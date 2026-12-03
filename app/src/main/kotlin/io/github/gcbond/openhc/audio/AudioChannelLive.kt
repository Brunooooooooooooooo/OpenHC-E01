package io.github.gcbond.openhc.audio

import io.github.gcbond.openhc.platform.media.AudioPreview
import io.github.gcbond.openhc.platform.media.AudioStreamChoice
import io.github.gcbond.openhc.platform.media.AudioUsage
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 声道设置改了要马上生效：设置页「声道测试」改完调 [changed]，正在放声音的 [AudioOutput] 听到就把那一路的播放器关掉，
 * 下一包声音到来时按新设置重建（不用重连）。「导航出声时压低音乐」改了调 [duckChanged]，只重算音量。进程内的事，任意线程可调。
 */
object AudioChannelLive {
    private val listeners = CopyOnWriteArrayList<(AudioUsage) -> Unit>()
    private val duckListeners = CopyOnWriteArrayList<() -> Unit>()

    fun listen(listener: (AudioUsage) -> Unit) {
        listeners.add(listener)
    }

    fun ignore(listener: (AudioUsage) -> Unit) {
        listeners.remove(listener)
        duckListeners.clear()
    }

    fun changed(usage: AudioUsage) {
        for (listener in listeners) listener(usage)
    }

    /** 「导航出声时压低音乐」改了：只重算音量，不动播放器。 */
    fun listenDuck(listener: () -> Unit) {
        duckListeners.add(listener)
    }

    fun duckChanged() {
        for (listener in duckListeners) listener()
    }
}

/**
 * E01 车机的声道号和名字（安卓老式的流类型）。表来自嘉际固件的 `com.ecarx.xui.adaptapi.policy.AudioPolicy`
 * （和 DiPlay 在 E01 上用的 `STREAM_NAVI_TTS = 10` 对得上）；本车没核过，以「试听」听没听到为准。
 * 0 通话、6 蓝牙 SCO 不给选：车机通话时系统把它们改道到原车蓝牙的 SCO，放上去就没声（2026-11-30 实车）。
 * 12 表里没有；7、8 是系统强制音和拨号音，没用。
 */
object CarStreamNames {
    /** 给选的号：自动在最前。 */
    val choices = listOf(
        AudioStreamChoice.AUTO, 1, 2, 3, 4, 5, 9, 10, 11, 13, 14, 15,
    )

    fun label(stream: Int): String = when (stream) {
        AudioStreamChoice.AUTO -> "自动"
        1 -> "1 系统"
        2 -> "2 铃声"
        3 -> "3 媒体"
        4 -> "4 闹钟"
        5 -> "5 通知"
        9 -> "9 TTS"
        10 -> "10 导航播报"
        11 -> "11 ECall"
        13 -> "13 AM"
        14 -> "14 FM"
        15 -> "15 来电提示"
        else -> "$stream 号"
    }
}

/**
 * 「试听」的结果按（用途、声道）记最后一条，导出诊断时带上：车机上按号建音轨多半都建得成，建成不代表车机认了这个号，
 * 所以结果行里写明走的哪条路；响没响要人听，页面上写「放出」只是说写进去了。
 */
object AudioPreviewLog {
    private val entries = LinkedHashMap<String, String>()

    @Synchronized
    fun record(usage: AudioUsage, result: AudioPreview.Result) {
        val head = "${usage.label} ${CarStreamNames.label(result.stream)}"
        val tail = if (result.error != null) {
            "没放出来：${result.error}"
        } else if (result.streamRejected) {
            "号被系统拒绝，改按用途放：${result.route}"
        } else {
            "写出去了：${result.route}"
        }
        entries[head] = tail
    }

    @Synchronized
    fun report(): List<String> = entries.map { "${it.key}：${it.value}" }
}
