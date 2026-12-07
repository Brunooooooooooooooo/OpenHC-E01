package io.github.gcbond.openhc.connection

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.AppIntents
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.audio.AudioOutput
import io.github.gcbond.openhc.audio.MicInput
import io.github.gcbond.openhc.audio.MicPermission
import io.github.gcbond.openhc.core.common.identity.IdentityAssets
import io.github.gcbond.openhc.core.hisight.AccessUnit
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.core.nearby.NearbySession
import io.github.gcbond.openhc.core.session.ReceiverConfig
import io.github.gcbond.openhc.core.session.ReceiverSession
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.core.session.SocketRunner
import io.github.gcbond.openhc.core.session.VideoParameters
import io.github.gcbond.openhc.identity.BrandIcon
import io.github.gcbond.openhc.input.MediaKeys
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.platform.media.VideoStats
import io.github.gcbond.openhc.platform.net.VpnConsent
import io.github.gcbond.openhc.platform.usb.E01UsbHub
import io.github.gcbond.openhc.platform.usb.E01UsbRecovery
import io.github.gcbond.openhc.platform.usb.E01UsbWatch
import io.github.gcbond.openhc.platform.usb.PhoneUsbMode
import io.github.gcbond.openhc.platform.usb.UsbDescriber
import io.github.gcbond.openhc.platform.usb.UsbStage
import io.github.gcbond.openhc.platform.usb.WiredSession
import io.github.gcbond.openhc.platform.usb.WiredEndReason
import io.github.gcbond.openhc.platform.usb.WiredSessionConfig
import io.github.gcbond.openhc.platform.usb.WiredState
import io.github.gcbond.openhc.platform.usb.WiredTimeouts
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.ClarityPreferences
import io.github.gcbond.openhc.settings.MediaKeyPreferences
import io.github.gcbond.openhc.settings.VideoPreferences
import io.github.gcbond.openhc.trust.FileTrustStore
import io.github.gcbond.openhc.trust.TrustStoreCorruptException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * 有线投屏的总调度：一次连接从开始到收尾、拔线重插的闸门、界面状态。进程内唯一（应用对象持有），
 * 有连接要求期间由前台服务 [ConnectionService] 保活，切到后台也不断。
 *
 * 一次连接里各零件的接线顺序：
 * 1. 读身份资产、查 VPN 授权、打开信任库、定蓝牙地址和画布、选控制端口，建 [ReceiverConfig]（声明接受触摸）；
 * 2. 起前台服务；用 [SocketRunner] 跑 [ReceiverSession]：控制监听绑通配地址，只接受连到车机 IP 的连接；
 * 3. 收到 ControlListening(端口) 后，用 nearby 按这个端口和配置里同一个蓝牙地址生成 carInfo，开 [WiredSession] 等手机
 *    （监听事先绑在通配地址上，网卡就绪时不用再绑）；
 * 4. 收到 VideoNegotiated 时在协议线程上建 [VideoDecoder] 接到会话的视频回调，之后每帧同步送进解码器；
 * 5. 会话事件、有线状态映射成 [ConnectionSignal]，归并成 [state] 给界面。
 *
 * 收尾（不管哪头先结束，都要带走另一头）：执行器 close（趁链路还在发 TEARDOWN、关全部连接）→ 解码器 close →
 * 稍等让最后几个包经 USB 发出 → 有线会话 stop → 等到它报 Ended 才算结束，之后才能开下一次
 * （同一进程同时只能有一个有线会话）。界面显示最先结束的那一头的原因。
 *
 * 发过 carInfo 的连接结束后不立刻重开：手机约 1.5 秒后才退回普通状态，这时发 carInfo 它不理。
 * 要用户拔线等 5 秒再插，手机离开够久后自动开始下一次（[ReplugGate]）。
 *
 * 线程：除 [sendInput]（主线程，直接投到协议线程）外，调度都在自己的 [HandlerThread] 上串行执行；
 * 公开方法可以在任意线程调用。
 */
class ConnectionController(context: Context) {

    /** 前台服务监听：要不要留在前台、通知内容要不要更新。在主线程上回调。 */
    fun interface HostListener {
        fun onControllerChanged()
    }

