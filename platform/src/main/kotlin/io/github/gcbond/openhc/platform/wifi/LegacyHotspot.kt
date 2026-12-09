package io.github.gcbond.openhc.platform.wifi

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import java.util.Random

/**
 * 车机热点的频段选择（2026-12-09，试验）：车主要不要 5 GHz。应用启动时和改设置时由设置写进来，默认关。
 */
object HotspotBand {
    /** 5 GHz 的信道（这台 ROM 的热点配置里 channel = 149 就是 5 GHz，0 是自动选）。 */
    const val CHANNEL_5_GHZ = 149

    @Volatile
    var fiveGhz: Boolean = false
}/**
 * 安卓 8.0 以下（E01 是 5.1）的车机热点控制。
 *
 * 系统的 `startLocalOnlyHotspot` 要安卓 8.0；这台车机能用的两条路：
 * - 反射 `WifiManager.setWifiApEnabled(config, true)`（安卓 5.1 上是系统隐藏接口，反射可调）；
 * - 反射被拒时，经 [E01RootShell]（ExtraUtilsService root）执行 `/system/bin/service call wifi <code> i32 0 i32 1`，
 *   直接在 Binder 层开热点——但这条路传不了配置，用的是车机保存的热点配置（SSID/口令要从系统读回来）。
 *
 * MT6735 单射频：station（WiFi 客户端）和 AP（热点）互斥，开热点前要先关 WiFi。
 *
 * 验证：调用后轮询 `getWifiApState`（隐藏接口，反射）等它进入 enabled；超时算失败。
 * 状态值跟 DiPlay-Geely-E01 在星瑞 E01 上核对过的一组：10=disabling, 11=disabled, 12=enabling, 13=enabled。
 */
@SuppressLint("WifiManagerPotentialLeak", "MissingPermission")
internal class LegacyHotspotController(context: Context, private val wifi: WifiManager?) {

    private val app = context.applicationContext ?: context

    class Config(val ssid: String, val passphrase: String, val band: Int)

    /** 老系统没有 LocalOnlyHotspotReservation，用这个占位交给 [LocalHotspotOwner] 的流程。 */
    class Reservation(val config: Config)

    sealed class StartResult {
        class Started(val config: Config, val viaRoot: Boolean, val note: String) : StartResult()
        class Failed(val reason: String) : StartResult()
    }

    private val setApEnabled: (WifiConfiguration?, Boolean) -> Boolean? by lazy {
        val method = try {
            wifi?.javaClass?.getMethod(
                "setWifiApEnabled",
                WifiConfiguration::class.java,
                Boolean::class.javaPrimitiveType,
            )
        } catch (_: Throwable) {
            null
        }
        if (method == null) {
            { _, _ -> null }
        } else {
            { config, enable ->
                try {
                    @Suppress("DEPRECATION")
                    method.invoke(wifi, config, enable) as? Boolean
                } catch (_: Throwable) {
                    null
                }
            }
        }
    }

    private val getApState: () -> Int? by lazy {
        val method = try {
            wifi?.javaClass?.getMethod("getWifiApState")
        } catch (_: Throwable) {
            null
        }
        if (method == null) {
            { null }
        } else {
            {
                try {
                    @Suppress("DEPRECATION")
                    (method.invoke(wifi) as? Int)
                } catch (_: Throwable) {
                    null
                }
            }
        }
    }

    private val getApConfiguration: () -> WifiConfiguration? by lazy {
        val method = try {
            wifi?.javaClass?.getMethod("getWifiApConfiguration")
        } catch (_: Throwable) {
            null
        }
        if (method == null) {
            { null }
        } else {
            {
                try {
                    @Suppress("DEPRECATION")
                    method.invoke(wifi) as? WifiConfiguration
                } catch (_: Throwable) {
                    null
                }
            }
        }
    }

    /** 5 GHz 的信道（这台 ROM 的热点配置里 channel = 149 就是 5 GHz，0 是自动选）。 */

    /** 车主要不要 5 GHz（设置里的「热点用 5 GHz」，由应用启动时和改设置时写进来）。默认关。 */

    /** 车机保存的热点配置里现在的信道；读不出为 null。 */
    private fun savedChannel(): Int? {
        val saved = getApConfiguration() ?: return null
        return try {
            WifiConfiguration::class.java.getField("channel").getInt(saved)
        } catch (_: Throwable) {
            null
        }
    }

    /** 车机保存的热点配置复制一份，只改信道。 */
    private fun savedWithChannel(channel: Int): WifiConfiguration? {
        val saved = getApConfiguration() ?: return null
        val copy = WifiConfiguration(saved)
        for (name in listOf("channel", "apChannel")) {
            try {
                WifiConfiguration::class.java.getField(name).setInt(copy, channel)
            } catch (_: Throwable) {
            }
        }
        try {
            WifiConfiguration::class.java.getField("apBand").setInt(copy, if (channel == 0) 0 else 1)
        } catch (_: Throwable) {
        }
        return copy
    }

