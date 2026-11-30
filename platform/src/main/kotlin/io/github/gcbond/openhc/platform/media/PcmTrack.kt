package io.github.gcbond.openhc.platform.media

import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build

/**
 * 建 16 位 PCM 的流模式音轨。正式播放（[AudioPlayer]）和设置页的试听（[AudioPreview]）都用它，
 * 试听听到的就是连上以后实际走的路。
 *
 * - 声道 [AudioStreamChoice.AUTO]：按 [AudioUsage] 的属性建（[trackAttributes]），安卓 8.0 起可以要低延迟输出。
 * - 声道 1～20：用按声道号建音轨的老接口，车机厂商自己加的声道号要靠它。老接口没有低延迟输出。
 *   系统不认的号多半照样建成、当媒体放（标准安卓只直接拒绝 10 号），所以建成不代表车机认了这个号，
 *   以车机上实际听到的为准；只有抛异常或没初始化成功才算被拒，这时退回按用途建。
 */
object PcmTrack {

    class Built(
        val track: AudioTrack,
        /** 这一路实际走了哪条路，给日志和试听结果看；按用途建、属性也没有特别之处时为空。 */
        val route: String,
        /** 向系统要了低延迟输出。 */
        val lowLatencyRequested: Boolean,
        /** 指定的声道号被系统拒绝，退回了按用途建。 */
        val streamRejected: Boolean,
    )

    /**
     * 建一条音轨。[stream] 是 [AudioStreamChoice] 的值；[bufferBytes] 是申请的缓冲。
     * 按用途也建不起来时抛异常，消息给日志看。
     */
    fun build(
        usage: AudioUsage,
        stream: Int,
        sampleRate: Int,
        channelMask: Int,
        bufferBytes: Int,
        lowLatency: Boolean,
    ): Built {
        val choice = AudioStreamChoice.normalize(stream)
        var rejection: String? = null
        if (choice != AudioStreamChoice.AUTO) {
            val byNumber = byStreamNumber(choice, sampleRate, channelMask, bufferBytes)
            byNumber.getOrNull()?.let { track ->
                return Built(track, "声道 $choice 号（按号建，没有低延迟输出）", lowLatencyRequested = false, streamRejected = false)
            }
            val why = byNumber.exceptionOrNull()
            rejection = "声道 $choice 号被系统拒绝（${why?.javaClass?.simpleName}：${why?.message}），改按用途建"
        }
        // E01 是安卓 5.1：AudioTrack.Builder（6.0 起）、性能模式（8.0 起）都没有，一律走老构造函数。
        // 通话那一路在 E01 上走媒体流：见 [callOnMediaStream]。
        val stream = when (usage) {
            AudioUsage.CALL -> if (callOnMediaStream()) android.media.AudioManager.STREAM_MUSIC else android.media.AudioManager.STREAM_VOICE_CALL
            AudioUsage.RINGTONE -> android.media.AudioManager.STREAM_RING
            else -> android.media.AudioManager.STREAM_MUSIC
        }
        val track = try {
            @Suppress("DEPRECATION")
            AudioTrack(stream, sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT, bufferBytes, AudioTrack.MODE_STREAM)
        } catch (e: Exception) {
            throw IllegalStateException("音轨建不起来（老构造）：${e.message}", e)
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            throw IllegalStateException("音轨没有初始化成功（老构造）")
        }
        val route = listOfNotNull(rejection, "老构造（安卓 5.1，流 $stream${if (usage == AudioUsage.CALL && stream == android.media.AudioManager.STREAM_MUSIC) "，通话走媒体流" else ""}）")
            .joinToString("；")
        return Built(track, route, lowLatencyRequested = false, streamRejected = rejection != null)
    }

    /**
     * E01 适配：通话声音走媒体流，不走通话流。
     * 2026-11-30 实车：车机接管通话声音后听不到（媒体声音正常）。这台车的蓝牙是 NForetek 的用户态协议栈（车机蓝牙组件），
     * 手机一进入通话，原车蓝牙按 HFP 报的通话状态打开通话音频通道（SCO），系统就把 `STREAM_VOICE_CALL` 改道送到
     * 原车蓝牙的 SCO 上；可通话声音其实是从 HiCar 传过来的，SCO 上什么都没有，于是静音。媒体流不受影响。
     * 车主要改回去：设置里把声道号固定成别的号（按号建音轨在前面，不走到这里）。
     * 只对已经确认是 E01 的车机这么做；别的车机、没查过之前照旧走通话流。
     */
    fun callOnMediaStream(): Boolean = io.github.gcbond.openhc.platform.bluetooth.E01BtBridge.knownE01() == true

    /** 按声道号建：抛异常或没初始化成功都算被拒（没初始化成功的当场释放）。 */
    private fun byStreamNumber(stream: Int, sampleRate: Int, channelMask: Int, bufferBytes: Int): Result<AudioTrack> {
        val track = try {
            // 故意用老接口：厂商加的声道号只有它认，新的属性写法只认标准用途。
            @Suppress("DEPRECATION")
            AudioTrack(stream, sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT, bufferBytes, AudioTrack.MODE_STREAM)
        } catch (e: Exception) {
            return Result.failure(e)
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return Result.failure(IllegalStateException("没有初始化成功"))
        }
        return Result.success(track)
    }
}
