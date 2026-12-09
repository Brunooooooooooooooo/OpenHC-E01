package io.github.gcbond.openhc.platform.usb

import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.wifi.E01RootShell

/**
 * 两个车主 USB 口的「充电模式」（2026-12-09，做法来自 06Link 项目）。
 *
 * E01 的每个 USB 口有一个开关：
 * - 数据口（usb2，集线器 2 号口）：`/sys/class/host_peripheral/charging_mode`
 * - 另一个口（usb1，集线器 4 号口）：`/sys/class/otg_peripheral/charging_mode`
 * 值有三种：`dcp`（只充电）、`cdp`（带数据的充电）、`sdp`（普通数据口）。
 *
 * 车机原厂的策略会在手机插上后把口切到 `dcp`，手机就从 USB 总线上消失。以前遇到这种情况只能断电再上电、
 * 再让车主把手机拔掉重插；这里改成：发现是 `dcp` 就写回 `cdp`，连接结束后把原来的值写回去。
 * 这台车（ICON）上还没验证过写 `cdp` 有没有用，所以只作为「断电再上电」之前的第一步，后面的步骤照旧。
 */
object E01UsbChargeMode {
    private const val TAG = "OpenHC-UsbMode"
    const val DATA_PORT_NODE = "/sys/class/host_peripheral/charging_mode"
    const val OTHER_PORT_NODE = "/sys/class/otg_peripheral/charging_mode"
    private const val READ_COMMAND = "cat $DATA_PORT_NODE 2>&1; echo -; cat $OTHER_PORT_NODE 2>&1"
    private val KNOWN = setOf("dcp", "cdp", "sdp")

    /** 改写之前记下的原值，连接结束后写回去；没改过为 null。 */
    @Volatile
    private var original: Pair<String, String>? = null

    /** 写过几次（一次连接里最多 3 次，和 06Link 一样留有余量）。 */
    @Volatile
    private var writes = 0

    class Reading(val dataPort: String?, val otherPort: String?) {
        fun describe(): String =
            "USB 充电模式：数据口（usb2）=${name(dataPort)}；另一个口（usb1）=${name(otherPort)}"

        private fun name(v: String?) = when (v) {
            "dcp" -> "dcp（只充电）"
            "cdp" -> "cdp（带数据的充电）"
            "sdp" -> "sdp（普通数据口）"
            null -> "读不到"
            else -> "$v（不认识）"
        }
    }

    /** 读两个口的值。没有 root 通道返回 null。 */
    fun read(): Reading? {
        if (!E01RootShell.isAvailable()) return null
        val (rc, out) = try {
            E01RootShell.execute(READ_COMMAND)
        } catch (e: RuntimeException) {
            Log.w(TAG, "读 USB 充电模式出错：${e.javaClass.simpleName}：${e.message}")
            return null
        } ?: return null
        if (rc == null) return null
        val parts = out.split("-", limit = 2).map { it.trim().lines().filter { l -> l.isNotBlank() }.lastOrNull()?.trim() ?: "" }
        val data = parts.getOrNull(0)?.takeIf { it in KNOWN }
        val other = parts.getOrNull(1)?.takeIf { it in KNOWN }
        return Reading(data, other)
    }

    /**
     * 数据口是「只充电」时改回「带数据的充电」。返回给日志看的一句；不用改、或改不了时也说明原因。
     */
    fun toDataMode(): String {
        val reading = read() ?: return "充电模式：读不到（没有 root 通道）"
        val mode = reading.dataPort
        if (mode == null) return "充电模式：数据口的开关读出来不是 dcp / cdp / sdp，不动它"
        if (mode != "dcp") return "充电模式：数据口是 $mode，本来就是带数据的，不用改"
        if (writes >= 3) return "充电模式：数据口又变成了只充电，这次连接里已经改过 $writes 次，不再改"
        if (original == null) original = "dcp" to (reading.otherPort ?: "")
        val (rc, out) = E01RootShell.execute("echo cdp > $DATA_PORT_NODE; cat $DATA_PORT_NODE") ?: return "充电模式：改写后通道没有返回"
        writes++
        val after = out.trim()
        return if (rc == 0 && after.startsWith("cdp")) {
            Log.i(TAG, "数据口的充电模式从 dcp（只充电）改回 cdp（带数据的充电），第 $writes 次")
            "充电模式：数据口是 dcp（只充电），已改回 cdp（带数据的充电）（第 $writes 次）"
        } else {
            Log.w(TAG, "改写充电模式没有生效：rc=$rc，读回来 $after")
            "充电模式：数据口是 dcp（只充电），改写没有生效（rc=$rc，读回来「${after.take(40)}」）"
        }
    }

    /** 连接结束后把改过的值写回去。没改过什么都不做。 */
    fun restore() {
        val saved = original ?: return
        original = null
        writes = 0
        val r = try {
            E01RootShell.execute("echo ${saved.first} > $DATA_PORT_NODE; cat $DATA_PORT_NODE")
        } catch (e: RuntimeException) {
            Log.w(TAG, "恢复充电模式出错：${e.javaClass.simpleName}：${e.message}")
            return
        } ?: return
        Log.i(TAG, "数据口的充电模式写回 ${saved.first}：${r.second.trim().take(20)}")
    }
}
