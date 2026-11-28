package io.github.gcbond.openhc.platform.wifi

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import java.util.Random

/**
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

    /** 开热点。照搬 DiPlay-Geely-E01：传 null 配置，用车机保存的热点，不创建随机 SSID。 */
    fun start(): StartResult {
        if (wifi == null) return StartResult.Failed("拿不到系统的 WiFi 服务")
        val stationOff = disableStation()
        if (!stationOff) return StartResult.Failed("车机 WiFi 关不掉（单射频要先关 WiFi 才能开热点）")
        // DiPlay 方案：传 null 给 setWifiApEnabled，系统用车机保存的热点配置。
        // 不创建随机 SSID——车机自己的热点配置在车机设置里已经配好了。
        setApEnabled(null, true)?.let { accepted ->
            if (accepted && waitApEnabled(AP_WAIT_MILLIS)) {
                // 开好后读回车机保存的热点配置，拿 SSID 和口令给二维码用。
                val saved = readSavedConfig()
                    ?: return StartResult.Failed("热点开起了但读不出车机保存的热点名称和口令")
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
        return StartResult.Started(saved, viaRoot = true, note = "root service call（车机保存的热点配置）")
    }

    /** 关热点。关闭时也顺手把本机自己的热点配置清掉的要求没有：系统保存的配置不动。 */
    fun disable(config: Config?) {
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
        if (!rootOff) {
            // root 不可用或命令失败，退回 API 调用（车机蓝牙可能受影响，但至少热点能开）。
            return try {
                @Suppress("DEPRECATION")
                wifi?.setWifiEnabled(false) ?: return false
                waitForStationOff()
            } catch (_: RuntimeException) {
                false
            }
        }
        return waitForStationOff()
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

    private fun apEnabled(): Boolean = getApState() == AP_STATE_ENABLED

    private companion object {
        const val AP_STATE_ENABLED = 13
        const val AP_POLL_MILLIS = 300L
        const val AP_WAIT_MILLIS = 12_000L
        const val STATION_WAIT_MILLIS = 2_000
    }
}

/** 安卓版本检查用；放在文件级避免每个调用点都写。 */
internal val isLegacyHotspotSystem: Boolean
    get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.O
