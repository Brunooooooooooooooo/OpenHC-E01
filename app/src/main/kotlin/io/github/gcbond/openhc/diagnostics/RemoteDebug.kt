package io.github.gcbond.openhc.diagnostics

import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.wifi.E01RootShell
import java.io.File

/**
 * 网络调试：车机其实有网（TBox 的 RNDIS 网卡，2026-12-01 车主确认），不用每次靠 U 盘导出。
 *
 * 两条路：
 * 1. **ADB over WiFi**（root：`setprop service.adb.tcp.port 5555` → `stop adbd` → `start adbd`）：电脑或手机连上车机热点后
 *    `adb connect <车机 IP>:5555`，logcat、dmesg、shell 全都有，是实时的。安卓 5.1 的 adbd 要认电脑的公钥
 *    （`ro.adb.secure=1` 时）：把电脑上的 `%USERPROFILE%\.android\adbkey.pub` 复制到 U 盘的 `OpenHC\adbkey.pub`，按一下「信任电脑公钥」，
 *    本应用用 root 把它分几段追加进 `/data/misc/adb/adb_keys`，再重启 adbd。
 * 2. **车机上的 root 命令台**：诊断页输入一条命令（220 字节以内）立刻看输出，`dmesg | grep -i usb` 这种实时查。
 *
 * 全是 root 操作，只在诊断页里、按了才做；不改任何持久设置（`service.adb.tcp.port` 不是 persist，重启就没了）。
 */
internal object RemoteDebug {
    private const val TAG = "OpenHC-RemoteDebug"
    private const val PORT = 5555
    private const val KEYS_FILE = "/data/misc/adb/adb_keys"

    class Snapshot(
        val debuggable: String,
        val secure: String,
        val buildType: String,
        val tcpPort: String,
        val adbd: String,
        val addresses: String,
        val keyLines: String,
    )

    /** 现在的状态（几条 root 命令，放后台线程）。 */
    fun snapshot(): Snapshot {
        fun get(prop: String) = E01RootShell.execute("getprop $prop").second.trim()
        return Snapshot(
            debuggable = get("ro.debuggable"),
            secure = get("ro.adb.secure"),
            buildType = get("ro.build.type"),
            tcpPort = get("service.adb.tcp.port"),
            adbd = get("init.svc.adbd"),
            addresses = addresses(),
            keyLines = E01RootShell.execute("wc -l $KEYS_FILE").second.trim(),
        )
    }

    fun describe(s: Snapshot): String {
        val sb = StringBuilder()
        sb.appendLine("构建 ${s.buildType}，ro.debuggable=${s.debuggable}，ro.adb.secure=${s.secure}")
        sb.appendLine("adbd ${if (s.adbd == "running") "在跑" else s.adbd.ifEmpty { "没跑" }}；网络端口 ${s.tcpPort.ifEmpty { "没开（只在 USB 上）" }}")
        sb.appendLine("车机的网络地址：")
        s.addresses.lines().filter { it.isNotBlank() }.forEach { sb.appendLine("  $it") }
        sb.appendLine("信任的电脑公钥（$KEYS_FILE）：${s.keyLines.ifEmpty { "读不到" }}")
        sb.appendLine()
        sb.appendLine("用法：① 车机开热点（设置里开，或本应用无线时开的热点），电脑 / 手机连上这个热点；")
        sb.appendLine("② 按「开 ADB 网络」，等 3 秒；③ 电脑上 adb connect <上面 ap 那个地址>:$PORT。")
        sb.appendLine("④ ro.adb.secure=1 时先「信任电脑公钥」：把电脑的 %USERPROFILE%\\.android\\adbkey.pub 复制到 U 盘 OpenHC\\adbkey.pub。")
        return sb.toString().trimEnd()
    }

