package io.github.gcbond.openhc.platform.usb

import android.content.Context
import android.os.Build
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.wifi.E01RootShell
import java.io.File

/**
 * E01：直接问内部集线器 1-1（0424:4715）「某个口现在什么状态」，并在需要时复位这个口 / 让内核重新探测整个集线器。
 *
 * 2026-12-01 实车：usb2 过流 → 恢复按钮（供电开关 back on）→ 之后 20 分钟反复插拔，内核在 1-1.2 上既认不出手机、
 * 内部设备 346d:5678 也没回来，手机只充电。供电开关正常、线也插着，内核却什么都没认出——要么集线器芯片把口锁了，
 * 要么内核的集线器驱动放弃了这个口。这台车 dmesg 读不出来，只能直接问集线器：USB 规范的 GetStatus(PORT)，
 * 返回 wPortStatus / wPortChange（connect / enable / over_current …），uhubctl 就是这么做的。
 *
 * 实现：一个几百字节的小程序 `usbres`（tools/usbres/usbres.c，NDK 静态编译，arm64 + arm 两份在 assets/e01-usb），
 * 用 root 通道跑；它打开集线器的 usbfs 设备（/dev/bus/usb/001/00N，从 /sys/bus/usb/devices/1-1/busnum、devnum 查），
 * 发 Class/Other 类控制请求。没有 root、不是 E01、程序跑不起来（比如 /data 不允许执行）时各方法返回 null / 失败，
 * 调用方按「查不到」处理。
 *
 * 「内核重新探测集线器」= 把集线器接口 `1-1:1.0` 从 usb 驱动解绑再绑回去（/sys/bus/usb/drivers/usb/unbind、bind）：
 * 驱动探测时对每个有连接的口都会走一遍认设备，比等插拔事件可靠。代价：挂在 1-1 上的东西（TBox 1-1.1、RNDIS 1-1.3、
 * 内部 USB2 控制器 1-1.5）都会掉几秒再回来，车机网络会断一下；所以只在供电断电再上电、端口复位都不管用之后才做。
 */
object E01UsbHub {
    private const val TAG = "OpenHC-E01UsbHub"
    private const val ASSET_DIR = "e01-usb"
    private const val HELPER_ARM64 = "usbres-arm64"
    private const val HELPER_ARM = "usbres-arm"

    /** 内部集线器的 sysfs 设备名。 */
    const val HUB = "1-1"

    /** usb1（otg_peripheral，集线器 4 号口）。 */
    const val PORT_USB1 = 4

    /** usb2（host_peripheral，集线器 2 号口；和内部设备 346d:5678 共用）。 */
    const val PORT_USB2 = 2

    /**
     * 车机的数据口 = usb2（集线器 2 号口，1-1.2）。12-01 实车两次有线全通都是手机在 1-1.2 上认出的；
     * usb1（4 号口）一整天都是 0x0100（供电、没连接），插什么都不认。恢复只动它（再带上供电开关断着的口）。
     */
    const val DATA_PORT = PORT_USB2

    /** 车主能插的两个口对应的集线器口号。 */
    val USER_PORTS = listOf(PORT_USB1, PORT_USB2)

