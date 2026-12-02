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

    /** 首次没抓到新行时再等两次（250、450 毫秒），免得车机主线程调度慢就误判成「接收器没跑」。 */
    val RETRY_DELAYS_MILLIS = longArrayOf(250L, 450L)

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
            try {
                var dump = filtered(sentAtWallMs)
                var witness = resolve(dump)
                // 2026-12-02 实车：17:48:21 那条 left 广播 277 毫秒的窗口里没抓到见证，right 15 秒后却抓到了；多看两眼
                for (delay in RETRY_DELAYS_MILLIS) {
                    if (witness.proof != PageProof.MISSING) break
                    try {
                        Thread.sleep(delay)
                        dump = filtered(sentAtWallMs)
                        witness = resolve(dump)
                    } catch (_: InterruptedException) {
                        onWitness(PageWitness(PageProof.UNCONFIRMED))
                        return@thread
                    }
                }
                FlyTrace.reportLines(which, dump).forEach { Log.i(TAG, it) }
                onWitness(witness)
            } catch (e: Throwable) {
                // 抓不到也得留下痕迹（2026-12-01 实车：诊断页按了三次翻页，一条见证都没有，不知道是没抓还是没跑）。
                Log.w(TAG, "fly.extra 抓 Extraservice 日志出错：${e.javaClass.simpleName}：${e.message}")
                onWitness(PageWitness(PageProof.UNCONFIRMED))
            }
        }
    }

    /**
     * 导航开 / 关广播发出后抄一份 Extraservice 的 logcat（广播之后记的行，最多 [RAW_MAX_LINES] 行），原样交给 [onLines]。
     * 翻页之外的指令没有判定逻辑，看原文。
     */
    fun rawAfter(label: String, sentAtWallMs: Long, onLines: (List<String>) -> Unit) {
        thread(name = "OpenHC-FlyTrace", isDaemon = true) {
            try {
                Thread.sleep(RAW_DELAY_MILLIS)
                val dump = filtered(sentAtWallMs)
                val rc = dump.first
                val lines = if (rc == null) listOf("fly.extra $label 拿不到 root 通道，抄不到 Extraservice 的日志")
                else dump.second.lines().filter { it.isNotBlank() }.take(RAW_MAX_LINES).map { "fly.extra $label ${brief(it)}" }
                if (lines.isEmpty()) onLines(listOf("fly.extra $label 广播后 Extraservice 没有新日志（接收器没跑，或者它不记日志）"))
                else onLines(lines)
            } catch (e: Throwable) {
                onLines(listOf("fly.extra $label 抄日志出错：${e.javaClass.simpleName}：${e.message}"))
            }
        }
    }

    /** 抓导航广播的日志：等得比翻页久一点，接收器可能要查东西。 */
    const val RAW_DELAY_MILLIS = 600L
    const val RAW_MAX_LINES = 12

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

    /** `logcat -v threadtime` 的行只留「标签: 正文」，最多 [BRIEF_MAX_CHARS] 个字符。 */
    private fun brief(line: String): String {
        val body = line.trimStart().replace(Regex("^\\S+\\s+\\S+\\s+\\d+\\s+\\d+\\s+"), "").trimEnd()
        return if (body.length > BRIEF_MAX_CHARS) body.take(BRIEF_MAX_CHARS) + "…" else body
    }

    private const val BRIEF_MAX_CHARS = 140
}
