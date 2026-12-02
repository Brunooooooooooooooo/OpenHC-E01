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

    /** 最近一次读到的供电开关状态（`usb1(otg_peripheral)=… usb2(host_peripheral)=…`）；连接调度判断「口被过电保护断着」用。 */
    @Volatile
    var powerState: String? = null
        private set

    /** 车机熄屏 / 关机时置 true：巡检不再发 root 命令（停车后每 2 秒两条命令、进程一直在跑）；亮屏后恢复。 */
    @Volatile
    var paused: Boolean = false

    /**
     * 过流保护断了口、而且断完没认出设备时自动「断电再上电」（见 [E01UsbProtect.powerCycle]）。
     * 2026-12-01 实车：过流后车主按「恢复 USB 口」，开关回到 on，插着的手机还是不认出——要掉一次电才重新认。
     * 供电开关在手机正常接入的那一刻也会读到 off（11-30 17:50:07，认出来后整个会话一直是 off），所以光看开关不行，
     * 要连着两轮都是 off、而且车主口上一个设备都没认出，才当过流处理。每次进程最多自动做 [MAX_AUTO_CYCLES] 次。
     */
    @Volatile
    var autoRecover: Boolean = true

    /** 这次进程里自动断电再上电做了几次。 */
    @Volatile
    var autoCycles: Int = 0
        private set

    /** 最近一次自动恢复的时刻（系统时间；0 表示没做过）。 */
    @Volatile
    var autoCycledAt: Long = 0L
        private set

    private const val MAX_AUTO_CYCLES = 3

    /** 开关的读数里 usb1 / usb2 有没有 power off。 */
    fun cutPorts(state: String): List<String> = listOfNotNull(
        "usb1".takeIf { USB1_CUT.containsMatchIn(state) },
        "usb2".takeIf { USB2_CUT.containsMatchIn(state) },
    )

    private val USB1_CUT = Regex("usb1\\(otg_peripheral\\)=\\S*(, )?power off")
    private val USB2_CUT = Regex("usb2\\(host_peripheral\\)=\\S*(, )?power off")

    /**
     * 这一行设备是不是挂在车主口上的（[plugged] 用）。设备树每行「地址 厂商:产品 …」：
     * - `1-1.2 xxx:xxx`：直接插在 usb2 上的（手机 12d1:107e 就是这样）——但内部设备 346d:5678 也在这，不算；
     * - `1-1.4 …` / `1-1.5 …`：usb1 直插 / 内部 USB2 控制器；
     * - `1-1.N.M`：挂在带供电集线器下面的。
     * 2026-12-01 之前的写法漏了 `1-1.2␠`（只认 1-1.4 带空格），于是 usb2 上的手机永远算「没认出」：恢复流程每次都走完三步、
     * 自动恢复把插手机那一瞬开关读 off 当成过流、断电切在枚举中间——那次「有时管用有时不管用」一半是它造成的。
     *
     * 2026-12-01 傍晚实车又改一处：`1-1.5 0424:4940 USB2 Controller Hub` 是车机内部的集线器，开机就在树上（17:44 没插任何东西
     * 时就有它）。之前把它算成「车主口上的设备」，于是 `plugged()` 永远不为空：「恢复 USB 口」每次都在第 1 步「认出 1 个」收工
     * （18:28 三次都是这样，手机其实根本没枚举），自动恢复也永远不触发。现在 1-1.5 上的 0424:4940 不算，1-1.5.N（外接集线器下面的）照算。
     *
     * 2026-12-02 星瑞 2021（E01，集线器是 04b8:0910，口是 1-1.1 U 盘 / 1-1.3 ZTE / 1-1.4 RNDIS，没有 1-1.2）：口位和 ICON 不一样，
     * 上面按口位的规则认不出插在那台车上的手机。加一条通用的：根集线器下任何一层挂着的华为 / 荣耀设备（12d1 / 339b）都算车主口上的手机。
     */
    private val PLUGGED = Regex(
        "^1-1\\.2(?=\\s|:|$)(?!\\s+346d:5678)|^1-1\\.4(?=\\s|:|$)(?!\\s+(1234:0005|19d2:|05c6:))|^1-1\\.5(?=\\s|:|$)(?!\\s+0424:4940)|^1-1\\.(2|4|5)\\.\\d|^1-1(\\.\\d+)+\\s+(12d1|339b):",
    )

    /** 这一行设备是不是挂在车主口上的（[plugged] 用）。 */
    fun isPlugged(line: String): Boolean = PLUGGED.containsMatchIn(line)

    /** 巡检线程之外看了一眼设备树（比如恢复之后）：记成最近一次看到的，界面和报告马上能用新结果。 */
    fun recordTree(tree: List<String>) {
        this.tree = tree
    }

    /** 应用上下文（恢复时解集线器小工具用）；没有就只做断电再上电，不做端口复位和重新探测。 */
    @Volatile
    private var appContext: android.content.Context? = null

    /** 这次进程里自动做过几次「重新探测集线器」：TBox 和车机网络会断几秒，自动只做 [MAX_AUTO_REPROBES] 次。 */
    @Volatile
    var autoReprobes: Int = 0
        private set

    private const val MAX_AUTO_REPROBES = 1

    /** 应用有连接在进行（等手机、握手中、投屏中）时为 true：这时候绝不做自动恢复（12-01 自动恢复的断电切断了两次正在进行的连接）。 */
    @Volatile
    var connectionBusy: Boolean = false

    /** 车主上一次按「恢复 USB 口」的时间：之后 [MANUAL_LOCKOUT_MILLIS] 内不自动恢复。 */
    @Volatile
    var manualRecoverAt: Long = 0L

    const val MANUAL_LOCKOUT_MILLIS = 30_000L

    /**
     * 车主能插的口上现在认出来的设备：直接插在 4 号口的（`1-1.4`）和挂在 2、4、5 号口下面集线器里的（`1-1.N.M`）。
     * 插着集线器和手机时这里是空的，就是车机内核根本没看到它们（线不通、集线器没上游供电，或口被过电保护屏蔽了）。
     */
    fun plugged(): List<String> = tree.orEmpty().filter { PLUGGED.containsMatchIn(it) }

    fun start(context: android.content.Context? = null) {
        context?.let { appContext = it.applicationContext ?: it }
        if (started) return
        started = true
        Thread({
            var lastState: String? = null
            var lastTree: List<String>? = null
            var cutRounds = 0
            while (true) {
                try {
                    if (paused) {
                        Thread.sleep(PAUSE_POLL_MILLIS)
                        continue
                    }
                    val state = E01RootShell.execute(POWER_COMMAND).second.trim()
                    powerState = state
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

                    // 过流自动恢复：开关连着 3 轮（6 秒）是 off、车主口上一个设备都没有、没有连接正在进行、30 秒内没按过「恢复」，才算过流保护断的。
                    // 12-01 下午：插手机那一瞬开关会读 off 一两轮，之前只看 2 轮 + 判断漏了 usb2，三次自动恢复全是误触发。
                    val cut = cutPorts(state)
                    if (cut.isEmpty() || paused || !autoRecover) {
                        cutRounds = 0
                    } else {
                        cutRounds++
                        val plugged = tree.filter { PLUGGED.containsMatchIn(it) }
                        val quiet = System.currentTimeMillis() - manualRecoverAt > MANUAL_LOCKOUT_MILLIS
                        if (cutRounds >= 3 && plugged.isEmpty() && autoCycles < MAX_AUTO_CYCLES && !connectionBusy && quiet) {
                            autoCycles++
                            autoCycledAt = System.currentTimeMillis()
                            Log.w(TAG, "车主口 ${cut.joinToString("/")} 的供电断着（第 $cutRounds 轮），一个设备都没认出：自动恢复（第 $autoCycles 次）")
                            // 自动只做「断电再上电 → 救口」，不做重新探测集线器（TBox 会掉）；见 E01UsbRecovery。
                            val outcome = E01UsbRecovery.recover(appContext, allowReprobe = false, ports = cut.mapNotNull { if (it == "usb1") E01UsbHub.PORT_USB1 else E01UsbHub.PORT_USB2 })
                            for (line in outcome.text.lines().takeLast(6)) Log.i(TAG, "  $line")
                            Thread.sleep(1_000L)
                            lastState = null
                            lastTree = null
                            cutRounds = 0
                            continue
                        }
                    }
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
    const val TREE_COMMAND =
        "for f in /sys/bus/usb/devices/*; do case \"\$f\" in *:*) continue;; esac; echo \"\${f##*/} \$(cat \$f/idVendor 2>/dev/null):\$(cat \$f/idProduct 2>/dev/null) \$(cat \$f/product 2>/dev/null)\"; done"
}