    class PortStatus(
        val port: Int,
        val connect: Boolean,
        val enable: Boolean,
        val overCurrent: Boolean,
        val raw: String,
        val error: String? = null,
        /** wPortStatus 第 8 位：集线器自己给这个口供着电（过流后集线器会把它清 0，MCU 开关回到 on 也不会自己回来）。 */
        val powerOn: Boolean = true,
        /** wPortChange 第 3 位：集线器记着「发生过一次过流」，没清之前这个口不会重新工作。 */
        val overCurrentChange: Boolean = false,
    ) {
        val ok: Boolean get() = error == null

        /** 给人看的一句。 */
        fun describe(): String = if (error != null) "  集线器 1-1 的 $port 号口：读不到（$error）" else "  集线器 1-1 的 $port 号口：$raw"

        /** 口是好的：供电、有连接、启用了。 */
        val healthy: Boolean get() = ok && powerOn && connect && enable && !overCurrent

        /** 要救一下的口：供电断了、挂着过流变化位、还报过流、或有连接没启用。 */
        val needsRevive: Boolean get() = ok && (!powerOn || overCurrentChange || overCurrent || (connect && !enable))

        /**
         * 从集线器的角度这个口为什么认不出设备；口是好的返回 null。
         * - 集线器把口的供电断了：过流保护后它会这样，MCU 开关回到 on 也不会自己回来，要给集线器重新 SET_FEATURE(POWER)；
         * - 过流还在：保护芯片 / MCU 还没放开，再断电也没用；
         * - 没连接：数据线没接到集线器。两种：手机在等 VBUS 上升沿（断电再上电就好），或者过流后 MCU 把数据通道切回了
         *   内部设备、要等一次新的插拔（拔掉手机等 3 秒再插）；
         * - 连接着但没启用：内核把这个口停了，复位端口 / 重新探测集线器才有机会。
         */
        fun verdict(): String? = when {
            error != null -> "集线器的口状态读不出来，原因没法判断"
            !powerOn -> "集线器把这个口的供电断着（过流保护后它会这样）；恢复时会给它重新供电"
            overCurrent -> "集线器还报着这个口过流：保护还没放开，等 10 秒再点「恢复 USB 口」，还不行只能重启车机"
            !connect -> "集线器在这个口上没看到设备。手机没插就是这个；如果手机插着在充电：过流后数据通道被切回了内部设备，要把手机拔掉、等 3 秒再插，插上会立刻认出"
            !enable -> "集线器看到设备了，但内核没启用这个口：内核的集线器驱动放弃过它，要复位端口或重新探测集线器"
            else -> null
        }
    }

    /** 小程序放在应用私有目录里的路径（null：没 root 通道、不是 E01、解不出来）。 */
    private fun helper(context: Context): File? {
        if (!E01RootShell.isAvailable()) return null
        val is64 = Build.SUPPORTED_ABIS.firstOrNull()?.contains("64") == true || System.getProperty("os.arch")?.contains("64") == true
        val asset = if (is64) HELPER_ARM64 else HELPER_ARM
        val dir = File(context.applicationContext.noBackupFilesDir, ASSET_DIR)
        val file = File(dir, "usbres")
        return try {
            dir.mkdirs()
            // assets 里没扩展名的文件会被压着存，不能按长度比；每次读出来（8 KB）比内容。
            val bytes = context.assets.open("$ASSET_DIR/$asset").use { it.readBytes() }
            if (!file.isFile || !file.readBytes().contentEquals(bytes)) {
                file.writeBytes(bytes)
                file.setExecutable(true, false)
                file.setReadable(true, false)
                Log.i(TAG, "解出集线器小工具（$asset，${bytes.size} 字节）到 ${file.absolutePath}")
            }
            file
        } catch (e: Throwable) {
            Log.w(TAG, "集线器小工具解不出来：${e.javaClass.simpleName}：${e.message}")
            null
        }
    }

    private fun run(file: File, vararg args: String): Pair<Int?, String> {
        val command = (listOf(file.absolutePath, HUB) + args).joinToString(" ")
        val (rc, out) = E01RootShell.execute(command)
        if (rc == null) Log.w(TAG, "跑不了集线器小工具：${out.take(120)}")
        return rc to out
    }

    /** 读 [ports] 的状态（root，后台线程调）；没有小工具时返回空表。 */
    fun status(context: Context, ports: List<Int> = USER_PORTS): List<PortStatus> {
        val file = helper(context) ?: return emptyList()
        val (rc, out) = run(file, "status", *ports.map { it.toString() }.toTypedArray())
        if (rc == null) return ports.map { PortStatus(it, false, false, false, "", "命令没执行") }
        val lines = out.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val result = ArrayList<PortStatus>()
        for (line in lines) {
            val port = Regex("port (\\d+) ").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val status = Regex("status=0x([0-9a-fA-F]{4})").find(line)?.groupValues?.get(1)?.toInt(16)
            val change = Regex("change=0x([0-9a-fA-F]{4})").find(line)?.groupValues?.get(1)?.toInt(16)
            if (status == null) {
                result += PortStatus(port, false, false, false, line, "读不到（${line.substringAfter("status=")}）")
                continue
            }
            result += PortStatus(
                port,
                status and 0x1 != 0,
                status and 0x2 != 0,
                status and 0x8 != 0,
                line + " change=0x%04x".format(change ?: 0),
                powerOn = status and 0x100 != 0,
                overCurrentChange = (change ?: 0) and 0x8 != 0,
            )
        }
        return result
    }

