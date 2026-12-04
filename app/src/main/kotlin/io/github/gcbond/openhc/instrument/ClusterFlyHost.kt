package io.github.gcbond.openhc.instrument

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import android.widget.Toast
import io.github.gcbond.openhc.MainActivity
import io.github.gcbond.openhc.core.instrument.ClusterFlyController
import io.github.gcbond.openhc.core.instrument.ClusterFlyGate
import io.github.gcbond.openhc.core.instrument.ClusterFlyLog
import io.github.gcbond.openhc.core.instrument.ClusterFlySequencer
import io.github.gcbond.openhc.core.instrument.FlyChain
import io.github.gcbond.openhc.core.instrument.FlyChainLog
import io.github.gcbond.openhc.core.instrument.FlyCommand
import io.github.gcbond.openhc.core.instrument.FlyDisplayInfo
import io.github.gcbond.openhc.core.instrument.FlyPhase
import io.github.gcbond.openhc.core.instrument.PageProof
import io.github.gcbond.openhc.core.instrument.ThreeFingerSwipeDetector
import io.github.gcbond.openhc.core.instrument.chooseClusterDisplay
import io.github.gcbond.openhc.core.instrument.displayLines
import io.github.gcbond.openhc.platform.instrument.ClusterFlyMcu
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.media.ClusterMirror
import io.github.gcbond.openhc.platform.media.DisplayRefreshRate
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.platform.wifi.E01RootShell
import io.github.gcbond.openhc.settings.AppSettings

/**
 * 仪表飞屏在 OpenHC 里的宿主：把状态机（core 的 [ClusterFlyController]）、车机指令（[ClusterFlyMcu] + 两个广播）、
 * 画面镜像（[ClusterMirror]）和仪表窗口（[FlyClusterPresentation]）串起来。DiPlay 那边这一层长在 CarPlayHostActivity 里，
 * 这里单独成一个类，MainActivity 只做三件事：解码器来了交给 [attachDecoder]、手势交给 [onGesture]、销毁时 [close]。
 *
 * 两条路，由设置「仪表飞屏」决定：
 * - 关（默认）：和以前完全一样，解码器直接出中控的 SurfaceView；
 * - 开：解码器整个会话都出在 [ClusterMirror] 的纹理上，GL 线程画到中控；三指左滑 / 「仪表」按钮后再多挂一个仪表窗口。
 *   E01（安卓 5.1）上解码器换 Surface 必然重建、要等下一个关键帧，HiCar 又没法请求关键帧，所以不照 DiPlay 那样
 *   「飞屏时才把解码器换到纹理上」——那样每次飞屏画面都要黑一阵。
 *
 * 1885（掀开仪表的地图层）只能由 Extraservice 的 ThreeFingerReceiver 去写，本应用只发三指广播，然后抄它自己的 logcat
 * 看页到底翻没翻（[FlyTraceCapture]）：这台车没有 adb，导出的日志是唯一的证据。
 */
internal class ClusterFlyHost(private val activity: MainActivity, private val settings: AppSettings) {

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 这一次投屏的控制器；没有投屏、或者设置关着时为 null。 */
    private var controller: ClusterFlyController? = null

    /** GL 镜像；设置开着、投屏中、且建得起来时非 null。 */
    private var mirror: ClusterMirror? = null

    /** 正对着镜像画面的解码器。 */
    private var mirrorDecoder: VideoDecoder? = null

    /** 这次投屏 GL 这条路已经失败过：退回直出，不再试。 */
    private var mirrorRefused = false

    private var presentation: FlyClusterPresentation? = null

    /** 正在进行的那一次挂图的链路，各步的结果。 */
    private var chain: FlyChain? = null

    private var videoWidth = 0
    private var videoHeight = 0

    /** 最近一条三指广播发出时的系统时间，给 [FlyTraceCapture] 筛日志行用。 */
    @Volatile
    private var pageSentAtWallMs = 0L

    private var lastDebugAt = Long.MIN_VALUE

/** 诊断页翻页没等到 Extraservice 的任何新行时，隔这么久补发一次（只补一次）。 */
private val RESEND_DELAY_MILLIS = 800L

    /** 设置里开着「仪表飞屏」。 */
    val enabled: Boolean get() = settings.clusterFly

    /** 画面正走 GL 镜像（设置开着才可能）。 */
    val mirrored: Boolean get() = mirror != null

    /** 仪表上正在飞（或正在飞过去）。给界面上的按钮定文字。 */
    val busy: Boolean
        get() = when (controller?.phase) {
            FlyPhase.PUSHING, FlyPhase.WAITING_FOR_VIDEO -> true
            else -> false
        }

