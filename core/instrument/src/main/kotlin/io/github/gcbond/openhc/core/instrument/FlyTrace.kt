/*
 * 移植自 DiPlay-Geely-E01（https://github.com/MarioZero99/DiPlay-Geely-E01，GPL-3.0，提交 473fdc8）
 * 的 instrument/fly/FlyTrace.kt，只换了包名、按 OpenHC 的需要有改动。设计见 docs/CLUSTER-FLY-PORT-PLAN.md。
 *
 * 改动：这里只留「拿两份 logcat 对比出页翻没翻」的纯逻辑（[witness]、[select]、[reportLines]）；
 * 抓 logcat（root 通道、延时、重试）由应用侧做，本模块不碰安卓和 root。
 */
package io.github.gcbond.openhc.core.instrument

/** What Extra's log says about the page this swipe asked for. */
enum class PageProof { OPENED, CLOSED, DENIED, DROPPED, MISSING, UNCONFIRMED }

data class PageWitness(val proof: PageProof)

/**
 * 1885 出没出去，只有 Extraservice 的 logcat 知道。
 * 车机主缓冲大约 11 秒就被冲掉，诊断报告又只收本进程的行，所以在三指广播发出后马上抽一次：
 * 发之前抽一份 [before]，发完稍等再抽一份，两份之间多出来的行才是这一次的。
 */
object FlyTrace {
    /**
     * 给 Extraservice 主线程跑完接收器。仍远小于主缓冲被冲掉的时间。
     */
    const val CAPTURE_DELAY_MILLIS = 200L

    /** 首次未抓到新行时再等一次，避免车机主线程调度慢导致的误判。 */
    const val RETRY_DELAY_MILLIS = 250L

    /** 必须放进 ExtraUtils 的 220 字节命令上限，含退出码包装。带 threadtime 方便去重对齐。 */
    const val COMMAND = "logcat -d -v threadtime -t 200 -s Extra:D '*:S'"

    private val keys = listOf(
        "导航状态" to "导航状态",
        "mmi" to "setMMI_NavigationMod_indicator",
        "navi-front" to "Navi front",
        "navi-back" to "Navi back",
        "threefinger" to "ThreeFingerReceiver",
    )

    /** The page-proof tokens. `setInfo` prints the whole 25-byte array, so only its prefix is fixed. */
    private const val NAVIGATION = "ThreeFingerReceiver isNavigation = "
    private const val LEFT = "ThreeFingerReceiver left"
    private const val RIGHT = "ThreeFingerReceiver right"
    private const val OPEN_INFO = "setInfo = [74, 1,"
    private const val CLOSE_INFO = "setInfo = [74, 2,"

    /**
     * Compares two dumps of the same logcat. Only lines that arrived after [before] count: an old
     * `setInfo` still in the ring buffer belongs to an earlier swipe.
     */
    fun witness(before: String, after: String): PageWitness {
        val delta = newLines(before, after).joinToString("\n")
        val hasNavigation = delta.contains(NAVIGATION)
        val hasLeft = delta.contains(LEFT) && delta.contains(OPEN_INFO)
        val hasRight = delta.contains(RIGHT) && delta.contains(CLOSE_INFO)
        val proof = when {
            hasLeft -> PageProof.OPENED
            hasRight -> PageProof.CLOSED
            hasNavigation && lastNavigation(delta) == false -> PageProof.DENIED
            hasNavigation -> PageProof.DROPPED
            else -> PageProof.MISSING
        }
        return PageWitness(proof)
    }

    /** Returns only the lines in [after] that follow the overlapping suffix of [before]. */
    internal fun newLines(before: String, after: String): List<String> {
        val beforeLines = before.lineSequence().map { it.trimEnd() }.filter { it.isNotEmpty() }.toList()
        val afterLines = after.lineSequence().map { it.trimEnd() }.filter { it.isNotEmpty() }.toList()
        if (beforeLines.isEmpty() || afterLines.isEmpty()) return afterLines
        val maxOverlap = minOf(beforeLines.size, afterLines.size)
        for (overlap in maxOverlap downTo 1) {
            if (beforeLines.subList(beforeLines.size - overlap, beforeLines.size) ==
                afterLines.subList(0, overlap)
            ) {
                return afterLines.subList(overlap, afterLines.size)
            }
        }
        return afterLines
    }

    private fun lastNavigation(body: String): Boolean? {
        val at = body.lastIndexOf(NAVIGATION)
        if (at < 0) return null
        return body.startsWith("true", at + NAVIGATION.length)
    }

    /**
     * When the main logcat ring buffer has been flushed by other processes (no Extra gate lines
     * remain at all), treat a `MISSING` diff as `UNCONFIRMED` so the cluster's own 3s surface
     * timeout decides instead of aborting on a wiped buffer.
     */
    fun resolveDeviceWitness(before: String?, dump: Pair<Int?, String>): PageWitness {
        if (before == null) return PageWitness(PageProof.UNCONFIRMED)
        val result = witnessOf(dump, before)
        if (result.proof == PageProof.MISSING && select(dump.second).isEmpty()) {
            return PageWitness(PageProof.UNCONFIRMED)
        }
        return result
    }

    private fun witnessOf(dump: Pair<Int?, String>, before: String): PageWitness {
        val rc = dump.first
        if (rc == null || rc != 0) return PageWitness(PageProof.UNCONFIRMED)
        return witness(before, dump.second)
    }

    internal fun select(body: String): List<String> {
        return body.lineSequence()
            .map { it.trim() }
            .filter { line -> line.isNotEmpty() && keys.any { (_, key) -> line.contains(key) } }
            .toList()
            .takeLast(16)
    }

    /**
     * 一次抓取该写进日志的行（不带标签）：命令失败时先是 `logcat rc=…` 那一行；然后是匹配到的原文；
     * 最后五个关键字各一行 hit / miss——没抓到也是证据，只有抓到才说明 Extra 真的跑了接收器。
     */
    fun reportLines(which: String, dump: Pair<Int?, String>): List<String> {
        val lines = mutableListOf<String>()
        val rc = dump.first
        val body = dump.second
        if (rc != null && rc != 0) lines.add("fly.extra logcat rc=$rc body=${body.take(160)}")
        // 2026-12-04 实车：翻页后的三次抓取只有 miss，分不清是「Extra 没记日志」还是「root 通道超时没拿到结果」。
        if (rc == null) lines.add("fly.extra logcat 没拿到结果（root 通道超时，或者命令没发出去）")
        select(body).forEach { line -> lines.add("fly.extra $which $line") }
        keys.forEach { (label, key) ->
            val hit = body.contains(key)
            lines.add("fly.extra $label ${if (hit) "hit" else "miss"}")
        }
        return lines
    }
}
