package io.github.gcbond.openhc.diagnostics

import android.content.Context
import android.os.Build
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.platform.model.CarModelNames
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 上传文件的名字（2026-12-09 车主：以前每台车都是「日期-时间」，分不清是哪台车传的）。
 *
 * 诊断文件：`openhc-<日期>-<时间>-<车型代码>-<车辆编号>-<随机码>.txt`
 * （例：`openhc-20261209-103512-SX12QJ-a1b2c3-7f2a.txt`；日期和时间放在最前面，后台按文件名排序就是按时间排序）
 * - 车型代码：车机固件自报的（`SX12QJ`、`FS11GQJ`、`GE1ABQJ`…），认不出车名时也是它；
 * - 车辆编号：每台车固定的 6 位十六进制。由车机蓝牙地址加一段固定文字做 SHA-256 取前 6 位——不同车不一样，
 *   又推不回蓝牙地址；读不到蓝牙地址的车机用第一次生成后存下来的随机编号；
 * - 随机码：让外人猜不到文件地址（以前的文件名只有日期时间，很容易被猜中）。
 */
internal object UploadName {
    private const val TAG = "OpenHC-UploadName"

    /** 车型代码，只留字母数字（`GE1ABQJ`）；没有就用 `E01`。 */
    fun modelCode(): String {
        val raw = (Build.DEVICE ?: "").trim()
        val code = raw.filter { it.isLetterOrDigit() && it.code < 128 }.uppercase(Locale.US)
        return code.ifEmpty { "E01" }
    }

    /** 车名（认得出时），给诊断报告里写一句。 */
    fun carName(): String? = CarModelNames.nameForDevice(Build.DEVICE, Build.MODEL)

    /** 这台车的固定编号（6 位十六进制）。 */
    fun carTag(context: Context): String {
        val app = context.applicationContext ?: context
        val prefs = app.getSharedPreferences("upload_name", Context.MODE_PRIVATE)
        val address = DeviceInfo.systemBluetoothAddress()?.replace(":", "")?.uppercase(Locale.US)
        if (!address.isNullOrBlank()) {
            val md = MessageDigest.getInstance("SHA-256")
            val digest = md.digest(("E01Link-car-v1:" + modelCode() + ":" + address).toByteArray(Charsets.UTF_8))
            val tag = hex(digest).take(6)
            prefs.edit().putString("car", tag).apply()
            return tag
        }
        prefs.getString("car", null)?.let { return it }
        val bytes = ByteArray(3)
        SecureRandom().nextBytes(bytes)
        val tag = hex(bytes)
        prefs.edit().putString("car", tag).apply()
        return tag
    }

    /** 诊断文件的名字。日期和时间打头：车主在后台按文件名排序，一眼能分出哪些是今天的、哪些是昨天的。 */
    fun reportName(context: Context, at: Date = Date()): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(at)
        return "openhc-$stamp-${modelCode()}-${carTag(context)}-${random(4)}.txt"
    }

    /** 其它上传文件（车上的系统文件编成文本）的名字，时间同样打头。 */
    fun fileName(context: Context, what: String, digest: String): String =
        "openhc-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}-${modelCode()}-${carTag(context)}-$what-${random(4)}.txt"

    private fun random(chars: Int): String {
        val bytes = ByteArray((chars + 1) / 2)
        SecureRandom().nextBytes(bytes)
        return hex(bytes).take(chars)
    }

    private fun hex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) sb.append("%02x".format(x))
        return sb.toString()
    }
}
