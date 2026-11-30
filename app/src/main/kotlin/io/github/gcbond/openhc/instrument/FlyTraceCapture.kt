package io.github.gcbond.openhc.instrument

import io.github.gcbond.openhc.core.instrument.ClusterFlyLog
import io.github.gcbond.openhc.core.instrument.FlyTrace
import io.github.gcbond.openhc.core.instrument.PageProof
import io.github.gcbond.openhc.core.instrument.PageWitness
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.wifi.E01RootShell
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * 翻页（1885）到底出没出去，只有 Extraservice 的 logcat 知道（DiPlay-Geely-E01 的 FlyTrace，GPL-3.0，提交 473fdc8；
 * 这里是它的车机侧：抓 logcat，判定逻辑在 core 的 [FlyTrace]）。
 *
 * 车机主缓冲大约 11 秒就被冲掉，所以三指广播发出后马上抽一次。DiPlay 在发广播前先抽一份做对照；E01 上一条 root 命令
 * 要 1.5 秒超时、是同步的，放界面线程上会卡，所以这里改成**只抽一次**、按日志行的时间戳只留广播之后的行
 * （logcat 的时间就是系统时间），整个抓取在后台线程上做，绝不占界面线程。
 */
internal object FlyTraceCapture {
    private const val TAG = ClusterFlyLog.TAG

    /** `logcat -v threadtime` 行开头的时间 `MM-DD HH:mm:ss.SSS`。 */
    private val TIME = Regex("^\\s*(\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3})\\s")
    private val FORMAT = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    /** 给 Extraservice 主线程跑完接收器。仍远小于主缓冲被冲掉的时间。 */
    const val CAPTURE_DELAY_MILLIS = 200L

    /** 首次没抓到新行时再等一次，免得车机主线程调度慢就误判成「接收器没跑」。 */
    const val RETRY_DELAY_MILLIS = 250L

    /** 广播时间往前留的余量：接收器可能记下的是它开始跑的时刻。 */
    const val CLOCK_TOLERANCE_MILLIS = 300L

    /**
     * 在后台线程上等一会儿、抽 logcat、判页翻没翻，结果在 [onWitness] 里回报（后台线程，调用方自己切回主线程）。
     * [sentAtWallMs] 是广播发出时的系统时间（毫秒）。
     */
    fun captureAfter(which: String, sentAtWallMs: Long, onWitness: (PageWitness) -> Unit) {
        thread(name = "OpenHC-FlyTrace", isDaemon = true) {
            try {
                Thread.sleep(CAPTURE_DELAY_MILLIS)
            } catch (_: InterruptedException) {
                onWitness(PageWitness(PageProof.UNCONFIRMED))
                return@thread
            }
            var dump = filtered(sentAtWallMs)
            var witness = resolve(dump)
            if (witness.proof == PageProof.MISSING) {
                try {
                    Thread.sleep(RETRY_DELAY_MILLIS)
                    dump = filtered(sentAtWallMs)
                    witness = resolve(dump)
                } catch (_: InterruptedException) {
                    onWitness(PageWitness(PageProof.UNCONFIRMED))
                    return@thread
                }
            }
            FlyTrace.reportLines(which, dump).forEach { Log.i(TAG, it) }
            onWitness(witness)
        }
    }

    /** 没拿到 root 通道（别的车机、命令发不出）时说不准：按「没证实」处理，让仪表自己的 3 秒超时去判。 */
    private fun resolve(dump: Pair<Int?, String>): PageWitness {
        if (dump.first == null) return PageWitness(PageProof.UNCONFIRMED)
        return FlyTrace.resolveDeviceWitness("", dump)
    }

    /** 抽一次 logcat，只留广播之后记的行；拿不到 root 通道返回 `null to ""`。 */
    private fun filtered(sentAtWallMs: Long): Pair<Int?, String> {
        val since = FORMAT.format(Date(sentAtWallMs - CLOCK_TOLERANCE_MILLIS))
        val (rc, out) = E01RootShell.execute(FlyTrace.COMMAND)
        if (rc == null) return null to ""
        return rc to out.lines().filter { line -> line.time()?.let { it >= since } == true }.joinToString("\n")
    }

    private fun String.time(): String? = TIME.find(this)?.groupValues?.get(1)
}
