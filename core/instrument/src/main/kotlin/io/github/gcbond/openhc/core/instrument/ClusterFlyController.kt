/*
 * 移植自 DiPlay-Geely-E01（https://github.com/MarioZero99/DiPlay-Geely-E01，GPL-3.0，提交 473fdc8）
 * 的 instrument/fly/ClusterFlyController.kt，只换了包名、按 OpenHC 的需要有改动。设计见 docs/CLUSTER-FLY-PORT-PLAN.md。
 *
 * 改动：不依赖安卓（时钟 [clock] 和延时 [postDelayed] 必须由宿主给，投屏界面用主线程 Handler）；
 * 「出流就预置导航状态」（[preArmOnStream]）DiPlay 默认开；OpenHC 默认关（预置会往仪表小区域推一组占位的导航数据，
 * 车主没用飞屏时仪表也一直亮着导航卡片），诊断页可以用 [setPreArmOnStream] 在投屏中打开做对照（DiPlay 的主路径就是预置）。
 */
package io.github.gcbond.openhc.core.instrument

import io.github.gcbond.openhc.core.instrument.ThreeFingerSwipeDetector.Decision

/** Where the factory commands really go. The Activity sends them; tests record them. */
fun interface FlyCommandSink {
    /** False means the command did not get out. Only a failed [FlyCommand.FLY_LEFT] aborts. */
    fun send(command: FlyCommand): Boolean
}

/**
 * Joins the gesture, the state machine, the cluster's display and the centre screen's picture.
 *
 * The session and everything that steers it sit behind one lock: the Activity puts its picture on the
 * cluster and reports the first cluster frame on one side, gestures arrive on the other. The same
 * decoder feeds both screens, so there is nothing to subscribe to and no second picture to start.
 */
