package io.github.gcbond.openhc.platform.media

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 车机麦克风交出两倍帧数时，按数据的形状挑修法（2026-12-07 实车：按「每个采样重复」去修，车主听着像变声）。
 */
class MicRepairTest {

    /** 一段像说话的信号（带一点噪声）：6000 个采样。 */
    private fun speech(count: Int): ShortArray {
        var seed = 12345
        val out = ShortArray(count)
        var low = 0.0
        for (i in 0 until count) {
            seed = seed * 1103515245 + 12345 and 0x7fffffff
            val noise = (seed % 2001 - 1000) / 1000.0
            low = 0.92 * low + 0.08 * noise
            val v = 0.5 * sin(2 * PI * 300 * i / 16000.0) + 0.3 * sin(2 * PI * 1900 * i / 16000.0) + 3 * low
            out[i] = (v * 4000).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    @Test
    fun everySampleRepeatedIsUndoneByTakingEveryOtherOne() {
        val s = speech(16000)
        val doubled = ShortArray(32000)
        for (i in s.indices) {
            doubled[2 * i] = s[i]
            doubled[2 * i + 1] = s[i]
        }
        val a = MicRepair.analyze(doubled, 32000)
        assertTrue(a.evenOdd > 0.95, "相邻采样相同的比例 ${a.evenOdd}")
        assertEquals(MicRepair.Mode.SAMPLES, a.mode)
    }

    @Test
    fun repeatedBlocksAreUndoneByDroppingEveryOtherBlock() {
        val s = speech(16000)
        val period = 320
        val blocks = s.size / period
        val doubled = ShortArray(s.size * 2)
        for (b in 0 until blocks) {
            System.arraycopy(s, b * period, doubled, (2 * b) * period, period)
            System.arraycopy(s, b * period, doubled, (2 * b + 1) * period, period)
        }
        val a = MicRepair.analyze(doubled, doubled.size)
        assertTrue(a.evenOdd < 0.1, "相邻采样相同的比例 ${a.evenOdd}")
        assertTrue(a.lagEqual > 0.4, "隔一段相同的比例 ${a.lagEqual}")
        assertEquals(MicRepair.Mode.BLOCKS, a.mode)
        assertEquals(period, a.lag)
        // 修回去：隔一段丢一段，按 1000 个一块地喂（不按段边界），得到的和原信号一样。
        val dropper = MicRepair.BlockDropper(a.lag)
        val kept = ShortArray(1000)
        val out = ShortArray(s.size)
        var written = 0
        var at = 0
        while (at < doubled.size) {
            val n = minOf(1000, doubled.size - at)
            val k = dropper.process(doubled.copyOfRange(at, at + n), n, kept)
            System.arraycopy(kept, 0, out, written, k)
            written += k
            at += n
        }
        assertEquals(s.size, written)
        for (i in s.indices) assertEquals(s[i].toInt(), out[i].toInt(), "采样 $i")
    }

    @Test
    fun aRealDoubleRateSignalIsAveraged() {
        // 真的按 32000Hz 采的 3kHz 正弦：没有相同的采样。
        val x = ShortArray(32000) { (sin(2 * PI * 3000 * it / 32000.0) * 8000).toInt().toShort() }
        val a = MicRepair.analyze(x, x.size)
        assertTrue(a.evenOdd < 0.1, "相邻采样相同的比例 ${a.evenOdd}")
        assertEquals(MicRepair.Mode.AVERAGE, a.mode)
        // 取平均再隔一个：输出第 1000 个是输入第 2000、2001 个的平均。
        val resampler = PcmResampler(32000, 16000, 8000)
        val out = ShortArray(resampler.maxOutputFrames(x.size))
        val n = resampler.process(x, x.size, out)
        assertTrue(n in 15999..16001, "输出 $n 帧")
        assertEquals<Int>(((x[2000] + x[2001]) / 2).toInt(), out[1000].toInt(), "两个的平均")
    }

    @Test
    fun averagingSuppressesWhatIsAboveTheNewNyquist() {
        // 12kHz 的成分（直接隔一个取会折成 4kHz 的啸叫）：两个一平均、再隔一个取，剩下不到三分之一。
        val x = ShortArray(32000) { (sin(2 * PI * 12000 * it / 32000.0) * 8000).toInt().toShort() }
        val resampler = PcmResampler(32000, 16000, 8000)
        val out = ShortArray(resampler.maxOutputFrames(x.size))
        val n = resampler.process(x, x.size, out)
        var peak = 0
        for (i in 0 until n) peak = maxOf(peak, abs(out[i].toInt()))
        assertTrue(peak < 8000 / 3 + 200, "剩下的幅度 $peak")
    }

    @Test
    fun pitchPeriodicityIsNotMistakenForRepetition() {
        // 200Hz 的「音高」：隔一个周期（32k 速率下 160 个采样）很像，但没有一个采样是相同的。不能当成重复。
        val x = ShortArray(32000) { i ->
            val t = i / 32000.0
            val v = sin(2 * PI * 200 * t) + 0.5 * sin(2 * PI * 400 * t) + 0.3 * sin(2 * PI * 600 * t) + 0.2 * sin(2 * PI * 2500 * t)
            (v * 5000).toInt().toShort()
        }
        val a = MicRepair.analyze(x, x.size)
        assertTrue(a.evenOdd < 0.1, "相邻采样相同的比例 ${a.evenOdd}")
        assertTrue(a.lagEqual > 0.9, "隔一段相同的比例 ${a.lagEqual}（信号本身有周期）")
        assertEquals(MicRepair.Mode.AVERAGE, a.mode)
        assertEquals(MicRepair.Mode.AVERAGE, a.mode)
    }

    @Test
    fun tooLittleOrSilentDataFallsBackToTheOldWay() {
        assertEquals(MicRepair.Mode.SAMPLES, MicRepair.analyze(ShortArray(100), 100).mode)
        assertEquals(0.0, MicRepair.equalFraction(ShortArray(4000), 4000, 100), "没有声音")
    }
}
