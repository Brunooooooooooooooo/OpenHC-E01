package io.github.gcbond.openhc.platform.usb

import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.wifi.E01RootShell

/**
 * E01：盯着 USB 口的供电开关和内核里的 USB 设备树，一有变化就记一笔（没变化不记）。
 *
 * 2026-11-29 实车：车机频繁弹「USB接口过电流」，之后口只充电不认设备，但每次导出时插拔早就过去了，看不出是
 * 哪一刻、插的那一下触发的。这台车的内核日志读不出来（dmesg 是空的），只能自己每 2 秒看一次：
 * - `/sys/class/otg_peripheral/power`、`/sys/class/host_peripheral/power`：两个车主口（usb1、usb2）的 5V 供电开关。车机的
 *   「USB过电保护」断/放的就是它（原车 `extra_utils` 的 USBProtectDevice 往这两个节点写值）。`otg_state` 开关在过流、
 *   屏蔽的整个过程一直是 1，不再看它；
 * - `/sys/bus/usb/devices` 下的每个设备目录：设备树，谁挂上了、谁掉了。车机内部集线器 1-1（0424:4715）上：
 *   1-1.1 = TBox，1-1.2 = 346d:5678（内部设备，开机就在），1-1.3 = RNDIS，1-1.5 = 0424:4940 集线器；
 *   车主能插的两个口是 1-1 的 4 号口（厂商叫 usb1，地址 1-1.4）和 2 号口（厂商叫 usb2，地址 1-1.2 下换设备）。
 *   外接集线器或手机直接插上时会以 `1-1.4…` 或 `1-1.5.N` 出现（[plugged]）。
 * 每 2 秒两条 root 命令，各十几毫秒。
 */
object E01UsbWatch {
    private const val TAG = "OpenHC-E01UsbWatch"
    private const val PERIOD_MILLIS = 2_000L

    /** 暂停期间多久看一次有没有恢复。 */
    private const val PAUSE_POLL_MILLIS = 30_000L

    /** 两个车主口的 5V 供电开关（`extra_utils` 的 USBProtectDevice 写的就是这两个节点；usb1 = 4 号口，usb2 = 2 号口）。 */
    private const val POWER_COMMAND =
        "echo \"usb1(otg_peripheral)=\$(cat /sys/class/otg_peripheral/power 2>&1) usb2(host_peripheral)=\$(cat /sys/class/host_peripheral/power 2>&1)\""

    @Volatile
    private var started = false

    /** 最近一次看到的设备树（每行：地址 厂商:产品 产品名）；还没看过时为 null。 */
    @Volatile
    var tree: List<String>? = null
        private set

    /** 车机熄屏 / 关机时置 true：巡检不再发 root 命令（停车后每 2 秒两条命令、进程一直在跑）；亮屏后恢复。 */
    @Volatile
    var paused: Boolean = false

    private val PLUGGED = Regex("^1-1\\.4(\\s|\\.)|^1-1\\.(2|4|5)\\.\\d")

    /**
     * 车主能插的口上现在认出来的设备：直接插在 4 号口的（`1-1.4`）和挂在 2、4、5 号口下面集线器里的（`1-1.N.M`）。
     * 插着集线器和手机时这里是空的，就是车机内核根本没看到它们（线不通、集线器没上游供电，或口被过电保护屏蔽了）。
     */
    fun plugged(): List<String> = tree.orEmpty().filter { PLUGGED.containsMatchIn(it) }

    fun start() {
        if (started) return
        started = true
        Thread({
            var lastState: String? = null
            var lastTree: List<String>? = null
            while (true) {
                try {
                    if (paused) {
                        Thread.sleep(PAUSE_POLL_MILLIS)
                        continue
                    }
                    val state = E01RootShell.execute(POWER_COMMAND).second.trim()
                    if (state != lastState) {
                        Log.i(TAG, "车主口供电开关（过电保护断/放的就是它）：${lastState ?: "？"} → ${state.ifEmpty { "读不到" }}")
                        lastState = state
                    }
                    val tree = E01RootShell.execute(TREE_COMMAND).second.lines().map { it.trim() }.filter { it.isNotEmpty() }.sorted()
                    val before = lastTree
                    if (before != null && before != tree) {
                        val added = tree - before
                        val removed = before - tree
                        Log.i(TAG, "USB 设备树变了：挂上 ${added.size} 个${if (removed.isEmpty()) "" else "，掉 ${removed.size} 个"}")
                        for (line in removed) Log.i(TAG, "  掉了: $line")
                        for (line in added) Log.i(TAG, "  挂上: $line")
                    } else if (before == null) {
                        Log.i(TAG, "USB 设备树（现在 ${tree.size} 个）: ${tree.joinToString(" | ")}")
                    }
                    lastTree = tree
                    this.tree = tree
                } catch (e: RuntimeException) {
                    Log.w(TAG, "看 USB 状态出错：${e.javaClass.simpleName}：${e.message}")
                }
                try {
                    Thread.sleep(PERIOD_MILLIS)
                } catch (e: InterruptedException) {
                    return@Thread
                }
            }
        }, "OpenHC-E01UsbWatch").apply { isDaemon = true }.start()
    }

    /** 每个设备一行：地址 厂商:产品 产品名（读不到的略）。 */
    private const val TREE_COMMAND =
        "for f in /sys/bus/usb/devices/*; do case \"\$f\" in *:*) continue;; esac; echo \"\${f##*/} \$(cat \$f/idVendor 2>/dev/null):\$(cat \$f/idProduct 2>/dev/null) \$(cat \$f/product 2>/dev/null)\"; done"
}