    /**
     * 解码器来了 / 换了 / 没了（界面线程）。同一条解码器重复传没有影响。
     * 设置关着就是直出：交给 [io.github.gcbond.openhc.projection.ProjectionView.attachDecoder]；
     * 开着就先把解码器换到镜像的纹理上，中控的 Surface 由镜像接手。
     */
    fun attachDecoder(decoder: VideoDecoder?) {
        val old = mirrorDecoder
        if (decoder === old) return
        if (decoder == null) mirrorRefused = false
        if (old != null) {
            // 旧的解码器要走了：仪表上还飞着就先收回来（要走完关闭序列，不能直接扔），再让解码器离开纹理，最后关镜像。
            detachFromMirror()
        }
        if (decoder == null || !enabled || mirrorRefused) {
            activity.projectionView.attachDecoder(decoder)
            return
        }
        val created = ClusterMirror { line -> Log.i(TAG, line) }
        val texture = created.start(videoWidth, videoHeight, mirrorListener)
        if (texture == null) {
            created.close()
            mirrorRefused = true
            Log.w(TAG, "飞屏：GL 镜像建不起来，这次投屏退回解码器直出")
            activity.projectionView.attachDecoder(decoder)
            return
        }
        mirror = created
        mirrorDecoder = decoder
        controller = newController().also { it.onCarPlayStarted() }
        decoder.setSurface(texture)
        activity.projectionView.setSurfaceListener { surface ->
            if (surface != null) {
                decoder.setDisplayTiming(DisplayRefreshRate.timingOf(activity.projectionView.display))
                created.attachCenter(surface)
            } else {
                created.detachCenter()
            }
        }
        Log.i(TAG, "飞屏：解码器输出走 GL 镜像（中控${videoWidth}x${videoHeight}），三指左滑或点「仪表」推到仪表")
    }