    /** 复位一个口：先清掉过流变化位，再 SetFeature(PORT_RESET)（root，后台线程调）。返回给人看的一行。 */
    fun reset(context: Context, port: Int): String {
        val file = helper(context) ?: return "  $port 号口：没有集线器小工具，复位不了"
        val (rc, out) = run(file, "reset", port.toString())
        return "  $port 号口复位：rc=$rc ${out.trim().ifEmpty { "没有输出" }}"
    }

    /**
     * 救一个口（12-01 实车定的三样）：清掉过流 / 连接 / 复位变化位 → 给集线器 SET_FEATURE(PORT_POWER)（过流后集线器会把这个位清 0，
     * MCU 开关回到 on 也不会自己回来）→ 集线器说有连接但没启用就复位。返回给人看的几行。
     */
    fun revive(context: Context, port: Int): String {
        val file = helper(context) ?: return "  $port 号口：没有集线器小工具，救不了"
        val sb = StringBuilder()
        val (rcClear, outClear) = run(file, "clear", port.toString())
        sb.appendLine("  $port 号口清变化位：rc=$rcClear ${outClear.trim().ifEmpty { "没有输出" }}")
        val (rcPower, outPower) = run(file, "power", port.toString(), "on")
        sb.appendLine("  $port 号口集线器供电：rc=$rcPower ${outPower.trim().ifEmpty { "没有输出" }}")
        val after = status(context, listOf(port)).firstOrNull()
        if (after?.ok == true) {
            sb.appendLine(after.describe())
            if (after.connect && !after.enable) sb.appendLine(reset(context, port).trimEnd())
        }
        return sb.toString().trimEnd()
    }

    /**
     * 让内核重新探测整个集线器（解绑再绑回 `1-1:1.0`，由 usbres 做：它会报 errno，并用 TBox 1-1.1 的 devnum 证明真的重新枚举了）。
     * TBox、RNDIS 会掉几秒再回来。12-01 之前走 root 通道的 `echo > unbind` 一直是 rc=1 静默失败，所以改成小工具做。
     */
    fun reprobe(context: Context): String {
        val file = helper(context) ?: return "  没有集线器小工具，重新探测不了"
        val (rc, out) = run(file, "reprobe")
        Log.i(TAG, "重新探测集线器：rc=$rc ${out.trim()}")
        return "  重新探测集线器（usbres reprobe）：rc=$rc ${out.trim().ifEmpty { "没有输出" }}（TBox 和车机网络会断几秒再回来）"
    }

    /** 集线器接口现在绑在驱动上吗（/sys/bus/usb/drivers/usb/1-1:1.0 存在）；查不到返回 null。 */
    fun bound(): Boolean? {
        val (rc, out) = E01RootShell.execute("ls -d /sys/bus/usb/drivers/usb/1-1:1.0")
        if (rc == null) return null
        return rc == 0 && out.contains("1-1:1.0")
    }

    /** 集线器小工具能不能跑（诊断页用）：跑一次 status，返回给人看的一行。 */
    fun selfTest(context: Context): String {
        val file = helper(context)
        if (file == null) return "集线器小工具：没有 root 通道或解不出来"
        val (rc, out) = run(file, "status", PORT_USB1.toString(), PORT_USB2.toString())
        return "集线器小工具 ${file.absolutePath}（${file.length()} 字节，可执行=${file.canExecute()}）：rc=$rc\n${out.trim()}"
    }
}
