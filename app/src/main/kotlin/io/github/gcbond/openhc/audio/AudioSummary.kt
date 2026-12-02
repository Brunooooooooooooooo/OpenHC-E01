package io.github.gcbond.openhc.audio

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TreeMap

/**
 * 这个进程里每一路声音的汇总（给诊断页和导出文件用）：包数、字节、起播 / 放空 / 出错次数、第一包和最后一包的时间。
 * 2026-12-02 车主测了「车机打电话双向无声」「音乐开着导航没声、还时不时压低音乐」，导出里一条音频日志都没有，
 * 下一次哪怕连接早就结束了，也能从这几行看出手机到底有没有送通话 / 导航那一路、送了多少、放出来没有。
 * 全部在内存里，最多留 [MAX_STREAMS] 路（一个进程里几十次连接也够）。任意线程。
 */
internal object AudioSummary {
    private class Row {
        var packets = 0L
        var bytes = 0L
        var started = 0
        var starved = 0
        var failed = 0
        var firstAt: Long = 0
        var lastAt: Long = 0
    }

    private val rows = TreeMap<String, Row>()
    private val time = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun packet(key: String, bytes: Int, nowWall: Long) = synchronized(rows) {
        val row = row(key) ?: return@synchronized
        row.packets++
        row.bytes += bytes
        if (row.firstAt == 0L) row.firstAt = nowWall
        row.lastAt = nowWall
    }

    fun started(key: String) = synchronized(rows) { row(key)?.let { it.started++ } }

    fun starved(key: String) = synchronized(rows) { row(key)?.let { it.starved++ } }

    fun failed(key: String) = synchronized(rows) { row(key)?.let { it.failed++ } }

    private fun row(key: String): Row? = rows[key] ?: if (rows.size >= MAX_STREAMS) null else Row().also { rows[key] = it }

    /** [prefix] 只取键以它开头的行（例如 `#3 `）；null 取全部。没有过声音时为空。 */
    fun report(prefix: String? = null): List<String> = synchronized(rows) {
        if (rows.isEmpty()) return@synchronized emptyList()
        rows.filter { prefix == null || it.key.startsWith(prefix) }.map { (key, r) ->
            "声音 $key：${r.packets} 包 ${(r.bytes / 1024)} KB，${if (r.firstAt == 0L) "没收到包" else "${clock(r.firstAt)}～${clock(r.lastAt)}"}；" +
                "起播 ${r.started} 次，放空 ${r.starved} 次${if (r.failed > 0) "，出错 $r.failed 次" else ""}"
        }
    }

    private fun clock(at: Long): String = time.format(Date(at))

    private const val MAX_STREAMS = 64
}