    /** 开热点。照搬 DiPlay-Geely-E01：传 null 配置，用车机保存的热点，不创建随机 SSID。 */
    fun start(): StartResult {
        if (wifi == null) return StartResult.Failed("拿不到系统的 WiFi 服务")
        val stationOff = disableStation()
        if (!stationOff) return StartResult.Failed("车机 WiFi 关不掉（单射频要先关 WiFi 才能开热点）")
        // 2026-12-09（06Link 的做法）：要 5 GHz 时，把车机保存的热点配置复制一份、把信道改成 149 再开；
        // 开不起来就回到下面的 2.4 GHz。关掉开关后再开热点，会把信道写回 0（自动）。
        val channelWanted = if (HotspotBand.fiveGhz) HotspotBand.CHANNEL_5_GHZ else 0
        val channelSaved = savedChannel()
        if (channelSaved != null && channelSaved != channelWanted) {
            val config = savedWithChannel(channelWanted)
            if (config != null) {
                val accepted = setApEnabled(config, true)
                if (accepted == true && waitApEnabled(AP_WAIT_MILLIS)) {
                    val saved = readSavedConfig()
                        ?: return StartResult.Failed("热点开起了但读不出车机保存的热点名称和口令")
                    markStartedByUs()
                    val now = savedChannel()
                    val what = if (channelWanted == 0) "自动选信道" else "信道 $channelWanted（5 GHz）"
                    return StartResult.Started(saved, viaRoot = false, note = "热点请求用${what}，配置里的信道现在是 $now")
                }
                io.github.gcbond.openhc.platform.log.Log.w("OpenHC-Hotspot", "热点改成信道 $channelWanted 没有开起来（accepted=$accepted），回到原来的办法")
            }
        }
        // DiPlay 方案：传 null 给 setWifiApEnabled，系统用车机保存的热点配置。
        // 不创建随机 SSID——车机自己的热点配置在车机设置里已经配好了。
        setApEnabled(null, true)?.let { accepted ->
            if (accepted && waitApEnabled(AP_WAIT_MILLIS)) {
                // 开好后读回车机保存的热点配置，拿 SSID 和口令给二维码用。
                val saved = readSavedConfig()
                    ?: return StartResult.Failed("热点开起了但读不出车机保存的热点名称和口令")
                markStartedByUs()
                return StartResult.Started(saved, viaRoot = false, note = "反射 setWifiApEnabled(null)（车机保存的热点）")
            }
        }
        // 反射被拒或没等到 enabled：走 root service call（同样用车机保存的配置）
        val code = E01RootShell.wifiApTransactionCode() ?: return StartResult.Failed(
            "setWifiApEnabled 反射失败，且拿不到 setWifiApEnabled 的 Binder 事务码（root 兜底用不了）",
        )
        val (rc, body) = E01RootShell.hotspotServiceCall(code, enable = true)
        if (rc != 0) return StartResult.Failed("root 开热点失败（rc=$rc）：${body.take(120)}")
        if (!waitApEnabled(AP_WAIT_MILLIS)) return StartResult.Failed("root 收到了热点指令，但 ${AP_WAIT_MILLIS / 1000} 秒内热点没有起来")
        val saved = readSavedConfig()
            ?: return StartResult.Failed("root 开起了车机保存的热点，但读不出它的名称和口令")
        markStartedByUs()
        return StartResult.Started(saved, viaRoot = true, note = "root service call（车机保存的热点配置）")
    }

