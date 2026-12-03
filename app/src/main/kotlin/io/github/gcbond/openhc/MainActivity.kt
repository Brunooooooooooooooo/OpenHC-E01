package io.github.gcbond.openhc

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.provider.Settings
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.widget.ViewFlipper
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import io.github.gcbond.openhc.connection.DisplayPlan
import io.github.gcbond.openhc.platform.instrument.DayNightSignal
import io.github.gcbond.openhc.ui.Touch
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.audio.MicPermission
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.connection.Notice
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.connection.Step
import io.github.gcbond.openhc.connection.UsbAttachPrompts
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.identity.IdentityResolution
import io.github.gcbond.openhc.input.MediaKeys
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.platform.net.VpnConsent
import io.github.gcbond.openhc.platform.usb.HuaweiPhone
import io.github.gcbond.openhc.platform.usb.PhoneUsbMode
import io.github.gcbond.openhc.platform.usb.UsbDescriber
import io.github.gcbond.openhc.platform.wifi.E01RootShell
import io.github.gcbond.openhc.projection.ProjectionView
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.platform.bluetooth.E01BluetoothPower
import io.github.gcbond.openhc.platform.bluetooth.E01BtBridge
import io.github.gcbond.openhc.startup.AppExit
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.startup.BootStartPolicy
import io.github.gcbond.openhc.wireless.WirelessController
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessStartFlow
import io.github.gcbond.openhc.wireless.WirelessNotice
import io.github.gcbond.openhc.wireless.WirelessStep
import io.github.gcbond.openhc.wireless.WirelessUiState
import kotlinx.coroutines.launch
import java.io.File
import java.util.Hashtable

class MainActivity : AppCompatActivity() {

    private enum class StartKind { START, USB_ATTACHED, BOOT }
    private enum class Screen { HOME, SETTINGS, PROJECTION, WIRELESS, DIAGNOSTICS }

    private lateinit var settings: AppSettings
    private var pendingStart: StartKind? = null

    private val controller get() = (application as OpenHcApp).connection
    private val wireless get() = (application as OpenHcApp).wireless

    private val wirelessStart = WirelessStartFlow(this) { wireless }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { askNextPermission() }

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Log.i(TAG, "用户没有给录音权限：这次不声明车机麦克风")
                Toast.makeText(this, R.string.mic_permission_denied, Toast.LENGTH_LONG).show()
            }
            askNextPermission()
        }

    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val kind = pendingStart
        pendingStart = null
        if (kind == null) return@registerForActivityResult
        if (result.resultCode == RESULT_OK && VpnConsent.isGranted(this)) {
            dispatch(kind)
        } else {
            Log.i(TAG, "用户没有同意 VPN 授权")
            controller.reportBlocked(Notice.VpnConsentRequired)
        }
    }

    // Views
    private lateinit var flipper: ViewFlipper

    /** 投屏视图；仪表飞屏的宿主要把解码器、Surface 接到它上面（[io.github.gcbond.openhc.instrument.ClusterFlyHost]）。 */
    internal lateinit var projectionView: ProjectionView
    private lateinit var projectionWaitingText: TextView

