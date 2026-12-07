package io.github.gcbond.openhc.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 一再放空时把重新起播的门槛抬高（2026-12-07 实车：叫完手机上的语音助手之后，手机把媒体声音改成约每半秒集中送一批，
 * 80ms 的起播门槛撑不到下一批，音乐每半秒断一次）。
 */
class AudioResumeThresholdTest {
    private fun seconds(s: Long) = s * 1_000_000_000L

    /** 16 位单声道：每帧 2 个字节。 */
    private fun chunk(frames: Int) = ByteArray(frames * 2)

    @Test
    fun repeatedStarvationRaisesTheThresholdAndCalmLowersIt() {
        var now = 0L
        val q = AudioJitterQueue(startFrames = 80, targetFrames = 100, maxFrames = 300, clockNanos = { now })
        assertEquals(80, q.resumeThresholdFrames, "没放空过就是起播门槛")
        q.offer(chunk(100), 100)
        assertTrue(q.isReleasing)
        now = seconds(1)
        q.onStarved()
        assertEquals(80, q.resumeThresholdFrames, "第一次放空先不抬")
        assertTrue(q.isReleasing, "手里还有 100 帧，不低于门槛，接着放")

        // 两秒之内又放空：每放一次抬一个起播门槛。每次先让手里有一点、处在往外放的状态，再放空。
        now = seconds(2)
        q.take(0)
        q.onStarved()
        assertEquals(160, q.resumeThresholdFrames)
        now = seconds(2) + 500_000_000L
        q.offer(chunk(200), 200)
        q.take(0)
        q.onStarved()
        assertEquals(240, q.resumeThresholdFrames)
        // 抬到最多 12 个起播门槛（960 帧）。
        repeat(20) {
            now += seconds(1)
            q.offer(chunk(2_000), 2_000)
            q.take(0)
            q.onStarved()
        }
        assertEquals(80 * 12, q.resumeThresholdFrames)

        // 门槛抬高期间，硬上限和削峰下限都跟着抬：一下子来一大批，只丢到门槛，不会又放空。
        now += seconds(1)
        // 一下子来 2000 帧（一小块一小块地到）：只丢到门槛附近，不会丢到目标又放空。
        repeat(100) { q.offer(chunk(20), 20) }
        assertTrue(q.bufferedFrames in (80 * 12)..(80 * 12 * 3 / 2), "硬上限跟着门槛抬，实际 ${q.bufferedFrames}")
        assertTrue(q.isReleasing)

        // 很久不再放空：再放空时门槛降一级。
        now += seconds(60)
        q.take(0)
        q.onStarved()
        assertEquals(80 * 11, q.resumeThresholdFrames)
    }

    @Test
    fun aRaisedThresholdIsNotTrimmedBackToTheTargetWhileReleasing() {
        var now = 0L
        val q = AudioJitterQueue(startFrames = 80, targetFrames = 100, maxFrames = 300, startWindowMillis = 1_000, clockNanos = { now })
        q.offer(chunk(100), 100)
        q.onStarved()
        now = seconds(1)
        q.onStarved()
        assertEquals(160, q.resumeThresholdFrames, "两秒内第二次放空")
        assertFalse(q.isReleasing, "手里的不够抬高的门槛，先攒")
        // 一批到了：攒够 300 帧，起播窗口里不会被削回目标（削回 100 又会放空）。
        repeat(30) { q.offer(chunk(10), 10) }
        assertTrue(q.isReleasing)
        val first = q.take(0)
        assertTrue(first != null)
        assertTrue(q.bufferedFrames >= 150, "起播窗口里只丢到门槛（取走一块之前不低于门槛），实际还剩 ${q.bufferedFrames}")
    }
}
