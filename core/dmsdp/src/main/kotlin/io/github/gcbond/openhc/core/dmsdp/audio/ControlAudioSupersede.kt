package io.github.gcbond.openhc.core.dmsdp.audio

/**
 * 控制连接上的声音要不要丢掉：手机的声音数据连接已经在送声音时，控制连接那一路送的是**同一份声音**。
 *
 * 为什么要丢：两条路各自按自己的分路规则建播放器，控制连接那一路按 SSRC 判成媒体，数据连接那一路带着包尾路号判成通话，
 * 于是同一句话被两个播放器各放一遍，缓冲还差两三百毫秒，听起来是糊、闷、像被压住
 * （2026-12-08 实车：微信语音期间同时有「媒体（源 1512）」和「媒体（第 8 路）」两个播放器在放）。
 *
 * 判据只看时间：数据连接这么久之内收到过声音，就认为数据连接这条主路在工作，控制连接那一路是重复的。
 * 手机的数据连接一直连不上、只有控制连接在送声音时，这里永远不会命中，照旧从控制连接放。
 *
 * 做法和常数来自 LinkeZhang/OpenHC 的 android4-support 分支（0.3.5，提交 3b08e10）。
 *
 * **本车上默认不开**：2026-12-05 实车看到小艺的声音也是从控制连接送来的（「媒体（源 1512）」），
 * 它和音乐不是同一份声音。开着的话，放音乐时小艺的回答会被丢掉。所以做成设置里的试验开关（默认关），由车主在车上比较。
 */
object ControlAudioSupersede {
    /** 数据连接上的声音这么久之内收到过，就算主路还在工作。 */
    const val DATA_ACTIVE_MILLIS = 1_500L

    /** 从没收到过数据连接上的声音。 */
    const val NEVER = Long.MIN_VALUE

    /** 设置里的试验开关（「丢掉控制连接上的重复声音」），默认关。 */
    @Volatile
    var enabled: Boolean = false

    /**
     * 这一包该不该丢。
     *
     * @param control 这一包是不是从控制连接来的
     * @param nowMillis 收到这一包的时刻（单调时钟毫秒）
     * @param lastDataAudioAt 最近一次收到数据连接上声音的时刻，从没收到过传 [NEVER]
     */
    fun drop(control: Boolean, nowMillis: Long, lastDataAudioAt: Long): Boolean {
        if (!enabled) return false
        if (!control) return false
        if (lastDataAudioAt == NEVER) return false
        val since = nowMillis - lastDataAudioAt
        return since in 0..DATA_ACTIVE_MILLIS
    }
}