/** 投屏页上「手机暂停了投屏」的说明卡（手机点了「车机」图标后连接还在但不发画面，再进 OpenHC 是黑的）。 */
private lateinit var projectionPausedCard: LinearLayout
    private lateinit var wiredStatusText: TextView
    private lateinit var wiredPinText: TextView
    private lateinit var wiredStartBtn: Button
    private lateinit var wiredStopBtn: Button
    private lateinit var wirelessStatusText: TextView
    private lateinit var btAddressStatusText: TextView
    private lateinit var statusHistoryText: TextView
    private lateinit var wirelessPinText: TextView
    private lateinit var wirelessQrImage: ImageView
    private lateinit var wirelessStartBtn: Button
    private lateinit var wirelessStopBtn: Button
    private lateinit var settingsBtn: Button
    private lateinit var settingsBtInfo: TextView
    private lateinit var daemonBannerText: TextView

    /** 第一次看到蓝牙组件状态是 RUNNING 的时刻（elapsedRealtime）；不是 RUNNING 时为 0。 */
    private var daemonRunningSince = 0L
    private var daemonReadyAt = 0L
    private var daemonBlocked = false

    /** 横幅上次画上去的样子（文字、显不显示、字色、底色）：500 毫秒一轮的轮询只在变了的时候才重画。 */
    private var bannerText: String? = null
    private var bannerShown: Boolean? = null
    private var bannerTextColor = 0
    private var bannerBgColor = 0
    private var bannerClickBtOff: Boolean? = null
    private val daemonPoll = object : Runnable {
        override fun run() {
            refreshDaemonBanner()
            // 启动那一次探测（DeviceInfo，要跑七八条 root 命令）多半在车机蓝牙服务连上之前就跑完了，读不到地址；
            // E01 上原车蓝牙应用报的地址是异步到的，到了就补到界面上（2026-12-01 实车：主屏一直写着「未找到」，其实连的时候地址读到了）。
            if (e01Features() && cachedBtAddress == null) {
                io.github.gcbond.openhc.platform.bluetooth.E01BtPhones.localAddress?.let { updateBtAddressStatus(it) }
            }
            window.decorView.postDelayed(this, 500)
        }
    }

    private var currentScreen = Screen.HOME
    private var projectionWireless = false

    /** 仪表飞屏（默认关）：解码器、手势、仪表窗口都由它管，见 [io.github.gcbond.openhc.instrument.ClusterFlyHost]。 */
    private lateinit var fly: io.github.gcbond.openhc.instrument.ClusterFlyHost
    private lateinit var flyButton: Button

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        MediaKeys.onWindowKey(event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        MediaKeys.onWindowKey(event) || super.onKeyUp(keyCode, event)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = AppSettings(this)
        fly = io.github.gcbond.openhc.instrument.ClusterFlyHost(this, settings)
        // 仪表音乐卡片：手机送来的曲目 / 歌手写仪表（车机没东软仪表媒体服务时什么都不做）。
        io.github.gcbond.openhc.instrument.ClusterMediaFeed.enabled = settings.clusterMedia
        io.github.gcbond.openhc.instrument.ClusterMediaFeed.attach(applicationContext)
        val identity = IdentityLoader.load(this)
        // 导出的诊断文件里带上诊断页那一份现场报告（系统信息、root、蓝牙组件、连接状态）和 USB 那一节
        // （USB 在诊断页上不占地方、按按钮才看，导出文件里照带：有线要是又出问题，得有它对照）。
        io.github.gcbond.openhc.diagnostics.DiagnosticsExport.liveReport = { buildDiagnosticReport(includeUsb = true) }

        buildViews(identity)
        observeState()

        if (savedInstanceState == null) handleLaunch(intent)
    }

    private fun buildViews(identity: IdentityLoader.Result) {
        flipper = ViewFlipper(this).apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        }
        setContentView(flipper)

        // HOME screen。宽屏（E01 是 1920×720、160dpi，1dp = 1px）用顶栏 + 左右两栏，一屏放完不滚动；
        // 窄屏（手机、竖屏车机）照旧竖着排、可滚动。
        val wide = isWideScreen()
        val titleText = TextView(this).apply {
            text = getString(R.string.app_name)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (wide) 30f else 28f)
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(2))
        }
        val taglineText = TextView(this).apply {
            text = getString(R.string.home_tagline)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (wide) 15f else 13f)
            setTextColor(0x99FFFFFF.toInt())
            setPadding(0, 0, 0, if (wide) 0 else dp(24))
        }
        // Wired section
        val wiredTitle = TextView(this).apply {
            text = "有线连接"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (wide) 24f else 18f)
            setTextColor(Color.WHITE)
            setPadding(0, dp(8), 0, dp(8))
        }
        wiredStatusText = TextView(this).apply {
            text = getString(R.string.hint_idle)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (wide) 20f else 14f)
            setTextColor(0xCCFFFFFF.toInt())
            setPadding(0, 0, 0, dp(8))
        }
        wiredPinText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            setTextColor(0xFF4CAF50.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
            visibility = View.GONE
        }
        wiredStartBtn = Button(this).apply {
            text = getString(R.string.action_start)
            if (wide) textSize = 20f
            if (wide) minHeight = dp(56)
            setOnClickListener { requestStart(StartKind.START) }
        }
        wiredStopBtn = Button(this).apply {
            text = getString(R.string.action_stop)
            visibility = View.GONE
            if (wide) textSize = 20f
            if (wide) minHeight = dp(56)
            setOnClickListener { controller.stop() }
        }

        // Wireless section
        val wirelessTitle = TextView(this).apply {
            text = "无线连接"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (wide) 24f else 18f)
            setTextColor(Color.WHITE)
            setPadding(0, dp(8), 0, dp(8))
        }
        wirelessStatusText = TextView(this).apply {
            text = "点「开始」后用车机蓝牙扫码连接。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (wide) 20f else 14f)
            setTextColor(0xCCFFFFFF.toInt())
            setPadding(0, 0, 0, dp(4))
        }
        // 蓝牙地址状态行——车友一眼能看到地址有没有找到
        btAddressStatusText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (wide) 15f else 12f)
            setTextColor(0x99FFFFFF.toInt())
            setPadding(0, 0, 0, dp(4))
        }
        // 关键步骤记录区——实时积累，出问题截图就能看到全过程
        statusHistoryText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (wide) 15f else 11f)
            setTextColor(0xAAFFD700.toInt())
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setBackgroundColor(0x33FFFFFF.toInt())
            text = ""
            if (wide) movementMethod = android.text.method.ScrollingMovementMethod()
        }
        wirelessPinText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setTextColor(0xFF4CAF50.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
            visibility = View.GONE
        }
        wirelessQrImage = ImageView(this).apply {
            visibility = View.GONE
            setPadding(0, dp(8), 0, dp(8))
        }
        wirelessStartBtn = Button(this).apply {
            text = getString(R.string.action_start)
            if (wide) textSize = 20f
            if (wide) minHeight = dp(56)
            setOnClickListener { wirelessStart.start() }
        }
        wirelessStopBtn = Button(this).apply {
            text = getString(R.string.action_stop)
            visibility = View.GONE
            if (wide) textSize = 20f
            if (wide) minHeight = dp(56)
            setOnClickListener { wireless.stop() }
        }

        // Settings button
        settingsBtn = Button(this).apply {
            text = getString(R.string.action_settings)
            if (wide) textSize = 18f
            setOnClickListener { showScreen(Screen.SETTINGS) }
        }
        val diagBtn = Button(this).apply {
            text = "诊断"
            if (wide) textSize = 18f
            setOnClickListener { showDiagnostics() }
        }
        // E01：一打开就要准备无线连接（10～40 秒，期间车机蓝牙断几秒）。顶上一条横幅说清楚在干什么，
        // 换好之前「开始」先不让点——2026-11-29 实车车友以为软件卡死了。
        daemonBannerText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (wide) 16f else 13f)
            setTextColor(0xCCFFFFFF.toInt())
            setPadding(dp(14), dp(8), dp(14), dp(8))
            visibility = View.GONE
        }
        if (wide) {
            buildWideHome(
                titleText, taglineText, wiredTitle, wirelessTitle, identity,
                wiredViews = listOf(wiredStatusText, wiredPinText),
                wirelessViews = listOf(wirelessStatusText, btAddressStatusText, wirelessPinText, wirelessQrImage),
                settingsButton = settingsBtn, diagButton = diagBtn,
            )
        } else {
            val homeScroll = ScrollView(this)
            val homeLayout = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(24), dp(24), dp(24))
            }
            homeLayout.addView(daemonBannerText)
            homeLayout.addView(exitButtonRow())
            if (identity is IdentityLoader.Result.Missing || identity is IdentityLoader.Result.Invalid) {
                val warn = TextView(this).apply {
                    text = if (identity is IdentityLoader.Result.Missing)
                        getString(R.string.notice_identity_missing)
                    else
                        getString(R.string.notice_identity_invalid, (identity as IdentityLoader.Result.Invalid).reason)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(0xFFFF6B66.toInt())
                    setPadding(0, 0, 0, dp(16))
                }
                homeLayout.addView(warn)
            }
            homeLayout.addView(titleText)
            homeLayout.addView(taglineText)
            homeLayout.addView(wiredTitle)
            homeLayout.addView(wiredStatusText)
            homeLayout.addView(wiredPinText)
            homeLayout.addView(wiredStartBtn)
            homeLayout.addView(wiredStopBtn)
            homeLayout.addView(wirelessTitle)
            homeLayout.addView(wirelessStatusText)
            homeLayout.addView(btAddressStatusText)
            homeLayout.addView(wirelessPinText)
            homeLayout.addView(wirelessQrImage)
            homeLayout.addView(wirelessStartBtn)
            homeLayout.addView(wirelessStopBtn)
            homeLayout.addView(statusHistoryText)
            homeLayout.addView(settingsBtn)
            homeLayout.addView(diagBtn)
            homeScroll.addView(homeLayout)
            flipper.addView(homeScroll, 0)
        }

        // PROJECTION screen
        val projLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        projectionView = ProjectionView(this).apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            fullScreen = settings.fullScreen
            onInput = { input -> sendProjectionInput(input) }
            // 三指左滑 / 右滑推到仪表、收回（设置里开着才有）；三指手势过不到应用时还有下面的「仪表」按钮。
            enableFlyGestures(settings.clusterFly)
            onFlyGesture = { decision -> fly.onGesture(decision) }
            // 投屏画面上碰一下，左上角淡下去的「仪表」按钮就亮回来。
            onTouchActivity = { if (::flyButton.isInitialized && flyButton.visibility == View.VISIBLE) showFlyButtonBriefly() }
        }
        // 投屏页左上角的「仪表」按钮：三指手势靠不住时的保底入口，设置里开着「仪表飞屏」才显示。
        // 叠在画面上，所以几秒不碰就淡下去（见 showFlyButtonBriefly），碰一下画面又亮起来。
        flyButton = Button(this).apply {
            text = "▶ 仪表"
            textSize = 16f
            setOnClickListener { fly.toggle() }
            visibility = View.GONE
        }
        Touch.minSize(flyButton, heightDp = 48, widthDp = 110)
        projectionWaitingText = TextView(this).apply {
            text = getString(R.string.projection_waiting_frame)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        projLayout.addView(projectionView)
        projLayout.addView(projectionWaitingText, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ).apply { gravity = Gravity.CENTER })
        // 手机暂停了投屏（点了投屏界面上的「车机」图标等）：连接还在、画面没了，回到这一页时说明情况并给出口。
        // 手机又开始发画面就收起（ConnectionUiState.phonePausedProjection）。
        val pausedText = TextView(this).apply {
            text = getString(R.string.projection_paused_by_phone)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        val pausedStopBtn = Button(this).apply {
            text = getString(R.string.projection_paused_stop)
            setOnClickListener { if (projectionWireless) wireless.stop() else controller.stop() }
        }
        val pausedHomeBtn = Button(this).apply {
            text = getString(R.string.projection_paused_home)
            setOnClickListener { io.github.gcbond.openhc.connection.CarHome.goHome(this@MainActivity) }
        }
        // 「让手机继续」：再发一次 203（回到前台时已经自动发过一次）；手机理了画面就回来，卡片自己收起。
        val pausedResumeBtn = Button(this).apply {
            text = getString(R.string.projection_paused_resume)
            setOnClickListener { setProjectionAction(io.github.gcbond.openhc.core.session.DISPLAY_ACTION_RESUME, "说明卡上按了「让手机继续」") }
        }
        Touch.minSize(pausedResumeBtn, heightDp = 48)
        Touch.minSize(pausedStopBtn, heightDp = 48)
        Touch.minSize(pausedHomeBtn, heightDp = 48)
        projectionPausedCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xE6_101418.toInt())
            visibility = View.GONE
            addView(pausedText)
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(4), dp(20), dp(16))
                addView(pausedResumeBtn)
                addView(pausedStopBtn)
                addView(pausedHomeBtn)
            })
        }
        projLayout.addView(projectionPausedCard, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.CENTER })
        projLayout.addView(flyButton, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.TOP or Gravity.START; topMargin = dp(8); leftMargin = dp(8) })
        flipper.addView(projLayout, 1)

        // SETTINGS screen
        val settingsScroll = ScrollView(this)
        val settingsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(24))
        }
        val settingsTitleView = TextView(this).apply {
            text = getString(R.string.settings_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (wide) 26f else 22f)
            setTextColor(Color.WHITE)
        }
        val settingsBackBtn = Button(this).apply {
            text = getString(R.string.action_back)
            if (wide) textSize = 18f
            setOnClickListener { showScreen(Screen.HOME) }
        }
        // 返回放在顶上一行：不用滚到底就能回去。
        val settingsBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(16))
        }
        settingsBar.addView(settingsTitleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        settingsBar.addView(settingsBackBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val settingsHint = TextView(this).apply {
            text = getString(R.string.settings_apply_hint)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(0x99FFFFFF.toInt())
            setPadding(0, 0, 0, dp(16))
        }
        val fullscreenToggle = Button(this).apply {
            text = "全屏显示: " + if (settings.fullScreen) "开" else "关"
            setOnClickListener {
                settings.fullScreen = !settings.fullScreen
                projectionView.fullScreen = settings.fullScreen
                this.text = "全屏显示: " + if (settings.fullScreen) "开" else "关"
            }
        }
        // 仪表飞屏：默认关；开着时解码器多走一道 GL 镜像。下次连接生效，所以只存设置、不马上换路。
        val clusterFlyToggle = Button(this).apply {
            text = "仪表飞屏（投屏画面推到仪表）: " + if (settings.clusterFly) "开" else "关"
            setOnClickListener {
                settings.clusterFly = !settings.clusterFly
                projectionView.enableFlyGestures(settings.clusterFly)
                this.text = "仪表飞屏（投屏画面推到仪表）: " + if (settings.clusterFly) "开" else "关"
                Toast.makeText(
                    this@MainActivity,
                    if (settings.clusterFly) "已开：下次连接投屏时，三指左滑或点投屏页左上角的「仪表」推到仪表" else "已关：下次连接生效",
                    Toast.LENGTH_LONG,
                ).show()
                updateFlyButton()
            }
        }
        // 仪表音乐卡片：手机送来的曲目 / 歌手写到仪表（东软仪表媒体服务）。默认开；车机没这个服务时按了也没事。下次投屏生效。
        val clusterMediaToggle = Button(this).apply {
            text = "仪表音乐卡片（曲目、歌手上仪表）: " + if (settings.clusterMedia) "开" else "关"
            setOnClickListener {
                settings.clusterMedia = !settings.clusterMedia
                io.github.gcbond.openhc.instrument.ClusterMediaFeed.enabled = settings.clusterMedia
                this.text = "仪表音乐卡片（曲目、歌手上仪表）: " + if (settings.clusterMedia) "开" else "关"
                Toast.makeText(
                    this@MainActivity,
                    if (settings.clusterMedia) "已开：投屏后手机会弹一次「音频元数据」授权，同意后歌曲信息上仪表" else "已关：仪表不再显示歌曲信息",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
        // 「界面大小」：上游 OpenHC 0.2.2 就有的设置（声明给手机的 DPI 按百分比缩小），E01 版重写设置页时把入口丢了，
        // 一直是 100%。现在加回来——这就是 DiPlay 那个「CarPlay 界面缩放 75/85/100」的对应物，只影响投屏画面。
        val uiScaleToggle = Button(this).apply {
            text = uiScaleLabel()
            setOnClickListener {
                val choices = DisplayPlan.UI_SCALE_CHOICES
                val next = choices[(choices.indexOf(settings.uiScalePercent) + 1) % choices.size]
                settings.uiScalePercent = next
                text = uiScaleLabel()
                Toast.makeText(this@MainActivity, getString(R.string.settings_ui_scale_hint), Toast.LENGTH_LONG).show()
            }
        }
        // 「画面流畅度」同样是上游有、E01 版丢了入口的；默认「自动」不动它就是原样。
        val fpsToggle = Button(this).apply {
            text = fpsLabel()
            setOnClickListener {
                val current = settings.fps
                val next = when (current) {
                    0 -> DisplayPlan.FPS_CHOICES.first()
                    in DisplayPlan.FPS_CHOICES -> {
                        val i = DisplayPlan.FPS_CHOICES.indexOf(current)
                        if (i + 1 < DisplayPlan.FPS_CHOICES.size) DisplayPlan.FPS_CHOICES[i + 1] else 0
                    }
                    else -> 0
                }
                settings.fps = next
                text = fpsLabel()
                Toast.makeText(this@MainActivity, getString(R.string.settings_fps_hint), Toast.LENGTH_SHORT).show()
            }
        }
        val manualAddress = settings.manualBluetoothAddress
        settingsBtInfo = TextView(this).apply {
            text = when {
                !manualAddress.isNullOrBlank() -> "车机蓝牙地址: $manualAddress（手动）"
                cachedBtAddress != null -> "车机蓝牙地址: $cachedBtAddress（系统）"
                else -> "车机蓝牙地址: 探测中…"
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(0xCCFFFFFF.toInt())
            setPadding(0, dp(8), 0, dp(8))
        }
        val btInput = EditText(this).apply {
            hint = "手动填蓝牙地址 AA:BB:CC:DD:EE:FF（清空=用系统读到的）"
            setText(manualAddress ?: "")
            setTextColor(Color.WHITE)
            setHintTextColor(0x88FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        val btSave = Button(this).apply {
            text = "保存蓝牙地址"
            setOnClickListener {
                val value = btInput.text.toString().trim().uppercase()
                if (value.isEmpty()) {
                    settings.manualBluetoothAddress = null
                    Toast.makeText(this@MainActivity, "已清空，用系统读到的地址", Toast.LENGTH_SHORT).show()
                } else if (value.matches(Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$"))) {
                    settings.manualBluetoothAddress = value
                    Toast.makeText(this@MainActivity, "已保存: $value", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@MainActivity, "格式不对：要 AA:BB:CC:DD:EE:FF", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                settingsBtInfo.text = when {
                    !settings.manualBluetoothAddress.isNullOrBlank() ->
                        "车机蓝牙地址: ${settings.manualBluetoothAddress}（手动）"
                    cachedBtAddress != null -> "车机蓝牙地址: $cachedBtAddress（系统）"
                    else -> "车机蓝牙地址: 没读到"
                }
            }
        }
        if (wide) {
            fullscreenToggle.textSize = 18f
            clusterFlyToggle.textSize = 18f
            uiScaleToggle.textSize = 18f
            fpsToggle.textSize = 18f
            settingsBtInfo.textSize = 17f
            btInput.textSize = 16f
            btSave.textSize = 18f
        }
        settingsLayout.addView(settingsBar)
        settingsLayout.addView(settingsHint)
        settingsLayout.addView(uiScaleToggle)
        settingsLayout.addView(fpsToggle)
        settingsLayout.addView(fullscreenToggle)
        settingsLayout.addView(clusterFlyToggle)
        settingsLayout.addView(clusterMediaToggle)
        settingsLayout.addView(settingsBtInfo)
        settingsLayout.addView(btInput)
        settingsLayout.addView(btSave)
        settingsScroll.addView(settingsLayout)
        flipper.addView(settingsScroll, 2)

        // DIAGNOSTICS screen：顶上一行是标题和三个按钮（固定不动），报告在下面的滚动区里——报告再长，按钮也不会被顶出屏幕。
        val diagRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }
        val diagBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        diagTitleView = TextView(this).apply {
            text = "诊断信息"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (wide) 24f else 20f)
            setTextColor(Color.WHITE)
        }
        diagTextView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (wide) 15f else 12f)
            setTextColor(0xDDDDDDDD.toInt())
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(0, dp(12), 0, dp(12))
            text = "点「刷新」生成诊断报告…"
        }
        val diagGenBtn = Button(this).apply {
            text = "刷新"
            if (wide) textSize = 18f
            setOnClickListener { refreshDiagnostics() }
        }
        val diagExportBtn = Button(this).apply {
            text = "导出到U盘/文件"
            if (wide) textSize = 18f
            setOnClickListener {
                Toast.makeText(this@MainActivity, "正在导出…", Toast.LENGTH_SHORT).show()
                lifecycleScope.launch {
                    val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        io.github.gcbond.openhc.diagnostics.DiagnosticsExport.export(this@MainActivity)
                    }
                    val msg = when (result) {
                        is io.github.gcbond.openhc.diagnostics.DiagnosticsExport.Result.Saved -> "已导出: ${result.location}"
                        is io.github.gcbond.openhc.diagnostics.DiagnosticsExport.Result.Failed -> "导出失败: ${result.reason}"
                    }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
        val diagUsbBtn = Button(this).apply {
            text = "USB"
            if (wide) textSize = 18f
            setOnClickListener { showUsbReport() }
        }
        // E01：车机有网（TBox），网络调试（ADB over WiFi、root 命令台）不用每次靠 U 盘导出。2026-12-01 起只在 E01 上显示。
        val diagNetBtn = Button(this).apply {
            text = "网络调试"
            if (wide) textSize = 18f
            visibility = if (e01Features()) View.VISIBLE else View.GONE
            setOnClickListener { showRemoteDebug() }
        }
        io.github.gcbond.openhc.diagnostics.RemoteDebug.attach(this)
        // 诊断报告和实时日志直接发出去：电脑上跑的 tools/diagrecv/recv.py（RemoteUpload），或车主自己的服务器（ServerUpload）。
        // 2026-12-01 车主在模拟器上找不到按钮：以前只在 E01 上显示，现在任何机器都显示。
        val diagUploadBtn = Button(this).apply {
            text = "导出到电脑/服务器"
            if (wide) textSize = 18f
            setOnClickListener { showRemoteUpload() }
        }
        // E01：把补丁版车机蓝牙组件永久装进 /system（GeekPlay 的路，见 E01BtPermanent）。只在 E01 上显示。
        val diagBtFwBtn = Button(this).apply {
            text = "车机蓝牙组件"
            if (wide) textSize = 18f
            visibility = if (e01Features()) View.VISIBLE else View.GONE
            setOnClickListener { showBtFirmware() }
        }
        val diagBackBtn = Button(this).apply {
            text = getString(R.string.action_back)
            if (wide) textSize = 18f
            setOnClickListener { showScreen(Screen.HOME) }
        }
        diagBar.addView(diagTitleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        for (b in listOf(diagGenBtn, diagExportBtn, diagUsbBtn, diagNetBtn, diagBtFwBtn, diagUploadBtn, diagBackBtn)) {
            b.setPadding(dp(16), 0, dp(16), 0)
            diagBar.addView(
                b,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(8)
                },
            )
        }
        diagRoot.addView(diagBar)
        // 「仪表」一排：实车验证车机认不认本应用发的指令（普通应用发的三指广播 Extraservice 会不会拒、RpcService 写不写得进去）。
        // 不经状态机，按一条发一条，结果记在诊断日志里（导出文件里看）。
        val diagFlyBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(4))
        }
        val diagFlyLabel = TextView(this).apply {
            text = "仪表指令（每次按一条，隔 1 秒）:"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (wide) 15f else 12f)
            setTextColor(0xCCFFFFFF.toInt())
        }
        diagFlyBar.addView(diagFlyLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        for ((label, command) in listOf(
            "导航开" to io.github.gcbond.openhc.core.instrument.FlyCommand.NAV_ON,
            "导航模式开" to io.github.gcbond.openhc.core.instrument.FlyCommand.NAV_MODE_ON,
            "在前" to io.github.gcbond.openhc.core.instrument.FlyCommand.NAV_FRONT,
            "飞到仪表" to io.github.gcbond.openhc.core.instrument.FlyCommand.FLY_LEFT,
            "飞回中控" to io.github.gcbond.openhc.core.instrument.FlyCommand.FLY_RIGHT,
            "导航模式关" to io.github.gcbond.openhc.core.instrument.FlyCommand.NAV_MODE_OFF,
            "导航关" to io.github.gcbond.openhc.core.instrument.FlyCommand.NAV_OFF,
        )) {
            val b = Button(this).apply {
                text = label
                textSize = if (wide) 14f else 11f
                setPadding(dp(10), 0, dp(10), 0)
                setOnClickListener { fly.debug(command) }
            }
            diagFlyBar.addView(b, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(4) })
        }
        diagRoot.addView(diagFlyBar)
        // 「一键飞屏」（不需要投屏）：先挂测试色块，再按 DiPlay 的顺序把整套指令发一遍，仪表出绿块 = 翻页成功。
        val diagFlyFull = Button(this).apply {
            text = "一键飞屏测试（不用投屏，约 3 秒后仪表应出现绿色块）"
            textSize = if (wide) 14f else 11f
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { fly.fullTest() }
        }
        diagRoot.addView(diagFlyFull, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })
        // 「请求曲目信息」：向手机要音频元数据授权（车辆数据 514）。投屏一开始会自动要一次，这里手动再要；手机同意后 515 一条一条来，
        // 诊断日志里看「MetadataAuthReply」和「AudioMetadata(歌名 / 歌手 …)」。
        val diagMedia = Button(this).apply {
            text = "请求曲目信息（投屏中按；手机可能弹授权，看日志 AudioMetadata）"
            textSize = if (wide) 14f else 11f
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener {
                if (projectionWireless) wireless.requestAudioMetadata() else controller.requestAudioMetadata()
            }
        }
        diagRoot.addView(diagMedia, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })
        // 「蓝牙拨号测试」一排（只在 E01 上显示）：让车机侧蓝牙组件按三种拨法各拨一次手机，看手机接不接（无线卡住的根因在这）。
        if (e01Features()) {
            val diagBtBar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(2), 0, dp(4))
            }
            diagBtBar.addView(TextView(this).apply {
                text = "蓝牙拨号测试（手机连着车机蓝牙时按，每次 8 秒）:"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (wide) 15f else 12f)
                setTextColor(0xCCFFFFFF.toInt())
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            for ((label, selector) in listOf(
                "拨 FE35" to io.github.gcbond.openhc.platform.bluetooth.E01BtDialer.SELECTOR_CONTROL,
                "拨 0x1101" to io.github.gcbond.openhc.platform.bluetooth.E01BtDialer.SELECTOR_SERIAL_PORT,
                "拨 FE36" to io.github.gcbond.openhc.platform.bluetooth.E01BtDialer.SELECTOR_AUTH,
            )) {
                val b = Button(this).apply {
                    text = label
                    textSize = if (wide) 14f else 11f
                    setPadding(dp(10), 0, dp(10), 0)
                    setOnClickListener { runDialProbe(selector) }
                }
                diagBtBar.addView(b, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(4) })
            }
            // 「监听 FE35」：不拨，等手机拨进车机（补丁版守护进程的 selector 4，同时开 HiCar 的 BLE 广播）。手机端要先发现车机才会拨入。
            for ((label, selector) in listOf(
                "监听 FE35" to io.github.gcbond.openhc.platform.bluetooth.E01BtDialer.SELECTOR_LISTEN,
                "监听(不发广播)" to io.github.gcbond.openhc.platform.bluetooth.E01BtDialer.SELECTOR_LISTEN_PLAIN,
            )) {
                diagBtBar.addView(Button(this).apply {
                    text = label
                    textSize = if (wide) 14f else 11f
                    setPadding(dp(10), 0, dp(10), 0)
                    setOnClickListener { runListenProbe(selector) }
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(4) })
            }
            diagRoot.addView(diagBtBar)
        }
        val diagScroll = ScrollView(this)
        diagScroll.addView(diagTextView)
        diagRoot.addView(diagScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        flipper.addView(diagRoot, 3)

        // 四个页面都建好了：给所有按钮加按压反馈和最小点击尺寸（见 Touch）。
        Touch.decorate(flipper)
    }

    /** 投屏页左上角「仪表」按钮多大：够手指点（最小 48dp 高、110dp 宽），叠在画面上，几秒不动就淡下去。 */
    private fun showFlyButtonBriefly() {
        if (!::flyButton.isInitialized) return
        window.decorView.removeCallbacks(flyButtonFade)
        flyButton.animate().cancel()
        flyButton.alpha = 1f
        window.decorView.postDelayed(flyButtonFade, FLY_BUTTON_FADE_MILLIS)
    }

    private val flyButtonFade = Runnable {
        if (::flyButton.isInitialized) flyButton.animate().alpha(FLY_BUTTON_FADED_ALPHA).setDuration(600L).start()
    }

    /** 宽屏车机（E01 是 1920×720、160dpi）：横向空间大、高度只有 720dp，适合左右排版。 */
    private fun isWideScreen(): Boolean = resources.configuration.screenWidthDp >= 900

    private fun uiScaleLabel(): String {
        val percent = settings.uiScalePercent
        val name = if (percent == DisplayPlan.DEFAULT_UI_SCALE) getString(R.string.settings_ui_scale_default) else "$percent%"
        return "${getString(R.string.settings_ui_scale)}: $name"
    }

    private fun fpsLabel(): String {
        val fps = settings.fps
        val refresh = window?.windowManager?.defaultDisplay?.refreshRate?.toInt()?.takeIf { it > 0 }
        val name = if (fps == 0) getString(R.string.settings_fps_auto, refresh ?: 60) else getString(R.string.settings_fps_fixed, fps)
        return "${getString(R.string.settings_fps)}: $name"
    }

    /**
     * 宽屏首页，排法照 DiPlay-Geely-E01：顶栏放标题和「设置」「诊断」，下面左栏「有线连接」、右栏「无线连接」，
     * 一屏放完、不用滚动（竖着排在这一屏上比屏幕还高，「诊断」会被挤到下面看不见）。
     */
    private fun buildWideHome(
        titleText: TextView,
        taglineText: TextView,
        wiredTitle: TextView,
        wirelessTitle: TextView,
        identity: IdentityLoader.Result,
        wiredViews: List<View>,
        wirelessViews: List<View>,
        settingsButton: Button,
        diagButton: Button,
    ) {
        val pad = dp(28)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(daemonBannerText)
        val header = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        header.addView(titleText)
        header.addView(taglineText)
        if (identity is IdentityLoader.Result.Missing || identity is IdentityLoader.Result.Invalid) {
            header.addView(
                TextView(this).apply {
                    text = if (identity is IdentityLoader.Result.Missing) getString(R.string.notice_identity_missing)
                    else getString(R.string.notice_identity_invalid, (identity as IdentityLoader.Result.Invalid).reason)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTextColor(0xFFFF6B66.toInt())
                },
            )
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, dp(8), pad, dp(4))
        }
        topBar.addView(header, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        for (b in listOf(settingsButton, diagButton)) {
            b.minWidth = dp(150)
            b.setPadding(dp(20), 0, dp(20), 0)
        }
        topBar.addView(exitButtonRow())
        topBar.addView(
            settingsButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(56)).apply { leftMargin = dp(12); rightMargin = dp(12) },
        )
        topBar.addView(diagButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(56)))
        root.addView(topBar)

        val columns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(pad, dp(8), pad, dp(16))
        }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(wiredTitle)
        for (v in wiredViews) left.addView(v)
        left.addView(buttonRow(wiredStartBtn, wiredStopBtn))
        right.addView(wirelessTitle)
        for (v in wirelessViews) right.addView(v)
        right.addView(buttonRow(wirelessStartBtn, wirelessStopBtn))
        // 状态历史占满右栏剩下的高度，行数多了在自己里面滚动。
        right.addView(
            statusHistoryText,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) },
        )
        columns.addView(
            left,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply { rightMargin = dp(32) },
        )
        columns.addView(right, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        root.addView(columns, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        flipper.addView(root, 0)
    }

    /** 「重启」「退出」并排一行（测试用：出了问题不用重启车机）。 */
    private fun exitButtonRow(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val height = if (isWideScreen()) dp(56) else LinearLayout.LayoutParams.WRAP_CONTENT
        val restart = Button(this@MainActivity).apply {
            text = "重启"
            if (isWideScreen()) { textSize = 18f; minWidth = dp(110); setPadding(dp(16), 0, dp(16), 0) }
            setOnClickListener { confirmExit(restart = true) }
        }
        val exit = Button(this@MainActivity).apply {
            text = "退出"
            if (isWideScreen()) { textSize = 18f; minWidth = dp(110); setPadding(dp(16), 0, dp(16), 0) }
            setOnClickListener { confirmExit(restart = false) }
        }
        addView(restart, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, height))
        addView(exit, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, height).apply { leftMargin = dp(8) })
    }

    private fun confirmExit(restart: Boolean) {
        android.app.AlertDialog.Builder(this)
            .setTitle(if (restart) "重启应用？" else "退出应用？")
            .setMessage(
                if (restart) "马上关掉再打开（约 2 秒）。车机蓝牙不受影响。"
                else "关掉以后车机蓝牙会在 10 秒内换回原车的，这期间蓝牙电话、音乐会断一下。",
            )
            .setPositiveButton(if (restart) "重启" else "退出") { _, _ ->
                if (restart) AppExit.restart(application as OpenHcApp) else AppExit.exit(application as OpenHcApp)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * E01：顶上横幅说车机蓝牙组件换到哪一步了；换好之前「开始」不让点。
     * 状态文件 5 秒才变一次，这里每 0.5 秒看一眼（只读文件、不发 root 命令）。
     */
    /**
     * 打开车机厂商自己的设置（这台车上只有它能开关蓝牙）。按包名找：带「setting」字样、不是安卓自带的那个；
     * 有桌面图标就打开它的首页。找不到就打开安卓的蓝牙设置页凑数。
     */
    private fun openCarSettings() {
        val candidates = try {
            packageManager.getInstalledPackages(0)
        } catch (e: RuntimeException) {
            null
        } ?: return
        val vendor = candidates.map { it.packageName }.filter { it.contains("setting", ignoreCase = true) && it != "com.android.settings" }
        for (name in vendor) {
            val launch = packageManager.getLaunchIntentForPackage(name) ?: continue
            if (try {
                    startActivity(launch)
                    true
                } catch (e: RuntimeException) {
                    false
                }
            ) {
                Log.i(TAG, "打开了车机设置 $name")
                return
            }
        }
        try {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        } catch (e: RuntimeException) {
            Log.w(TAG, "打不开设置：${e.javaClass.simpleName}：${e.message}")
        }
    }

    private fun refreshDaemonBanner() {
        // 顺带刷「仪表」按钮上的字（飞着的时候写「收回」）；这个轮询本来每 500 毫秒一次。
        updateFlyButton()
        val known = E01BtBridge.knownE01()
        val status = if (known == true) E01BtBridge.status(this) else null
        val running = known != false && (known == null || status == null || status.startsWith("RUNNING"))
        val now = android.os.SystemClock.elapsedRealtime()
        if (running) {
            if (daemonRunningSince == 0L) daemonRunningSince = now
        } else {
            // 刚换好：横幅再停 8 秒报一声「就绪」，然后收起。
            if (daemonRunningSince != 0L && status != null && status.startsWith("READY")) daemonReadyAt = now
            daemonRunningSince = 0L
        }
        val waited = if (running) (now - daemonRunningSince) / 1000 else 0L
        val justReady = daemonReadyAt != 0L && now - daemonReadyAt < 8_000 && status != null && status.startsWith("READY")
        // 换了 90 秒还在 RUNNING 就不再拦着：有线本来不靠它，车友还能用；横幅照旧提醒。
        val block = running && waited < 90
        val text = when {
            known == false -> null
            known == null -> "正在检查车机…"
            running && E01BluetoothPower.on() == false ->
                "在等车机蓝牙：无线连接要车机蓝牙开着才能就绪（已经 ${waited} 秒）。\n" +
                    "请在车机的设置里打开蓝牙，开了会自动继续。"
            running -> "正在替换车机蓝牙组件（车机原装蓝牙组件 → 替换版），已经 ${waited} 秒，通常 10～40 秒。\n" +
                "这期间车机蓝牙会断几秒再连回，请先别点「开始」。"
            justReady -> "车机蓝牙已就绪，可以连了。"
            status != null && status.startsWith("READY") -> null
            status != null && status.startsWith("RESTORED") -> "车机蓝牙组件还没准备好，无线连接用不了（点「重启」可以再试一次）。"
            status != null -> "车机蓝牙组件准备失败：$status\n无线连接用不了；有线不受影响。点「重启」可以再试。"
            else -> null
        }
        // 下面只在上一次的样子变了的时候才碰控件：这个轮询每 500 毫秒一次，每次都 setText / setBackground 会让
        // MT6735 白白重排重画（2026-11-30 盘界面时发现的）。
        val btOff = running && E01BluetoothPower.on() == false
        val ok = status != null && status.startsWith("READY")
        val textColor = if (running) 0xFFFFD54F.toInt() else if (ok) 0xCCFFFFFF.toInt() else 0xFFFF8A80.toInt()
        val bgColor = if (running) 0x33FFD54F.toInt() else if (ok) 0x22FFFFFF.toInt() else 0x33FF5252.toInt()
        if (text == null) {
            if (bannerShown != false) {
                daemonBannerText.visibility = View.GONE
                bannerShown = false
            }
        } else {
            if (bannerShown != true) {
                daemonBannerText.visibility = View.VISIBLE
                bannerShown = true
            }
            if (bannerText != text) {
                daemonBannerText.text = text
                bannerText = text
            }
            // 车机蓝牙关着时点横幅打开车机自己的设置（安卓自带的设置在这台车上打不开蓝牙）。
            if (bannerClickBtOff != btOff) {
                daemonBannerText.setOnClickListener(null)
                if (btOff) daemonBannerText.setOnClickListener { openCarSettings() }
                bannerClickBtOff = btOff
            }
            if (bannerTextColor != textColor) {
                daemonBannerText.setTextColor(textColor)
                bannerTextColor = textColor
            }
            if (bannerBgColor != bgColor) {
                daemonBannerText.setBackgroundColor(bgColor)
                bannerBgColor = bgColor
            }
        }
        if (block != daemonBlocked) {
            daemonBlocked = block
            for (b in listOf(wiredStartBtn, wirelessStartBtn)) {
                b.isEnabled = !block
                b.alpha = if (block) 0.5f else 1f
            }
            if (block) Log.i(TAG, "蓝牙组件还在换，「开始」先不让点（已经 ${waited} 秒）")
        }
    }

    /** 「开始」「停止」并排一行：哪个藏着，另一个就占满整行。 */
    private fun buttonRow(start: Button, stop: Button): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(start, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(
            stop,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(12) },
        )
    }

    /** 刷新诊断报告：在后台生成（要跑一二十条 root 命令、问车机蓝牙服务，在主线程上做会卡住界面）。 */
    private fun refreshDiagnostics() {
        diagTextView.text = "正在生成诊断报告…"
        lifecycleScope.launch {
            val report = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                buildDiagnosticReport()
            }
            diagTextView.text = report
        }
    }

    private lateinit var diagTitleView: TextView
    private lateinit var diagTextView: TextView

    private fun showDiagnostics() {
        showScreen(Screen.DIAGNOSTICS)
        refreshDiagnostics()
    }

    /**
     * USB 那一节单独看：2026-11-29 实车有线已经通了，这一节（十来条 root 命令、几十行）不用每次刷新都占在诊断页上，
     * 改成按「USB」才查、在一个单独的窗口里显示。导出的诊断文件里照带。
     */
    private fun showUsbReport() {
        if (usbDialog?.isShowing == true) return
        val text = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            text = "正在查 USB…"
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val scroll = ScrollView(this).apply { addView(text) }
        usbDialog = android.app.AlertDialog.Builder(this)
            .setTitle("USB")
            .setView(scroll)
            .apply {
                // E01：车机的「USB过电保护」连弹三次后把口屏蔽数据，原车只有重启才能恢复；这里直接给 MCU 发「放开」。
                if (e01Features()) setNeutralButton("恢复 USB 口") { _, _ -> restoreUsbPorts(text) }
                // 插 U 盘、插手机就弹「要用 XX 打开吗」：把会抢 USB 设备的应用的入口停掉 / 恢复。
                // 改的是车机的系统设置（root `pm disable`），所以点一下先问一句，别误触。
                if (e01Features()) setNegativeButton("U 盘弹窗") { _, _ -> confirmUsbPrompts(text) }
            }
            .setPositiveButton(getString(R.string.action_back), null)
            .show()
        usbDialog?.window?.decorView?.let { Touch.decorate(it) }
        lifecycleScope.launch {
            val report = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { usbReport() }
            if (usbDialog?.isShowing == true) text.text = report
        }
    }

    /**
     * 把被车机过电保护屏蔽的两个 USB 口（usb1、usb2）恢复：整套由轻到重（[io.github.gcbond.openhc.platform.usb.E01UsbRecovery.recover]）——
     * 断电再上电 → 不行就复位集线器上的那个口 → 再不行让内核重新探测整个集线器（TBox 和车机网络断几秒）；
     * 前后各问一次集线器口的状态，最后按集线器说的给结论。结果接着写在 USB 窗口里。
     *
     * 2026-12-01 实车：车主按了恢复、反复插拔 20 分钟都没认出，内核在 1-1.2 上连内部设备都没回来，所以光断电再上电不够。
     */
    private fun restoreUsbPorts(text: TextView) {
        if (usbRestoring) {
            Toast.makeText(this, "正在恢复 USB 口，稍等…", Toast.LENGTH_SHORT).show()
            return
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("恢复 USB 口")
            .setMessage(
                "只动数据口 usb2（手机插的那个）。会按顺序试：① 断电 1.5 秒再上电；② 还没认出就让集线器清掉过流记录、重新给口供电、复位；" +
                    "③ 再不行让内核重新探测整个集线器（TBox 和车机网络会断几秒再回来，蓝牙不受影响）。哪一步认出了就停。\n\n" +
                    "如果最后说「集线器没看到设备」而手机插着在充电：把手机拔掉、等 3 秒再插，会立刻认出。\n\n继续吗？",
            )
            .setPositiveButton("继续") { _, _ -> runUsbRecovery(text) }
            .setNegativeButton("取消", null)
            .show()
        Touch.decorate(dialog.window!!.decorView)
    }

    private fun runUsbRecovery(text: TextView) {
        usbRestoring = true
        io.github.gcbond.openhc.platform.usb.E01UsbWatch.manualRecoverAt = System.currentTimeMillis()
        text.append("\n\n----- 恢复 USB 口：断电再上电 → 救口（清过流位 / 供电 / 复位）→ 重新探测集线器（认出就停），请稍等… -----\n")
        lifecycleScope.launch {
            val outcome = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                io.github.gcbond.openhc.platform.usb.E01UsbRecovery.recover(this@MainActivity, allowReprobe = true)
            }
            usbRestoring = false
            val clock = android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis())
            val sb = StringBuilder("----- 恢复 USB 口（").append(clock).append("） -----\n").appendLine(outcome.text)
            Log.i("OpenHC-Main", "恢复 USB 口到第 ${outcome.steps} 步：${if (outcome.recovered) "认出 ${outcome.plugged.size} 个" else "没认出"}")
            if (usbDialog?.isShowing == true) text.append(sb)
            else {
                val last = outcome.text.lines().lastOrNull { it.isNotBlank() }?.trim() ?: ""
                android.widget.Toast.makeText(this@MainActivity, if (outcome.recovered) "恢复 USB 口：认出 ${outcome.plugged.size} 个设备" else "恢复 USB 口没认出：$last", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    private var usbRestoring = false

    /**
     * 「U 盘弹窗」点下去先问一句：这一下会用 root 改车机的系统设置（停掉或恢复几个应用的 USB 入口），误触了不好往回找。
     */
    private fun confirmUsbPrompts(text: TextView) {
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("U 盘弹窗")
            .setMessage(
                "会查出车机上会抢 USB 设备的应用，把它们的「插上就问」入口停掉（已经停了的再恢复）。\n" +
                    "这是用 root 改车机的系统设置，应用本身照常能用；随时回到这里再点一次就能改回来。\n\n继续吗？",
            )
            .setPositiveButton("继续") { _, _ -> toggleUsbPrompts(text) }
            .setNegativeButton("取消", null)
            .show()
        Touch.decorate(dialog.window!!.decorView)
    }

    /**
     * 「U 盘弹窗」：列出会抢 USB 设备的应用（插上就弹「要在连接此 USB 设备时打开 XX 吗」），把它们的这个入口停掉；
     * 已经停了的再点一次恢复。只动那一个入口（root：`pm disable 包名/入口类名`），应用本身照常能用。结果写在 USB 窗口里。
     */
    private fun toggleUsbPrompts(text: TextView) {
        lifecycleScope.launch {
            val clock = android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis())
            val sb = StringBuilder("\n\n----- U 盘弹窗（").append(clock).append("） -----\n")
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val entries = UsbAttachPrompts.entries(this@MainActivity)
                if (entries.isEmpty()) return@withContext sb.append("没有别的应用抢 USB 设备的入口。\n").toString()
                for (e in entries) {
                    val (rc, out) = UsbAttachPrompts.setEnabled(e, !e.enabled)
                    sb.appendLine("  ${e.label}：${if (e.enabled) "停掉" else "恢复"} → ${if (rc == 0) "成功" else "没成（rc=$rc ${out.take(60)}）"}")
                }
                sb.append("\n现在：\n")
                for (e in UsbAttachPrompts.entries(this@MainActivity)) {
                    sb.appendLine("  ${e.label}：${if (e.enabled) "开着（会弹）" else "已停（不弹）"}")
                }
                sb.toString()
            }
            if (usbDialog?.isShowing == true) text.append(result)
        }
    }

    private var usbDialog: android.app.AlertDialog? = null

    /**
     * 蓝牙拨号测试（诊断页，E01）：拿连着车机蓝牙的第一台手机，让车机侧蓝牙组件按 [selector] 拨它，8 秒后把结论写进界面和日志。
     * 2026-12-01 实车的三次无线，从导出里看清是「没拨通」；这个按钮把三种拨法并排各试一次，下次导出就有对照。
     */
    private fun runDialProbe(selector: Int) {
        lifecycleScope.launch {
            val target = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                runCatching { io.github.gcbond.openhc.platform.bluetooth.E01BtPhones.snapshot() }.getOrDefault(emptyList())
                    .firstOrNull { it.connected }?.address
            }
            if (target == null) {
                Toast.makeText(this@MainActivity, "没有连着车机蓝牙的手机（电话或音乐连着才算）", android.widget.Toast.LENGTH_LONG).show()
                return@launch
            }
            Toast.makeText(this@MainActivity, "正在拨 ${io.github.gcbond.openhc.platform.bluetooth.E01BtDialProbe.selectorName(selector)}，等 8 秒…", android.widget.Toast.LENGTH_SHORT).show()
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                io.github.gcbond.openhc.platform.bluetooth.E01BtDialProbe.run(selector, target)
            }
            diagTextView.text = "----- 蓝牙拨号测试 ${android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis())} -----\n$result\n\n" + diagTextView.text
        }
    }

    /** 诊断页「监听 FE35」：车机侧蓝牙组件登记监听、不拨号，等手机经 FE35 拨入，30 秒后把结论写进界面和日志。 */
    private fun runListenProbe(selector: Int = io.github.gcbond.openhc.platform.bluetooth.E01BtDialer.SELECTOR_LISTEN) {
        val plain = selector == io.github.gcbond.openhc.platform.bluetooth.E01BtDialer.SELECTOR_LISTEN_PLAIN
        lifecycleScope.launch {
            Toast.makeText(this@MainActivity, "开始监听 FE35（${if (plain) "不发广播" else "发广播"}），等手机拨入（30 秒）", android.widget.Toast.LENGTH_LONG).show()
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                runCatching { io.github.gcbond.openhc.platform.bluetooth.E01BtDialProbe.listen(selector) }
                    .getOrElse { "监听测试出错：${it.javaClass.simpleName}：${it.message}" }
            }
            diagTextView.text = "----- 蓝牙监听测试 ${android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis())} -----\n$result\n\n" + diagTextView.text
        }
    }

    private var netDialog: android.app.AlertDialog? = null

    /** 网络调试（E01）：ADB over WiFi、信任电脑公钥、车机上的 root 命令台和实时系统日志。见 [io.github.gcbond.openhc.diagnostics.RemoteDebug]。 */
    private fun showRemoteDebug() {
        if (netDialog?.isShowing == true) return
        val text = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            text = "正在查…"
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val scroll = ScrollView(this).apply { addView(text) }
        val command = android.widget.EditText(this).apply {
            hint = "root 命令（220 字节以内），如 dmesg | grep -i usb"
            isSingleLine = true
            setTextColor(Color.WHITE)
            setHintTextColor(0x88FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, dp(8), dp(8))
            addView(command, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(280)))
        }
        fun bg(work: () -> String, into: Boolean = true) {
            lifecycleScope.launch {
                val out = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { runCatching { work() }.getOrElse { "出错：${it.javaClass.simpleName}：${it.message}" } }
                if (into && netDialog?.isShowing == true) text.text = out else if (netDialog?.isShowing == true) text.append("\n\n$out")
            }
        }
        netDialog = android.app.AlertDialog.Builder(this)
            .setTitle("网络调试（车机有网时用）")
            .setView(column)
            .apply {
                setPositiveButton("刷新", null)
                setNeutralButton("开 ADB 网络", null)
            }
            .setNegativeButton(getString(R.string.action_back), null)
            .create()
        fun decorate() {
            Touch.decorate(netDialog!!.window!!.decorView)
        }
        netDialog?.apply {
            setOnShowListener { d ->
                (d as android.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener { bg({ io.github.gcbond.openhc.diagnostics.RemoteDebug.describe(io.github.gcbond.openhc.diagnostics.RemoteDebug.snapshot()) + "\n\n" + io.github.gcbond.openhc.diagnostics.RemoteDebug.hotspot() }) }
                (d as android.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener { bg({ io.github.gcbond.openhc.diagnostics.RemoteDebug.enable() }) }
                val bar = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                for ((label, work) in listOf<Pair<String, () -> String>>(
                    "关 ADB 网络" to { io.github.gcbond.openhc.diagnostics.RemoteDebug.disable() },
                    "信任电脑公钥" to { io.github.gcbond.openhc.diagnostics.RemoteDebug.installKeyFromUsb(this@MainActivity) },
                    "系统日志" to { io.github.gcbond.openhc.diagnostics.RemoteDebug.logcatTail() },
                    "内核日志" to { io.github.gcbond.openhc.diagnostics.RemoteDebug.runCommand("dmesg | grep -i -E 'usb|hub|over' | tail -n 60") },
                    "执行命令" to { io.github.gcbond.openhc.diagnostics.RemoteDebug.runCommand(command.text?.toString().orEmpty()) },
                )) {
                    bar.addView(Button(this@MainActivity).apply {
                        this.text = label
                        textSize = 13f
                        setPadding(dp(12), 0, dp(12), 0)
                        setOnClickListener { bg(work, into = false) }
                    }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(4) })
                }
                column.addView(bar, 1)
                decorate()
            }
            setOnDismissListener { netDialog = null }
            show()
        }
        bg({ io.github.gcbond.openhc.diagnostics.RemoteDebug.describe(io.github.gcbond.openhc.diagnostics.RemoteDebug.snapshot()) + "\n\n" + io.github.gcbond.openhc.diagnostics.RemoteDebug.hotspot() })
    }

    private var uploadDialog: android.app.AlertDialog? = null

    /** 现在用的电脑（手填或上次找到的）；上传、实时日志都发到这里。 */
    private var uploadTarget: io.github.gcbond.openhc.diagnostics.RemoteUpload.Target? = null

    /**
     * 「传到电脑」（E01）：电脑上跑 `python tools/diagrecv/recv.py`，车机和电脑同一个网。这里找电脑（UDP 广播）或手填 IP，
     * 然后把诊断报告整个发过去、或者开着实时日志边跑边看。见 [io.github.gcbond.openhc.diagnostics.RemoteUpload]。
     */
    private fun showRemoteUpload() {
        if (uploadDialog?.isShowing == true) return
        if (uploadTarget == null) uploadTarget = io.github.gcbond.openhc.diagnostics.RemoteUpload.saved(this)
        val text = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            text = "正在查…"
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val scroll = ScrollView(this).apply { addView(text) }
        fun field(hintText: String, initial: String, secret: Boolean = false) = android.widget.EditText(this).apply {
            hint = hintText
            isSingleLine = true
            setTextColor(Color.WHITE)
            setHintTextColor(0x88FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            if (secret) inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            if (initial.isNotEmpty()) setText(initial)
        }
        fun label(value: String) = TextView(this).apply {
            this.text = value
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(4), dp(10), dp(4), dp(2))
        }
        val savedServer = io.github.gcbond.openhc.diagnostics.ServerUpload.load(this)
        val serverUrl = field("https://你的服务器:8787/upload（或 http://）", savedServer.url)
        val serverToken = field("口令（服务器没设就留空）", savedServer.token, secret = true)
        val address = field("电脑 IP:端口（找得到就不用填），如 192.168.43.100:8787", uploadTarget?.key ?: "")
        // OSS 直传（OssUpload）：接口地址 / AK / SK / biz 默认来自私有配置，这里能改。
        val savedOss = io.github.gcbond.openhc.diagnostics.OssUpload.load(this)
        val ossApi = field("OSS 接口地址（OpenAPI，到 call/xxxx）", savedOss.api)
        val ossAk = field("AK（appkey）", savedOss.ak)
        val ossSk = field("SK（appsecret，只存车机）", savedOss.sk, secret = true)
        val ossBiz = field("biz（业务类型，维护人员给的那个值）", savedOss.biz)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, dp(8), dp(8))
            addView(label("服务器（车主自己的，公网也行；协议见 ServerUpload.kt，recv.py --token --cert 就能当它）"), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(serverUrl, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(serverToken, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(label("OSS 直传（接口取凭证 → 阿里云 OSS；不用自己搭服务器）"), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            for (f in listOf(ossApi, ossAk, ossSk, ossBiz)) addView(f, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(label("电脑（同一个网：电脑连车机热点，或都在车机 TBox 网 / 手机热点）"), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(address, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(220)))
        }
        fun serverFromInput(save: Boolean): io.github.gcbond.openhc.diagnostics.ServerUpload.Endpoint? {
            val e = io.github.gcbond.openhc.diagnostics.ServerUpload.load(this@MainActivity).let { saved ->
                io.github.gcbond.openhc.diagnostics.ServerUpload.Endpoint(serverUrl.text.toString().trim(), serverToken.text.toString().trim(), saved.pin)
            }
            if (!e.valid) return null
            if (save) io.github.gcbond.openhc.diagnostics.ServerUpload.save(this@MainActivity, e)
            return e
        }
        fun ossFromInput(save: Boolean): io.github.gcbond.openhc.diagnostics.OssUpload.Config? {
            val c = io.github.gcbond.openhc.diagnostics.OssUpload.Config(
                ossApi.text.toString().trim(), ossAk.text.toString().trim(), ossSk.text.toString().trim(), ossBiz.text.toString().trim(),
            )
            if (!c.valid || c.ak.isEmpty() || c.sk.isEmpty()) return null
            if (save) io.github.gcbond.openhc.diagnostics.OssUpload.save(this@MainActivity, c)
            return c
        }
        fun status() {
            val target = uploadTarget
            val session = io.github.gcbond.openhc.diagnostics.RemoteUpload.live
            val server = io.github.gcbond.openhc.diagnostics.ServerUpload.load(this)
            val oss = io.github.gcbond.openhc.diagnostics.OssUpload.load(this)
            text.text = buildString {
                appendLine("服务器：${if (server.valid) server.url + (if (server.pin.isNotEmpty()) "（已信任证书）" else "") else "没设（上面填地址，点「保存服务器」）"}")
                appendLine("OSS：${if (oss.valid && oss.ak.isNotEmpty()) oss.display else "没配（上面填接口地址和 AK / SK）"}")
                appendLine("电脑：${target?.display ?: "还没找到（点「找电脑」，或在下面填电脑 IP 后点「用这个地址」）"}")
                appendLine("实时日志：${if (session?.running == true) "开着 → ${session.label}（已发 ${session.sent} 行${session.lastError?.let { "，最近一次出错：$it" } ?: ""}）" else "没开"}")
                appendLine("车机的地址：$lastAddresses")
            }
        }
        fun bg(work: () -> String, into: Boolean = true) {
            lifecycleScope.launch {
                val out = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { runCatching { work() }.getOrElse { "出错：${it.javaClass.simpleName}：${it.message}" } }
                if (uploadDialog?.isShowing != true) return@launch
                if (into) {
                    status()
                    if (out.isNotEmpty()) text.append("\n\n$out")
                } else {
                    text.append("\n\n$out")
                }
                // 结果追加在这个框的最底下；框只露几行，不滚到底就像「没反应」（2026-12-03 模拟器实测）。
                // 里面滚到底，再把整个表单滚到这个框，最后弹一下结果（刚打开弹窗那次不算，别把表单一上来就滚到底）。
                if (!into) {
                    text.post {
                        (text.parent as? android.widget.ScrollView)?.fullScroll(android.view.View.FOCUS_DOWN)
                        (text.parent?.parent as? android.widget.ScrollView)?.fullScroll(android.view.View.FOCUS_DOWN)
                    }
                    if (out.length in 1..600) android.widget.Toast.makeText(this@MainActivity, out.take(300), android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
        uploadDialog = android.app.AlertDialog.Builder(this)
            .setTitle("导出：电脑 / 服务器")
            // 整个表单套进滚动区：模拟器 / 车机的屏幕矮，内容比窗口高时底下会被裁掉（2026-12-03 实测状态框下半截被按钮行挡住）。
            .setView(android.widget.ScrollView(this@MainActivity).apply { addView(column) })
            .apply {
                setPositiveButton("上传诊断报告", null)
                setNeutralButton("找电脑", null)
            }
            .setNegativeButton(getString(R.string.action_back), null)
            .create()
        uploadDialog?.apply {
            setOnShowListener { d ->
                (d as android.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                    // 配了哪个就发哪个：服务器（上面两个框）和电脑（找出来的 / 填的）都发。
                    val server = serverFromInput(save = true)
                    val target = uploadTarget ?: parseUploadTarget(address.text?.toString().orEmpty())
                    val oss = ossFromInput(save = true)
                    if (server == null && target == null && oss == null) {
                        bg({ "先填服务器地址，或找电脑 / 填电脑 IP，或填 OSS 的接口和 AK / SK" })
                        return@setOnClickListener
                    }
                    bg({
                        val out = StringBuilder()
                        oss?.let { o ->
                            val r = runCatching { io.github.gcbond.openhc.diagnostics.OssUpload.uploadReport(this@MainActivity, o) }
                            out.appendLine(if (r.isSuccess) "OSS：" + r.getOrThrow() else "OSS 没传上去：${r.exceptionOrNull()?.message}")
                        }
                        server?.let { s ->
                            val r = runCatching { io.github.gcbond.openhc.diagnostics.ServerUpload.uploadReport(this@MainActivity, s) }
                            out.appendLine(if (r.isSuccess) "服务器：" + r.getOrThrow() else "服务器没发出去：${r.exceptionOrNull()?.message}")
                        }
                        target?.let { t ->
                            val r = runCatching { io.github.gcbond.openhc.diagnostics.RemoteUpload.uploadReport(this@MainActivity, t) }
                            out.appendLine(if (r.isSuccess) "电脑 ${t.display}：" + r.getOrThrow() else "电脑没发出去：${r.exceptionOrNull()?.message}")
                        }
                        out.toString().trim()
                    })
                }
                (d as android.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
                    bg({
                        val found = io.github.gcbond.openhc.diagnostics.RemoteUpload.discover()
                        if (found.isEmpty()) "没找到电脑。确认电脑上 recv.py 在跑、车机和电脑在同一个网、电脑防火墙放行了 UDP 8788 / TCP 8787；或直接在上面填电脑 IP。"
                        else {
                            uploadTarget = found.first()
                            io.github.gcbond.openhc.diagnostics.RemoteUpload.save(this@MainActivity, found.first())
                            "找到 ${found.size} 台：${found.joinToString("；") { it.display }}\n用了 ${found.first().display}；它说：${io.github.gcbond.openhc.diagnostics.RemoteUpload.ping(found.first())}"
                        }
                    })
                }
                val bar = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                for ((label, work) in listOf<Pair<String, () -> String>>(
                    "用这个地址" to {
                        val t = parseUploadTarget(address.text?.toString().orEmpty())
                        if (t == null) "地址不对（要像 192.168.43.100:8787 或只填 IP）" else {
                            uploadTarget = t
                            io.github.gcbond.openhc.diagnostics.RemoteUpload.save(this@MainActivity, t)
                            "用 ${t.display}；它说：${io.github.gcbond.openhc.diagnostics.RemoteUpload.ping(t)}"
                        }
                    },
                    "保存服务器" to {
                        val e = serverFromInput(save = true)
                        if (e == null) "地址要以 http:// 或 https:// 开头" else "已保存 ${e.url}；它说：${io.github.gcbond.openhc.diagnostics.ServerUpload.ping(e)}"
                    },
                    "测试 OSS 接口" to {
                        val o = ossFromInput(save = true)
                        when {
                            o == null -> "接口地址要以 http:// 或 https:// 开头，AK / SK 要填"
                            else -> runCatching { io.github.gcbond.openhc.diagnostics.OssUpload.ticket(o) }
                                .fold({ "接口通了：OSS host ${it.host}${if (it.domain.isNotBlank()) "，自定义域名 ${it.domain}" else ""}；点「传到 OSS」上传" }, { "接口没通：${it.message}" })
                        }
                    },
                    "传到 OSS" to {
                        val o = ossFromInput(save = true)
                        when {
                            o == null -> "接口地址要以 http:// 或 https:// 开头，AK / SK 要填"
                            else -> runCatching { io.github.gcbond.openhc.diagnostics.OssUpload.uploadReport(this@MainActivity, o) }
                                .fold({ "已传到：${it}" }, { "OSS 没传上去：${it.message}" })
                        }
                    },
                    "信任服务器证书" to {
                        // 只连这一次、不验证、只读证书：把指纹记下来，以后只放行这一台（安卓 5.1 不认 Let's Encrypt 的根）。
                        val e = serverFromInput(save = false)
                        when {
                            e == null -> "先填服务器地址"
                            !e.secure -> "http 不需要证书"
                            else -> {
                                val seen = io.github.gcbond.openhc.diagnostics.ServerUpload.fetchCertificateFingerprint(e)
                                val pinned = e.copy(pin = io.github.gcbond.openhc.diagnostics.ServerUpload.pinOf(seen))
                                io.github.gcbond.openhc.diagnostics.ServerUpload.save(this@MainActivity, pinned)
                                "已记下服务器证书：$seen\n之后它就按这个指纹放行；换证书要再点一次。它说：${io.github.gcbond.openhc.diagnostics.ServerUpload.ping(pinned)}"
                            }
                        }
                    },
                    "实时日志 开/关" to {
                        val session = io.github.gcbond.openhc.diagnostics.RemoteUpload.live
                        if (session?.running == true) {
                            io.github.gcbond.openhc.diagnostics.RemoteUpload.stopLive()
                            "实时日志已停（共 ${session.sent} 行）"
                        } else {
                            val t = uploadTarget ?: parseUploadTarget(address.text?.toString().orEmpty())
                            val s = serverFromInput(save = true)
                            if (t == null && s == null) "先填服务器地址，或找电脑 / 填电脑 IP" else {
                                // 先把完整报告发一份当上下文，再开始实时；报告发不出去也照常实时。
                                val report = buildString {
                                    t?.let { tt ->
                                        val r = runCatching { io.github.gcbond.openhc.diagnostics.RemoteUpload.uploadReport(this@MainActivity, tt) }
                                        appendLine(if (r.isSuccess) "电脑：" + r.getOrThrow() else "电脑报告没发出去：${r.exceptionOrNull()?.message}")
                                    }
                                    s?.let { ss ->
                                        val r = runCatching { io.github.gcbond.openhc.diagnostics.ServerUpload.uploadReport(this@MainActivity, ss) }
                                        appendLine(if (r.isSuccess) "服务器：" + r.getOrThrow() else "服务器报告没发出去：${r.exceptionOrNull()?.message}")
                                    }
                                }.trim()
                                io.github.gcbond.openhc.diagnostics.RemoteUpload.startLive(t, s) { _ -> }
                                "报告：$report\n实时日志开始（每秒发新行）。再按一次停。"
                            }
                        }
                    },
                )) {
                    bar.addView(Button(this@MainActivity).apply {
                        this.text = label
                        textSize = 13f
                        setPadding(dp(12), 0, dp(12), 0)
                        setOnClickListener { bg(work, into = false) }
                    }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(4) })
                }
                column.addView(bar, 1)
                Touch.decorate(uploadDialog!!.window!!.decorView)
            }
            setOnDismissListener { uploadDialog = null }
            show()
        }
        status()
        bg({
            lastAddresses = io.github.gcbond.openhc.diagnostics.RemoteDebug.addressesBrief()
            "热点：${io.github.gcbond.openhc.diagnostics.RemoteDebug.hotspot()}"
        })
    }

    private var btFwDialog: android.app.AlertDialog? = null

    /**
     * 「车机蓝牙组件」（E01）：把补丁版 gocsdk 永久装进 /system/bin/gocsdk（照 GeekPlay），或恢复原车版。
     * 见 `platform/bluetooth/E01BtPermanent.kt`。装 / 恢复都先弹确认；每一步的 sha256 核对和失败回滚都在脚本里。
     */
    private fun showBtFirmware() {
        if (btFwDialog?.isShowing == true) return
        val text = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            text = "正在查…"
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val scroll = ScrollView(this).apply { addView(text) }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, dp(8), dp(8))
            addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(300)))
        }
        val perm = io.github.gcbond.openhc.platform.bluetooth.E01BtPermanent
        fun refresh() {
            lifecycleScope.launch {
                val out = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    runCatching { perm.describe(this@MainActivity) }.getOrElse { "读不到：${it.javaClass.simpleName}：${it.message}" }
                }
                if (btFwDialog?.isShowing == true) text.text = out
            }
        }
        fun confirm(title: String, body: String, action: () -> String) {
            android.app.AlertDialog.Builder(this@MainActivity)
                .setTitle(title)
                .setMessage(body)
                .setPositiveButton("确定") { _, _ ->
                    text.text = "正在做（20～60 秒，别关应用）…"
                    lifecycleScope.launch {
                        val out = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { runCatching { action() }.getOrElse { "出错：${it.javaClass.simpleName}：${it.message}" } }
                        if (btFwDialog?.isShowing == true) text.text = out
                        // 装了就按永久模式走、恢复了就回到临时替换：让桥重新判断并起来。
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                            runCatching { io.github.gcbond.openhc.platform.bluetooth.E01BtBridge.startIfE01(this@MainActivity) }
                        }
                        refresh()
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
        btFwDialog = android.app.AlertDialog.Builder(this)
            .setTitle("车机蓝牙组件（永久安装 / 恢复）")
            .setView(column)
            .setNegativeButton(getString(R.string.action_back), null)
            .create()
        btFwDialog?.apply {
            setOnShowListener { d ->
                val bar = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                for ((label, work) in listOf<Pair<String, () -> Unit>>(
                    "刷新" to { { refresh() } },
                    "永久安装" to {
                        {
                            confirm(
                                "永久安装补丁版车机蓝牙组件？",
                                "会把本应用带的补丁版 gocsdk 写进 /system/bin/gocsdk（先备份到 gocsdk.original，每一步核对 sha256，失败自动回滚）。" +
                                    "装好以后开机就是补丁版，不用每次临时替换；蓝牙电话、音乐和原车一样，另外多一个给本应用用的拨号口。\n\n" +
                                    "要恢复随时回到这里点「恢复原车」。车机蓝牙会断几秒。继续？",
                            ) { perm.install(this@MainActivity).let { describeResult(it) } }
                        }
                    },
                    "恢复原车" to {
                        {
                            confirm("恢复原车版 gocsdk？", "用 /system/bin/gocsdk.original 覆盖回去，核对 sha256 后重启车机蓝牙服务；之后无线连接回到临时替换的方式。继续？") {
                                perm.restore(this@MainActivity).let { describeResult(it) }
                            }
                        }
                    },
                )) {
                    bar.addView(Button(this@MainActivity).apply {
                        this.text = label
                        textSize = 13f
                        setPadding(dp(12), 0, dp(12), 0)
                        setOnClickListener { work() }
                    }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(4) })
                }
                column.addView(bar, 1)
                Touch.decorate(btFwDialog!!.window!!.decorView)
            }
            setOnDismissListener { btFwDialog = null }
            show()
        }
        refresh()
    }

    private fun describeResult(r: io.github.gcbond.openhc.platform.bluetooth.E01BtPermanent.Result): String =
        buildString {
            appendLine("${r.action}：${if (r.ok) "成功" else "失败"}（rc=${r.rc}）  阶段：${r.stage} ${r.detail}")
            appendLine("脚本输出：${r.output.take(600)}")
        }

    /** 车机网卡的 IPv4 地址（「传到电脑」窗口显示用；后台线程更新，界面线程只读）。 */
    @Volatile
    private var lastAddresses: String = "查不到"

    private fun parseUploadTarget(value: String): io.github.gcbond.openhc.diagnostics.RemoteUpload.Target? =
        io.github.gcbond.openhc.diagnostics.RemoteUpload.parse(value)

    private fun buildDiagnosticReport(includeUsb: Boolean = false): String {
        val sb = StringBuilder()
        val s = controller.state.value
        val w = wireless.state.value
        sb.appendLine("═══ 系统信息 ═══")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("型号: ${Build.MANUFACTURER} / ${Build.MODEL}")
        sb.appendLine("固件: ${Build.DISPLAY}")
        sb.appendLine("内核: ${System.getProperty("os.version")}")
        // 车机日 / 夜（位置灯）：查一次当前值 + 订阅状态。这台车上系统 uiMode 不跟大灯，只有这条 RPC。
        run {
            val name = when (val s = DayNightSignal.query() ?: dayNightLast) {
                DayNightSignal.State.DAY -> "白天（位置灯灭）"
                DayNightSignal.State.NIGHT -> "夜间（位置灯亮）"
                DayNightSignal.State.UNKNOWN -> "不知道（位置灯状态不是 0 / 1）"
                null -> "查不到"
            }
            sb.appendLine(
                "车机日夜: $name；RpcManager ${if (DayNightSignal.available()) "在" else "没有"}，推送${if (dayNightUnregister != null) "已订阅" else "没订阅"}（本车是否通，见日志「日夜：」行）",
            )
        }
        sb.appendLine()
        sb.appendLine("═══ 应用信息 ═══")
        sb.appendLine("E01Link：吉利 ICON 2020（Geely ICON）E01 车机 HiCar 接收端。亿咖通 ECARX、GKUI 19、FS11、MT6735、Android 5.1 / API 22。基于开源项目 OpenHC 改造")
        sb.appendLine("版本: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        sb.appendLine("构建: ${BuildConfig.BUILD_ID}")
        sb.appendLine("连接参数: ${if (IdentityLoader.load(this) is IdentityLoader.Result.Loaded) "已带" else "缺"}")
        sb.appendLine()
        sb.appendLine("═══ Root (ExtraUtilsService) ═══")
        sb.appendLine("（见下方日志：root 命令执行结果）")
        sb.appendLine()
        sb.appendLine("═══ 蓝牙地址 ═══")
        // 启动时那一次探测常常读不到（车机蓝牙服务还没连上）；E01 上真正用的是原车蓝牙应用报的地址，两行都写出来。
        sb.appendLine("启动时探测: ${cachedBtAddress ?: "当时没读到"}")
        sb.appendLine("手填地址: ${settings.manualBluetoothAddress ?: "无"}")
        val own = io.github.gcbond.openhc.platform.bluetooth.E01BtPhones.localAddress
        sb.appendLine("原车蓝牙应用报的车机地址（E01 上连接时用的就是它）: ${own ?: "还没问到"}")
        sb.appendLine("车机蓝牙地址的来源: ${if (own != null) "原车蓝牙应用 com.nforetek.bt 自动读到，不是写死的" else "还没读到；手填的才用「${settings.manualBluetoothAddress ?: "无"}」"}")
        sb.appendLine()
        sb.appendLine("═══ E01 车机蓝牙组件═══")
        sb.appendLine(io.github.gcbond.openhc.platform.bluetooth.E01BtBridge.report(this))
        sb.appendLine("═══ E01 连着车机蓝牙的手机 ═══")
        sb.appendLine(io.github.gcbond.openhc.platform.bluetooth.E01BtPhones.report(this))
        sb.appendLine()
        if (includeUsb) {
            sb.appendLine("═══ USB（按「USB」按钮才查，这里照带）═══")
            sb.appendLine(usbReport())
        }
        sb.appendLine("═══ 有线连接状态 ═══")
        sb.appendLine("阶段: ${s.phase}")
        sb.appendLine("步骤: ${s.step}")
        sb.appendLine("连接码: ${s.pinCode ?: "无"}")
        sb.appendLine("视频: ${if (s.video != null) "${s.video.width}x${s.video.height}@${s.video.fps}fps" else "无"}")
        sb.appendLine("第一帧: ${s.firstFrame}")
        sb.appendLine("通知: ${s.notice}")
        sb.appendLine("尝试次数: ${s.attempt}")
        sb.appendLine("自动救口: 本次进程已用 ${io.github.gcbond.openhc.platform.usb.E01UsbRecovery.autoKicks}/${io.github.gcbond.openhc.platform.usb.E01UsbRecovery.MAX_AUTO_KICKS} 次；最近一次：${io.github.gcbond.openhc.platform.usb.E01UsbRecovery.lastAutoText ?: "无"}")
        sb.appendLine("数据口供电开关: ${io.github.gcbond.openhc.platform.usb.E01UsbWatch.powerState ?: "读不到"}")
        // 这个进程里每一路声音收了多少、放出来没有（12-02 车主测了通话和导航，导出里翻不到音频日志）
        val sound = io.github.gcbond.openhc.audio.AudioSummary.report()
        if (sound.isNotEmpty()) {
            sb.appendLine("声音汇总（本次进程）:")
            sound.forEach { sb.appendLine("  $it") }
        }
        sb.appendLine()
        sb.appendLine("═══ 无线连接状态 ═══")
        sb.appendLine("阶段: ${w.phase}")
        sb.appendLine("步骤: ${w.step}")
        sb.appendLine("二维码: ${if (w.qrCode != null) "已显示" else "无"}")
        sb.appendLine("通知: ${w.notice}")
        sb.appendLine()
        sb.appendLine("═══ 仪表飞屏 ═══")
        sb.appendLine(fly.describe())
        sb.appendLine()
        sb.appendLine("═══ 最近日志（过滤后最多500行）═══")
        sb.appendLine(readRecentLogs(500))
        return sb.toString()
    }

    /**
     * USB 现状：车机当不当得了 USB 主机、安卓看到哪些设备（有线投屏认不认得是手机）、内核看到哪些设备、
     * 哪些进程和 USB 有关、内核 USB 日志的尾巴。手机显示「充电」说明不了有没有数据，要靠这里对照：
     * 安卓和内核都看到手机 → 问题在识别或权限；只有内核看到 → 被别的进程占着或系统没认；内核都没看到 → 线、口、手机这一侧。
     * 内核那一半要有 root 通道（E01），别的车机上只有安卓这一半。
     */
    private fun usbReport(): String {
        val sb = StringBuilder()
        val host = try {
            packageManager.hasSystemFeature("android.hardware.usb.host")
        } catch (_: RuntimeException) {
            false
        }
        sb.appendLine("USB 主机模式: ${if (host) "支持" else "不支持"}")
        val usb = getSystemService(Context.USB_SERVICE) as? UsbManager
        val devices = try {
            usb?.deviceList?.values?.toList() ?: emptyList()
        } catch (_: RuntimeException) {
            emptyList()
        }
        sb.appendLine("安卓看到的 USB 设备: ${if (devices.isEmpty()) "没有" else "${devices.size} 个"}")
        for (d in devices) {
            val name = try {
                listOfNotNull(d.manufacturerName, d.productName).filter { it.isNotBlank() }.joinToString(" ")
            } catch (_: RuntimeException) {
                ""
            }
            val granted = try {
                usb?.hasPermission(d) == true
            } catch (_: RuntimeException) {
                false
            }
            val dsc = try {
                UsbDescriber.summary(d)
            } catch (_: RuntimeException) {
                "读不出描述"
            }
            val mode = try {
                val disk = (0 until d.interfaceCount).any { i -> d.getInterface(i).interfaceClass == 8 }
                when (UsbDescriber.phoneMode(d)) {
                    PhoneUsbMode.NOT_A_PHONE ->
                        if (disk) "大容量存储设备（U 盘），有线投屏不管它"
                        else "不是华为/荣耀设备（厂商号 %04x），有线投屏不管它".format(java.util.Locale.ROOT, d.vendorId)
                    PhoneUsbMode.NORMAL -> "华为/荣耀手机，普通状态（可以发 carInfo）"
                    PhoneUsbMode.UNSUPPORTED ->
                        "华为/荣耀设备，但产品号 %04x 不认识（这个 USB 模式不支持）".format(java.util.Locale.ROOT, d.productId)
                    PhoneUsbMode.USB_DEBUGGING -> "华为/荣耀手机，开着 USB 调试（要在手机上关掉）"
                    PhoneUsbMode.NCM -> "华为/荣耀手机，已经切成 USB 网卡"
                }
            } catch (_: RuntimeException) {
                "认不出"
            }
            sb.appendLine("  ${d.deviceName}  $dsc  $name")
            sb.appendLine("      $mode；本应用${if (granted) "有" else "没有"}它的权限")
            sb.appendLine("      接口: ${usbInterfaceHint(d)}")
        }
        val androidSeesPhone = devices.any { d -> try { HuaweiPhone.isHuaweiVendor(d.vendorId) } catch (_: RuntimeException) { false } }
        if (!io.github.gcbond.openhc.platform.wifi.E01RootShell.isAvailable()) {
            sb.appendLine("内核那一半: 没有 root 通道，查不了")
            return sb.toString()
        }
        val config = E01RootShell.execute("getprop sys.usb.config").second.ifEmpty { "?" }
        val state = E01RootShell.execute("getprop sys.usb.state").second.ifEmpty { "?" }
        sb.appendLine("系统 USB 配置: config=$config，state=$state")
        // E01 的过流保护分两层：集线器芯片 0424:4715（1-1）每个口各自报过流（内核 uevent `hub1-1:1.0:over-current`），
        // 原车 popview 收到后经 ExtraUtilsService 让 MCU 把这个口的数据断掉，同时弹「USB过电保护」；连过 4 次（弹 3 次）
        // 就一直断着，只有重启才清零。充电芯片的 otg_state 开关只是对照——2026-11-29 实车过流、屏蔽的整个过程它一直是 1。
        // 过流的时刻在日志里看 E01UsbWatch：2026-11-29 20:11:19 实车插集线器的那一刻，内部设备 1-1.2 跟着掉了
        //（原因没确认，可能和车主口共用一路供电，MCU 断口时一起掉），重启后才回来。
        val otgState = E01RootShell.execute("cat /sys/class/switch/otg_state/state")
        val otgName = E01RootShell.execute("cat /sys/class/switch/otg_state/name").second.trim()
        sb.appendLine("OTG 供电开关（过流时它会变）: $otgName = ${otgState.second.trim().ifEmpty { if (otgState.first == null) "命令没执行" else "rc=${otgState.first}（没有这个节点）" }}")
        sb.appendLine("车主口上现在认出的设备（1-1.4 = usb1 直插，1-1.2.x / 1-1.4.x / 1-1.5.x = 口上的集线器）: ${io.github.gcbond.openhc.platform.usb.E01UsbWatch.plugged().ifEmpty { listOf("没有") }.joinToString(" | ")}")
        for (port in io.github.gcbond.openhc.platform.usb.E01UsbProtect.PORTS) {
            val power = E01RootShell.execute("cat ${io.github.gcbond.openhc.platform.usb.E01UsbProtect.powerNode(port.action)}")
            val pin = E01RootShell.execute("cat /sys/class/${if (port.action == io.github.gcbond.openhc.platform.usb.E01UsbProtect.ACTION_RESET_OTG) "otg" else "host"}_peripheral/pin_status/status").second.trim()
            sb.appendLine("${port.name}（${port.hubPort}）供电开关 ${io.github.gcbond.openhc.platform.usb.E01UsbProtect.powerNode(port.action)} = ${power.second.trim().ifEmpty { if (power.first == null) "命令没执行" else "rc=${power.first}（没有这个节点）" }}；插针状态 pin_status = ${pin.ifEmpty { "读不到" }}")
        }
        sb.appendLine("车机过电保护: 集线器 1-1 的 4 号口 = usb1，2 号口 = usb2，1 号口 = TBox（不对外）。过流前 3 次弹「USB过电保护」并关掉这个口的供电开关，")
        sb.appendLine("      点「确定」恢复；第 4 次起只关不弹，计数只在车机重启时清零——所以连弹三次后只供电、不认设备。")
        sb.appendLine("      被屏蔽了不用重启：点本窗口的「恢复 USB 口」，由轻到重：断电 1.5 秒再上电 → 复位集线器上的口 → 让内核重新探测集线器（认出就停）。")
        sb.appendLine("      过流后供电开关断着、又没认出设备时，应用会自动做前两步（每次启动最多 3 次）和一次重新探测。")
        // 直接问集线器（usbres）：口上有没有连接、内核启没启用、还报不报过流。dmesg 读不出来，这是唯一的内核侧证据。
        run {
            val hub = io.github.gcbond.openhc.platform.usb.E01UsbHub
            val status = hub.status(this)
            sb.appendLine("集线器 1-1 车主口的口状态（GetStatus，集线器自己报的；2 号口 = usb2，4 号口 = usb1）:")
            if (status.isEmpty()) sb.appendLine("  读不到：${hub.selfTest(this).lines().firstOrNull() ?: "没有集线器小工具"}")
            for (s in status) {
                sb.appendLine(s.describe())
                s.verdict()?.let { sb.appendLine("      → $it") }
            }
            sb.appendLine("  集线器接口绑在驱动上: ${hub.bound()?.let { if (it) "是" else "不是（刚重新探测过？）" } ?: "查不到"}")
        }
        sb.appendLine("----- 仪表飞屏预检（DiPlay 的 cluster fly 移植过来要用，现在只看不发） -----")
        sb.append(flyPrecheck())
        val otgLog = E01RootShell.execute("dmesg | grep -i -e otg -e 'over current' -e overcurrent -e boost -e 'oc '")
        sb.appendLine("内核 OTG/过流日志（最后 20 行）:")
        sb.appendLine(
            if (otgLog.first == null) "  （没查到：${otgLog.second.take(80)}）"
            else otgLog.second.lines().filter { it.isNotBlank() }.takeLast(20).joinToString("\n").ifEmpty { "  （空）" },
        )
        val usbProps = E01RootShell.execute("getprop | grep -i -e usb -e otg")
        sb.appendLine("和 USB/OTG 有关的系统属性: ${usbProps.second.trim().ifEmpty { "（没有）" }}")
        val kernel = E01RootShell.execute(
            "for f in /sys/bus/usb/devices/*; do echo \$f:\$(cat \$f/idVendor 2>/dev/null):\$(cat \$f/idProduct 2>/dev/null) \$(cat \$f/speed)M \$(cat \$f/product 2>/dev/null); done",
        )
        sb.appendLine("内核看到的 USB 设备（厂商号:产品号 速度 名字）:")
        sb.appendLine(kernel.second.ifEmpty { "  （没查到：${if (kernel.first == null) "命令没执行" else "rc=${kernel.first}"}）" })
        val kernelVendors = E01RootShell.execute("cat /sys/bus/usb/devices/*/idVendor").second
        val kernelSeesPhone = kernelVendors.lineSequence().any { it.trim().equals("12d1", ignoreCase = true) || it.trim().equals("339b", ignoreCase = true) }
        sb.appendLine("内核里的 USB 驱动: ${E01RootShell.execute("ls /sys/bus/usb/drivers").second.ifEmpty { "（没查到）" }}")
        // 车机的 busybox 没有 tail，内核日志整段取回来在这里截尾巴。
        val dmesg = E01RootShell.execute("dmesg | grep -i -e usb -e musb")
        sb.appendLine("内核 USB 日志（最后 30 行，看插拔那一刻内核有没有反应）:")
        sb.appendLine(
            if (dmesg.first == null) "  （没查到：${dmesg.second.take(80)}）"
            else dmesg.second.lines().filter { it.isNotBlank() }.takeLast(30).joinToString("\n").ifEmpty { "  （空）" },
        )
        sb.appendLine("和 USB 有关的进程:")
        sb.appendLine(E01RootShell.execute("ps | grep -i -e natp -e mtp -e usb -e xiaoka").second.ifEmpty { "  （没有）" })
        // 结论：车机到底有没有识别到手机。手机上显示「充电」不代表有数据连接，以这里为准。
        if (androidSeesPhone) {
            sb.appendLine("结论: 车机识别到华为/荣耀设备${if (kernelSeesPhone) "" else "（但内核列表里没看到，奇怪）"}，能不能连看上面它的状态。")
        } else if (kernelSeesPhone) {
            sb.appendLine("结论: 内核看到手机了，但安卓没把它交给应用（多半被别的进程占着，或安卓的 USB 服务没认）。")
        } else {
            sb.appendLine("结论: 车机完全没看到手机。插着手机时还是这句，就和本应用无关了：")
            sb.appendLine("      ① 手机下拉通知栏 → 「USB 连接方式」选「传输文件」；开发者选项里关掉「USB 调试」；")
            sb.appendLine("      ② 等 10 秒再点「刷新」；还是不行就换线、换口。内核日志里插拔那一刻有反应才算线通。")
        }
        return sb.toString()
    }

    /** 接口类别翻成人话：有线投屏靠接口类别认手机处于哪种 USB 模式。 */
    private fun usbInterfaceHint(d: UsbDevice): String {
        val classes = try {
            (0 until d.interfaceCount).map { i -> d.getInterface(i).interfaceClass to d.getInterface(i).interfaceSubclass }
        } catch (_: RuntimeException) {
            return "读不出"
        }
        val hints = LinkedHashSet<String>()
        for ((c, s) in classes) {
            when {
                c == 6 -> hints += "大容量存储（U 盘那种）"
                c == 2 && s == 13 -> hints += "CDC NCM 控制（USB 网卡）"
                c == 10 -> hints += "CDC 数据"
                c == 2 && s == 2 -> hints += "CDC ACM（串口/调制解调器）"
                c == 0xff -> hints += "厂商自定义（MTP、ADB、HiCar 都走这类）"
                c == 3 -> hints += "HID"
                c == 1 -> hints += "音频"
                c == 8 -> hints += "大容量存储"
                c == 9 -> hints += "Hub"
                c == 0xe0 -> hints += "无线"
                else -> hints += "类 $c/$s"
            }
        }
        return hints.joinToString("、")
    }

    private fun readRecentLogs(maxLines: Int): String {
        return try {
            // 先把内存队列里的日志刷到文件，否则刚发生的连接日志还没写进去。
            io.github.gcbond.openhc.diagnostics.LogRecorder.flush()
            val dir = File(filesDir, io.github.gcbond.openhc.diagnostics.LogRecorder.DIR)
            val logFile = File(dir, io.github.gcbond.openhc.diagnostics.LogRecorder.CURRENT)
            if (!logFile.isFile) return "(日志文件不存在)"
            // E01 适配：过滤掉刷屏的系统日志，只保留有诊断价值的行
            // SurfaceView updateWindow 每秒刷几十条，200 行全被它淹没了
            val spamPatterns = setOf(
                "ECarXBluetoothAdapter: getDefaultAdapter",
                "SurfaceView: updateWindow",
                "Surface: setBuffersDimensions",
                "Surface: setBuffersGeometry",
                "OpenGLRenderer: Flushing caches",
                "OpenGLRenderer: initEGL",
                "NotificationManager: notify",
                "InputMethodManager",
                "SettingsInterface: NoSetting",
                "FeatureProxyBase",
                "libEGL",
                "MALI:",
                "TypedValue",
                "Choreographer",
                "ActivityThread: ACT-AM",
                "ActivityThread: ACT-LOCAL",
                "ViewRootImpl",
                "InputEventReceiver",
                "BundleImpl",
            )
            val allLines = logFile.readLines()
            val filtered = allLines.filter { line ->
                // 永远保留 OpenHC 自己的日志
                if (line.contains("OpenHC-")) return@filter true
                // 过滤刷屏日志
                for (spam in spamPatterns) {
                    if (line.contains(spam)) return@filter false
                }
                // 运行时的刷屏日志（art: / dalvikvm:）只在说了类加载、校验、找不到方法时才留：
                // 2026-11-29 实车 NoClassDefFoundError 的原因就在这类行里，之前被整段滤掉了。
                if (line.contains("art:") || line.contains("dalvikvm:")) {
                    val keep = listOf("esolv", "Reject", "erif", "NoClassDef", "ClassNotFound", "NoSuchMethod", "NoSuchField", "xception", "Failed")
                    if (keep.none { line.contains(it) }) return@filter false
                    return@filter true
                }
                // 保留蓝牙、WiFi、热点、root 相关
                if (line.contains("Bluetooth") || line.contains("bluetooth")) return@filter true
                if (line.contains("wifi") || line.contains("Wifi") || line.contains("WIFI")) return@filter true
                if (line.contains("hotspot") || line.contains("Hotspot")) return@filter true
                if (line.contains("gocsdk") || line.contains("GOC")) return@filter true
                if (line.contains("RFCOMM") || line.contains("rfcomm")) return@filter true
                if (line.contains("SPP") || line.contains("spp")) return@filter true
                if (line.contains("Takeover") || line.contains("takeover")) return@filter true
                if (line.contains("Error") || line.contains("error") || line.contains("FAIL")) return@filter true
                if (line.contains("Exception") || line.contains("exception")) return@filter true
                // 其余系统日志过滤掉
                false
            }
            filtered.takeLast(maxLines).joinToString("\n")
        } catch (e: Exception) {
            "(读日志失败: ${e.message})"
        }
    }

    private fun observeState() {
        // 启动时后台探测蓝牙地址（不能在主线程跑：root 命令每条 1.5s 超时，会卡死 UI）
        lifecycleScope.launch {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                io.github.gcbond.openhc.connection.DeviceInfo.systemBluetoothAddress()
            }
            btProbeDone = true
            updateBtAddressStatus(result)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    controller.state.collect { state ->
                        if (!projectionWireless) {
                            updateWiredState(state)
                            // 走着 GL 镜像时解码器出不来画面：这次投屏退回解码器直出，别让画面一直黑着。
                            state.decoderProblem?.let { if (fly.mirrored) fly.abandonMirror(it) }
                        }
                        // 连接进行中（等手机 → 投屏 → 收尾）不许 USB 巡检做自动恢复；IDLE / 等重插时才放开。见 E01UsbWatch.connectionBusy。
                        io.github.gcbond.openhc.platform.usb.E01UsbWatch.connectionBusy =
                            !projectionWireless && state.phase != Phase.IDLE && state.phase != Phase.REPLUG_REQUIRED
                    }
                }
                launch {
                    controller.decoder.collect { decoder ->
                        if (!projectionWireless) fly.attachDecoder(decoder)
                    }
                }
                // 投屏开始 / 结束都重新算一次要不要常亮（见 applyAwake）。
                launch {
                    controller.state.collect { applyAwake() }
                }
                launch {
                    controller.touchResets.collect { projectionView.resetTouches() }
                }
                launch {
                    wireless.state.collect { wState ->
                        updateWirelessState(wState)
                        if (wState.phase == WirelessPhase.PROJECTING) {
                            wState.projection.decoderProblem?.let { if (fly.mirrored) fly.abandonMirror(it) }
                            projectionWireless = true
                            fly.attachDecoder(wireless.decoder.value)
                            if (currentScreen != Screen.PROJECTION) showScreen(Screen.PROJECTION)
                        } else if (projectionWireless && wState.phase != WirelessPhase.PROJECTING) {
                            projectionWireless = false
                            fly.attachDecoder(null)
                            showScreen(Screen.HOME)
                        }
                    }
                }
                launch {
                    wireless.decoder.collect { decoder ->
                        if (projectionWireless) fly.attachDecoder(decoder)
                    }
                }
                launch {
                    wireless.state.collect { applyAwake() }
                }
                launch {
                    wireless.touchResets.collect { projectionView.resetTouches() }
                }
            }
        }
        // Auto-switch to projection when wired connection starts projecting
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                controller.state.collect { state ->
                    if (state.phase == Phase.PROJECTING && !projectionWireless) {
                        if (currentScreen != Screen.PROJECTION) showScreen(Screen.PROJECTION)
                    } else if (state.phase != Phase.PROJECTING && !projectionWireless && currentScreen == Screen.PROJECTION) {
                        showScreen(Screen.HOME)
                    }
                }
            }
        }
    }

    private fun updateWiredState(state: ConnectionUiState) {
        wiredStatusText.text = phaseText(state)
        wiredPinText.apply {
            if (state.phase == Phase.PAIRING && state.pinCode != null) {
                text = state.pinCode
                visibility = View.VISIBLE
            } else {
                visibility = View.GONE
            }
        }
        val active = state.phase != Phase.IDLE && state.phase != Phase.REPLUG_REQUIRED
        wiredStartBtn.visibility = if (active) View.GONE else View.VISIBLE
        wiredStopBtn.visibility = if (active) View.VISIBLE else View.GONE
        projectionWaitingText.visibility = if (state.phase == Phase.PROJECTING && !state.firstFrame) View.VISIBLE else View.GONE
        // 手机暂停了投屏（连接还在、不发画面）：投屏页上给说明和出口，手机恢复发画面就收起。
        projectionPausedCard.visibility = if (state.phase == Phase.PROJECTING && state.phonePausedProjection) View.VISIBLE else View.GONE
        if (state.phase == Phase.PROJECTING && state.videoWidth > 0) {
            projectionView.setVideoSize(state.videoWidth, state.videoHeight)
            fly.setVideoSize(state.videoWidth, state.videoHeight)
        }
    }

    @Volatile private var cachedBtAddress: String? = null
    @Volatile private var btProbeDone = false

    private fun updateBtAddressStatus(probeResult: String? = null) {
        if (probeResult != null) {
            cachedBtAddress = probeResult
            btProbeDone = true
        } else if (!btProbeDone) {
            // 探测还没跑完，显示"探测中"
        } else {
            // 探测跑完了但没找到
        }
        val system = cachedBtAddress
        val manual = settings.manualBluetoothAddress
        btAddressStatusText.text = when {
            system != null -> "车机蓝牙地址：$system（原车蓝牙应用报的，自动读）"
            !manual.isNullOrBlank() -> "车机蓝牙地址：$manual（手填）"
            btProbeDone -> "车机蓝牙地址：等车机蓝牙服务…（手机连着车机蓝牙后自动读到，不用手填）"
            else -> "车机蓝牙地址：探测中…"
        }
        if (::settingsBtInfo.isInitialized) {
            settingsBtInfo.text = when {
                !manual.isNullOrBlank() -> "车机蓝牙地址: $manual（手动）"
                system != null -> "车机蓝牙地址: $system（原车蓝牙应用报的）"
                btProbeDone -> "车机蓝牙地址: 车机蓝牙服务还没报；连无线时自动读，不用手填"
                else -> "车机蓝牙地址: 探测中…"
            }
        }
    }

    private val statusHistory = mutableListOf<String>()
    private var lastWirelessPhase: WirelessPhase? = null

    /** 二维码图上现在画的是哪一份（内容 + 尺寸）；null 表示没画。 */
    private var qrShownKey: String? = null

    private fun updateWirelessState(state: WirelessUiState) {
        // 无线投屏中手机暂停了投屏：同有线的说明卡（见 updateWiredState）。有线投屏时无线状态的变化不碰它。
        if (state.phase == WirelessPhase.PROJECTING) {
            projectionPausedCard.visibility = if (state.projection.phonePausedProjection) View.VISIBLE else View.GONE
        } else if (projectionWireless) {
            projectionPausedCard.visibility = View.GONE
        }
        wirelessStatusText.text = wirelessPhaseText(state)
        wirelessPinText.apply {
            if (state.pinCode != null && state.phase == WirelessPhase.WAITING_FOR_SCAN) {
                text = "连接码: ${state.pinCode}"
                visibility = View.VISIBLE
            } else {
                visibility = View.GONE
            }
        }
        wirelessQrImage.apply {
            if (state.qrCode != null && state.phase == WirelessPhase.WAITING_FOR_SCAN) {
                val size = dp(if (isWideScreen()) 200 else 240)
                // 等扫码期间状态每变一次都会走到这里：内容没变就不重新生成位图（zxing 编码 + 分配，MT6735 上白耗）。
                val key = "${state.qrCode}@$size"
                if (key != qrShownKey) {
                    val bmp = generateQrCode(state.qrCode, size)
                    qrShownKey = key
                    if (bmp != null) {
                        setImageBitmap(bmp)
                        visibility = View.VISIBLE
                    }
                }
            } else if (qrShownKey != null) {
                qrShownKey = null
                setImageBitmap(null)
                visibility = View.GONE
            }
        }
        val active = state.phase != WirelessPhase.IDLE
        wirelessStartBtn.visibility = if (active) View.GONE else View.VISIBLE
        wirelessStopBtn.visibility = if (active) View.VISIBLE else View.GONE
        if (state.phase == WirelessPhase.PROJECTING && state.projection.videoWidth > 0) {
            projectionView.setVideoSize(state.projection.videoWidth, state.projection.videoHeight)
            fly.setVideoSize(state.projection.videoWidth, state.projection.videoHeight)
        }

        // 关键步骤记录：状态变化时追加一行
        if (state.phase != lastWirelessPhase) {
            val time = android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis())
            val msg = when (state.phase) {
                WirelessPhase.IDLE -> if (state.notice != null) "✗ ${formatWirelessNotice(state.notice).take(160)}" else null
                WirelessPhase.PREPARING -> "▶ 准备中…"
                WirelessPhase.WAITING_FOR_SCAN -> "✓ 二维码已显示（连接码 ${state.pinCode ?: "?"}）"
                WirelessPhase.CONNECTING -> if (e01Features()) "▶ 车机已拨通手机蓝牙，连接中…" else "▶ 手机已扫码，连接中…"
                WirelessPhase.PROJECTING -> "✓ 投屏成功！"
                WirelessPhase.STOPPING -> "▶ 断开中…"
            }
            if (msg != null) {
                statusHistory.add("[$time] $msg")
                // 宽屏上状态历史占满右栏下半截，多留几条。
                if (statusHistory.size > (if (isWideScreen()) 24 else 10)) statusHistory.removeAt(0)
                statusHistoryText.text = statusHistory.joinToString("\n")
            }
            lastWirelessPhase = state.phase
        }
    }

    private fun phaseText(state: ConnectionUiState): String {
        val phaseStr = when (state.phase) {
            Phase.IDLE -> if (state.notice != null) noticeText(state.notice) else getString(R.string.hint_idle)
            Phase.PREPARING -> getString(R.string.hint_preparing)
            Phase.WAITING_FOR_PHONE -> getString(R.string.hint_waiting_for_phone) + e01UsbHint()
            Phase.USB_DEBUGGING_ON -> getString(R.string.hint_usb_debugging)
            Phase.WAITING_USB_PERMISSION -> getString(R.string.hint_usb_permission_phone)
            Phase.CONFIRM_ON_PHONE -> getString(R.string.hint_phone_switch)
            Phase.CONNECTING -> stepText(state.step)
            Phase.PAIRING -> getString(R.string.hint_pairing)
            Phase.PROJECTING -> if (state.video != null)
                getString(R.string.hint_projecting, state.video.width, state.video.height, state.video.fps)
            else getString(R.string.projection_waiting_frame)
            Phase.STOPPING -> getString(R.string.hint_stopping)
            Phase.REPLUG_REQUIRED -> if (state.step == Step.REPLUG_WAIT)
                getString(R.string.hint_replug_wait) else getString(R.string.hint_replug_unplug)
        }
        return phaseStr
    }

    /**
     * 仪表飞屏的预检和现状，只读不发：飞屏靠四样东西——`com.neusoft.extraservice` 的三指接收器翻页、`RpcService` 写 MCU 指令、
     * 仪表这一路显示屏、本应用能在副屏上开窗口。嘉际固件里四样都在，本车固件是否一样，每次导出带一份
     * （实现在 [io.github.gcbond.openhc.instrument.ClusterFlyHost.describe]，计划见 docs/CLUSTER-FLY-PORT-PLAN.md）。
     */
    private fun flyPrecheck(): String = fly.describe()

    /** 投屏页左上角「仪表」按钮：设置开着、正在投屏页才显示；飞着的时候写「收回」。只在变了的时候改。 */
    private fun updateFlyButton() {
        if (!::flyButton.isInitialized) return
        val show = settings.clusterFly && currentScreen == Screen.PROJECTION
        val text = if (fly.busy) "◀ 收回" else "▶ 仪表"
        if (flyButton.visibility != (if (show) View.VISIBLE else View.GONE)) {
            flyButton.visibility = if (show) View.VISIBLE else View.GONE
            if (show) showFlyButtonBriefly()
        }
        if (show && flyButton.text != text) flyButton.text = text
    }

    /**
     * E01 上等手机时内核在车主口上什么都没看到：多半是口被车机的过电保护屏蔽了（连弹三次「USB过电保护」后只供电）。
     * 2026-11-29 实车就是这样白等了三次。直接在提示里说清楚怎么办，不用重启车机。
     */
    private fun e01UsbHint(): String {
        if (!e01Features()) return ""
        val auto = io.github.gcbond.openhc.platform.usb.E01UsbRecovery.lastAutoText
        val autoLine = auto?.let { "\n（$it）" } ?: ""
        val tree = io.github.gcbond.openhc.platform.usb.E01UsbWatch.tree ?: return autoLine
        if (io.github.gcbond.openhc.platform.usb.E01UsbWatch.plugged().isNotEmpty()) return autoLine
        return autoLine + "\n（车机在 USB 口上什么都没认出来。如果刚才弹过「USB过电保护」，这个口被车机断过电：点诊断页的「USB」→「恢复 USB 口」，" +
            "会由轻到重做断电再上电、复位端口、重新探测集线器，认出就停；最后按集线器说的给结论（是数据线没接上，还是内核放弃了这个口）。不用重启车机。）"
    }

    private fun stepText(step: Step?): String = when (step) {
        Step.SENDING_CAR_INFO -> getString(R.string.hint_sending_car_info)
        Step.PHONE_SWITCH -> getString(R.string.hint_phone_switch)
        Step.PHONE_SWITCH_SLOW -> getString(R.string.hint_phone_switch_slow)
        Step.OPENING_NETWORK -> getString(R.string.hint_opening_network)
        Step.WAITING_PHONE_LINK -> getString(R.string.hint_waiting_phone_link)
        Step.HANDSHAKE -> getString(R.string.hint_handshake)
        Step.WAITING_AUTH -> getString(R.string.hint_waiting_auth)
        Step.AUTHENTICATING -> getString(R.string.hint_authenticating)
        Step.DEVICE_SESSION -> getString(R.string.hint_device_session)
        Step.WAITING_PROJECTION -> getString(R.string.hint_waiting_projection)
        Step.NEGOTIATING -> getString(R.string.hint_negotiating)
        else -> getString(R.string.hint_connecting)
    }

    private fun noticeText(notice: Notice): String = when (notice) {
        is Notice.IdentityMissing -> getString(R.string.notice_identity_missing)
        is Notice.IdentityInvalid -> getString(R.string.notice_identity_invalid, notice.reason)
        is Notice.VpnConsentRequired -> getString(R.string.notice_vpn_required)
        is Notice.VpnUnavailable -> getString(R.string.notice_vpn_unavailable, notice.reason)
        is Notice.TrustStoreCorrupt -> getString(R.string.notice_trust_corrupt, notice.reason)
        is Notice.TrustStoreUnavailable -> getString(R.string.notice_trust_unavailable, notice.reason)
        is Notice.StartFailed -> getString(R.string.notice_start_failed, notice.reason)
        is Notice.Ended -> getString(R.string.notice_ended, notice.cause.toString())
    }

    private fun wirelessPhaseText(state: WirelessUiState): String = when (state.phase) {
        // E01 上没有扫码这条路：文案按「车机去拨手机」写，免得让人去扫码。
        WirelessPhase.IDLE -> if (state.notice != null) {
            formatWirelessNotice(state.notice)
        } else if (e01Features()) {
            "点「开始」后由车机去拨连着车机蓝牙的手机（手机要先和车机配对并连着）。"
        } else {
            "点「开始」后用车机蓝牙扫码连接。"
        }
        WirelessPhase.PREPARING -> if (e01Features()) {
            "车机正在拨手机：先等车机蓝牙组件就绪、手机连回车机蓝牙（最多 45 秒）…"
        } else {
            "正在准备：探测蓝牙地址、开启热点、开蓝牙监听…"
        }
        WirelessPhase.WAITING_FOR_SCAN -> "二维码已显示，请用手机扫码连接\n连接码：${state.pinCode ?: "?"}"
        WirelessPhase.CONNECTING -> (if (e01Features()) "车机已拨通手机蓝牙，正在连接…" else "手机已扫码，正在连接…") +
            "\n${wirelessStepDetail(state.step)}"
        WirelessPhase.PROJECTING -> "HiCar 投屏中"
        WirelessPhase.STOPPING -> "正在断开…"
    }

    /** 这台车是不是 E01（无线走「车机去拨手机」）：只影响文案；结果查过一次就记住了。 */
    private fun e01Features(): Boolean = io.github.gcbond.openhc.platform.bluetooth.E01BtBridge.isE01(this)

    private fun wirelessStepDetail(step: WirelessStep?): String = when (step) {
        null -> ""
        WirelessStep.BLUETOOTH_HANDSHAKE -> "蓝牙握手"
        WirelessStep.WAITING_AUTH -> "等待认证"
        WirelessStep.CONFIRM_ON_PHONE -> "请在手机上确认连接"
        WirelessStep.AUTH_PAIRING -> "正在认证（首次需输连接码）"
        WirelessStep.AUTH_TRUSTED -> "正在认证（免码回连）"
        WirelessStep.NEGOTIATING_WIFI -> "协商 WiFi 连接"
        WirelessStep.SENDING_NETWORK -> "发送网络信息"
        WirelessStep.WAITING_PHONE_JOIN -> "等待手机加入热点"
        WirelessStep.WIFI_HANDSHAKE -> "WiFi 握手"
        WirelessStep.DEVICE_SESSION -> "建立设备会话"
        WirelessStep.WAITING_PROJECTION -> "等待投屏"
        WirelessStep.NEGOTIATING_PROJECTION -> "协商投屏参数"
    }

    private fun formatWirelessNotice(notice: WirelessNotice): String = when (notice) {
        WirelessNotice.HotspotUnsupported -> "错误：热点不支持（Android 版本太低）"
        WirelessNotice.BluetoothUnsupported -> "错误：蓝牙不可用（车机蓝牙没开？）"
        WirelessNotice.BluetoothOff -> "错误：蓝牙没开，请先打开车机蓝牙"
        is WirelessNotice.BluetoothAddressMissing -> "错误：读不到车机蓝牙地址\n请去设置页手动填写蓝牙地址"
        is WirelessNotice.PermissionsDenied -> "错误：缺少权限：${notice.missing.joinToString("、")}"
        is WirelessNotice.IdentityMissing -> "错误：连接参数文件缺失"
        is WirelessNotice.IdentityInvalid -> "错误：连接参数无效：${notice.reason}"
        is WirelessNotice.TrustStoreCorrupt -> "错误：配对记录损坏：${notice.reason}"
        is WirelessNotice.TrustStoreUnavailable -> "错误：配对记录不可用：${notice.reason}"
        is WirelessNotice.StartFailed -> "错误：${notice.reason}"
        is WirelessNotice.WiredOnly -> "只用数据线连接"
        is WirelessNotice.WiredActive -> "有线连接正在进行，请先停止"
        is WirelessNotice.Ended -> "连接结束：${notice.cause}"
        else -> notice.toString()
    }

    private fun generateQrCode(content: String, size: Int): Bitmap? {
        return try {
            val hints = Hashtable<EncodeHintType, Any>()
            hints[EncodeHintType.MARGIN] = 1
            val writer = QRCodeWriter()
            val bitMatrix = writer.encode(content, BarcodeFormat.QR_CODE, size, size, hints)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
            for (x in 0 until size) {
                for (y in 0 until size) {
                    bmp.setPixel(x, y, if (bitMatrix[x, y]) Color.BLACK else Color.WHITE)
                }
            }
            bmp
        } catch (e: Exception) {
            Log.e(TAG, "生成二维码失败: ${e.message}")
            null
        }
    }

    private fun sendProjectionInput(input: HiSightInput) {
        // 回控发出去的东西记一笔（按键每次记，触摸 2 秒一条）：主页键那一瞬间我们到底给手机发了什么，诊断里要能对出来。
        val now = android.os.SystemClock.uptimeMillis()
        if (input !is HiSightInput.Touch || now - lastInputLoggedAt > 2_000L) {
            lastInputLoggedAt = now
            Log.i(TAG, "回控发出：$input")
        }
        if (projectionWireless) wireless.sendInput(input) else controller.sendInput(input)
    }

    private var lastInputLoggedAt = Long.MIN_VALUE

    private fun showScreen(screen: Screen) {
        currentScreen = screen
        flipper.displayedChild = when (screen) {
            Screen.HOME, Screen.WIRELESS -> 0
            Screen.PROJECTION -> 1
            Screen.SETTINGS -> 2
            Screen.DIAGNOSTICS -> 3
        }
        // E01 适配：非投屏页面隐藏 SurfaceView，防止它无限重绘
        // （MT6735 上 SurfaceView 在 mHaveFrame=false 时会死循环 updateWindow，
        //   导致 GPU 占满 + GC 频繁 + 内存压力。必须在非投屏页把它藏住。）
        projectionView.visibility = if (screen == Screen.PROJECTION) View.VISIBLE else View.GONE
        updateFlyButton()
        // Return from projection/settings to home: re-attach decoder if still projecting
        if (screen == Screen.HOME) {
            val state = controller.state.value
            val wState = wireless.state.value
            if (projectionWireless && wState.phase == WirelessPhase.PROJECTING) {
                showScreen(Screen.PROJECTION)
            } else if (!projectionWireless && state.phase == Phase.PROJECTING) {
                showScreen(Screen.PROJECTION)
            }
        }
        applyAwake()
    }

    /**
     * E01 适配：屏幕常亮只在「投屏中」或「车主 2 分钟内操作过界面」时；待机页把熄屏交还给车机。
     * 上游只要界面在前台就常亮（别的车机锁车会强制休屏，无所谓）；2026-11-30 E01 实车：待机页也常亮，
     * 锁车一个多小时屏幕不灭、蓄电池亏电。熄屏后的收尾见 [CarPowerWatch]。
     */
    private var awakeUntil = 0L
    private val awakeTick = Runnable { applyAwake() }

    private fun applyAwake() {
        val projecting = (!projectionWireless && controller.state.value.phase == Phase.PROJECTING) ||
            (projectionWireless && wireless.state.value.phase == WirelessPhase.PROJECTING)
        val now = android.os.SystemClock.uptimeMillis()
        val on = projecting || now < awakeUntil
        if (projectionView.keepScreenOn != on) projectionView.keepScreenOn = on
        window.decorView.removeCallbacks(awakeTick)
        if (!projecting && now < awakeUntil) window.decorView.postDelayed(awakeTick, awakeUntil - now)
    }

    /** 触摸、按键都会走到这里：往后推 2 分钟常亮。 */
    override fun onUserInteraction() {
        awakeUntil = android.os.SystemClock.uptimeMillis() + AWAKE_AFTER_TOUCH_MILLIS
        applyAwake()
        super.onUserInteraction()
    }

    override fun onBackPressed() {
        if (currentScreen != Screen.HOME) {
            showScreen(Screen.HOME)
        } else {
            super.onBackPressed()
        }
    }

    /** 生命周期那一行：带投屏状态和手机暂停标记，主页键 → 手机发 202 的时间差靠它对（2026-12-01 实车：按主页键后 1 秒内手机暂停了显示服务）。 */
    private fun lifecycleLine(what: String) {
        val wired = controller.state.value
        val wireless = wireless.state.value
        val phase = if (projectionWireless) wireless.phase.name else wired.phase.name
        Log.i(TAG, "界面 $what（$phase，手机暂停投屏=${if (projectionWireless) wireless.projection.phonePausedProjection else wired.phonePausedProjection}）")
    }

    override fun onResume() {
        super.onResume()
        lifecycleLine("onResume")
        // 回到前台而手机还暂停着投屏（主页键回来那种）：按 SDK 文档的 203「恢复」让手机接着发画面。手机不理就还是说明卡。
        if (phonePausedProjection()) setProjectionAction(io.github.gcbond.openhc.core.session.DISPLAY_ACTION_RESUME, "回到前台，手机暂停着投屏")
    }

    override fun onPause() {
        lifecycleLine("onPause")
        // 不在这里给手机发 202「暂停」：12-01 实车是手机自己先暂停的，而且 203 手机认不认还没实车验证——
        // 弹个对话框就 onPause，要是发了 202 而 203 不灵，投屏就被我们自己按停了。
        super.onPause()
    }

    /** 手机是否暂停着投屏（有线/无线哪条在投屏看哪条）。 */
    private fun phonePausedProjection(): Boolean {
        val wired = controller.state.value
        val wireless = wireless.state.value
        return if (projectionWireless) wireless.phase == WirelessPhase.PROJECTING && wireless.projection.phonePausedProjection
        else wired.phase == Phase.PROJECTING && wired.phonePausedProjection
    }

    private fun setProjectionAction(action: Int, why: String) {
        if (projectionWireless) wireless.setProjectionAction(action, why) else controller.setProjectionAction(action, why)
    }

    override fun onStart() {
        super.onStart()
        lifecycleLine("onStart")
        wireless.onAppForeground()
        window.decorView.removeCallbacks(daemonPoll)
        window.decorView.post(daemonPoll)
        applyAwake()
        // E01：熄屏时把车机蓝牙恢复了原状，车主又打开本应用才重新准备无线连接。
        io.github.gcbond.openhc.startup.CarPowerWatch.resume(application as OpenHcApp)
        watchDayNight()
    }

    override fun onStop() {
        lifecycleLine("onStop")
        window.decorView.removeCallbacks(daemonPoll)
        dayNightUnregister?.invoke()
        dayNightUnregister = null
        super.onStop()
    }

    /** 取消订阅车机日夜推送的函数；null 表示没订阅（界面在后台，或者这台车没有这个信号）。 */
    private var dayNightUnregister: (() -> Unit)? = null

    /** 最近一次知道的车机日 / 夜（见 [io.github.gcbond.openhc.platform.instrument.DayNightSignal]）。 */
    @Volatile
    private var dayNightLast: DayNightSignal.State? = null

    /**
     * 界面在前台时订阅车机的日 / 夜（位置灯）推送，变化记一行日志。这一版只用来在实车上确认这条信号
     * 在本车通不通（诊断页里也查一次当前值）；确认了，界面跟着大灯换配色是下一步的事。
     */
    private fun watchDayNight() {
        if (dayNightUnregister != null) return
        lifecycleScope.launch {
            val stop = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                DayNightSignal.register { state ->
                    if (state != dayNightLast) {
                        dayNightLast = state
                        Log.i("OpenHC-Main", "日夜：车机位置灯${if (state == DayNightSignal.State.NIGHT) "开 → 夜间" else "关 → 白天"}")
                    }
                }
            }
            dayNightUnregister = stop
            if (stop == null && DayNightSignal.available()) Log.i("OpenHC-Main", "日夜：注册车机推送没成")
        }
    }

    override fun onDestroy() {
        // 仪表上还飞着：窗口没了，把仪表收回来（关闭序列照发完，连接本身归服务管，这里不动）。
        fly.close()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunch(intent)
    }

    private fun handleLaunch(intent: Intent?) {
        if (BootStart.isBootLaunch(intent)) {
            if (BootStart.waitForCable(this)) {
                Log.i(TAG, "开机自动打开：开始等插线")
                requestStart(StartKind.BOOT)
            } else {
                Log.i(TAG, "开机自动打开：不等插线")
            }
        } else if (intent?.action == BootStartPolicy.ACTION_SHOW_PROJECTION) {
            Log.i(TAG, "开机静默连接：手机连上了，界面带到前台")
        } else {
            handleUsbAttach(intent)
        }
    }

    private fun handleUsbAttach(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        settings.usbAttachAccepted = true
        Log.i(TAG, "插线拉起")
        requestStart(StartKind.USB_ATTACHED)
    }

    private fun requestStart(kind: StartKind) {
        if (wireless.blocksWired) {
            Log.i(TAG, "无线连接正在进行，不开始有线连接（$kind）")
            if (kind == StartKind.START)
                controller.reportBlocked(Notice.StartFailed(getString(R.string.wireless_notice_wireless_active)))
            return
        }
        pendingStart = kind
        askNextPermission()
    }

    private fun askNextPermission() {
        if (pendingStart == null) return
        // （安卓 13 起要先申请通知权限，上游在这里做；E01 是安卓 5.1，不用。）
        val audio = AudioPreferences(this)
        if (audio.micEnabled && !audio.micPermissionAsked && !MicPermission.granted(this)) {
            audio.micPermissionAsked = true
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        continueStart()
    }

    private fun continueStart() {
        val kind = pendingStart ?: return
        when (val consent = VpnConsent.check(this)) {
            VpnConsent.Status.Granted -> {
                pendingStart = null
                dispatch(kind)
            }
            is VpnConsent.Status.NeedsUserConsent -> try {
                vpnConsent.launch(consent.intent)
            } catch (e: ActivityNotFoundException) {
                pendingStart = null
                controller.reportBlocked(Notice.VpnUnavailable(getString(R.string.vpn_dialog_missing)))
            }
            is VpnConsent.Status.Unavailable -> {
                pendingStart = null
                controller.reportBlocked(Notice.VpnUnavailable(consent.reason))
            }
        }
    }

    private fun dispatch(kind: StartKind) {
        wireless.yieldToWired()
        when (kind) {
            StartKind.START, StartKind.BOOT -> controller.start()
            StartKind.USB_ATTACHED -> controller.onUsbAttached()
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private companion object {
        const val TAG = "OpenHC-App"

        /** 车主操作过界面之后常亮多久（见 [applyAwake]）。 */
        const val AWAKE_AFTER_TOUCH_MILLIS = 2 * 60_000L

        /** 投屏页「仪表」按钮亮着多久淡下去（车主有几秒看清楚它在哪）。 */
        const val FLY_BUTTON_FADE_MILLIS = 5_000L
        const val FLY_BUTTON_FADED_ALPHA = 0.25f
    }
}