    /** 画面尺寸（解码器给的）：镜像给纹理定缓冲大小。 */
    fun setVideoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        videoWidth = width
        videoHeight = height
        mirror?.setFrameSize(width, height)
    }

    /** 三指手势的结果（界面线程）。 */
    fun onGesture(decision: ThreeFingerSwipeDetector.Decision) {
        controller?.onGesture(decision)
    }

    /** 投屏页上「仪表」按钮：没飞就飞过去，飞着就收回来。 */
    fun toggle() {
        val fly = controller
        if (fly == null) {
            toast(
                if (mirrorDecoder != null && mirrorRefused) "这台车上画面镜像建不起来（或已退回直出），仪表飞屏用不了，原因看诊断日志"
                else "还没进入投屏，仪表不会换页",
            )
            return
        }
        val wasBusy = fly.phase != FlyPhase.IDLE
        fly.onToggle()
        if (!wasBusy) toast("正在推到仪表：车机要求指令间隔 1 秒，大约要 4 秒，请稍等")
    }

    /**
     * 诊断页「仪表」一排按钮：不看状态机，直接发一条指令（三指广播照抄 Extraservice 的日志）。
     * 用来实车验证普通应用发的广播 Extraservice 认不认、RpcService 写不写得进去；两次之间至少隔 1 秒。
     */
    fun debug(command: FlyCommand, allowResend: Boolean = true) {
        val now = SystemClock.uptimeMillis()
        if (lastDebugAt != Long.MIN_VALUE && now - lastDebugAt < ClusterFlyGate.MIN_COMMAND_INTERVAL_MILLIS) {
            toast("刚才那条还没过 1 秒，稍等再按")
            return
        }
        lastDebugAt = now
        // 2026-12-01 实车：没有投屏时仪表那块屏上什么都没画，翻页成功也看不见。所以「飞到仪表」先把测试色块挂到仪表屏上。
        if (command == FlyCommand.FLY_LEFT && controller == null) showTestCard()
        val ok = sendCommand(command)
        Log.i(TAG, "fly.debug ${command.name} $ok")
        // 翻页到底出没出去、原车接不认普通应用的广播，只有 Extraservice 的 logcat 知道：每条广播后面都抄一次。
        when (command) {
            FlyCommand.FLY_LEFT, FlyCommand.FLY_RIGHT -> capturePageWitness(command == FlyCommand.FLY_LEFT, allowResend)
            FlyCommand.NAV_ON, FlyCommand.NAV_OFF -> FlyTraceCapture.rawAfter(if (command == FlyCommand.NAV_ON) "navon" else "navoff", navSentAtWallMs) {
                lines -> mainHandler.post { lines.forEach { Log.i(TAG, it) } }
            }
            else -> Unit
        }
        if (command == FlyCommand.FLY_RIGHT) mainHandler.postDelayed({ dismissTestCard() }, TEST_CARD_CLOSE_DELAY_MILLIS)
        val what = when (command) {
            FlyCommand.NAV_ON -> "导航开（广播）"
            FlyCommand.NAV_MODE_ON -> "导航模式开（1900 + 1899）"
            FlyCommand.NAV_FRONT -> "导航在前（1887）"
            FlyCommand.FLY_LEFT -> "飞到仪表（三指广播，1885 由 Extraservice 写）"
            FlyCommand.FLY_RIGHT -> "飞回中控（三指广播）"
            FlyCommand.NAV_MODE_OFF -> "导航模式关（1900 + 1899）"
            FlyCommand.NAV_OFF -> "导航关（广播）"
            FlyCommand.NAV_BACK -> "导航在后（1887）"
        }
        val extra = if (command == FlyCommand.FLY_LEFT) "。仪表上出现绿色色块 = 翻页成功；没出现看日志里的 fly.extra 行" else ""
        toast("已发：$what（${if (ok) "发出去了" else "没发出去"}）$extra。结果记在诊断日志里")
    }

    /**
     * 翻页的见证（Extraservice 的 logcat）：诊断页按的也抄，结果按 core 的 [FlyTrace] 判定写成 `fly.extra …` 行。
     * 没有控制器（没投屏）时以前不抄，2026-12-01 实车按了三个翻页指令，导出里一条见证都没有。
     */
    private fun capturePageWitness(left: Boolean, allowResend: Boolean = true) {
        val sentAt = pageSentAtWallMs
        FlyTraceCapture.captureAfter(if (left) "left" else "right", sentAt) { witness ->
            mainHandler.post {
                // 2026-12-02 实车：17:48:21 那条 left 广播没等到 Extraservice 的任何新行（接收器没跑或没记）；补发一次再看
                if (allowResend && witness.proof == PageProof.MISSING && lastDebugAt != Long.MIN_VALUE) {
                    Log.i(TAG, "fly.debug 翻页见证 $witness（广播后 Extraservice 没动静），800 毫秒后补发一次")
                    mainHandler.postDelayed({
                        lastDebugAt = Long.MIN_VALUE
                        debug(if (left) FlyCommand.FLY_LEFT else FlyCommand.FLY_RIGHT, allowResend = false)
                    }, RESEND_DELAY_MILLIS)
                    return@post
                }
                controller?.let { return@post }
                Log.i(TAG, "fly.debug 翻页见证 $witness（没投屏，仪表屏上没画面，翻过去也是空的）")
            }
        }
    }

    /**
     * 诊断页「一键飞屏测试」（不用投屏）。2026-12-01 实车：七个指令一条一条按，仪表没反应、也没色块。
     * 单按「飞到仪表」时车机的导航标志还是关的，Extraservice 的三指接收器不会翻页；DiPlay 的顺序是
     * 导航开（广播）→ 400 毫秒后在前（1887）→ 再 1000 毫秒后左滑（1885），导航模式（1900 + 1899）提前打开。
     * 这里先把测试色块挂到仪表屏，再按这个顺序把整套发一遍；15 秒后按相反顺序收回来，结果都写进诊断日志。
     */
    fun fullTest() {
        if (fullTestRunning) {
            toast("一键飞屏测试还在跑，等它跑完")
            return
        }
        showTestCard()
        if (testCard == null) return
        fullTestRunning = true
        mainHandler.removeCallbacks(fullTestSteps)
        Log.i(TAG, "fly.full 一键飞屏测试开始：色块已挂，按 DiPlay 顺序发指令")
        toast("一键飞屏测试：约 3 秒后仪表应出现绿色块，15 秒后收回")
        fullTestAt = SystemClock.uptimeMillis()
        fullTestIndex = 0
        mainHandler.postDelayed(fullTestSteps, 0)
    }

    private var fullTestRunning = false
    private var fullTestAt = 0L
    private var fullTestIndex = 0

    /** [指令, 发出时刻（毫秒，相对测试开始）]。 */
    private val fullTestPlan = listOf(
        FlyCommand.NAV_MODE_ON to 0L,
        FlyCommand.NAV_ON to 1_100L,
        FlyCommand.NAV_FRONT to 1_500L,
        FlyCommand.FLY_LEFT to 2_600L,
        FlyCommand.FLY_RIGHT to 17_600L,
        FlyCommand.NAV_BACK to 18_800L,
        FlyCommand.NAV_OFF to 19_900L,
        FlyCommand.NAV_MODE_OFF to 21_000L,
    )

    private val fullTestSteps = object : Runnable {
        override fun run() {
            if (fullTestIndex >= fullTestPlan.size) {
                fullTestRunning = false
                dismissTestCard()
                Log.i(TAG, "fly.full 一键飞屏测试结束：仪表上出现过绿色块 = 翻页、显示屏、窗口三样都通；没出现看 fly.extra 行")
                return
            }
            val (command, at) = fullTestPlan[fullTestIndex++]
            val elapsed = SystemClock.uptimeMillis() - fullTestAt
            if (elapsed < at) {
                fullTestIndex--
                mainHandler.postDelayed(this, at - elapsed)
                return
            }
            lastDebugAt = Long.MIN_VALUE
            debug(command)
            mainHandler.postDelayed(this, 0)
        }
    }

    // ---------------------------------------------------------------- 诊断：仪表测试色块

    private var testCard: FlyTestPresentation? = null
    private var testCardTicks = 0

    /** 最近一条导航开 / 关广播发出时的系统时间。 */
    @Volatile
    private var navSentAtWallMs = 0L

    /**
     * 在仪表那块屏上挂一块测试色块（[FlyTestPresentation]），每秒改一次数字，[TEST_CARD_LIFETIME_MILLIS] 后自己收。
     * 只用来回答一个问题：仪表到底能不能显示本应用画上去的东西。
     */
    private fun showTestCard() {
        if (testCard != null) {
            testCardTicks = 0
            return
        }
        val manager = activity.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val infos = if (manager == null) emptyList() else displayInfos()
        val chosen = chooseClusterDisplay(infos)
        val display = chosen?.let { c -> manager?.displays?.firstOrNull { it.displayId == c.id } }
        if (display == null) {
            Log.w(TAG, "fly.test 没有仪表那块屏（显示屏清单：${displayLines(infos, chosen).joinToString(" | ")}），测试画面挂不上")
            toast("车机没有报出仪表那块屏，测试画面挂不上")
            return
        }
        val card = FlyTestPresentation(activity, display)
        try {
            card.show()
        } catch (error: RuntimeException) {
            Log.w(TAG, "fly.test 测试画面 show 失败 ${error.javaClass.simpleName}")
            return
        }
        testCard = card
        testCardTicks = 0
        card.tick(0)
        mainHandler.postDelayed(testCardTick, 1_000L)
        mainHandler.postDelayed({ dismissTestCard() }, TEST_CARD_LIFETIME_MILLIS)
        Log.i(TAG, "fly.test 已在仪表屏上（id=${display.displayId}）挂了测试色块，现在按「飞到仪表」看仪表有没有色块")
    }

    private val testCardTick = object : Runnable {
        override fun run() {
            val card = testCard ?: return
            testCardTicks++
            card.tick(testCardTicks)
            mainHandler.postDelayed(this, 1_000L)
        }
    }

    private fun dismissTestCard() {
        val card = testCard ?: return
        testCard = null
        mainHandler.removeCallbacks(testCardTick)
        runCatching { card.dismiss() }.onFailure { Log.w(TAG, "fly.test 测试画面 dismiss 失败 ${it.javaClass.simpleName}") }
        Log.i(TAG, "fly.test 测试色块收了")
    }

    /** 投屏结束了（解码器没了之前调，见 [attachDecoder]）：仪表上还飞着就走关闭序列。 */
    private fun endFly() {
        val fly = controller ?: return
        if (fly.phase == FlyPhase.IDLE) return
        fly.onCarPlayEnded()
        // 关闭序列要分三步、隔着两秒才发完；控制器这时候不能 close（close 会作废排着的步骤）。
        mainHandler.postDelayed({ fly.close() }, CLOSE_SETTLE_MILLIS)
    }

    /** Activity 要没了：仪表上还飞着就收回来（连接本身归服务管，这里不动画面）；测试色块也收。 */
    fun close() {
        endFly()
        dismissTestCard()
    }

    /** 诊断页「飞屏预置」现在开没开（存设置的，下次投屏沿用）。 */
    fun preArm(): Boolean = settings.flyPreArm

    /**
     * 诊断页切「飞屏预置」：存下（下次投屏沿用）；正在投屏就当场生效——打开时马上把导航状态发出去，
     * 关掉时（没在飞屏）把它收回。副作用同 DiPlay：仪表会亮着一张导航卡片。
     */
    fun setPreArm(enabled: Boolean) {
        settings.flyPreArm = enabled
        Log.i(TAG, "诊断页：飞屏预置${if (enabled) "开" else "关"}（DiPlay 的做法：投屏一开始就把仪表置成导航状态，滑动时直接翻页）")
        val c = controller
        if (c == null) {
            toast(if (enabled) "已开：下次连接投屏时生效" else "已关：下次连接投屏时生效")
        } else {
            c.setPreArmOnStream(enabled)
            toast(if (enabled) "已开：仪表应该会出现导航卡片；现在三指左滑试试" else "已关")
        }
    }

    /** 给诊断页和导出文件：预检四样在不在、现在什么状态。任意线程（只读）。 */
    fun describe(): String {
        val sb = StringBuilder()
        val extras = ClusterFlySequencer.PACKAGE_EXTRASERVICE
        val pm = activity.packageManager
        val threeFinger = runCatching {
            pm.getReceiverInfo(ComponentName(extras, ClusterFlySequencer.RECEIVER_THREE_FINGER), 0)
            "有"
        }.getOrElse { "没有（${it.javaClass.simpleName}）" }
        val autonavi = runCatching {
            pm.getReceiverInfo(ComponentName(extras, ClusterFlySequencer.RECEIVER_NAV_STATE), 0)
            "有"
        }.getOrElse { "没有" }
        val rpc = ClusterFlyMcu.lookup() != null
        sb.appendLine("设置「仪表飞屏」: ${if (enabled) "开" else "关"}；这次投屏${if (mirrored) "走 GL 镜像" else "直出"}" +
            if (mirrorRefused) "（镜像建不起来，已退回直出）" else "")
        sb.appendLine("仪表状态: ${controller?.phase ?: FlyPhase.IDLE}")
        sb.appendLine("Extraservice（$extras）: 三指接收器 $threeFinger，导航状态接收器 $autonavi")
        sb.appendLine("RpcService（写 MCU 1900/1887/1899）: ${if (rpc) "在" else "拿不到"}")
        val displays = displayInfos()
        displayLines(displays, chooseClusterDisplay(displays)).forEach { sb.appendLine(it.replace("fly.", "")) }
        return sb.toString().trimEnd()
    }

    private fun displayInfos(): List<FlyDisplayInfo> {
        val manager = activity.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            ?: return emptyList()
        return manager.displays.map {
            FlyDisplayInfo(it.displayId, it.name, it.width, it.height, it.displayId == Display.DEFAULT_DISPLAY)
        }
    }

    // ---------------------------------------------------------------- 控制器的回调

    private fun newController(): ClusterFlyController = ClusterFlyController(
        commands = { sendCommand(it) },
        showWarning = { text -> toast(text) },
        log = { line -> Log.i(TAG, line) },
        clock = { SystemClock.uptimeMillis() },
        postDelayed = { delay, action -> mainHandler.postDelayed(action, delay) },
        onLayerOpened = { attachClusterPresentation() },
        onMain = { action -> mainHandler.post(action) },
        onGiveUp = { dismissCluster() },
        onPictureFailed = { at ->
            val c = chain
            if (c != null && at == "frame") c.frame = FlyChainLog.FALSE
            emitPicture(c, FlyChainLog.FAIL, at)
        },
        confirmPage = { command, report ->
            val which = if (command == FlyCommand.FLY_LEFT) "left" else "right"
            val sentAt = pageSentAtWallMs
            FlyTraceCapture.captureAfter(which, sentAt) { witness -> mainHandler.post { report(witness) } }
        },
        // 「出流就预置导航状态」默认不照 DiPlay 开：会让仪表小区域一直亮着一张占位的导航卡片。诊断页「飞屏预置」可以打开
        // （settings.flyPreArm）：2026-12-04 实车翻页、窗口、第一帧都成了仪表还是原车界面，而我们的指令和 DiPlay 逐字节相同，
        // 剩下的差别只有 DiPlay 是预置的——滑动时直接翻页。
        preArmOnStream = settings.flyPreArm,
        // 2026-12-04 实车：翻页、窗口、第一帧都成了，仪表上还是原车界面。原车导航是先往仪表那块屏上画、再被翻过去的，
        // 所以改成同样的顺序：1887 一发就把窗口挂到仪表屏上，等第一帧出来再发翻页广播（等不到也就照常翻）。
        holdPageForPicture = true,
        onFrontSent = { attachClusterPresentation() },
    )

    /**
     * 车机的指令，按序列器要的顺序发（DiPlay 的 sendFlyCommand）。
     * 导航开 / 关是给 `AutoNaviReceiver` 的广播（KEY_TYPE 10019，EXTRA_STATE 8 开 / 9 关），设置车机的导航标志；
     * 1900、1899、1887 直接写 RpcService，和车机自己的代理写的 Parcel 一样；翻页只发三指广播，1885 由 Extraservice 写。
     * 返回 true 只表示「交出去了」，页翻没翻要看 Extraservice 的日志（[FlyTraceCapture]）。
     */
    private fun sendCommand(command: FlyCommand): Boolean {
        val extras = ClusterFlySequencer.PACKAGE_EXTRASERVICE
        return when (command) {
            FlyCommand.NAV_MODE_ON, FlyCommand.NAV_MODE_OFF -> {
                val on = command == FlyCommand.NAV_MODE_ON
                // 2026-12-01 傍晚实车：一键测试里第一条「1900 开」RpcService 回了 0，后面几条都是 1；DiPlay 把这当失败放弃。
                // 这里补两次（间隔 150ms），还不成才算不成。
                var ok = ClusterFlyMcu.send1900(on)
                var tries = 1
                while (!ok && tries < 3) {
                    try {
                        Thread.sleep(NAV_MODE_RETRY_MILLIS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                    ok = ClusterFlyMcu.send1900(on)
                    tries++
                }
                if (tries > 1) Log.i(TAG, "fly.mcu 1900 ${if (on) "on" else "off"} 第 $tries 次才${if (ok) "成" else "没成"}")
                Log.i(TAG, ClusterFlyLog.mcu1900(on, ok))
                val ok1899 = ClusterFlyMcu.send1899Batch(on)
                Log.i(TAG, ClusterFlyLog.mcu1899(on, ok1899))
                ok
            }

            FlyCommand.NAV_FRONT, FlyCommand.NAV_BACK -> {
                val front = command == FlyCommand.NAV_FRONT
                val ok = ClusterFlyMcu.send(front)
                Log.i(TAG, ClusterFlyLog.mcu(front, ok))
                ok
            }

            FlyCommand.NAV_ON, FlyCommand.NAV_OFF -> {
                val on = command == FlyCommand.NAV_ON
                navSentAtWallMs = System.currentTimeMillis()
                sendBroadcast(
                    Intent(ClusterFlySequencer.ACTION_NAV_STATE)
                        .setClassName(extras, ClusterFlySequencer.RECEIVER_NAV_STATE)
                        .putExtra(ClusterFlySequencer.EXTRA_KEY_TYPE, ClusterFlySequencer.KEY_TYPE_NAV_STATE)
                        .putExtra(ClusterFlySequencer.EXTRA_STATE, if (on) ClusterFlySequencer.STATE_NAV_ON else ClusterFlySequencer.STATE_NAV_OFF),
                )
                Log.i(TAG, ClusterFlyLog.broadcast(on))
                true
            }

            FlyCommand.FLY_LEFT, FlyCommand.FLY_RIGHT -> {
                val open = command == FlyCommand.FLY_LEFT
                pageSentAtWallMs = System.currentTimeMillis()
                sendBroadcast(
                    Intent(ClusterFlySequencer.ACTION_THREE_FINGER)
                        .setClassName(extras, ClusterFlySequencer.RECEIVER_THREE_FINGER)
                        .putExtra(
                            ClusterFlySequencer.EXTRA_DIRECTION,
                            if (open) ClusterFlySequencer.DIRECTION_LEFT else ClusterFlySequencer.DIRECTION_RIGHT,
                        ),
                )
                Log.i(TAG, ClusterFlyLog.pageBroadcast(open))
                true
            }
        }
    }

    private fun sendBroadcast(intent: Intent): Boolean = try {
        activity.sendBroadcast(intent)
        true
    } catch (thrown: RuntimeException) {
        Log.w(TAG, "fly.broadcast failed ${thrown.javaClass.simpleName}")
        false
    }

    private fun toast(text: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { toast(text) }
            return
        }
        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- 仪表窗口

    /**
     * 把仪表窗口挂到仪表那块屏上。显示屏清单里挑非默认的那块（嘉际是 1920x720，别的尺寸就取第一块非默认的）。
     * 现在每次飞屏会进来两次：1887 发出去之后一次（这时页还没翻），Extraservice 证明翻页之后又一次。
     */
    private fun attachClusterPresentation() {
        val fly = controller ?: return
        val glass = mirror
        if (glass == null) {
            fly.onMirrorFailed()
            return
        }
        val up = presentation
        if (up != null) {
            // 窗口在翻页前就挂好了，页已经掀开：不用再挂。窗口早就在了，不会再报一次「Surface 来了」，
            // 所以这里替它把那两步补上（开始等第一帧；第一帧已经出过就直接算画面通了）。
            val frame = if (clusterFrameShown) "已经出过" else "还没出"
            Log.i(TAG, "fly.display 窗口在翻页前就挂上了，首帧$frame")
            fly.onMirrorStarted()
            if (clusterFrameShown) fly.onMirrorReady()
            dumpClusterState()
            return
        }
        val manager = activity.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val infos = if (manager == null) emptyList() else displayInfos()
        val chosen = chooseClusterDisplay(infos)
        displayLines(infos, chosen).forEach { Log.i(TAG, it) }
        val c = FlyChain()
        chain = c
        if (chosen == null || manager == null) {
            // 1885 已经掀开了地图层，却没有可以画的屏：盖回去。
            c.display = FlyChainLog.NONE
            emitPicture(c, FlyChainLog.FAIL, "display")
            fly.onMirrorFailed()
            return
        }
        c.display = chosen.id.toString()
        val display = manager.displays.firstOrNull { it.displayId == chosen.id }
        if (display == null) {
            emitPicture(c, FlyChainLog.FAIL, "display")
            fly.onMirrorFailed()
            return
        }
        var created: FlyClusterPresentation? = null
        val presentation = FlyClusterPresentation(activity, display) { surface ->
            onClusterSurface(created, surface)
        }
        created = presentation
        try {
            presentation.show()
        } catch (error: RuntimeException) {
            Log.i(TAG, "fly.display show failed ${error.javaClass.simpleName}")
            emitPicture(c, FlyChainLog.FAIL, "show")
            fly.onMirrorFailed()
            return
        }
        c.show = FlyChainLog.TRUE
        Log.i(TAG, "fly.display show ok id=${chosen.id}（页还没翻，等首帧出来再翻）")
        this.presentation = presentation
        clusterFrameShown = false
        dumpDone = false
    }

    /** 抓第二屏状态用的几条 root 命令（每条连包装不超过 220 字节；车机没有 head/tail，只用 grep 过滤）。 */
    private val clusterDumpCommands = listOf(
        "dumpsys display | grep -E \"mDisplayId=|DisplayDeviceInfo|mHasContent|mBaseDisplayInfo\"",
        "dumpsys window windows | grep -E \"^  Window #|ty=|mDisplayId=|isOnScreen=|mViewVisibility=\"",
        "dumpsys SurfaceFlinger | grep -E \"^\\+ Layer|layerStack=1|Display\"",
        "getprop | grep -iE \"hdmi|display|cluster|lcd|dim\"",
    )

    /** 这次飞屏抓过系统里第二屏的状态没有（每次挂图抓一次，页翻过去之后才抓）。 */
    private var dumpDone = true

    /** 这次挂的仪表窗口出过第一帧没有（翻页前挂窗口时，用它决定翻页之后还要不要等画面）。 */
    @Volatile
    private var clusterFrameShown = false

    /**
     * 页翻过去之后 1.5 秒抓一次系统里第二屏的真实状态：显示屏清单、在屏的窗口（谁在上面、什么类型）、
     * 合成器里第二块屏上的图层、相关系统属性。2026-12-04 实车：安卓这边每一步都成了（1900/1887 回 true、Extraservice 翻页、
     * 窗口显示、第一帧画出），仪表上就是没画面——光靠应用日志分不清是「仪表没切到这一层」还是「我们的图层被别人的盖住 / 没进
     * 合成器」。root 通道一条命令最多 220 字节、回显有限，所以只能抓过滤后的短输出。
     */
    private fun dumpClusterState() {
        if (dumpDone) return
        dumpDone = true
        Thread({
            try {
                Thread.sleep(1_500L)
                for (cmd in clusterDumpCommands) {
                    val (rc, out) = E01RootShell.execute(cmd)
                    val lines = out.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
                    Log.i(TAG, "fly.dump rc=$rc ${lines.size} 行：$cmd")
                    for (line in lines.take(60)) Log.i(TAG, "fly.dump | ${line.take(220)}")
                    if (lines.size > 60) Log.i(TAG, "fly.dump | …还有 ${lines.size - 60} 行没抄")
                }
            } catch (e: Throwable) {
                Log.w(TAG, "fly.dump 出错：${e.javaClass.simpleName}")
            }
        }, "OpenHC-FlyDump").start()
    }

    /** 仪表窗口的 Surface 来了 / 没了（界面线程）。 */
    private fun onClusterSurface(p: FlyClusterPresentation?, surface: Surface?) {
        if (p != null && presentation !== p) return
        val fly = controller ?: return
        val c = chain
        if (surface == null) {
            c?.surface = FlyChainLog.FALSE
            Log.i(TAG, "fly.display surface lost")
            emitPicture(c, FlyChainLog.FAIL, "surface")
            mirror?.detachCluster()
            fly.onMirrorFailed()
            return
        }
        val glass = mirror
        if (glass == null || !surface.isValid) {
            c?.surface = FlyChainLog.FALSE
            fly.onMirrorFailed()
            return
        }
        c?.surface = FlyChainLog.TRUE
        Log.i(TAG, "fly.display surface ready")
        glass.attachCluster(surface)
        fly.onMirrorStarted()
    }

    /** 收仪表窗口（右滑、失败、投屏结束都会走到）。 */
    private fun dismissCluster() {
        val p = presentation ?: return
        presentation = null
        mirror?.detachCluster()
        p.closing = true
        runCatching { p.dismiss() }
            .onFailure { Log.w(TAG, "fly.display dismiss failed ${it.javaClass.simpleName}") }
    }

    /** 一次挂图只记一行汇总：第一次失败、或者第一帧，只记先到的那个。 */
    private fun emitPicture(chain: FlyChain?, result: String, at: String?) {
        val c = chain ?: return
        if (c.reported) return
        c.reported = true
        Log.i(TAG, c.line(result, at))
    }

    private val mirrorListener = object : ClusterMirror.Listener {
        override fun onClusterFrame() {
            mainHandler.post {
                chain?.frame = FlyChainLog.TRUE
                emitPicture(chain, FlyChainLog.FRAME, null)
                clusterFrameShown = true
                val fly = controller ?: return@post
                // 翻页前挂的窗口：第一帧出来了，告诉控制器可以翻页了。
                fly.onPicturePrepared()
                fly.onMirrorReady()
                // 系统状态要等页翻过去再抓（还在准备翻页时抓到的是翻页前的样子）。
                if (fly.phase != FlyPhase.ARMING) dumpClusterState()
            }
        }

        override fun onWindowBroken(slot: Int) {
            mainHandler.post {
                when (slot) {
                    ClusterMirror.SLOT_CLUSTER -> controller?.onMirrorFailed()
                    else -> onCenterBroken()
                }
            }
        }
    }

    /** 中控那块窗口画不上去了（Surface 在背后被销毁之类）：这次投屏退回解码器直出，别让画面冻着。 */
    private fun onCenterBroken() {
        if (mirror == null) return
        Log.w(TAG, "飞屏：中控窗口画不上去了，这次投屏退回解码器直出")
        mirrorRefused = true
        val decoder = mirrorDecoder
        // 先和镜像脱钩，再走一遍 attachDecoder：mirrorRefused 已经置上，会落到直出那条路。
        detachFromMirror()
        attachDecoder(decoder)
    }

    /**
     * 解码器在镜像的纹理上出不了画面（建不起来、出错；界面从连接状态的 decoderProblem 看出来）：这次投屏退回解码器直出，
     * 下一个关键帧在 SurfaceView 上重新起解码器。界面线程。没走镜像时什么都不做。
     */
    fun abandonMirror(reason: String) {
        if (mirror == null) return
        Log.w(TAG, "飞屏：GL 镜像上画面出不来（$reason），这次投屏退回解码器直出")
        mirrorRefused = true
        val decoder = mirrorDecoder
        detachFromMirror()
        attachDecoder(decoder)
    }

    private fun detachFromMirror() {
        val old = mirrorDecoder ?: return
        val fly = controller
        if (fly != null && fly.phase != FlyPhase.IDLE) endFly() else fly?.close()
        mirror?.detachCenter()
        old.setSurface(null)
        dismissCluster()
        mirror?.close()
        mirror = null
        mirrorDecoder = null
        controller = null
        chain = null
    }

    private companion object {
        const val TAG = ClusterFlyLog.TAG

        /** 关闭序列发完（两个 1 秒间隔）再多留一会儿，才让控制器作废排着的步骤。 */
        const val CLOSE_SETTLE_MILLIS = 5_000L

        /** 诊断测试色块挂多久自己收。 */
        const val TEST_CARD_LIFETIME_MILLIS = 60_000L

        /** 「飞回中控」之后多久收测试色块（先让页翻回去，免得仪表上留着色块）。 */
        const val TEST_CARD_CLOSE_DELAY_MILLIS = 2_500L

        /** 1900 被 RpcService 拒了，隔多久再写一次（见 [sendCommand]）。 */
        const val NAV_MODE_RETRY_MILLIS = 150L
    }
}
