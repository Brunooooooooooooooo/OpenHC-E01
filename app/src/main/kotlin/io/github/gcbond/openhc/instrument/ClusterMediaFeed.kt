package io.github.gcbond.openhc.instrument

import android.content.Context
import io.github.gcbond.openhc.core.dmsdp.AudioMetadataInfo
import io.github.gcbond.openhc.platform.log.Log

/**
 * 仪表音乐卡片的入口：连接控制器拿到手机的音频元数据（车辆数据 515）就交到这里，设置里关着就只记日志。
 * 卡片对象按需建、整个应用一个；投屏结束清屏。
 */
object ClusterMediaFeed {
    private const val TAG = "OpenHC-ClusterMedia"

    @Volatile
    var enabled: Boolean = true

    private var card: ClusterMediaCard? = null

    fun attach(context: Context) {
        if (card == null) card = ClusterMediaCard(context.applicationContext)
    }

    /** 手机发来一条曲目信息。任何线程可调。 */
    fun onMediaInfo(info: AudioMetadataInfo, from: String) {
        val playing = !isPaused(info.status)
        if (!enabled) {
            Log.i(TAG, "[$from] 曲目信息（仪表音乐卡片关着，只记日志）：${info.title} - ${info.by} / ${info.album ?: "-"} ${info.elapsedSeconds ?: "?"}/${info.totalSeconds ?: "?"}s 状态 ${info.status ?: "?"}")
            return
        }
        val c = card ?: return
        Log.i(TAG, "[$from] 曲目信息 → 仪表：${info.title} - ${info.by} / ${info.album ?: "-"} ${if (playing) "播放" else "暂停"}")
        c.update(info.title, info.by, info.album, playing)
    }

    /** 投屏结束：仪表上的曲目清掉（保留服务绑定，下次直接发）。 */
    fun onProjectionEnded(from: String) {
        val c = card ?: return
        Log.i(TAG, "[$from] 投屏结束，清仪表上的曲目")
        c.clear()
    }

    /** 「状态」字段叫什么文档没写：先认这几个值是暂停，其他（包括没有）都当播放中。 */
    internal fun isPaused(status: String?): Boolean {
        val s = status?.trim()?.lowercase() ?: return false
        return s == "0" || s == "2" || s == "pause" || s == "paused" || s == "stop" || s == "stopped"
    }
}