    private val app: Context = context.applicationContext ?: context
    private val settings = AppSettings(app)
    private val worker = HandlerThread("OpenHC-Connection").also { it.start() }
    private val handler = Handler(worker.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val usbManager = app.getSystemService(Context.USB_SERVICE) as? UsbManager
    /** 信任库目录：不参与备份的应用私有目录。第一次取会建目录，所以留到调度线程上用到时再取。 */
    private val trustDir by lazy { File(app.noBackupFilesDir, TRUST_DIR) }

    private val mutableState = MutableStateFlow(ConnectionUiState())

    /** 界面看的连接状态。 */
    val state: StateFlow<ConnectionUiState> = mutableState.asStateFlow()

    private val mutableDecoder = MutableStateFlow<VideoDecoder?>(null)

    /** 当前连接的解码器（协商出投屏参数后才有），投屏页把画面接到它上面。 */
    val decoder: StateFlow<VideoDecoder?> = mutableDecoder.asStateFlow()

    private val mutableTouchResets = MutableStateFlow(0)

    /** 每次加一，投屏视图就清一次本地触摸状态（发送端报告状态对不上、或回控刚就绪时）。 */
    val touchResets: StateFlow<Int> = mutableTouchResets.asStateFlow()

    /** 前台服务应该在前台：用户要求连接期间为 true。 */
    @Volatile
    var wantsForeground: Boolean = false
        private set

    /** 前台服务真的进了前台（服务自己报）。开机静默连接据此判断后台等待建立起来没有。 */
    @Volatile
    var serviceInForeground: Boolean = false
        internal set

    private val hostListeners = CopyOnWriteArrayList<HostListener>()

    // ---------------------------------------------------------------- 以下只在调度线程上访问

    /** 用户要求连接（从开始到停止，含等拔线重插）。 */
    private var connectionWanted = false
    private var attempt: Attempt? = null
    private var attemptCounter = 0
    private val gate = ReplugGate(REPLUG_ABSENT_MS)
    private var gatePolling = false

    /** 发触摸用，主线程读。 */
    @Volatile
    private var inputTarget: Attempt? = null

    // ---------------------------------------------------------------- 对外操作（任意线程）

    /** 首页「开始」。 */
    fun start() = post { onStartRequest(StartTrigger.BUTTON) }

    /** 应用被「设备接入」拉起（插线）。手机重新枚举也会走到这里，按 [StartPolicy] 忽略。 */
    fun onUsbAttached() = post { onStartRequest(StartTrigger.USB_ATTACH) }

    /** 等拔线重插时，用户坚持马上再试（例如手机其实已经换过）。 */
    fun retryNow() = post {
        if (attempt != null) return@post
        gate.disarm()
        connectionWanted = true
        beginAttempt()
    }

    /** 首页「停止」：本次连接按顺序收尾，不再自动重连。 */
    fun stop() = post {
        connectionWanted = false
        val current = attempt
        apply(ConnectionSignal.StopRequested)
        if (current == null) {
            releaseForeground()
            return@post
        }
        Log.i(TAG, "用户停止第 ${current.id} 次连接")
        current.causes.onUserStop()
        teardown(current)
    }

    /** 界面那边就开始不了（例如用户没同意 VPN 授权）。 */
    fun reportBlocked(notice: Notice) = post {
        if (attempt == null) block(notice)
    }

    /** 用户确认清除损坏的配对记录：把文件改名留存，然后重新开始。 */
    fun resetTrustStoreAndStart() = post {
        if (attempt != null) return@post
        try {
            FileTrustStore.setAside(trustDir, System.currentTimeMillis())?.let {
                Log.w(TAG, "损坏的配对记录已改名留存为 ${it.name}，之后手机要重新配对")
            }
        } catch (e: IOException) {
            block(Notice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
            return@post
        }
        gate.disarm()
        connectionWanted = true
        beginAttempt()
    }

    /**
     * 投屏视图换算好的触摸（主线程）。回控就绪前不发；发送在协议线程上做，异常就地接住：
     * 任务里抛出的异常会让整个执行器退出。
     */
    fun sendInput(input: HiSightInput) {
        val current = inputTarget ?: return
        if (!current.inputReady) return
        current.runner.submit {
            try {
                current.session.sendInput(input)
            } catch (e: IllegalStateException) {
                // 两边的按下状态对不上（例如回控就绪前的按下没发出去）：清本地状态，下一次按下重新开始。
                Log.d(TAG, "触摸状态对不上，清掉重来：${e.message}")
                mutableTouchResets.update { it + 1 }
                emptyList()
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "触摸不合法，丢弃：${e.message}")
                emptyList()
            }
        }
    }

    /** 向手机要音频元数据（仪表音乐卡片的数据源，手机第一次会弹授权）；投屏开始后已经自动要过一次，这里是诊断页手动再要。 */
    fun requestAudioMetadata() {
        val current = attempt ?: return
        requestMetadata(current, "诊断页")
    }

    /**
     * 诊断页：把车标再给手机发一次（车辆数据 502，投屏中才发得出去）。发完马上再要一次 514 探一下：
     * 手机 7 秒内不回授权应答，就当它收不到车机发的设备数据了，车标自动改回「不回」（见 [scheduleBrandIconCheck]）。
     */
    fun sendBrandIcon(data: ByteArray) {
        val current = attempt ?: return
        post {
            if (attempt !== current || current.finished) return@post
            current.brandIconBytes = data.size
            current.metadataAnswered = false
            current.runner.submit { current.session.sendCarData(BrandIcon.TYPE_BRAND_ICON, data) }
            requestMetadata(current, "诊断页发完车标，探一下手机还理不理车机")
            current.brandIconCheckScheduled = false
            scheduleBrandIconCheck(current, BRAND_ICON_PROBE_MS)
        }
    }

    /**
     * 回过车标之后过 [delayMs] 看手机回没回 514 的授权应答（没回车标时什么都不做）。2026-12-04/05 实车：回了一张 5239 字节的
     * 车标之后，整次连接手机收不到车机发的任何设备数据（514 不回、声音的 SETUP 不回，音乐导航全没声），所以回完车标必须查
     * （0.2.39 给 514 加的 `RequestCaller` 是另一个嫌疑，0.2.50 已经去掉；以后再动车标，就靠这个检查把它自己揪出来）。
     * 没回就把车标自动改回「不回」（下次连接生效）并提示；这次连接里车机 → 手机的声音等消息可能已经不通，要重连。
     */
    private fun scheduleBrandIconCheck(current: Attempt, delayMs: Long) {
        if (current.brandIconCheckScheduled) return
        current.brandIconCheckScheduled = true
        handler.postDelayed({
            if (attempt !== current || current.finished || current.tearingDown) return@postDelayed
            if (current.brandIconBytes == 0 || current.metadataAnswered) return@postDelayed
            if (BrandIcon.giveUp(app, current.brandIconBytes, "，${delayMs / 1000} 秒内手机没回 514 的授权应答")) {
                mainHandler.post {
                    Toast.makeText(app, "回车标后手机不理车机了：车标已改回「不回」，这次连接要重连才有声音", Toast.LENGTH_LONG).show()
                }
            }
        }, delayMs)
    }

    /**
     * 向手机请求音频元数据授权（514）：`{"RequestAAData":7}`，和 12-04 早上实车 140 毫秒就回的 0.2.38 一字不差。
     * 0.2.39 加过 `RequestCaller`（车型编号），0.2.40 起回车标，从那以后手机再没回过 514——这两个改动哪个是原因在车上分不开，
     * 两个都退回最后正常的样子。
     */
    private fun requestMetadata(current: Attempt, why: String) {
        current.metadataAskedAt = System.currentTimeMillis()
        current.runner.submit { current.session.requestAudioMetadata() }
        Log.i(TAG, "[${current.id}] $why，向手机请求音频元数据授权（514 RequestAAData=7）；手机可能弹授权确认")
    }

    /**
     * 车机 → 手机改显示服务状态：[io.github.gcbond.openhc.core.session.DISPLAY_ACTION_PAUSE]（界面退到后台）/
     * [io.github.gcbond.openhc.core.session.DISPLAY_ACTION_RESUME]（回到前台而手机暂停着）。格式有文档依据，手机认不认要实车看。
     */
    fun setProjectionAction(action: Int, why: String) {
        val current = attempt ?: return
        current.runner.submit { current.session.setDisplayServiceStatus(action) }
        Log.i(TAG, "[${current.id}] 显示服务状态 → 手机：$action（$why）")
    }

    fun addHostListener(listener: HostListener) {
        hostListeners += listener
    }

    fun removeHostListener(listener: HostListener) {
        hostListeners -= listener
    }

    /** 前台服务起不来（例如安卓 14 起前台服务的前置条件不满足）。 */
    fun onServiceStartFailed(message: String) = post {
        wantsForeground = false
        connectionWanted = false
        val current = attempt
        if (current == null) {
            block(Notice.StartFailed(message))
        } else {
            current.causes.onFailure(message)
            apply(ConnectionSignal.StopRequested)
            teardown(current)
        }
    }

    /** 前台服务不是自己要退出、却被销毁了：没有保活，停掉连接。 */
    fun onServiceDestroyed() = post {
        if (!wantsForeground) return@post
        Log.w(TAG, "前台服务被系统结束，停止连接")
        wantsForeground = false
        connectionWanted = false
        val current = attempt
        apply(ConnectionSignal.StopRequested)
        if (current != null) {
            current.causes.onUserStop()
            teardown(current)
        }
    }

    // ---------------------------------------------------------------- 开始

    private fun onStartRequest(trigger: StartTrigger) {
        val decision = StartPolicy.decide(trigger, connectionWanted || attempt != null, gateOpen())
        Log.i(TAG, "开始请求（$trigger）：$decision")
        when (decision) {
            StartDecision.IGNORE -> if (trigger == StartTrigger.BUTTON && attempt == null && gate.isArmed && connectionWanted) {
                // 2026-12-06 实车：替车主拔插之后手机认出了，内核里的设备记录却没变，拔线闸门一直关着；界面写着
                // 「这次插入已经用过」，车主点「开始」三次都没反应。这时点「开始」就替车主再拔插一次，做完直接重连。
                Log.i(TAG, "还在等拔线重插时车主点了「开始」：替车主拔插一次，做完直接重连")
                replugForOwner()
            }
            StartDecision.START -> {
                gate.disarm()
                connectionWanted = true
                beginAttempt()
            }
            StartDecision.WAIT_FOR_REPLUG -> {
                connectionWanted = true
                if (!requestForeground()) {
                    block(Notice.StartFailed(FOREGROUND_FAILED))
                    return
                }
                apply(ConnectionSignal.ReplugWaiting(unplugged = gate.phoneAway))
                ensureGatePolling()
            }
        }
    }

    private fun beginAttempt() {
        if (attempt != null) return
        val identity = when (val loaded = IdentityLoader.load(app)) {
            is IdentityLoader.Result.Loaded -> loaded.assets
            IdentityLoader.Result.Missing -> return block(Notice.IdentityMissing)
            is IdentityLoader.Result.Invalid -> return block(Notice.IdentityInvalid(loaded.reason))
        }
        // 每次开始前都重查：别的 VPN 应用被启用后，本应用的授权会被取代。
        when (val consent = VpnConsent.check(app)) {
            VpnConsent.Status.Granted -> Unit
            is VpnConsent.Status.NeedsUserConsent -> return block(Notice.VpnConsentRequired)
            is VpnConsent.Status.Unavailable -> return block(Notice.VpnUnavailable(consent.reason))
        }
        val trustStore = try {
            FileTrustStore.open(trustDir)
        } catch (e: TrustStoreCorruptException) {
            return block(Notice.TrustStoreCorrupt(e.message ?: ""))
        } catch (e: IOException) {
            return block(Notice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
        }
        val bluetooth = BluetoothAddressPolicy.choose(DeviceInfo.systemBluetoothAddress(), settings.manualBluetoothAddress)
        val fullScreen = settings.fullScreen
        val display = try {
            val screen = DisplayArea.screenFor(app, fullScreen)
            // 画布大小：默认按屏幕实际尺寸；设置里可以降到 5/6、3/4 换帧率（2026-12-06，E01 硬解吞吐固定）。
            DisplayPlan.resolve(screen, DisplayPlan.resolutionFor(screen, settings.resolutionPercent), settings.fps, settings.uiScalePercent)
        } catch (e: IllegalArgumentException) {
            return block(Notice.StartFailed("屏幕参数不对：${e.message}"))
        }
        DisplayArea.activeFullScreen = fullScreen
        val clarity = ClarityPreferences(app).clarity
        val port = try {
            pickControlPort()
        } catch (e: IOException) {
            return block(Notice.StartFailed("找不到能用的端口：${e.message}"))
        }
        val audio = AudioPreferences(app).toSettings()
        val micGranted = MicPermission.granted(app)
        val mic = AudioPreferences(app).micSettings(micGranted)
        val config = try {
            ReceiverConfig(
                identity = identity,
                bluetoothAddress = bluetooth.address,
                localIp = CAR_IP,
                controlPort = port,
                display = display.withClarity(clarity),
                authEnvelopeVersion = identity.authEnvelopeVersion,
                trustStore = trustStore,
                touchInput = true,
                mediaKeyInput = MediaKeyPreferences(app).enabled,
                audio = audio,
                mic = mic,
                brandIcon = BrandIcon.load(app),
            )
        } catch (e: IllegalArgumentException) {
            return block(Notice.StartFailed("配置不合法：${e.message}"))
        }
        if (!requestForeground()) return block(Notice.StartFailed(FOREGROUND_FAILED))

        val grace = UsbAutoConnectPolicy.permissionGraceMs(UsbAutoConnect.isEnabled(app), settings.usbAttachAccepted)
        val current = Attempt(++attemptCounter, identity, config, grace)
        current.paired = trustStore.peerCount > 0
        attempt = current
        inputTarget = current
        Log.i(
            TAG,
            "第 ${current.id} 次连接：蓝牙地址来源 ${bluetooth.source}，deviceId ${config.deviceId.take(4)}…，" +
                "画布 ${display.width}x${display.height}@${display.fps} dpi ${display.dpi}（界面大小 ${settings.uiScalePercent}%）GOP ${display.gop}" +
                "（全屏${if (DisplayArea.activeFullScreen) "开" else "关，让出底部导航栏 ${DisplayArea.navigationBarHeight(app)} 像素"}），控制端口 $port，" +
                "已配对手机 ${trustStore.peerCount} 台，USB 授权宽限 ${grace}ms",
        )
        Log.i(TAG, "第 ${current.id} 次连接的清晰度：${clarity.key}，声明码率 ${VideoClarity.describe(config.display.bitrate)}")
        Log.i(TAG, "第 ${current.id} 次连接的声音设置：${audio ?: "关（不声明扬声器）"}")
        Log.i(
            TAG,
            "第 ${current.id} 次连接的车机麦克风：" +
                (mic?.toString() ?: if (micGranted) "关（设置里关了，不声明麦克风）" else "不声明（没有录音权限）"),
        )
        apply(ConnectionSignal.AttemptStarted(current.id))
        current.runner.start()
        watchTermination(current)
    }

    /** 开始不了：回到空闲，显示原因。 */
    private fun block(notice: Notice) {
        Log.w(TAG, "不能开始：$notice")
        connectionWanted = false
        apply(ConnectionSignal.Blocked(notice))
        releaseForeground()
    }

    // ---------------------------------------------------------------- 一次连接

    /** 一次连接持有的全部资源。 */
    private inner class Attempt(
        val id: Int,
        val identity: IdentityAssets,
        val config: ReceiverConfig,
        val permissionGraceMs: Long,
    ) {
        val sink = ForwardingSink()

        /** 车机媒体键的去处（[MediaKeys]）：按键在主线程上转进来，投到协议线程上发给手机。 */
        val keys = MediaKeys.Target("有线 #$id") { key ->
            if (!tearingDown) runner.submit { MediaKeys.sendNow("有线 #$id", key, session::sendInput) }
        }

        /**
         * 声音出口：音频回调在协议线程上，收尾时在执行器停下之后关。车机这边的焦点变化（别的应用抢走焦点等）
         * 投到协议线程上发给手机；媒体焦点拿着与否报给 [MediaKeys]（媒体按钮会话跟着它建和关）。
         */
        val audio: AudioOutput = AudioOutput(app, id, mediaFocusChanged = { held -> MediaKeys.mediaFocus(keys, held) }) { change ->
            runner.submit { session.sendAudioFocus(change) }
        }

        /** 车机麦克风入口：麦克风回调在协议线程上，采到的声音经执行器投回协议线程送出；收尾时同样在执行器停下之后关。 */
        val mic: MicInput = MicInput(app, id)
        val session: ReceiverSession = ReceiverSession(config, sink, audio, mic)
        val runner: SocketRunner = SocketRunner(
            session,
            { event -> onProtocolEvent(this, event) },
            SocketRunner.Options(threadName = "OpenHC-Session-$id", log = { Log.i(TAG_SESSION, "[$id] $it") }),
        )

        init {
            mic.attach { bytes, done ->
                runner.submit { now ->
                    done()
                    session.sendMicAudio(bytes, 0, bytes.size, now)
                }
            }
        }
        val causes = EndCauseTracker()
        var wired: WiredSession? = null
        var wiredEnded = false
        var replugRequired = false

        /** 有线会话走到过「发 carInfo」或之后的状态：可能已经用掉了这次插入（有线会话没按时报结束时据此判断要不要拔线重插）。 */
        var carInfoMaybeSent = false
        var touchNegotiated = false
        var keyNegotiated = false
        @Volatile
        var tearingDown = false
        var finished = false

        /** 有线会话在等手机切成 USB 网卡（已发 carInfo）。 */
        var waitingForSwitch = false
        var switchWatchRunning = false
        val switchAbsence = AbsenceTimer()

        /** 等切换时手机已经连续拔下够久：拔线重插的要求已经满足，下一次不用再等。 */
        var replugSatisfied = false

        /** 有线会话在等手机插线（还没发 carInfo）。 */
        var waitingForPhone = false

        /** 这次插入发 carInfo 的时刻（毫秒）：判断「手机多久没反应」。 */
        var carInfoAt = 0L

        /** 这台手机已经配对过（信任库里有它）：发 carInfo 后手机不该再等确认。 */
        var paired = false

        /** 这次连接里自动救口已经做过（一次连接最多一次）。 */
        var kickTried = false

        /** 等手机时这次连接自动救口做了几回（可以反复救；第二回起加「重新探测集线器」）。 */
        var waitKicks = 0

        /** 手机推过曲目（515）了：之后不用再补发 514。 */
        var metadataReceived = false

        /** 自动救口正在后台做（断电再上电、救口要几秒）。 */
        @Volatile
        var kickRunning = false

        var portWatchRunning = false

        /** 数据口的供电开关连着几轮读到断着（巡检 2 秒一轮）。 */
        var cutRounds = 0

        /**
         * 协议线程建、调度线程收尾时关，两边都在 [decoderLock] 里改。收尾在关执行器之前就置了 [tearingDown]：
         * 执行器关闭超时、强行放弃时协议线程可能还在建解码器，靠这把锁保证建了的一定被收尾关掉，收尾之后不再建。
         */
        @Volatile
        var videoDecoder: VideoDecoder? = null
        val decoderLock = Any()

        /** 解码器选项（上屏节拍开关），开始连接时在调度线程上读一次设置。 */
        val videoOptions: VideoDecoder.Options = VideoPreferences(app).decoderOptions()

        @Volatile
        var inputReady = false

        /** 这次连接里向手机要过音频元数据授权没有（投屏一开始要一次）。 */
        var mediaRequested = false

        /** 这次连接里回给手机的品牌图标字节数（0 = 没回过）。 */
        var brandIconBytes = 0

        /** 手机回过 514 的授权应答：回过车标之后靠它判断手机还收得到车机发的设备数据。 */
        var metadataAnswered = false

        /** 最近一次发 514 的时刻（手机回了就报隔了多少毫秒）。 */
        var metadataAskedAt = 0L

        /** 回完车标后的检查排上没有（一次连接里排一次；诊断页手动重发车标会重新排）。 */
        var brandIconCheckScheduled = false
    }

    /** 视频回调的转接：解码器要等协商出参数才建，建好前到的帧丢掉（第一帧总在 PLAY 之后）。 */
    private class ForwardingSink : AccessUnitSink {
        @Volatile
        var target: AccessUnitSink? = null

        override fun onAccessUnit(unit: AccessUnit) {
            target?.onAccessUnit(unit)
        }
    }

    /** 会话事件，在协议线程上。 */
    private fun onProtocolEvent(current: Attempt, event: SessionEvent) {
        if (event is SessionEvent.Diagnostic) Log.d(TAG_SESSION, "[${current.id}] $event") else Log.i(TAG_SESSION, "[${current.id}] $event")
        when (event) {
            // 在协议线程上同步建好解码器：之后的帧也在这个线程上送，保证第一帧到时解码器已经接上。
            is SessionEvent.VideoNegotiated -> prepareDecoder(current, event.video)
            // 结束原因按发生的先后记，不等调度线程排到。
            is SessionEvent.Ended -> current.causes.onSessionEnded(event.reason)
            else -> Unit
        }
        post { onSessionEvent(current, event) }
    }

    private fun prepareDecoder(current: Attempt, video: VideoParameters) {
        val decoder = synchronized(current.decoderLock) {
            if (current.tearingDown) return
            current.videoDecoder ?: VideoDecoder(DecoderListener(current.id), current.videoOptions).also {
                current.videoDecoder = it
                current.sink.target = it
                mutableDecoder.value = it
            }
        }
        decoder.prepare(video.width, video.height, video.fps)
    }

    private inner class DecoderListener(private val attemptId: Int) : VideoDecoder.Listener {
        override fun onVideoSizeChanged(width: Int, height: Int) {
            post { if (attempt?.id == attemptId) apply(ConnectionSignal.VideoSize(width, height)) }
        }

        override fun onDecoderUnavailable(detail: String) {
            post { if (attempt?.id == attemptId) apply(ConnectionSignal.DecoderProblem(detail)) }
        }

        override fun onStats(stats: VideoStats) {
            // 手机暂停投屏后（界面在等它恢复）又开始来帧了：清掉「手机暂停了投屏」的提示。没暂停时什么都不做。
            if (stats.inputFps <= 0f) return
            post { if (attempt?.id == attemptId && state.value.phonePausedProjection) apply(ConnectionSignal.FramesFlowing) }
        }
    }

    private fun onSessionEvent(current: Attempt, event: SessionEvent) {
        if (current !== attempt || current.finished) return
        apply(ConnectionSignal.Session(event))
        when (event) {
            is SessionEvent.ControlListening -> startWired(current, event.port)
            is SessionEvent.VideoNegotiated -> {
                current.touchNegotiated = event.video.touchInput
                current.keyNegotiated = event.video.keyInput
                MediaKeys.negotiated(current.keys, current.config.mediaKeyInput, event.video.keyInput)
            }
            // PLAY 只在回控连上后才发：手机接受了 PLAY，回控就绪。
            SessionEvent.PlayAccepted -> {
                current.inputReady = current.touchNegotiated && !current.tearingDown
                if (current.keyNegotiated && !current.tearingDown) MediaKeys.ready(app, current.keys)
            }
            is SessionEvent.DeviceSessionReady -> CarHome.onDeviceSessionReady()
            SessionEvent.ProjectionPaused -> CarHome.onProjectionPaused("有线 #${current.id}")
            // 投屏一起来就向手机要一次音频元数据授权（514）：手机同意后播放状态一变就发 515。
            is SessionEvent.VideoStarted -> {
                // 投屏起来了：自动救口的次数清零（下次插线又是满额 3 次）。
                E01UsbRecovery.noteProjectionStarted()
                autoReplugs = 0
                if (!current.mediaRequested) {
                    current.mediaRequested = true
                    requestMetadata(current, "投屏开始")
                    // 手机回了授权却不推曲目（2026-12-04 实车：MEDIA=true，放歌 4 分钟一条 515 都没有）：隔 2 秒、5 秒各补发一次，
                    // 和 OpenHC-4.4 一样；已经在推就不补。
                    for (delay in METADATA_RETRY_DELAYS_MS) {
                        handler.postDelayed({
                            if (attempt === current && !current.finished && !current.metadataReceived) {
                                requestMetadata(
                                    current,
                                    if (current.metadataAnswered) "手机回了授权却没推曲目，补发" else "手机没回授权，再要一次",
                                )
                            }
                        }, delay)
                    }
                    // 投屏中定时把诊断报告传到 OSS（准实时，不用 U 盘）。
                    io.github.gcbond.openhc.diagnostics.OssUpload.onProjectionStarted(app)
                }
            }
            // 手机回过车标（502）：投屏已经开始就再要一次 514 当探针，过 9 秒手机还不回授权应答，车标自动改回「不回」。
            is SessionEvent.BrandIconReplied -> {
                current.brandIconBytes = event.size
                if (current.mediaRequested) {
                    current.metadataAnswered = false
                    requestMetadata(current, "回完车标，探一下手机还理不理车机")
                }
                current.brandIconCheckScheduled = false
                scheduleBrandIconCheck(current, BRAND_ICON_CHECK_MS)
            }
            is SessionEvent.MetadataAuthAnswered -> {
                current.metadataAnswered = true
                val ms = if (current.metadataAskedAt == 0L) -1L else System.currentTimeMillis() - current.metadataAskedAt
                Log.i(TAG, "[${current.id}] 手机回了 514 的授权应答（${ms} 毫秒后）：${event.answer}")
            }
            // 曲目信息 → 仪表音乐卡片（设置里关着就只记日志）。
            is SessionEvent.MediaInfoChanged -> {
                current.metadataReceived = true
                io.github.gcbond.openhc.instrument.ClusterMediaFeed.onMediaInfo(event.info, "有线 #${current.id}")
            }
            is SessionEvent.Ended -> {
                if (current.tearingDown) maybeFinish(current) else teardown(current)
                if (current.mediaRequested) {
                    io.github.gcbond.openhc.instrument.ClusterMediaFeed.onProjectionEnded("有线 #${current.id}")
                    // 投屏结束：停定时，立刻把报告传一份到 OSS（手机还插着也行，不用 U 盘）。
                    io.github.gcbond.openhc.diagnostics.OssUpload.onProjectionEnded(app)
                }
            }
            else -> Unit
        }
    }

    private fun startWired(current: Attempt, port: Int) {
        if (current.tearingDown || current.wired != null) return
        val carInfo = try {
            // 端口取监听实际开在的端口；蓝牙地址必须和会话配置里的是同一个，几处的 deviceId 才同源。
            NearbySession.carInfo(current.identity.host, current.config.bluetoothAddress, CAR_IP, port)
        } catch (e: IllegalArgumentException) {
            current.causes.onFailure("生成 carInfo 失败：${e.message}")
            teardown(current)
            return
        }
        val wiredConfig = WiredSessionConfig(
            carInfo = carInfo,
            carAddress = CAR_ADDRESS,
            timeouts = WiredTimeouts(permissionGraceMs = current.permissionGraceMs),
            vpnSessionName = VPN_SESSION_NAME,
            vpnConfigureIntent = AppIntents.openApp(app),
        )
        val wired = WiredSession(app, wiredConfig, object : WiredSession.Callback {
            override fun onStateChanged(state: WiredState) {
                post { onWiredState(current, state) }
            }
            // 控制监听事先绑在通配地址上，网卡就绪时不用再绑。
        })
        current.wired = wired
        Log.i(TAG, "控制监听已就绪（端口 $port），carInfo ${carInfo.size} 字节已生成，开始等手机")
        wired.start()
    }

    private fun onWiredState(current: Attempt, state: WiredState) {
        if (current !== attempt || current.finished) return
        state.toProgress()?.let { apply(ConnectionSignal.Wired(it)) }
        if (state is WiredState.SendingCarInfo || state is WiredState.WaitingForPhoneSwitch ||
            state is WiredState.OpeningNetwork || state is WiredState.Connected
        ) {
            current.carInfoMaybeSent = true
        }
        val wasWaitingForSwitch = current.waitingForSwitch
        current.waitingForSwitch = state is WiredState.WaitingForPhoneSwitch
        if (current.waitingForSwitch && !wasWaitingForSwitch) current.carInfoAt = SystemClock.elapsedRealtime()
        current.waitingForPhone = state is WiredState.WaitingForPhone
        if (current.waitingForPhone) current.cutRounds = 0
        if (current.waitingForSwitch) watchUnplugWhileSwitching(current)
        if (current.waitingForPhone || current.waitingForSwitch) watchPortWhileWaiting(current)
        if (state is WiredState.Ended) {
            current.wiredEnded = true
            current.replugRequired = state.replugRequired
            current.causes.onWiredEnded(state.reason, state.detail)
            if (current.tearingDown) maybeFinish(current) else teardown(current)
        }
    }

    /**
     * 等手机切成 USB 网卡时，平台层对拔线只记一笔、对重插回来的普通状态手机也不理，要等满切换上限（90 秒）才结束。
     * 界面这时让用户「拔线等 5 秒再插」，所以这里自己看：手机连续不在 [REPLUG_ABSENT_MS] 就结束这次连接，
     * 这段离开算作已经满足拔线重插，马上开始下一次等插线。正常切换只断开一两秒，等用户在手机上点「连接」时手机一直在。
     */
    private fun watchUnplugWhileSwitching(current: Attempt) {
        if (current.switchWatchRunning) return
        current.switchWatchRunning = true
        current.switchAbsence.reset()
        handler.post(object : Runnable {
            override fun run() {
                if (current.finished || current.tearingDown || !current.waitingForSwitch) {
                    current.switchWatchRunning = false
                    return
                }
                val now = SystemClock.elapsedRealtime()
                current.switchAbsence.update(phonePresent(), now)
                if (current.switchAbsence.awayFor(now) >= REPLUG_ABSENT_MS) {
                    // 2026-12-02 实车：发完 carInfo 手机掉下去切换，却再也没回来（口过流保护动了）。先自动救口，救完再收尾。
                    if (!current.kickTried && E01UsbRecovery.canAutoKick()) {
                        kickPort(current, "等手机切成 USB 网卡时手机消失了 ${REPLUG_ABSENT_MS / 1000} 秒")
                        handler.postDelayed(this, GATE_POLL_MS)
                        return
                    }
                    if (current.kickRunning) {
                        handler.postDelayed(this, GATE_POLL_MS)
                        return
                    }
                    current.switchWatchRunning = false
                    Log.i(
                        TAG,
                        if (current.kickTried) "等手机切换时手机消失 ${REPLUG_ABSENT_MS / 1000} 秒以上，自动救口后也没回来：结束这次连接，重新等插线"
                        else "等手机切换时手机已拔下 ${REPLUG_ABSENT_MS / 1000} 秒以上：结束这次连接，重新等插线",
                    )
                    finishStalled(current)
                    return
                }
                handler.postDelayed(this, GATE_POLL_MS)
            }
        })
    }

    /** 等切换卡死后收掉这次连接：手机离开的时间算作已满足拔线重插，马上开下一次等插线（手机救回来了就会自动再发 carInfo）。 */
    private fun finishStalled(current: Attempt) {
        if (current !== attempt || current.finished || current.tearingDown) return
        current.replugSatisfied = true
        current.causes.onWiredEnded(WiredEndReason.PHONE_UNPLUGGED, null)
        apply(ConnectionSignal.StopRequested)
        teardown(current)
    }

    /**
     * 等手机（还没发 carInfo）或等切换时，盯数据口的供电开关：车机「USB 过电保护」会把口断掉（原车 popview 弹窗的「关」，
     * 弹过三次之后再断就不弹了），这期间手机根本枚举不出来。巡检的自动恢复在这种情况下不动（连接进行中），这里自己救：
     * - 等手机：开关连着 3 轮（6 秒）断着、口上一个设备都没有 → 自动救口。手机回来了有线会话自己接着发 carInfo；
     * - 等切换：发 carInfo 已满 [SILENT_AFTER_CAR_INFO_MS]、手机还在却不切换、开关断着 2 轮、手机配对过（不存在等用户点确认）→
     *   自动救口，救完重开一次连接（有线会话对重新枚举回来的普通状态手机不理，见 [watchUnplugWhileSwitching]）。
     * 2026-12-02 实车：车主按「恢复 USB 口」后车机认出手机、手机上流转图标都出来了，切网卡那一下口又被断，
     * 手机从此不回来，车主只能再按一次恢复。
     * 等切换要集线器点头（[portInTrouble]：口供电位没了、挂着过流变化位、还报过流、有连接没启用）才动手——
     * 手机正常接入后供电开关也会一直读 off（11-30 17:50 整个会话都是），光看开关会在车主正要插线时断电。
     * 等手机不要求集线器点头（0.2.29）：12-02 实车过流后集线器没报、手动恢复一次就好，光看集线器就漏了。
     */
    private fun watchPortWhileWaiting(current: Attempt) {
        if (current.portWatchRunning) return
        current.portWatchRunning = true
        handler.post(object : Runnable {
            override fun run() {
                if (current.finished || current.tearingDown || (!current.waitingForPhone && !current.waitingForSwitch)) {
                    current.portWatchRunning = false
                    return
                }
                // 等手机那一路每次连接可以反复救（2026-12-04 实车：只救一回、没认出就再不管，车主得手动按「恢复 USB 口」）；
                // 等切换那一路照旧只救一回（救完重开一次连接）。
                if (current.kickRunning || !E01UsbRecovery.canAutoKick() || (current.waitingForSwitch && current.kickTried)) {
                    handler.postDelayed(this, PORT_WATCH_MS)
                    return
                }
                val cut = E01UsbWatch.cutPorts(E01UsbWatch.powerState.orEmpty()).contains("usb2")
                val present = phonePresent()
                val now = SystemClock.elapsedRealtime()
                when {
                    current.waitingForPhone -> {
                        current.cutRounds = if (cut && !present) current.cutRounds + 1 else 0
                        // 12-02 实车：过流后车主按「恢复 USB 口」一次就好，但自动救口没动——集线器 GetStatus 没报 needsRevive，
                        // 只看集线器会漏。等手机时口上本来就不该有手机在，开关断着 6 秒就是被车机切了电，直接救（救错只是多一次 2 秒断电）。
                        if (current.cutRounds >= CUT_ROUNDS_WAITING) {
                            kickPort(current, "等手机时数据口的供电断着（${current.cutRounds * PORT_WATCH_MS / 1000} 秒）、口上一个设备都没有${troubleSuffix()}")
                            current.portWatchRunning = false
                            return
                        }
                    }
                    current.waitingForSwitch && present -> {
                        val silent = now - current.carInfoAt
                        current.cutRounds = if (cut && silent >= SILENT_AFTER_CAR_INFO_MS) current.cutRounds + 1 else 0
                        if (current.cutRounds >= CUT_ROUNDS_SWITCHING && current.paired && portInTrouble()) {
                            kickPort(current, "发过 carInfo ${silent / 1000} 秒手机没反应，数据口的供电断着${troubleSuffix()}")
                            current.portWatchRunning = false
                            return
                        }
                    }
                }
                handler.postDelayed(this, PORT_WATCH_MS)
            }
        })
    }

    /** 问一次集线器数据口的状态（root，十几毫秒）；读不到 null。 */
    private fun portStatus(): E01UsbHub.PortStatus? = try {
        E01UsbHub.status(app, listOf(E01UsbHub.DATA_PORT)).firstOrNull { it.port == E01UsbHub.DATA_PORT && it.ok }
    } catch (e: RuntimeException) {
        null
    }

    /**
     * 集线器说数据口不对劲：供电位没了、挂着过流变化位、还报过流、有连接没启用。光看供电开关不够——手机正常接入后开关也会一直读到 off
     * （11-30 17:50 整个会话都是），集线器的 GetStatus 才是过流的铁证。读不到就当没事（宁可不救，也不在车主正要插线时断电）。
     */
    private fun portInTrouble(): Boolean = portStatus()?.needsRevive == true

    private fun troubleSuffix(): String = portStatus()?.let { "；集线器：${it.raw}" } ?: ""

    /**
     * 自动救口（见 [E01UsbRecovery.autoKick]）：后台线程做断电再上电 → 救口，先把集线器口的状态记进日志（事后分得清是过流还是没连接）。
     * 救完：等切换的那次连接收尾重开（新连接给重新枚举出来的手机再发 carInfo）；等手机的那次不动，有线会话自己接上。
     */
    private fun kickPort(current: Attempt, why: String) {
        if (current.kickRunning) return
        val forSwitch = current.waitingForSwitch
        if (forSwitch) current.kickTried = true else current.waitKicks++
        // 等手机时第二回起升级：光断电再上电不够（过流后集线器锁着口），加上重新探测集线器、探完再断电上电。
        val escalate = !forSwitch && current.waitKicks >= 2
        current.kickRunning = true
        current.cutRounds = 0
        Log.i(TAG, "自动救口（这次连接第 ${current.waitKicks} 回）：$why${if (forSwitch) "；救完重开一次连接" else ""}${if (escalate) "；上一回没认出，这次加「重新探测集线器」" else ""}")
        thread(name = "OpenHC-UsbKick-${current.id}", isDaemon = true) {
            try {
                for (line in E01UsbHub.status(app, listOf(E01UsbHub.DATA_PORT))) Log.i(TAG, "  救口前 ${line.describe().trim()}")
            } catch (e: RuntimeException) {
                Log.w(TAG, "  救口前读集线器口状态出错：${e.javaClass.simpleName}")
            }
            val outcome = try {
                E01UsbRecovery.autoKick(app, why, { phonePresent() }, escalate = escalate)
            } catch (e: RuntimeException) {
                Log.w(TAG, "自动救口出错：${e.javaClass.simpleName}：${e.message}")
                null
            }
            for (line in outcome?.text?.lines()?.takeLast(8).orEmpty()) Log.i(TAG, "  $line")
            handler.post {
                current.kickRunning = false
                if (outcome != null && forSwitch) finishStalled(current)
                // 等手机的那路没认出：接着盯（供电断着、口上没设备满 6 秒再救一回），直到认出或次数用完。
                if (attempt === current && !current.finished && !current.tearingDown && current.waitingForPhone &&
                    E01UsbRecovery.canAutoKick()
                ) {
                    current.portWatchRunning = false
                    watchPortWhileWaiting(current)
                }
            }
        }
    }

    /** 执行器意外退出（不会有 Ended 事件）时也要能收尾：另开一个线程等它结束。 */
    private fun watchTermination(current: Attempt) {
        thread(name = "OpenHC-SessionWatch-${current.id}", isDaemon = true) {
            try {
                while (!current.runner.awaitTermination(WATCH_SLICE_MS)) {
                    // 一直等到执行器结束。
                }
            } catch (e: InterruptedException) {
                return@thread
            }
            post { onRunnerTerminated(current) }
        }
    }

    private fun onRunnerTerminated(current: Attempt) {
        if (current.finished) return
        current.runner.failure?.let { failure ->
            Log.e(TAG, "第 ${current.id} 次连接的执行器意外结束", failure)
            current.causes.onFailure("执行器意外结束：${failure.javaClass.simpleName}：${failure.message}")
        }
        if (current.tearingDown) {
            maybeFinish(current)
        } else {
            apply(ConnectionSignal.StopRequested)
            teardown(current)
        }
    }

    /** 按顺序收尾，见类注释。可重复调用。 */
    private fun teardown(current: Attempt) {
        if (current.tearingDown) return
        current.tearingDown = true
        current.inputReady = false
        MediaKeys.gone(current.keys)
        // 1. 协议层：链路还在时 TEARDOWN 才发得出去；会话已经结束时立即返回，否则最多阻塞几秒。
        current.runner.close()
        // 声音：执行器已经停了，不会再有音频回调。
        current.audio.close()
        current.mic.close()
        // 2. 解码器：执行器停了就不会再有帧送进来；关闭超时、强行放弃时协议线程可能还在建，见 [Attempt.decoderLock]。
        val decoder = synchronized(current.decoderLock) {
            current.sink.target = null
            mutableDecoder.value = null
            current.videoDecoder.also { current.videoDecoder = null }
        }
        decoder?.close()
        // 3. 有线链路：稍等一下，让 TEARDOWN 和关连接的包经 TUN、USB 发到手机，再停。
        val wired = current.wired
        if (wired != null && !current.wiredEnded) {
            handler.postDelayed({ if (!current.wiredEnded) wired.stop() }, LINK_DRAIN_MS)
            handler.postDelayed({
                if (!current.finished && !current.wiredEnded) {
                    Log.w(TAG, "有线会话 ${WIRED_STOP_TIMEOUT_MS / 1000} 秒内没有结束，不再等（下次开始可能报「已有有线会话」）")
                    current.wiredEnded = true
                    // 它的结束报告之后才到也没人收了：发 carInfo 时就当这次插入已经用掉，宁可多要一次拔线重插。
                    current.replugRequired = current.carInfoMaybeSent
                    maybeFinish(current)
                }
            }, WIRED_STOP_TIMEOUT_MS)
        }
        maybeFinish(current)
    }

    private fun maybeFinish(current: Attempt) {
        if (current.finished || !current.tearingDown || !current.runner.isTerminated) return
        if (current.wired != null && !current.wiredEnded) return
        current.finished = true
        if (attempt === current) {
            attempt = null
            inputTarget = null
        }
        val cause = current.causes.result()
        // 2026-12-07 实车：carInfo 发不出去（控制传输 -1）而且数据口的供电是关着的——车机过电保护把 usb2 的供电关了没再合上，
        // 手机靠自己的电还能被认出（HDC 设备），但不响应；清数据、重启应用都没用，直到有人「恢复 USB 口」。
        // 这时替车主把口断电再上电，做完直接重连（这个进程里最多一回，免得口有硬件问题时反复通电）。
        val carInfoCut = (cause as? EndCause.Wired)?.reason == WiredEndReason.CAR_INFO_FAILED &&
            autoReplugs < MAX_AUTO_REPLUGS && connectionWanted && cause !is EndCause.UserStop &&
            io.github.gcbond.openhc.platform.usb.E01UsbWatch.cutPorts(io.github.gcbond.openhc.platform.usb.E01UsbWatch.powerState ?: "").isNotEmpty() &&
            E01UsbRecovery.canAutoKick()
        if (carInfoCut) rescueCutPort(current)
        val keepConnecting = connectionWanted && current.replugRequired && cause !is EndCause.UserStop
        // 等切换时已经拔下够久：不用再等拔线重插。
        val replugPending = current.replugRequired && !current.replugSatisfied
        Log.i(
            TAG,
            "第 ${current.id} 次连接已收尾：$cause；" + when {
                !current.replugRequired -> "没有发过 carInfo"
                replugPending -> "这次插入已经用过，要拔线等 5 秒再插"
                current.kickTried -> "手机切网卡时掉了，自动救口后直接再试"
                else -> "手机已经拔下够久，可以直接再插"
            },
        )
        if (replugPending) gate.arm(SystemClock.elapsedRealtime(), phonePresent())
        if (replugPending && keepConnecting && autoReplugWanted(current, cause)) autoReplug(current)
        if (!keepConnecting) connectionWanted = false
        apply(ConnectionSignal.AttemptFinished(cause, replugPending, keepConnecting))
        if (!keepConnecting) {
            releaseForeground()
        } else if (!replugPending) {
            beginAttempt()
        }
        ensureGatePolling()
    }

    // ---------------------------------------------------------------- 拔线重插

    /** 这次进程里替车主「拔插」了几回（USB 链路断了手机还在时）；上限 [MAX_AUTO_REPLUGS]，投屏成功清零。 */
    private var autoReplugs = 0

    /**
     * USB 链路断了（连续读错）、手机却还挂在总线上：不用车主拔线。2026-12-04 实车第二次有线 08:02:54 就是这样断的
     * （`usbReceiveErrors=3`，设备没掉、集线器没报断开——数据线瞬断或手机端卡了一下），原先是等车主拔插。
     */
    private fun autoReplugWanted(current: Attempt, cause: EndCause): Boolean {
        val wired = cause as? EndCause.Wired ?: return false
        return wired.reason == WiredEndReason.LINK_LOST && autoReplugs < MAX_AUTO_REPLUGS && phonePresent() && E01UsbRecovery.canAutoKick()
    }

    /**
     * carInfo 发不出去、数据口的供电又关着（[maybeFinish] 里的判断）：替车主把口断电再上电，做完直接重连（车主点「开始」的意愿还在）。
     * 调用方在连接收尾的路上：这次连接照常结束（界面上会看到一次「上次连接结束」），供电回来后自动再开始一次。
     */
    private fun rescueCutPort(current: Attempt) {
        autoReplugs++
        val port = io.github.gcbond.openhc.platform.usb.E01UsbWatch.powerState
        Log.w(TAG, "carInfo 发不出去，而且数据口的供电关着（$port）：车机过电保护关的。替车主断电再上电（第 $autoReplugs 回），做完直接重连")
        thread(name = "OpenHC-UsbPortRescue-${current.id}", isDaemon = true) {
            try {
                E01UsbRecovery.autoKick(app, "carInfo 发不出去、数据口供电关着，替车主断电再上电", null, cutMillis = AUTO_REPLUG_CUT_MS)
            } catch (e: RuntimeException) {
                Log.w(TAG, "替数据口断电再上电出错：${e.javaClass.simpleName}：${e.message}")
            }
            handler.post {
                val after = io.github.gcbond.openhc.platform.usb.E01UsbWatch.powerState
                Log.i(TAG, "数据口断电再上电做完了：$after；${if (attempt == null) "直接重连" else "已经有新的连接在进行，不重复开始"}")
                if (attempt == null) {
                    connectionWanted = true
                    beginAttempt()
                }
            }
        }
    }

    /** 替车主拔插：数据口断电 [AUTO_REPLUG_CUT_MS]（比拔线闸门要的 5 秒长）再上电，手机重新认出后闸门放行、自动重连。 */
    private fun autoReplug(current: Attempt) {
        autoReplugs++
        Log.i(TAG, "USB 链路断了但手机还挂在总线上：替车主拔插一次（数据口断电 ${AUTO_REPLUG_CUT_MS / 1000.0} 秒再上电，第 $autoReplugs 回，上限 $MAX_AUTO_REPLUGS），手机重新认出后自动重连")
        thread(name = "OpenHC-UsbAutoReplug-${current.id}", isDaemon = true) {
            val outcome = try {
                E01UsbRecovery.autoKick(app, "USB 链路断了手机还在，替车主拔插", null, cutMillis = AUTO_REPLUG_CUT_MS)
            } catch (e: RuntimeException) {
                Log.w(TAG, "替车主拔插出错：${e.javaClass.simpleName}：${e.message}")
                null
            }
            for (line in outcome?.text?.lines()?.takeLast(6).orEmpty()) Log.i(TAG, "  $line")
            // 2026-12-06 实车：断电再上电后手机认出了（11:04:36），但内核里的设备记录没变，闸门看不到「拔下 5 秒」，
            // 一直没重连（界面停在「这次插入已经用过」）。做完不等闸门，直接重连。
            onPortRevived("替车主拔插做完了")
        }
    }

    /** 车主在「等拔线重插」时点了「开始」：替车主拔插一次（数据口断电再上电），做完直接重连；做不了就只重连。 */
    private var ownerReplugRunning = false

    private fun replugForOwner() {
        if (ownerReplugRunning) return
        if (!E01UsbRecovery.canAutoKick()) {
            onPortRevived("车主点了「开始」")
            return
        }
        ownerReplugRunning = true
        thread(name = "OpenHC-UsbOwnerReplug", isDaemon = true) {
            try {
                val outcome = E01UsbRecovery.autoKick(app, "车主点了「开始」，替车主拔插", null, cutMillis = AUTO_REPLUG_CUT_MS)
                for (line in outcome.text.lines().takeLast(6)) Log.i(TAG, "  $line")
            } catch (e: RuntimeException) {
                Log.w(TAG, "替车主拔插出错：${e.javaClass.simpleName}：${e.message}")
            }
            ownerReplugRunning = false
            onPortRevived("替车主拔插做完了")
        }
    }

    /**
     * USB 口被动过、认出了设备（替车主拔插做完、车主按「恢复 USB 口」认出了）：不等拔线闸门，直接重连。
     * 2026-12-06 实车：拔线闸门靠「手机从设备列表里消失 5 秒」放行，可数据口断电再上电之后内核里的设备记录没变
     * （车主拔了线记录还留着，再插才变），闸门一直关着，只能车主自己拔插一次。
     */
    fun onPortRevived(why: String) = handler.post {
        if (attempt != null || !connectionWanted || !gate.isArmed) return@post
        gate.disarm()
        Log.i(TAG, "$why：不等拔线闸门了，直接重连")
        beginAttempt()
    }

    private fun gateOpen(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (gate.isArmed) gate.onPresence(phonePresent(), now)
        return gate.isOpen(now)
    }

    /** 闸门关着时每半秒查一次手机在不在：用户没在连接时也查，好判断下一次插线是不是拔够了时间。 */
    private fun ensureGatePolling() {
        if (gatePolling || !gate.isArmed) return
        gatePolling = true
        handler.post(gatePoll)
    }

    private val gatePoll = object : Runnable {
        override fun run() {
            gatePolling = false
            if (!gate.isArmed) return
            val now = SystemClock.elapsedRealtime()
            val present = phonePresent()
            gate.onPresence(present, now)
            if (gate.isOpen(now)) {
                gate.disarm()
                Log.i(TAG, "手机已拔下 ${REPLUG_ABSENT_MS / 1000} 秒以上，可以重新连接")
                if (connectionWanted && attempt == null) beginAttempt()
                return
            }
            if (connectionWanted && attempt == null) apply(ConnectionSignal.ReplugWaiting(unplugged = !present))
            gatePolling = true
            handler.postDelayed(this, GATE_POLL_MS)
        }
    }

    /** 车机上插着处于可用状态（普通、USB 调试、USB 网卡）的华为 / 荣耀手机。 */
    private fun phonePresent(): Boolean {
        val usb = usbManager ?: return false
        return try {
            usb.deviceList.values.any { UsbDescriber.phoneMode(it) in PRESENT_MODES }
        } catch (e: RuntimeException) {
            false
        }
    }

    // ---------------------------------------------------------------- 前台服务

    private fun requestForeground(): Boolean {
        if (wantsForeground) return true
        // 先置位：服务起来时据此决定留在前台还是退出。
        wantsForeground = true
        return try {
            ContextCompat.startForegroundService(app, Intent(app, ConnectionService::class.java))
            true
        } catch (e: RuntimeException) {
            // 例如安卓 12 起应用在后台时不能起前台服务。
            Log.e(TAG, "起不了前台服务", e)
            wantsForeground = false
            false
        }
    }

    private fun releaseForeground() {
        if (!wantsForeground) return
        wantsForeground = false
        notifyHost()
    }

    private fun notifyHost() {
        mainHandler.post { for (listener in hostListeners) listener.onControllerChanged() }
    }

    // ---------------------------------------------------------------- 工具

    private fun apply(signal: ConnectionSignal) {
        val before = mutableState.value
        val after = ConnectionReducer.reduce(before, signal)
        if (after == before) return
        mutableState.value = after
        // 回控刚就绪：清一次本地触摸状态，就绪前按下的手指不会接着发 MOVE。
        if (after.inputReady && !before.inputReady) mutableTouchResets.update { it + 1 }
        if (after.phase != before.phase || after.step != before.step) {
            Log.i(TAG, "状态 ${before.phase}/${before.step} → ${after.phase}/${after.step}")
            notifyHost()
        }
    }

    private fun post(block: () -> Unit) {
        handler.post(block)
    }

    private fun WiredState.toProgress(): WiredProgress? = when (this) {
        WiredState.Idle -> null
        WiredState.WaitingForPhone -> WiredProgress.WaitingForPhone
        WiredState.UsbDebuggingOn -> WiredProgress.UsbDebuggingOn
        is WiredState.WaitingForUsbPermission -> WiredProgress.WaitingForUsbPermission(forNetwork = stage == UsbStage.USB_NETWORK)
        WiredState.SendingCarInfo -> WiredProgress.SendingCarInfo
        is WiredState.WaitingForPhoneSwitch -> WiredProgress.WaitingForPhoneSwitch(slow)
        WiredState.OpeningNetwork -> WiredProgress.OpeningNetwork
        is WiredState.Connected -> WiredProgress.NetworkReady
        is WiredState.Ended -> WiredProgress.Ended(reason, replugRequired, detail)
    }

    /** 选一个空闲端口作控制监听端口（配置要求具体端口）。之后执行器在同一端口上开监听，中间被占的概率可以忽略。 */
    @Throws(IOException::class)
    private fun pickControlPort(): Int = ServerSocket().use { probe ->
        probe.reuseAddress = true
        probe.bind(InetSocketAddress(InetAddress.getByAddress(ByteArray(4)), 0))
        probe.localPort
    }

    companion object {
        private const val TAG = "OpenHC-Connection"
        private const val TAG_SESSION = "OpenHC-Session"

        /** 车机在 USB 网卡上的地址：carInfo 里这个字段定长 14 个字符，取 192.168.66.x 里正好 14 个字符的一个。 */
        const val CAR_IP = "192.168.66.150"
        private val CAR_ADDRESS =
            InetAddress.getByAddress(CAR_IP.split('.').map { it.toInt().toByte() }.toByteArray()) as Inet4Address

        private const val VPN_SESSION_NAME = "OpenHC"
        private const val TRUST_DIR = "trust"

        /** 执行器收尾后再等这么久才停有线链路，让 TEARDOWN 等最后几个包经 USB 发出去。 */
        private const val LINK_DRAIN_MS = 200L

        /** 停有线会话后等它报结束的上限。 */
        private const val WIRED_STOP_TIMEOUT_MS = 15_000L

        /** 手机要连续拔下这么久，才自动开始下一次连接。 */
        private const val REPLUG_ABSENT_MS = 5_000L

        /** 替车主拔插（USB 链路断了手机还在）：断电比闸门要的 5 秒长一点，上回数上限。 */
        private const val AUTO_REPLUG_CUT_MS = REPLUG_ABSENT_MS + 1_500L
        private const val MAX_AUTO_REPLUGS = 1

        /** 514 的补发节奏：手机回了授权却没推曲目时隔 2 秒、5 秒各补一次。 */
        private val METADATA_RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L)
        /** 回过车标之后过这么久看手机回没回 514 的授权应答（投屏开始后手机来要车标的那一次）。 */
        private const val BRAND_ICON_CHECK_MS = 9_000L

        /** 诊断页手动重发车标之后的检查时间。 */
        private const val BRAND_ICON_PROBE_MS = 7_000L

        private const val GATE_POLL_MS = 500L
        private const val WATCH_SLICE_MS = 60_000L

        /** 等手机 / 等切换时多久看一次数据口的供电开关（巡检也是 2 秒读一次）。 */
        private const val PORT_WATCH_MS = 2_000L

        /** 等手机时开关连着这么多轮断着、口上没设备，才算被过电保护断的（插手机那一瞬会读 off 一两轮，12-01 的教训）。 */
        private const val CUT_ROUNDS_WAITING = 3

        /** 等切换时开关连着这么多轮断着才算（手机在、不切换、开关断着）。 */
        private const val CUT_ROUNDS_SWITCHING = 2

        /** 发 carInfo 后手机这么久还不切换才算没反应（正常 5 秒内；12-02 实车那次 29 秒都没动）。 */
        private const val SILENT_AFTER_CAR_INFO_MS = 15_000L

        private const val FOREGROUND_FAILED = "前台服务启动失败"

        private val PRESENT_MODES = setOf(PhoneUsbMode.NORMAL, PhoneUsbMode.USB_DEBUGGING, PhoneUsbMode.NCM)
    }
}
