package io.github.gcbond.openhc

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.usb.UsbManager
import android.os.Build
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
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.audio.MicPermission
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.connection.Notice
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.connection.Step
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.identity.IdentityResolution
import io.github.gcbond.openhc.input.MediaKeys
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.platform.net.VpnConsent
import io.github.gcbond.openhc.projection.ProjectionView
import io.github.gcbond.openhc.settings.AppSettings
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
    private lateinit var projectionView: ProjectionView
    private lateinit var projectionWaitingText: TextView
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

    private var currentScreen = Screen.HOME
    private var projectionWireless = false

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        MediaKeys.onWindowKey(event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        MediaKeys.onWindowKey(event) || super.onKeyUp(keyCode, event)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = AppSettings(this)
        val identity = IdentityLoader.load(this)

        buildViews(identity)
        observeState()

        if (savedInstanceState == null) handleLaunch(intent)
    }

    private fun buildViews(identity: IdentityLoader.Result) {
        flipper = ViewFlipper(this).apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        }
        setContentView(flipper)

        // HOME screen
        val homeScroll = ScrollView(this)
        val homeLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val titleText = TextView(this).apply {
            text = getString(R.string.app_name)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(8))
        }
        val taglineText = TextView(this).apply {
            text = getString(R.string.home_tagline)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(0x99FFFFFF.toInt())
            setPadding(0, 0, 0, dp(24))
        }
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
        // Wired section
        val wiredTitle = TextView(this).apply {
            text = "有线连接"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(Color.WHITE)
            setPadding(0, dp(16), 0, dp(8))
        }
        wiredStatusText = TextView(this).apply {
            text = getString(R.string.hint_idle)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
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
            setOnClickListener { requestStart(StartKind.START) }
        }
        wiredStopBtn = Button(this).apply {
            text = getString(R.string.action_stop)
            visibility = View.GONE
            setOnClickListener { controller.stop() }
        }
        homeLayout.addView(titleText)
        homeLayout.addView(taglineText)
        homeLayout.addView(wiredTitle)
        homeLayout.addView(wiredStatusText)
        homeLayout.addView(wiredPinText)
        homeLayout.addView(wiredStartBtn)
        homeLayout.addView(wiredStopBtn)

        // Wireless section
        val wirelessTitle = TextView(this).apply {
            text = "无线连接"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(Color.WHITE)
            setPadding(0, dp(24), 0, dp(8))
        }
        wirelessStatusText = TextView(this).apply {
            text = "点「开始」后用车机蓝牙扫码连接。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(0xCCFFFFFF.toInt())
            setPadding(0, 0, 0, dp(4))
        }
        // 蓝牙地址状态行——车友一眼能看到地址有没有找到
        btAddressStatusText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(0x99FFFFFF.toInt())
            setPadding(0, 0, 0, dp(4))
        }
        // 关键步骤记录区——实时积累，出问题截图就能看到全过程
        statusHistoryText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(0xAAFFD700.toInt())
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setBackgroundColor(0x33FFFFFF)
            text = ""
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
            setOnClickListener { wirelessStart.start() }
        }
        wirelessStopBtn = Button(this).apply {
            text = getString(R.string.action_stop)
            visibility = View.GONE
            setOnClickListener { wireless.stop() }
        }
        homeLayout.addView(wirelessTitle)
        homeLayout.addView(wirelessStatusText)
        homeLayout.addView(btAddressStatusText)
        homeLayout.addView(wirelessPinText)
        homeLayout.addView(wirelessQrImage)
        homeLayout.addView(wirelessStartBtn)
        homeLayout.addView(wirelessStopBtn)
        homeLayout.addView(statusHistoryText)

        // Settings button
        settingsBtn = Button(this).apply {
            text = getString(R.string.action_settings)
            setOnClickListener { showScreen(Screen.SETTINGS) }
        }
        val diagBtn = Button(this).apply {
            text = "诊断"
            setOnClickListener { showDiagnostics() }
        }
        homeLayout.addView(settingsBtn)
        homeLayout.addView(diagBtn)
        homeScroll.addView(homeLayout)
        flipper.addView(homeScroll, 0)

        // PROJECTION screen
        val projLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        projectionView = ProjectionView(this).apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            fullScreen = settings.fullScreen
            onInput = { input -> sendProjectionInput(input) }
        }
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
        flipper.addView(projLayout, 1)

        // SETTINGS screen
        val settingsScroll = ScrollView(this)
        val settingsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val settingsTitleView = TextView(this).apply {
            text = getString(R.string.settings_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(16))
        }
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
        val backBtn = Button(this).apply {
            text = getString(R.string.action_back)
            setOnClickListener { showScreen(Screen.HOME) }
        }
        settingsLayout.addView(settingsTitleView)
        settingsLayout.addView(settingsHint)
        settingsLayout.addView(fullscreenToggle)
        settingsLayout.addView(settingsBtInfo)
        settingsLayout.addView(btInput)
        settingsLayout.addView(btSave)
        settingsLayout.addView(backBtn)
        settingsScroll.addView(settingsLayout)
        flipper.addView(settingsScroll, 2)

        // DIAGNOSTICS screen
        val diagScroll = ScrollView(this)
        val diagLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        diagTitleView = TextView(this).apply {
            text = "诊断信息"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(12))
        }
        diagTextView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(0xDDDDDDDD.toInt())
            typeface = android.graphics.Typeface.MONOSPACE
            text = "点下方按钮生成诊断报告…"
        }
        val diagGenBtn = Button(this).apply {
            text = "生成诊断报告"
            setOnClickListener { diagTextView.text = buildDiagnosticReport() }
        }
        val diagExportBtn = Button(this).apply {
            text = "导出日志到文件"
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
        val diagBackBtn = Button(this).apply {
            text = getString(R.string.action_back)
            setOnClickListener { showScreen(Screen.HOME) }
        }
        diagLayout.addView(diagTitleView)
        diagLayout.addView(diagGenBtn)
        diagLayout.addView(diagExportBtn)
        diagLayout.addView(diagTextView)
        diagLayout.addView(diagBackBtn)
        diagScroll.addView(diagLayout)
        flipper.addView(diagScroll, 3)
    }

    private lateinit var diagTitleView: TextView
    private lateinit var diagTextView: TextView

    private fun showDiagnostics() {
        diagTextView.text = "正在生成诊断报告…"
        showScreen(Screen.DIAGNOSTICS)
        // 后台生成报告（读日志文件 + flush 可能耗时）
        lifecycleScope.launch {
            val report = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                buildDiagnosticReport()
            }
            diagTextView.text = report
        }
    }

    private fun buildDiagnosticReport(): String {
        val sb = StringBuilder()
        val s = controller.state.value
        val w = wireless.state.value
        sb.appendLine("═══ 系统信息 ═══")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("型号: ${Build.MANUFACTURER} / ${Build.MODEL}")
        sb.appendLine("固件: ${Build.DISPLAY}")
        sb.appendLine("内核: ${System.getProperty("os.version")}")
        sb.appendLine()
        sb.appendLine("═══ 应用信息 ═══")
        sb.appendLine("版本: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        sb.appendLine("构建: ${BuildConfig.BUILD_ID}")
        sb.appendLine("连接参数: ${if (IdentityLoader.load(this) is IdentityLoader.Result.Loaded) "已带" else "缺"}")
        sb.appendLine()
        sb.appendLine("═══ Root (ExtraUtilsService) ═══")
        sb.appendLine("（见下方日志：root 命令执行结果）")
        sb.appendLine()
        sb.appendLine("═══ 蓝牙地址 ═══")
        sb.appendLine("探测结果: ${cachedBtAddress ?: "未找到（需要手填）"}")
        sb.appendLine("手填地址: ${settings.manualBluetoothAddress ?: "无"}")
        sb.appendLine()
        sb.appendLine("═══ 有线连接状态 ═══")
        sb.appendLine("阶段: ${s.phase}")
        sb.appendLine("步骤: ${s.step}")
        sb.appendLine("连接码: ${s.pinCode ?: "无"}")
        sb.appendLine("视频: ${if (s.video != null) "${s.video.width}x${s.video.height}@${s.video.fps}fps" else "无"}")
        sb.appendLine("第一帧: ${s.firstFrame}")
        sb.appendLine("通知: ${s.notice}")
        sb.appendLine("尝试次数: ${s.attempt}")
        sb.appendLine()
        sb.appendLine("═══ 无线连接状态 ═══")
        sb.appendLine("阶段: ${w.phase}")
        sb.appendLine("步骤: ${w.step}")
        sb.appendLine("二维码: ${if (w.qrCode != null) "已显示" else "无"}")
        sb.appendLine("通知: ${w.notice}")
        sb.appendLine()
        sb.appendLine("═══ 最近日志（过滤后最多500行）═══")
        sb.appendLine(readRecentLogs(500))
        return sb.toString()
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
                "SurfaceView: updateWindow",
                "Surface: setBuffersDimensions",
                "Surface: setBuffersGeometry",
                "OpenGLRenderer: Flushing caches",
                "OpenGLRenderer: initEGL",
                "NotificationManager: notify",
                "InputMethodManager",
                "SettingsInterface: NoSetting",
                "FeatureProxyBase",
                "art:",
                "dalvikvm:",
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
                        if (!projectionWireless) updateWiredState(state)
                    }
                }
                launch {
                    controller.decoder.collect { decoder ->
                        if (!projectionWireless) projectionView.attachDecoder(decoder)
                    }
                }
                launch {
                    controller.touchResets.collect { projectionView.resetTouches() }
                }
                launch {
                    wireless.state.collect { wState ->
                        updateWirelessState(wState)
                        if (wState.phase == WirelessPhase.PROJECTING) {
                            projectionWireless = true
                            projectionView.attachDecoder(wireless.decoder.value)
                            if (currentScreen != Screen.PROJECTION) showScreen(Screen.PROJECTION)
                        } else if (projectionWireless && wState.phase != WirelessPhase.PROJECTING) {
                            projectionWireless = false
                            projectionView.attachDecoder(null)
                            showScreen(Screen.HOME)
                        }
                    }
                }
                launch {
                    wireless.decoder.collect { decoder ->
                        if (projectionWireless) projectionView.attachDecoder(decoder)
                    }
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
        if (state.phase == Phase.PROJECTING && state.videoWidth > 0) {
            projectionView.setVideoSize(state.videoWidth, state.videoHeight)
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
            system != null -> "蓝牙地址：$system（自动探测）✓"
            !manual.isNullOrBlank() -> "蓝牙地址：$manual（手填）"
            btProbeDone -> "蓝牙地址：未找到 ⚠（请确保蓝牙已开）"
            else -> "蓝牙地址：探测中…"
        }
        if (::settingsBtInfo.isInitialized) {
            settingsBtInfo.text = when {
                !manual.isNullOrBlank() -> "车机蓝牙地址: $manual（手动）"
                system != null -> "车机蓝牙地址: $system（系统）"
                btProbeDone -> "车机蓝牙地址: 未找到。请确保蓝牙已开后点无线开始"
                else -> "车机蓝牙地址: 探测中…"
            }
        }
    }

    private val statusHistory = mutableListOf<String>()
    private var lastWirelessPhase: WirelessPhase? = null

    private fun updateWirelessState(state: WirelessUiState) {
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
                val bmp = generateQrCode(state.qrCode, dp(240))
                if (bmp != null) {
                    setImageBitmap(bmp)
                    visibility = View.VISIBLE
                }
            } else {
                visibility = View.GONE
            }
        }
        val active = state.phase != WirelessPhase.IDLE
        wirelessStartBtn.visibility = if (active) View.GONE else View.VISIBLE
        wirelessStopBtn.visibility = if (active) View.VISIBLE else View.GONE
        if (state.phase == WirelessPhase.PROJECTING && state.projection.videoWidth > 0) {
            projectionView.setVideoSize(state.projection.videoWidth, state.projection.videoHeight)
        }

        // 关键步骤记录：状态变化时追加一行
        if (state.phase != lastWirelessPhase) {
            val time = android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis())
            val msg = when (state.phase) {
                WirelessPhase.IDLE -> if (state.notice != null) "✗ ${formatWirelessNotice(state.notice).take(60)}" else null
                WirelessPhase.PREPARING -> "▶ 准备中…"
                WirelessPhase.WAITING_FOR_SCAN -> "✓ 二维码已显示（连接码 ${state.pinCode ?: "?"}）"
                WirelessPhase.CONNECTING -> "▶ 手机已扫码，连接中…"
                WirelessPhase.PROJECTING -> "✓ 投屏成功！"
                WirelessPhase.STOPPING -> "▶ 断开中…"
            }
            if (msg != null) {
                statusHistory.add("[$time] $msg")
                if (statusHistory.size > 10) statusHistory.removeAt(0)
                statusHistoryText.text = statusHistory.joinToString("\n")
            }
            lastWirelessPhase = state.phase
        }
    }

    private fun phaseText(state: ConnectionUiState): String {
        val phaseStr = when (state.phase) {
            Phase.IDLE -> if (state.notice != null) noticeText(state.notice) else getString(R.string.hint_idle)
            Phase.PREPARING -> getString(R.string.hint_preparing)
            Phase.WAITING_FOR_PHONE -> getString(R.string.hint_waiting_for_phone)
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
        WirelessPhase.IDLE -> if (state.notice != null) formatWirelessNotice(state.notice) else "点「开始」后用车机蓝牙扫码连接。"
        WirelessPhase.PREPARING -> "正在准备：探测蓝牙地址、开启热点、开蓝牙监听…"
        WirelessPhase.WAITING_FOR_SCAN -> "二维码已显示，请用手机扫码连接\n连接码：${state.pinCode ?: "?"}"
        WirelessPhase.CONNECTING -> "手机已扫码，正在连接…\n${wirelessStepDetail(state.step)}"
        WirelessPhase.PROJECTING -> "HiCar 投屏中"
        WirelessPhase.STOPPING -> "正在断开…"
    }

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
        if (projectionWireless) wireless.sendInput(input) else controller.sendInput(input)
    }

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
    }

    override fun onBackPressed() {
        if (currentScreen != Screen.HOME) {
            showScreen(Screen.HOME)
        } else {
            super.onBackPressed()
        }
    }

    override fun onStart() {
        super.onStart()
        wireless.onAppForeground()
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !settings.notificationPermissionAsked &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            settings.notificationPermissionAsked = true
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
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
    }
}
