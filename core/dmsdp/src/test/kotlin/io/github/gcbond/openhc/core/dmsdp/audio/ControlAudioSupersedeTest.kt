package io.github.gcbond.openhc.core.dmsdp.audio

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ControlAudioSupersedeTest {

    @Test
    fun offByDefault() {
        val before = ControlAudioSupersede.enabled
        try {
            ControlAudioSupersede.enabled = false
            assertFalse(ControlAudioSupersede.drop(control = true, nowMillis = 10_000, lastDataAudioAt = 10_000))
            ControlAudioSupersede.enabled = true
            assertTrue(ControlAudioSupersede.drop(control = true, nowMillis = 10_000, lastDataAudioAt = 10_000))
        } finally {
            ControlAudioSupersede.enabled = before
        }
    }

    @Test
    fun controlAudioIsDroppedOnlyWhileTheDataConnectionIsSending() {
        val before = ControlAudioSupersede.enabled
        ControlAudioSupersede.enabled = true
        try {
            // 数据连接 1 秒前送过声音：控制连接那一路是重复的。
            assertTrue(ControlAudioSupersede.drop(control = true, nowMillis = 10_000, lastDataAudioAt = 9_000))
            // 刚刚送过。
            assertTrue(ControlAudioSupersede.drop(control = true, nowMillis = 10_000, lastDataAudioAt = 10_000))
            // 超过 1.5 秒没送了：只有控制连接在送，照旧放。
            assertFalse(ControlAudioSupersede.drop(control = true, nowMillis = 10_000, lastDataAudioAt = 8_499))
            // 从没收到过数据连接上的声音。
            assertFalse(ControlAudioSupersede.drop(control = true, nowMillis = 10_000, lastDataAudioAt = ControlAudioSupersede.NEVER))
            // 数据连接自己送的不丢。
            assertFalse(ControlAudioSupersede.drop(control = false, nowMillis = 10_000, lastDataAudioAt = 10_000))
        } finally {
            ControlAudioSupersede.enabled = before
        }
    }
}