    /**
     * 热点是本应用开的这件事记到配置里：它是系统级设置，进程没了（退出、被收掉）不会自己关，
     * 下次启动或退出前由 [LegacyHotspotCleanup] 看着这个记号关掉。车友自己在车机设置里开的热点不记、不动。
     */
    private fun markStartedByUs() {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, true).apply()
    }

    /** 关热点。关闭时也顺手把本机自己的热点配置清掉的要求没有：系统保存的配置不动。 */
    fun disable(config: Config?) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, false).apply()
        if (wifi == null) return
        // 反射关：传当次用的配置；没有就自己生成一个占位（系统只看 enable=false）。
        val wifiConfig = (config ?: ownConfig()).toWifiConfiguration()
        runCatching { setApEnabled(wifiConfig, false) }
        // 反射没关掉时走 root。
        val code = E01RootShell.wifiApTransactionCode() ?: return
        if (apEnabled()) E01RootShell.hotspotServiceCall(code, enable = false)
    }

    private fun ownConfig(): Config {
        val random = Random()
        val ssid = "OpenHC-" + (1000 + random.nextInt(9000))
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val passphrase = buildString { repeat(10) { append(chars[random.nextInt(chars.length)]) } }
        return Config(ssid, passphrase, band = 0) // 2.4 GHz：MT6735 的 AP 只稳 2.4G
    }

    private fun Config.toWifiConfiguration(): WifiConfiguration = WifiConfiguration().apply {
        @Suppress("DEPRECATION")
        SSID = "\"$ssid\""
        @Suppress("DEPRECATION")
        preSharedKey = "\"$passphrase\""
        @Suppress("DEPRECATION")
        allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
        // 隐藏字段 apBand/apChannel：设置失败不影响（系统用默认频段）。
        try {
            javaClass.getField("apBand").setInt(this, band)
            javaClass.getField("apChannel").setInt(this, 0)
        } catch (_: Throwable) {
        }
    }

    private fun readSavedConfig(): Config? {
        val saved = getApConfiguration() ?: return null
        @Suppress("DEPRECATION")
        val ssid = saved.SSID?.trim('"')?.takeIf { it.isNotEmpty() } ?: return null
        @Suppress("DEPRECATION")
        val passphrase = saved.preSharedKey?.trim('"').orEmpty()
        val band = try {
            javaClass.getField("apBand").getInt(saved)
        } catch (_: Throwable) {
            0
        }
        return Config(ssid, passphrase, band)
    }

    /** 关 station（单射频互斥）。等待它真的关上，最多约 2 秒。 */
    private fun disableStation(): Boolean {
        val enabled = try {
            wifi?.isWifiEnabled
        } catch (_: RuntimeException) {
            null
        }
        if (enabled == false) return true
        // E01 适配：不用 setWifiEnabled(false) —— MT6735 CONSYS 组合芯片上 WiFi 和蓝牙共享芯片，
        // 直接调 API 关 WiFi 可能连带把蓝牙也搞挂（实测：OpenHC 运行后车机蓝牙无法打开，重启才恢复）。
        // 改用 root 命令 svc wifi disable，DiPlay-Geely-E01 同平台验证过这个方式不影响蓝牙。
        val rootOff = E01RootShell.isAvailable() &&
            E01RootShell.execute("/system/bin/svc wifi disable", 3_000L).first == 0
        if (rootOff) {
            return waitForStationOff()
        }
        // root 不可用或命令超时：不退回 setWifiEnabled(false)（CONSYS 芯片会挂蓝牙）。
        // 直接返回 true 继续开热点——MT6735 单射频，开 AP 时系统会自动关 station。
        // 如果系统不自动关，setWifiApEnabled 会返回 false，走 root 兜底。
        Log.w("OpenHC-Hotspot", "svc wifi disable 不可用，直接尝试开热点")
        return true
    }

    private fun waitForStationOff(): Boolean {
        var waited = 0
        while (waited < STATION_WAIT_MILLIS) {
            Thread.sleep(200)
            waited += 200
            if (wifi?.isWifiEnabled == false) return true
        }
        return wifi?.isWifiEnabled == false
    }

    /** 等热点进入 enabled（状态值 13）。E01 的固件状态值跟标准安卓一致（DiPlay 实测）。 */
    private fun waitApEnabled(timeoutMillis: Long): Boolean {
        var waited = 0L
        while (waited < timeoutMillis) {
            if (apEnabled()) return true
            Thread.sleep(AP_POLL_MILLIS)
            waited += AP_POLL_MILLIS
        }
        return apEnabled()
    }

    fun apEnabled(): Boolean = getApState() == AP_STATE_ENABLED

    private companion object {

        const val AP_STATE_ENABLED = 13
        const val AP_POLL_MILLIS = 300L
        const val AP_WAIT_MILLIS = 12_000L
        const val STATION_WAIT_MILLIS = 2_000
        const val PREFS = "openhc-hotspot"
        const val KEY_ON = "startedByUs"
    }
}

/**
 * 把本应用上次开的老式热点关掉（退出、重启应用前，和应用每次启动时调）。
 * 老式热点是系统级设置，进程没了不会自己关，车机 WiFi 也回不来；只关记号说明是本应用开的那个，
 * 车友自己在车机设置里开的热点不动。返回 true 表示这次真的关了。会在调用线程上阻塞最多一两秒（root 兜底时更久），别在主线程调。
 */
object LegacyHotspotCleanup {
    fun disableIfStartedByUs(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val prefs = app.getSharedPreferences("openhc-hotspot", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("startedByUs", false)) return false
        val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val controller = LegacyHotspotController(app, wifi)
        val on = controller.apEnabled()
        if (on) controller.disable(null)
        prefs.edit().putBoolean("startedByUs", false).apply()
        return on
    }
}

/** 安卓版本检查用；放在文件级避免每个调用点都写。 */
internal val isLegacyHotspotSystem: Boolean
    get() = true // 本应用只给 E01（安卓 5.1）：安卓 8.0 起的「本地热点」没有，一律是老式热点。
