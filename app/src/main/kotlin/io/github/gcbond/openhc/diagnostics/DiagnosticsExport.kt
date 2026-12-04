package io.github.gcbond.openhc.diagnostics

import android.annotation.TargetApi
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.connection.UsbAutoConnect
import io.github.gcbond.openhc.platform.bluetooth.E01BtDaemonLog
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.wireless.WirelessPermissions
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「导出诊断日志」：开头一段摘要（版本、系统、车机型号、关键设置、缺的权限，不含地址和密钥），接着上次崩溃的记录和
 * [LogRecorder] 记下的运行日志，存成一个文本文件，车主报告问题时附上。
 *
 * 存到哪：安卓 10 起经系统的媒体库存进公共的「下载/OpenHC」（不要权限，文件管理里能看到）；
 * 更早的系统写公共下载目录要存储权限，所以存进本应用的外部目录（`Android/data/…/files/OpenHC`），那些系统的文件管理一般也看得到。
 *
 * 阻塞：要读写几 MB 文件，别在界面线程上调。
 */
internal object DiagnosticsExport {
    sealed class Result {
        /** 存好了；[location] 是给车主看的位置。 */
        class Saved(val location: String) : Result()

        class Failed(val reason: String) : Result()
    }

    fun export(context: Context): Result {
        val app = context.applicationContext ?: context
        LogRecorder.flush()
        val now = Date()
        val name = DiagnosticsReport.fileName(SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now))
        return try {
            // E01（安卓 5.1）：先找 U 盘，直接写到 U 盘根目录的 OpenHC 文件夹里（车主拔下来插电脑就能发出来）；
            // 没有能写的 U 盘再存本应用的外部目录。（安卓 10 起写「下载」目录的那条上游路径去掉了。）
            val usb = UsbDisk.find(app)
            if (usb != null) saveToFolder(app, usb, name, now) else saveToAppFolder(app, name, now)
        } catch (e: IOException) {
            Result.Failed(describe(e))
        } catch (e: RuntimeException) {
            Result.Failed(describe(e))
        } catch (e: NoSuchMethodError) {
            // 车机系统里没有某个新接口：别让整个应用闪退，把是哪个接口告诉车主。
            Result.Failed("车机系统不支持 ${e.message}")
        }
    }

    private fun saveToAppFolder(app: Context, name: String, now: Date): Result {
        val base = app.getExternalFilesDir(null) ?: return Result.Failed("读不到存储（可能没挂载）")
        val dir = File(base, DiagnosticsReport.FOLDER)
        if (!dir.isDirectory && !dir.mkdirs()) return Result.Failed("建不了文件夹 ${dir.absolutePath}")
        val file = File(dir, name)
        FileOutputStream(file).use { writeReport(app, it, now) }
        val usb = UsbDisk.candidates
        val hint = if (usb.isEmpty()) "；没找到 U 盘（插上 U 盘再导出会直接存到 U 盘）" else "；U 盘写不进去（试过 ${usb.joinToString("、") { it.name }}）"
        return Result.Saved(file.absolutePath + hint)
    }

    private fun saveToFolder(app: Context, root: File, name: String, now: Date): Result {
        val dir = File(root, DiagnosticsReport.FOLDER)
        if (!dir.isDirectory && !dir.mkdirs()) return Result.Failed("在 U 盘上建不了文件夹 ${dir.absolutePath}")
        val file = File(dir, name)
        FileOutputStream(file).use { writeReport(app, it, now) }
        return Result.Saved("U 盘 ${DiagnosticsReport.FOLDER}/$name")
    }

    /** 诊断页上那一份现场报告，由界面登记；导出时一并写进去。 */
    @Volatile
    var liveReport: ((Context) -> String)? = null

    /**
     * 和导出到 U 盘一模一样的报告，直接流式写进一个文件（几十 MB 也不占内存），给 OSS 直传用。阻塞。
     * 运行日志只带最新的 [MAX_UPLOAD_LOG_BYTES] 以内（日志总量到 96MB 以后，每 3 分钟自动传一份全量太重），
     * 超出的最旧几份不带，报告里写明；U 盘导出永远是全量。
     */
    fun reportToFile(app: Context, file: File) {
        LogRecorder.flush()
        FileOutputStream(file).use { writeReport(app.applicationContext ?: app, it, Date(), MAX_UPLOAD_LOG_BYTES) }
    }

    const val MAX_UPLOAD_LOG_BYTES = 32L * 1024 * 1024

    /** 报告文件名（和 U 盘上的一样）。 */
    fun reportName(): String = DiagnosticsReport.fileName(SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()))

    private fun writeReport(app: Context, out: OutputStream, now: Date, maxLogBytes: Long = Long.MAX_VALUE) {
        val writer = out.bufferedWriter(Charsets.UTF_8)
        writer.write(DiagnosticsReport.header(facts(app, now)))
        // 诊断页上那一份现场报告（系统信息、root、蓝牙组件、USB、连接状态）：有就一起带上，车主不用再拍屏幕。
        liveReport?.invoke(app)?.let { report ->
            writer.write(DiagnosticsReport.section("诊断页现场报告"))
            for (line in report.lineSequence()) {
                writer.write(DiagnosticsReport.redact(line))
                writer.write("\n")
            }
        }
        // E01：车机侧蓝牙组件（标签 车机蓝牙组件）还在系统日志缓冲里的最后几行。连接期间抄过的已经在运行日志里，这里兜个底；
        // 没有 root 通道（别的车机）就没有这一段。
        E01BtDaemonLog.tail()?.takeIf { it.isNotEmpty() }?.let { lines ->
            writer.write(DiagnosticsReport.section("车机蓝牙的系统日志（缓冲里剩下的最后 ${lines.size} 行，新的在后）"))
            for (line in lines) {
                writer.write(DiagnosticsReport.redact(line))
                writer.write("\n")
            }
        }
        LogRecorder.crashFile()?.let {
            writer.write(DiagnosticsReport.section("上次崩溃的记录"))
            copy(it, writer)
        }
        val logs = LogRecorder.logFiles()
        // 新的在后。超上限就从最新的往前收，最旧的几份不带（下面写明）。
        var keptBytes = 0L
        var keepFrom = logs.size
        while (keepFrom > 0 && keptBytes + logs[keepFrom - 1].length() <= maxLogBytes) {
            keepFrom--
            keptBytes += logs[keepFrom].length()
        }
        val kept = logs.drop(keepFrom)
        val left = logs.take(keepFrom)
        writer.write(DiagnosticsReport.section("日志覆盖范围（先看这里：这份文件里的日志从几点到几点）"))
        writer.write(coverage(logs))
        if (left.isNotEmpty()) {
            val leftBytes = left.sumOf { it.length() }
            writer.write("为了上传体积，最旧的 ${left.size} 份（${left.first().name} ～ ${left.last().name}，共 ${leftBytes / 1024 / 1024} MB）没带进来；")
            writer.write("这份文件里的日志从 ${kept.firstOrNull()?.name ?: "—"} 起。要全的话用 U 盘导出。\n")
        }
        writer.write(DiagnosticsReport.section(if (kept.isEmpty()) "运行日志（没有记录：可能这台车机不让本应用读日志）" else "运行日志（旧的在前）"))
        for (file in kept) copy(file, writer)
        writer.flush()
    }

    /** 日志行开头的时间 `MM-DD HH:mm:ss.SSS`。 */
    private val LINE_TIME = Regex("^\\s*(\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3})")

    /**
     * 每份日志文件的首尾时间和大小，加上可用空间、这个进程里写失败的行数。
     * 2026-12-02 车主说「测完导出，日志不见了」：其实是那几项不是当天测的，可是从导出文件里看不出来它到底覆盖哪几天。
     */
    private fun coverage(logs: List<File>): String {
        val sb = StringBuilder()
        if (logs.isEmpty()) return "（没有日志文件）\n"
        var total = 0L
        for (file in logs) {
            val size = file.length()
            total += size
            val first = firstTime(file) ?: "？"
            val last = lastTime(file) ?: "？"
            sb.appendLine("${file.name}：${size / 1024} KB，$first ～ $last")
        }
        sb.appendLine("合计 ${total / 1024} KB，${LogRecorder.MAX_FILES} 份 × ${LogRecorder.MAX_FILE_BYTES / 1024 / 1024} MB 轮转（最旧的先删）")
        LogRecorder.freeBytes()?.let { sb.appendLine("日志目录所在分区可用：${it / 1024 / 1024} MB") }
        sb.appendLine("这个进程里写日志失败的行数：${LogRecorder.writeFailures}")
        return sb.toString()
    }

    private fun firstTime(file: File): String? = try {
        file.bufferedReader(Charsets.UTF_8).use { reader ->
            generateSequence { reader.readLine() }.take(50).mapNotNull { LINE_TIME.find(it)?.groupValues?.get(1) }.firstOrNull()
        }
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    private fun lastTime(file: File): String? = try {
        val size = file.length()
        FileInputStream(file).use { input ->
            val skip = maxOf(0L, size - 16 * 1024)
            var left = skip
            while (left > 0) {
                val n = input.skip(left)
                if (n <= 0) break
                left -= n
            }
            String(input.readBytes(), Charsets.UTF_8).lineSequence().mapNotNull { LINE_TIME.find(it)?.groupValues?.get(1) }.lastOrNull()
        }
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    /** 逐行抄进导出文件，抄的时候遮掉完整地址（[DiagnosticsReport.redact]）。 */
    private fun copy(file: File, writer: Writer) {
        file.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                writer.write(DiagnosticsReport.redact(line))
                writer.write("\n")
            }
        }
    }

    private fun facts(app: Context, now: Date): List<Pair<String, String>> {
        val sdk = Build.VERSION.SDK_INT
        val wireless = WirelessPreferences(app)
        val metrics = app.resources.displayMetrics
        // 车机是安卓 5.1：Context.checkSelfPermission 是 6.0 才有的，2026-11-29 实车点导出直接 NoSuchMethodError 闪退。
        val missing = WirelessPermissions.missing(sdk) {
            ContextCompat.checkSelfPermission(app, it) == PackageManager.PERMISSION_GRANTED
        }
        return listOf(
            "导出时间" to SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(now),
            "E01Link（基于开源 OpenHC）" to "${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}，${BuildConfig.BUILD_TYPE}）",
            // 2026-11-30 实车锁车后车机屏幕不灭、蓄电池亏电：导出时记下屏幕和熄屏设置（巡检每 10 分钟也记一行）。
            "电源状态" to runCatching { io.github.gcbond.openhc.startup.CarPowerWatch.describe(app as io.github.gcbond.openhc.OpenHcApp) }
                .getOrDefault("读不到"),
            "系统" to "Android ${Build.VERSION.RELEASE}（API $sdk）",
            "车机" to "${Build.MANUFACTURER} / ${Build.BRAND} / ${Build.MODEL}（${Build.DEVICE}，${Build.HARDWARE}）",
            "固件" to Build.DISPLAY,
            "屏幕" to "${metrics.widthPixels}x${metrics.heightPixels}，${metrics.densityDpi} dpi",
            "界面大小" to "${AppSettings(app).uiScalePercent}%",
            "仪表飞屏" to yesNo(AppSettings(app).clusterFly),
            "连接参数" to if (IdentityLoader.load(app) is IdentityLoader.Result.Loaded) "已带" else "缺",
            "系统读得到车机蓝牙地址" to yesNo(DeviceInfo.systemBluetoothAddress() != null),
            "只用数据线连接" to yesNo(wireless.wiredOnly),
            "无线方式" to when {
                wireless.carHotspot -> "车机自带热点（试验，${if (wireless.carHotspotFiveGhz) "5 GHz" else "2.4 GHz"}，" +
                    "名称密码${if (wireless.carHotspotSettings() != null) "已填" else "没填齐"}）"
                wireless.usesWifiDirect -> "WiFi 直连（试验）"
                wireless.wifiDirect -> "选了 WiFi 直连，但这台车机不支持，实际用热点"
                else -> "车机开热点"
            },
            "自动连接手机" to yesNo(wireless.connectOnBluetooth),
            "用无线连成功过的手机" to "${wireless.knownPhones.size} 台",
            "插线时不再弹窗" to yesNo(UsbAutoConnect.isEnabled(app)),
            "开机自动打开" to yesNo(BootStart.isEnabled(app)),
            "悬浮窗权限" to yesNo(BootStart.canDrawOverlays(app)),
            "无线缺的权限" to if (missing.isEmpty()) "无" else missing.joinToString("、") { it.substringAfterLast('.') },
        )
    }

    private fun yesNo(value: Boolean) = if (value) "是" else "否"

    private fun describe(e: Throwable): String = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
}
