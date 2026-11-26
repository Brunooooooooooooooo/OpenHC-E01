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
import io.github.gcbond.openhc.wireless.WirelessUiState
import kotlinx.coroutines.launch
import java.util.Hashtable

class MainActivity : AppCompatActivity() {

    private enum class StartKind { START, USB_ATTACHED, BOOT }
    private enum class Screen { HOME, SETTINGS, PROJECTION, WIRELESS }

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
    private lateinit var wirelessPinText: TextView
    private lateinit var wirelessQrImage: ImageView
    private lateinit var wirelessStartBtn: Button
    private lateinit var wirelessStopBtn: Button
    private lateinit var settingsBtn: Button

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
            setPadding(0, 0, 0, dp(8))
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
        homeLayout.addView(wirelessPinText)
        homeLayout.addView(wirelessQrImage)
        homeLayout.addView(wirelessStartBtn)
        homeLayout.addView(wirelessStopBtn)

        // Settings button
        settingsBtn = Button(this).apply {
            text = getString(R.string.action_settings)
            setOnClickListener { showScreen(Screen.SETTINGS) }
        }
        homeLayout.addView(settingsBtn)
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
        val btAddress = DeviceInfo.systemBluetoothAddress()
        val manualAddress = settings.manualBluetoothAddress
        val btInfo = TextView(this).apply {
            text = when {
                !manualAddress.isNullOrBlank() -> "车机蓝牙地址: $manualAddress（手动）"
                btAddress != null -> "车机蓝牙地址: $btAddress（系统）"
                else -> "车机蓝牙地址: 没读到。无线连接必须手填（车机蓝牙设置里能看到）"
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
                btInfo.text = when {
                    !settings.manualBluetoothAddress.isNullOrBlank() ->
                        "车机蓝牙地址: ${settings.manualBluetoothAddress}（手动）"
                    else -> "车机蓝牙地址: ${btAddress ?: "没读到"}（系统）"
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
        settingsLayout.addView(btInfo)
        settingsLayout.addView(btInput)
        settingsLayout.addView(btSave)
        settingsLayout.addView(backBtn)
        settingsScroll.addView(settingsLayout)
        flipper.addView(settingsScroll, 2)
    }

    private fun observeState() {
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
        WirelessPhase.IDLE -> if (state.notice != null) state.notice.toString() else "点「开始」后用车机蓝牙扫码连接。"
        WirelessPhase.PREPARING -> "正在准备…"
        WirelessPhase.WAITING_FOR_SCAN -> "请用手机扫描二维码连接。"
        WirelessPhase.CONNECTING -> "正在连接…"
        WirelessPhase.PROJECTING -> "投屏中。"
        WirelessPhase.STOPPING -> "正在断开…"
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
        }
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