    /** 开 ADB 网络端口：重启 adbd。返回给人看的几行。 */
    fun enable(): String {
        val sb = StringBuilder()
        fun run(cmd: String): String {
            val (rc, out) = E01RootShell.execute(cmd)
            sb.appendLine("  $cmd → rc=$rc ${out.trim().take(120)}")
            Log.i(TAG, "$cmd → rc=$rc ${out.trim().take(200)}")
            return out.trim()
        }
        run("setprop service.adb.tcp.port $PORT")
        run("stop adbd")
        try {
            Thread.sleep(700L)
        } catch (_: InterruptedException) {
        }
        run("start adbd")
        try {
            Thread.sleep(1_500L)
        } catch (_: InterruptedException) {
        }
        run("getprop init.svc.adbd")
        run("getprop service.adb.tcp.port")
        sb.appendLine("  热点 / 网卡地址：${addresses().replace('\n', ' ')}")
        Log.i(TAG, "ADB 网络端口已设为 $PORT")
        return sb.toString().trimEnd()
    }

    fun disable(): String {
        val (r1, o1) = E01RootShell.execute("setprop service.adb.tcp.port ''")
        val (r2, o2) = E01RootShell.execute("stop adbd")
        val (r3, o3) = E01RootShell.execute("start adbd")
        Log.i(TAG, "ADB 网络端口已关：rc=$r1 $r2 $r3 ${o1.trim()} ${o2.trim()} ${o3.trim()}")
        return "已关 ADB 网络端口（adbd 重启回 USB 模式）：rc=$r1 $r2 $r3"
    }

    /**
     * 把电脑的 adb 公钥（U 盘 `OpenHC/adbkey.pub`，一行 `AAAA… ==  user@host`）写进车机的 [KEYS_FILE]。
     * 公钥有一七百个字符，root 通道一条命令只能 220 字节，所以用 `printf %s '<一段>' >>` 分段追加；一段 110 个字符。
     * 文件里每行一个公钥，只取 base64 那一段（空格后的注释不要）。
     */
    fun installKeyFromUsb(context: Context): String {
        val disk = UsbDisk.find(context) ?: return "没找到 U 盘"
        val file = File(disk, "OpenHC/adbkey.pub").takeIf { it.isFile } ?: File(disk, "adbkey.pub").takeIf { it.isFile }
        ?: return "U 盘上没有 OpenHC\\adbkey.pub（把电脑的 %USERPROFILE%\\.android\\adbkey.pub 复制过去）"
        val text = runCatching { file.readText() }.getOrDefault("")
        val key = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.substringBefore(' ')?.trim()
            ?: return "U 盘上的 adbkey.pub 是空的"
        if (!key.matches(Regex("[A-Za-z0-9+/=]{200,}"))) {
            return "adbkey.pub 的内容不像 adb 公钥（一行 base64，${key.length} 个字符）：${key.take(30)}…"
        }
        // 先看车机里有没有这一把。
        val (_, existing) = E01RootShell.execute("cat $KEYS_FILE")
        if (existing.contains(key)) return "这把公钥车机已经信任了，不用再加"
        val sb = StringBuilder()
        var chunks = 0
        var at = 0
        while (at < key.length) {
            val chunk = key.substring(at, minOf(key.length, at + CHUNK))
            val (rc, out) = E01RootShell.execute("printf %s '$chunk' >> $KEYS_FILE")
            if (rc != 0) {
                Log.w(TAG, "写公钥第 $chunks 段失败 rc=$rc $out")
                return "写公钥失败（第 $chunks 段）：rc=$rc ${out.trim().take(80)}"
            }
            chunks++
            at += CHUNK
        }
        E01RootShell.execute("echo '' >> $KEYS_FILE")
        val (rcChown, outChown) = E01RootShell.execute("chown 1000:2000 $KEYS_FILE")
        val (rcChmod, outChmod) = E01RootShell.execute("chmod 640 $KEYS_FILE")
        val (_, tail) = E01RootShell.execute("wc -c $KEYS_FILE")
        sb.appendLine("公钥 ${key.length} 个字符，分 $chunks 段写进 $KEYS_FILE；文件现在 ${tail.trim()} 字节")
        sb.appendLine("chown system:shell → rc=$rcChown ${outChown.trim().take(60)}；chmod 640 → rc=$rcChmod ${outChmod.trim().take(60)}")
        // adbd 只在启动时读公钥文件：重启一遍。
        E01RootShell.execute("stop adbd")
        try {
            Thread.sleep(700L)
        } catch (_: InterruptedException) {
        }
        E01RootShell.execute("start adbd")
        sb.appendLine("adbd 已重启。电脑上 adb connect <车机 IP>:$PORT，第一次不该再弹授权。")
        Log.i(TAG, "信任了 U 盘上的 adb 公钥（${key.length} 字符），adbd 重启")
        return sb.toString().trimEnd()
    }