class ClusterFlyController(
    private val commands: FlyCommandSink,
    private val showWarning: (String) -> Unit,
    /** Whether the head unit has finished the settings that make the layer usable. */
    private val provisioned: () -> Boolean = { true },
    private val log: (String) -> Unit = {},
    /** The clock the one-second gates are measured on (the head unit's uptime). */
    private val clock: () -> Long,
    /** Runs [action] after [delay] milliseconds, on the thread the controller is used from. */
    private val postDelayed: (Long, () -> Unit) -> Unit,
    /** Runs once when the left step has gone out, so the Activity can put its picture on the cluster. */
    private val onLayerOpened: () -> Unit = {},
    /** Posts to the main thread. The decoder runs on the fly thread, the presentation does not. */
    private val onMain: (() -> Unit) -> Unit = { action -> action() },
    /** The Activity takes its cluster window down. Called once per failed picture. */
    private val onGiveUp: () -> Unit = {},
    /**
     * The picture chain stopped at a hop the controller owns: `surface` when the cluster never
     * brings a surface, `frame` when the mirror never puts a buffer on it.
     */
    private val onPictureFailed: (String) -> Unit = {},
    /**
     * Asks Extra to open or close the page and reports what its log proves. The default answers
     * synchronously so the controller's own tests need no Extra; the Activity must supply the real one.
     */
    private val confirmPage: (FlyCommand, (PageWitness) -> Unit) -> Unit = { command, report ->
        val proof = if (command == FlyCommand.FLY_LEFT) PageProof.OPENED else PageProof.CLOSED
        report(PageWitness(proof))
    },
    /** DiPlay's "pre-arm": navigation flag, 1900 and 1887 go out as soon as the stream starts. See [setPreArmOnStream]. */
    preArmOnStream: Boolean = true,
    /**
     * OpenHC: the picture goes onto the cluster *before* the page flips. 2026-12-04 on the car the page
     * flipped, the window came up and the first frame was drawn, and the cluster still showed the factory
     * UI. The factory navigation draws its own picture on that display first and is flipped to afterwards,
     * so the order here is turned around: when true the opening's `FLY_LEFT` is held, [onFrontSent]
     * tells the host to put its window up right after `NAV_FRONT`, and the page is flipped once the host
     * reports the first cluster frame with [onPicturePrepared] — or, after [PREPARE_WAIT_MILLIS], anyway,
     * which is never worse than flipping blind.
     */
    private val holdPageForPicture: Boolean = false,
    private val onFrontSent: () -> Unit = {},
) {

    private val session = ClusterFlySession(log)

    /** The session's phase, for tests and for anything that only reads. */
    val phase: FlyPhase
        get() = session.currentPhase

    /** The one lock. Taken by gestures, safety broadcasts and the mirror's callbacks. */
    private val lock = Any()

    /** Whether the navigation state is pre-armed when a stream starts; switched at runtime by [setPreArmOnStream]. */
    private var preArmOnStream = preArmOnStream

    /** Before any command has been sent. Not `0`: uptime can legitimately start there. */
    private var lastCommandAt = NO_TIME

    /** When the last MCU write actually went out. The gap line measures these, not broadcasts. */
    private var lastMcuAt = NO_TIME

    /** The open's three MCU results, `skip` until that hop is reached. Printed once, at 1885. */
    private var chain1900 = FlyChainLog.SKIP
    private var chain1887 = FlyChainLog.SKIP
    private var chain1885 = FlyChainLog.SKIP

    /** Pre-armed state set when CarPlay starts (and re-armed after a clean close). */
    private var preArmEnabled = false
    private var preArmed = false
    private var preArmedFrontOk = false
    private var preArm1900 = FlyChainLog.SKIP
    private var preArm1887 = FlyChainLog.SKIP

    private var radar = false
    private var ecall = false

    /** The projection is the navigation picture the cluster's map page is being pointed at. */
    private var carPlayActive = true

    /** A step scheduled before a session ended belongs to the old session and is dropped. */
    private var generation = 0

    /**
     * The wait for the cluster's picture. The three-second one runs from FLY_LEFT; the five-second
     * one replaces it when the cluster's surface arrives.
     */
    private var videoTimeoutGeneration = 0

    /** The opening's `FLY_LEFT`, waiting for the host's first cluster frame (only with [holdPageForPicture]). */
    private var heldPage: FlyStep? = null
    private var heldPageGeneration = 0
    private var pagePrepared = false

    /**
     * The host reports that its picture is on the cluster (first frame drawn), or that it will not come.
     * A held `FLY_LEFT` goes out as soon as its gap after `NAV_FRONT` has passed; nothing is flipped
     * earlier than the factory's one-second interval allows. Ignored when nothing is held.
     */
    fun onPicturePrepared() {
        synchronized(lock) {
            val step = heldPage ?: return
            pagePrepared = true
            // The due-time post (or the wait's last chance) is already queued and sends it then; only a picture
            // that comes after both have passed is sent from here.
            if (step.sendAtMillis <= clock()) sendHeldPageLocked(heldPageGeneration)
        }
    }

    private fun holdPage(step: FlyStep, expected: Int) {
        heldPage = step
        heldPageGeneration = expected
        pagePrepared = false
        val wait = (step.sendAtMillis - clock()).coerceAtLeast(0L)
        if (wait == 0L) {
            sendHeldPageLocked(expected)
        } else {
            postDelayed(wait) {
                synchronized(lock) { sendHeldPageLocked(expected) }
            }
        }
    }

    /**
     * Sends the held `FLY_LEFT`. At its due time the picture is given [PREPARE_WAIT_MILLIS] more unless
     * this already is that second call; past that the page is flipped without it and the line says so.
     * The session's due time moves with the wait, so a right swipe in the meantime still sees the arming
     * phase and takes everything back.
     */
    private fun sendHeldPageLocked(expected: Int, lastChance: Boolean = false) {
        if (generation != expected) return
        val step = heldPage ?: return
        if (pagePrepared && step.sendAtMillis > clock()) {
            // Run early: the factory's gap after the front message has not passed yet.
            val wait = step.sendAtMillis - clock()
            postDelayed(wait) {
                synchronized(lock) { sendHeldPageLocked(expected, lastChance) }
            }
            return
        }
        if (!pagePrepared) {
            if (!lastChance) {
                log(ClusterFlyLog.pageHeld())
                val until = clock() + PREPARE_WAIT_MILLIS
                session.deferFlyStep(until)
                postDelayed(PREPARE_WAIT_MILLIS) {
                    synchronized(lock) { sendHeldPageLocked(expected, lastChance = true) }
                }
                return
            }
            log(ClusterFlyLog.pageUnprepared())
        } else {
            log(ClusterFlyLog.pagePrepared())
        }
        heldPage = null
        // Sent before the time the wait moved the due time to: the wait starts with this send.
        session.flyStepSent(clock())
        sendStep(step)
    }

    fun onGesture(decision: Decision, preArmed: Boolean = false) {
        synchronized(lock) {
            val now = clock()
            when (decision) {
                Decision.FLY_LEFT -> {
                    log(ClusterFlyLog.gesture(FlyDirection.LEFT))
                    if (this.preArmed && !this.preArmedFrontOk) {
                        log(ClusterFlyLog.blocked(FlyBlock.TOO_SOON))
                        ClusterFlyWarning.text(FlyBlock.TOO_SOON)?.let(showWarning)
                        return
                    }
                    val usePreArmed = preArmed || (this.preArmed && this.preArmedFrontOk)
                    val effect = session.onLeft(now, conditions(now), usePreArmed)
                    if (usePreArmed && effect.steps.isNotEmpty()) {
                        chain1900 = if (this.preArmed) preArm1900 else FlyChainLog.TRUE
                        chain1887 = if (this.preArmed) preArm1887 else FlyChainLog.TRUE
                        chain1885 = FlyChainLog.SKIP
                        this.preArmed = false
                        this.preArmedFrontOk = false
                    }
                    handle(effect)
                }

                Decision.FLY_RIGHT -> {
                    log(ClusterFlyLog.gesture(FlyDirection.RIGHT))
                    val effect = session.onRight(now, conditions(now))
                    handle(effect)
                    if (effect.phase == FlyPhase.CLOSING) {
                        onGiveUp()
                    }
                }

                Decision.TRIGGER -> log(ClusterFlyLog.gestureDown())
                else -> Unit
            }
        }
    }

    /** A tap on the "cluster" button: left when nothing is flying, right when it is. */
    fun onToggle() {
        synchronized(lock) {
            if (session.currentPhase == FlyPhase.IDLE) {
                onGesture(Decision.FLY_LEFT)
            } else if (session.currentPhase == FlyPhase.PUSHING) {
                onGesture(Decision.FLY_RIGHT)
            }
        }
    }

    /**
     * The cluster's surface arrived and the window change is under way.
     */
    fun onMirrorStarted() {
        synchronized(lock) {
            val expected = ++videoTimeoutGeneration
            postDelayed(MIRROR_WAIT_TIMEOUT_MILLIS) {
                synchronized(lock) {
                    if (videoTimeoutGeneration != expected) return@synchronized
                    if (session.currentPhase != FlyPhase.WAITING_FOR_VIDEO) return@synchronized
                    onPictureFailed("frame")
                    onMirrorFailed()
                }
            }
        }
    }

    /** The first frame really reached the cluster: the picture is live. Idempotent. */
    fun onMirrorReady() {
        synchronized(lock) {
            videoTimeoutGeneration++
            if (session.currentPhase == FlyPhase.PUSHING) return
            val effect = session.onDisplayReady(clock())
            if (effect.phase != FlyPhase.PUSHING) return
            handle(effect)
        }
    }

    /**
     * The mirror could not come up, or no cluster frame arrived in time.
     *
     * The layer is up (1885 already went out), so it has to be covered again. The close obeys the
     * factory's one-second interval like any other; [ClusterFlySession.onRight] decides that.
     */
    fun onMirrorFailed() {
        synchronized(lock) {
            videoTimeoutGeneration++
            val phase = session.currentPhase
            if (phase != FlyPhase.WAITING_FOR_VIDEO && phase != FlyPhase.PUSHING) return
            val effect = session.onRight(clock(), conditions(clock()))
            handle(effect)
            onGiveUp()
        }
    }

    fun onRadar(active: Boolean) {
        synchronized(lock) {
            if (radar == active) return
            radar = active
            safetyChanged(if (active) FlyBlock.RADAR else null)
        }
    }

    fun onEcall(active: Boolean) {
        synchronized(lock) {
            if (ecall == active) return
            ecall = active
            safetyChanged(if (active) FlyBlock.ECALL else null)
        }
    }

    /** A screen stream is active again: the picture the cluster flies to is back. */
    fun onCarPlayStarted() {
        synchronized(lock) {
            carPlayActive = true
            if (!preArmOnStream) return
            preArmEnabled = true
            schedulePreArmIfIdle()
        }
    }

    /**
     * OpenHC: switches "pre-arm on stream" while a projection is running.
     *
     * 2026-12-04 on the car: page flipped, window up, first frame drawn — and the cluster still showed the
     * factory UI, the same as every version before. Every command of ours is byte-identical to DiPlay's; the
     * one difference left is that DiPlay pre-arms (navigation flag, 1900, 1899 and 1887 go out when the stream
     * starts, long before the swipe) and OpenHC sends all of it within one second of the swipe. This lets
     * the owner compare both in one sitting. On: the state goes out at once. Off: it is taken back if the
     * page is not showing.
     */
    fun setPreArmOnStream(enabled: Boolean) {
        synchronized(lock) {
            if (preArmOnStream == enabled) return
            preArmOnStream = enabled
            if (enabled) {
                log("fly.prearm on")
                preArmEnabled = true
                schedulePreArmIfIdle()
            } else {
                log("fly.prearm off")
                preArmEnabled = false
                if (session.currentPhase == FlyPhase.IDLE && preArmed) {
                    val hadFront = preArmedFrontOk
                    preArmed = false
                    preArmedFrontOk = false
                    preArm1900 = FlyChainLog.SKIP
                    preArm1887 = FlyChainLog.SKIP
                    disarmPreArmLocked(clock(), hadFront)
                }
            }
        }
    }

    /**
     * CarPlay ended and the layer has to come down.
     *
     * The close is judged on the session that was live — conditions are taken before the navigation
     * flag falls, or the gate would answer `NOT_NAVIGATING` and no close command would ever go out.
     */
    fun onCarPlayEnded() {
        synchronized(lock) {
            generation++
            preArmEnabled = false
            val now = clock()
            if (session.currentPhase == FlyPhase.IDLE && preArmed) {
                val hadFront = preArmedFrontOk
                preArmed = false
                preArmedFrontOk = false
                preArm1900 = FlyChainLog.SKIP
                preArm1887 = FlyChainLog.SKIP
                carPlayActive = false
                disarmPreArmLocked(now, hadFront)
                return
            }
            preArmed = false
            preArmedFrontOk = false
            preArm1900 = FlyChainLog.SKIP
            preArm1887 = FlyChainLog.SKIP
            val effect = session.onCarPlayEnded(now, conditions(now))
            carPlayActive = false
            handle(effect)
        }
        // The window is still open on the cluster. Take it down; a new session at the same display
        // must be able to attach again.
        onGiveUp()
    }

    /** The Activity is going away: no warning, no commands, no sockets. */
    fun close() {
        synchronized(lock) {
            generation++
            // The waits belong to this Activity; if it is gone, so are the timers.
            videoTimeoutGeneration++
        }
    }

    /**
     * The system took the presentation's display away. The session must not stay in PUSHING: the
     * next left swipe would be swallowed as if the layer were still up.
     */
    fun onClusterDisplayLost() {
        endPicture("display gone")
    }

    private fun endPicture(reason: String) {
        onMain {
            synchronized(lock) {
                if (session.currentPhase == FlyPhase.PUSHING) {
                    // 1885 already lifted the layer, so it has to be covered again.
                    val effect = session.onRight(clock(), conditions(clock()))
                    handle(effect)
                    onGiveUp()
                } else {
                    abortSession(reason)
                }
            }
        }
    }

    private fun conditions(now: Long): FlyConditions = FlyConditions(
        navigationArmed = carPlayActive,
        deviceProvisioned = provisioned(),
        reversing = false,
        radar = radar,
        ecall = ecall,
        millisSinceLastClusterCommand = when (lastCommandAt) {
            NO_TIME -> Long.MAX_VALUE
            else -> now - lastCommandAt
        },
    )

    private fun handle(effect: FlyEffect) {
        effect.warning?.let { block -> ClusterFlyWarning.text(block)?.let(showWarning) }

        if (effect.steps.isNotEmpty()) {
            // A new command pair supersedes anything still queued from the old one — a right swipe
            // during the left pair must not be followed by a late FLY_LEFT.
            generation++
        }
        val expected = generation
        var frontScheduled = false
        for (step in effect.steps) {
            if (step.command == FlyCommand.NAV_FRONT && !step.retraction) frontScheduled = true
            if (holdPageForPicture && step.command == FlyCommand.FLY_LEFT && !step.retraction) {
                // The window goes up as soon as the front message is on its way (a pre-armed opening has
                // no front message of its own: the window goes up now).
                if (!frontScheduled) onFrontSent()
                holdPage(step, expected)
                continue
            }
            val delay = (step.sendAtMillis - clock()).coerceAtLeast(0L)
            if (delay == 0L) {
                sendStep(step)
            } else {
                postDelayed(delay) {
                    synchronized(lock) {
                        if (generation == expected) sendStep(step)
                    }
                }
            }
        }
    }

    private fun sendStep(step: FlyStep) {
        log(ClusterFlyLog.command(step.command))
        val now = clock()
        // The gap line is written before the send so it reflects the interval the factory sees. A
        // broadcast is not an MCU write and shares an instant with the 1900 next to it.
        if (isMcu(step.command)) {
            log(ClusterFlyLog.mcuGap(if (lastMcuAt == NO_TIME) null else now - lastMcuAt))
        }
        val ok = commands.send(step.command)
        // A withdrawal does not restart the gate's interval: the driver waits one second from the
        // failure, not one second from the message that takes the failure back.
        if (isMcu(step.command)) lastMcuAt = now
        if (!step.retraction) lastCommandAt = now
        // The front message is out: the host may put its picture on the cluster (the page is still unflipped).
        if (step.command == FlyCommand.NAV_FRONT && !step.retraction) onFrontSent()
        // The three MCU results, printed once as one line when the last one is known.
        if (!step.retraction) recordChain(step.command, ok)
        // The mode write never reached RpcService. The front and the page have no meaning without
        // it, so they are withdrawn instead of being sent to a factory that ignores them.
        if (step.command == FlyCommand.NAV_MODE_ON && !ok) {
            abortSession("1900 on false")
            return
        }
        if (step.command == FlyCommand.FLY_LEFT) {
            if (!ok) {
                // The broadcast never left. Waiting for a page nobody asked the factory to open
                // would just keep the next swipe locked out.
                abortSession("page send false")
                return
            }
            // The broadcast is out; the page is still unproven. Do not attach the picture yet.
            handle(session.onWaitTimeout(clock()))
            val generationAtSend = generation
            var settled = false
            val settle: (PageWitness) -> Unit = { witness ->
                synchronized(lock) {
                    if (generation == generationAtSend && !settled) {
                        settled = true
                        applyOpenWitness(witness)
                    }
                }
            }
            confirmPage(step.command, settle)
            // A slow or hung logcat must not leave an already-lifted page with no picture; after
            // three seconds the broadcast counts as unconfirmed and the picture attaches.
            postDelayed(WITNESS_ASK_TIMEOUT_MILLIS) {
                synchronized(lock) {
                    if (generation == generationAtSend && !settled) {
                        settled = true
                        applyOpenWitness(PageWitness(PageProof.UNCONFIRMED))
                    }
                }
            }
            return
        }
        if (step.command == FlyCommand.FLY_RIGHT && ok) {
            confirmPage(step.command) { witness ->
                synchronized(lock) {
                    log(
                        if (witness.proof == PageProof.CLOSED) {
                            ClusterFlyLog.page(PageProof.CLOSED)
                        } else {
                            ClusterFlyLog.pageCloseMiss()
                        },
                    )
                }
            }
        }
        if (step.command == FlyCommand.NAV_BACK) {
            // Advance CLOSING -> IDLE now that the final close command has gone out, then re-arm
            // if CarPlay is still active so the next left swipe works without a 2s wait.
            session.onWaitTimeout(clock())
            if (preArmEnabled && carPlayActive && session.currentPhase == FlyPhase.IDLE) {
                schedulePreArmIfIdle()
            }
        }
    }

    /**
     * The page is proven (or could not be proven): the picture may attach only on a page Extra
     * opened. A denied, dropped or missing page is a factory refusal, never a reason to write 1885.
     */
    private fun applyOpenWitness(witness: PageWitness) {
        log(ClusterFlyLog.page(witness.proof))
        when (witness.proof) {
            PageProof.OPENED -> {
                chain1885 = FlyChainLog.TRUE
                emitChain(FlyChainLog.OK, null)
                attachIfWaiting()
            }
            PageProof.UNCONFIRMED -> {
                // The page did happen as far as we can tell; the summary omits `at=`.
                chain1885 = FlyChainLog.UNCONFIRMED
                emitChain(FlyChainLog.UNCONFIRMED, null)
                attachIfWaiting()
            }
            else -> {
                chain1885 = FlyChainLog.FALSE
                emitChain(FlyChainLog.FAIL, "1885")
                abortSession("page ${witness.proof.name.lowercase()}")
            }
        }
    }

    /** Puts the window up and starts the three-second wait, only while the session is waiting. */
    private fun attachIfWaiting() {
        if (session.currentPhase != FlyPhase.WAITING_FOR_VIDEO) return
        onLayerOpened()
        scheduleVideoTimeout()
    }

    private fun recordChain(command: FlyCommand, ok: Boolean) {
        val value = if (ok) FlyChainLog.TRUE else FlyChainLog.FALSE
        when (command) {
            FlyCommand.NAV_MODE_ON -> {
                chain1900 = value
                chain1887 = FlyChainLog.SKIP
                chain1885 = FlyChainLog.SKIP
                if (!ok) emitChain(FlyChainLog.FAIL, "1900")
            }
            FlyCommand.NAV_FRONT -> chain1887 = value
            else -> Unit
        }
    }

    private fun emitChain(result: String, at: String?) {
        log(FlyChainLog.commands(result, at, chain1900, chain1887, chain1885))
        chain1900 = FlyChainLog.SKIP
        chain1887 = FlyChainLog.SKIP
        chain1885 = FlyChainLog.SKIP
    }

    /** Starts the three-second clock. Only a real ask from the cluster cancels it. */
    private fun scheduleVideoTimeout() {
        val expected = ++videoTimeoutGeneration
        postDelayed(VIDEO_ASK_TIMEOUT_MILLIS) {
            synchronized(lock) {
                if (videoTimeoutGeneration != expected) return@synchronized
                if (session.currentPhase != FlyPhase.WAITING_FOR_VIDEO) return@synchronized
                onPictureFailed("surface")
                abortSession("cluster silent")
            }
        }
    }

    /**
     * Takes back what the opening sent and returns to idle.
     *
     * No `FLY_RIGHT`: the page change never took effect, so there is no layer to cover. The
     * navigation flag and the factory's front message are withdrawn; `handle` puts the owed
     * `NAV_BACK` on the queue under a new generation, so a second swipe cancels it.
     */
    private fun abortSession(reason: String) {
        onGiveUp()
        videoTimeoutGeneration++
        val effect = session.onAbort(clock())
        // The session refuses to abort a picture that is already flowing (it has no steps). Tearing
        // the link down anyway would leave the state machine pushing with nothing behind it.
        if (effect.steps.isEmpty()) return
        log(ClusterFlyLog.abort(reason))
        showWarning(ClusterFlyWarning.pageUnchanged())
        handle(effect)
    }

    private fun isMcu(command: FlyCommand): Boolean = when (command) {
        FlyCommand.NAV_ON,
        FlyCommand.NAV_OFF,
        FlyCommand.FLY_LEFT,
        FlyCommand.FLY_RIGHT,
        -> false
        else -> true
    }

    private fun safetyChanged(block: FlyBlock?) {
        if (block != null) log(ClusterFlyLog.safetyOn(block)) else log(ClusterFlyLog.safetyOff())
        val now = clock()
        handle(session.onSafety(conditions(now), now))
    }

    private fun millisUntilMcuReady(now: Long): Long {
        val latest = when {
            lastCommandAt == NO_TIME -> lastMcuAt
            lastMcuAt == NO_TIME -> lastCommandAt
            else -> maxOf(lastCommandAt, lastMcuAt)
        }
        if (latest == NO_TIME) return 0L
        return (ClusterFlyGate.MIN_COMMAND_INTERVAL_MILLIS - (now - latest)).coerceAtLeast(0L)
    }

    private fun schedulePreArmIfIdle() {
        if (!carPlayActive || session.currentPhase != FlyPhase.IDLE || preArmed) return
        val now = clock()
        val mcuWait = millisUntilMcuReady(now)
        if (mcuWait > 0L) {
            val expected = generation
            postDelayed(mcuWait) {
                synchronized(lock) {
                    if (generation == expected) schedulePreArmIfIdle()
                }
            }
            return
        }
        val cond = conditions(now)
        if (ClusterFlyGate.decide(cond) != FlyBlock.NONE) return

        log(ClusterFlyLog.command(FlyCommand.NAV_ON))
        commands.send(FlyCommand.NAV_ON)
        log(ClusterFlyLog.command(FlyCommand.NAV_MODE_ON))
        log(ClusterFlyLog.mcuGap(if (lastMcuAt == NO_TIME) null else now - lastMcuAt))
        val ok1900 = commands.send(FlyCommand.NAV_MODE_ON)
        lastMcuAt = now
        lastCommandAt = now
        preArm1900 = if (ok1900) FlyChainLog.TRUE else FlyChainLog.FALSE
        if (!ok1900) {
            preArmed = false
            preArmedFrontOk = false
            return
        }
        preArmed = true
        preArmedFrontOk = false
        preArm1887 = FlyChainLog.SKIP
        val expected = generation
        postDelayed(ClusterFlySequencer.MCU_GAP_MILLIS) {
            synchronized(lock) {
                if (generation != expected || !preArmed || !carPlayActive ||
                    session.currentPhase != FlyPhase.IDLE
                ) {
                    return@synchronized
                }
                val t = clock()
                log(ClusterFlyLog.command(FlyCommand.NAV_FRONT))
                log(ClusterFlyLog.mcuGap(if (lastMcuAt == NO_TIME) null else t - lastMcuAt))
                val ok1887 = commands.send(FlyCommand.NAV_FRONT)
                lastMcuAt = t
                lastCommandAt = t
                preArm1887 = if (ok1887) FlyChainLog.TRUE else FlyChainLog.FALSE
                if (!ok1887) {
                    // Do not leave preArmed=true with front=false, or every swipe would hit TOO_SOON.
                    preArmed = false
                    preArmedFrontOk = false
                    return@synchronized
                }
                preArmedFrontOk = true
            }
        }
    }

    private fun disarmPreArmLocked(now: Long, hadFront: Boolean) {
        val wait = millisUntilMcuReady(now)
        if (wait > 0L) {
            val expected = generation
            postDelayed(wait) {
                synchronized(lock) {
                    if (generation == expected) disarmPreArmNowLocked(clock(), hadFront)
                }
            }
            return
        }
        disarmPreArmNowLocked(now, hadFront)
    }

    private fun disarmPreArmNowLocked(now: Long, hadFront: Boolean) {
        log(ClusterFlyLog.command(FlyCommand.NAV_MODE_OFF))
        log(ClusterFlyLog.mcuGap(if (lastMcuAt == NO_TIME) null else now - lastMcuAt))
        commands.send(FlyCommand.NAV_MODE_OFF)
        lastMcuAt = now
        lastCommandAt = now
        log(ClusterFlyLog.command(FlyCommand.NAV_OFF))
        commands.send(FlyCommand.NAV_OFF)
        if (!hadFront) return
        val expected = generation
        postDelayed(ClusterFlySequencer.MCU_GAP_MILLIS) {
            synchronized(lock) {
                if (generation != expected) return@synchronized
                val t = clock()
                log(ClusterFlyLog.command(FlyCommand.NAV_BACK))
                log(ClusterFlyLog.mcuGap(if (lastMcuAt == NO_TIME) null else t - lastMcuAt))
                commands.send(FlyCommand.NAV_BACK)
                lastMcuAt = t
            }
        }
    }

    private companion object {
        const val NO_TIME = Long.MIN_VALUE

        /** How long Extra's log has to answer before the page is treated as unconfirmed. */
        const val WITNESS_ASK_TIMEOUT_MILLIS = 3_000L

        /** How long the cluster has to bring its display up after a successful 1885. */
        const val VIDEO_ASK_TIMEOUT_MILLIS = 3_000L

        /** How long the mirror has to put one frame on the cluster after the window changed. */
        const val MIRROR_WAIT_TIMEOUT_MILLIS = 5_000L

        /**
         * With the page held for the picture: how long past the page's due time the first cluster frame
         * may take before the page is flipped without it.
         */
        const val PREPARE_WAIT_MILLIS = 4_000L
    }
}