    /** 诊断页「命令」框：跑一条 root 命令，输出最多 [maxLines] 行（后台线程）。 */
    fun runCommand(command: String, maxLines: Int = 80): String {
        val cmd = command.trim()
        if (cmd.isEmpty()) return "（空命令）"
        if (cmd.length > 200) return "命令太长（root 通道一条最多 220 字节）：${cmd.length}"
        val (rc, out) = E01RootShell.execute(cmd)
        val lines = out.lines()
        val shown = if (lines.size > maxLines) lines.take(maxLines) + "…（共 ${lines.size} 行，只显示前 $maxLines 行）" else lines
        Log.i(TAG, "命令：$cmd → rc=$rc，${lines.size} 行")
        return "$ $cmd\n（rc=$rc）\n${shown.joinToString("\n").trimEnd()}"
    }

    /** 系统日志的最后几十行（root，全车都看得到，不只是本进程）。[filter] 是 logcat 的过滤串，空的话只看本应用和蓝牙守护进程。 */
    fun logcatTail(filter: String = "OpenHC:V goc:V AndroidRuntime:E *:S", lines: Int = 60): String {
        val safe = filter.trim().ifEmpty { "OpenHC:V goc:V AndroidRuntime:E *:S" }
        return runCommand("logcat -d -v brief -t $lines $safe", maxLines = 120)
    }

    /** 车机的网卡和地址：`netcfg`（安卓 5.1 有）；没有就用 `ip -o addr`。 */
    private fun addresses(): String {
        val (_, out) = E01RootShell.execute("netcfg")
        val lines = out.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("[") }
        if (lines.size > 1) return lines.joinToString("\n")
        val (_, alt) = E01RootShell.execute("ip -o addr")
        return alt.trim()
    }

    /** 只带 IPv4 地址的那些网卡（「传到电脑」窗口里给车主看：电脑要和哪个地址同一网段）。阻塞，放后台线程。 */
    fun addressesBrief(): String {
        val lines = runCatching { addresses() }.getOrDefault("").lines().map { it.trim() }.filter { Regex("\\d+\\.\\d+\\.\\d+\\.\\d+").containsMatchIn(it) }
        return lines.joinToString(" | ").ifEmpty { "读不到" }
    }

    /** 热点现在开没开、叫什么（反射 WifiManager，安卓 5.1）。 */
    fun hotspot(): String {
        return try {
            val wifi = contextOrNull()?.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return "拿不到 WifiManager"
            val stateMethod = WifiManager::class.java.getDeclaredMethod("getWifiApState").apply { isAccessible = true }
            val state = stateMethod.invoke(wifi) as Int
            val enabled = state == 13 || state == 14 // AP_STATE_ENABLED / FAILED 的常量值
            if (!enabled) return "热点没开"
            val configMethod = WifiManager::class.java.getDeclaredMethod("getWifiApConfiguration").apply { isAccessible = true }
            val config = configMethod.invoke(wifi) as? WifiConfiguration
            val ssid = config?.SSID?.trim('"')
            val psk = config?.preSharedKey?.trim('"')
            "热点开着：$ssid${if (psk.isNullOrEmpty()) "（无密码）" else "（密码 $psk）"}"
        } catch (e: Throwable) {
            "读热点状态失败：${e.javaClass.simpleName}"
        }
    }

    @Volatile
    private var appContext: Context? = null

    private fun contextOrNull(): Context? = appContext

    fun attach(context: Context) {
        appContext = context.applicationContext ?: context
    }

    /** 公钥一段多少个字符：`printf %s '<段>' >> /data/misc/adb/adb_keys` 加起来离 220 字节的上限还有余量。 */
    private const val CHUNK = 110
}
