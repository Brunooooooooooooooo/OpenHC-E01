package io.github.gcbond.openhc.instrument

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import io.github.gcbond.openhc.core.instrument.ClusterMediaText
import io.github.gcbond.openhc.platform.instrument.IDimTransListener
import io.github.gcbond.openhc.platform.log.Log
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 仪表音乐卡片：把曲目 / 歌手 / 专辑 / 播放状态经东软的仪表媒体服务（`IDimTransListener`）送进仪表。
 * 照 DiPlay-Geely-E01 的 XingruiInstrumentBridge（GPL-3.0，提交 473fdc8）搬的精简版：去掉了封面槽位、日/韩文优化和融合桌面的源切换。
 *
 * 要点（都是 DiPlay 实车踩出来的）：
 * - 车机上有两个进程提供同一个服务（instrumentserver uid 10028、extraservice uid 1000），东软的回调只注册在其中一个上；
 *   两个都发，没回调的那个什么都不做，有回调的那个才进 CAN。
 * - 每次 updateMedia 之前先 onSourceChanged：东软初始状态是 -101，没调过就整包丢掉。
 * - 音源 2（蓝牙）在 Settings.System `BTAudio` 不是 Connected 时整包被丢；A2DP 一断东软就把它写成 Disconnected，发之前改回来。
 * - CAN 一帧 31 字；两次发送至少隔 [MIN_SEND_INTERVAL_MS]，相同的文字不重发。
 */
class ClusterMediaCard(context: Context) {

    private class Endpoint(val component: ComponentName) {
        var binder: IBinder? = null
        var listener: IDimTransListener? = null
        var bound = false
        var death: IBinder.DeathRecipient? = null
        var connection: ServiceConnection? = null
    }

    private class Pending(val title: String, val artist: String, val album: String, val playing: Boolean)

    private val appContext = context.applicationContext
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OpenHC-ClusterMedia").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }
    private val released = AtomicBoolean(false)
    private val lock = Any()
    private var pending: Pending? = null
    private var lastSentKey: String? = null
    private var lastSentAtMs = -MIN_SEND_INTERVAL_MS
    private var receiverRegistered = false

    /** 车机上有没有这个服务（两个进程有一个能解析到就算）。 */
    val isSupported: Boolean
        get() = endpoints.any { ep ->
            runCatching { appContext.packageManager.resolveService(intentFor(ep.component), 0) != null }.getOrDefault(false)
        }

    private val endpoints = listOf(
        ComponentName(PKG_INSTRUMENT_SERVER, CLS_MEDIA_SERVICE),
        ComponentName(PKG_EXTRA_SERVICE, CLS_MEDIA_SERVICE),
    ).map { component ->
        Endpoint(component).also { ep ->
            ep.death = IBinder.DeathRecipient {
                Log.w(TAG, "仪表媒体服务没了：$component")
                ep.binder?.let { b -> ep.death?.let { runCatching { b.unlinkToDeath(it, 0) } } }
                ep.binder = null
                ep.listener = null
                ep.bound = false
            }
            ep.connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    Log.i(TAG, "连上仪表媒体服务：$name")
                    ep.binder = service
                    runCatching { service?.let { s -> ep.death?.let { s.linkToDeath(it, 0) } } }
                    ep.listener = service?.let { IDimTransListener.Stub.asInterface(it) }
                    // 服务刚起来时缓存的那首要补发一次（仪表要的是当前这首）。
                    if (released.get()) return
                    val p = synchronized(lock) { if (lastSentKey == null) null else Pending(lastTitle, lastArtist, lastAlbum, lastPlaying) }
                    if (p != null) executor.execute { send(p, force = true) }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    Log.w(TAG, "仪表媒体服务断了：$name")
                    ep.binder?.let { b -> ep.death?.let { runCatching { b.unlinkToDeath(it, 0) } } }
                    ep.binder = null
                    ep.listener = null
                    ep.bound = false
                }
            }
        }
    }

    /** 仪表要「当前播放信息」时（东软 AudioRequireAction 3）把缓存的那首再发一遍。 */
    private val audioRequireReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getIntExtra(EXTRA_BROADCAST_ACTION, -1) != ACTION_GET_PLAY_INFO) return
            val p = synchronized(lock) { if (lastSentKey == null) null else Pending(lastTitle, lastArtist, lastAlbum, lastPlaying) } ?: return
            Log.i(TAG, "仪表要播放信息，补发：${p.title} - ${p.artist}")
            executor.execute { send(p, force = true) }
        }
    }

    private var lastTitle = " "
    private var lastArtist = " "
    private var lastAlbum = " "
    private var lastPlaying = false

    /** 更新曲目。文字会整理到仪表能吃的样子；相同的文字不重发。任何线程可调。 */
    fun update(title: String?, artist: String?, album: String?, playing: Boolean) {
        if (released.get()) return
        if (!isSupported) {
            if (!unsupportedLogged) {
                unsupportedLogged = true
                Log.i(TAG, "这台车没有东软仪表媒体服务，仪表音乐卡片不开")
            }
            return
        }
        val p = Pending(ClusterMediaText.format(title), ClusterMediaText.format(artist), ClusterMediaText.format(album), playing)
        val key = "${p.title}|${p.artist}|${p.album}|${p.playing}"
        synchronized(lock) {
            if (key == lastSentKey && pending == null) return
            pending = p
            lastTitle = p.title
            lastArtist = p.artist
            lastAlbum = p.album
            lastPlaying = p.playing
        }
        bind()
        executor.execute {
            // 去抖：切歌时手机常常连发几条（标题、进度、状态），等一等只发最后一条。
            try {
                Thread.sleep(DEBOUNCE_MS)
            } catch (_: InterruptedException) {
                return@execute
            }
            val current = synchronized(lock) { val q = pending; pending = null; q } ?: return@execute
            send(current)
        }
    }

    /** 清掉仪表上的曲目（投屏结束时）。不解绑服务。 */
    fun clear() {
        if (released.get()) return
        if (!isSupported) return
        synchronized(lock) {
            pending = null
            lastSentKey = null
            lastTitle = " "
            lastArtist = " "
            lastAlbum = " "
            lastPlaying = false
        }
        bind()
        executor.execute {
            runCatching {
                eachService { label, s ->
                    ensureBtAudio()
                    s.onSourceChanged(SOURCE)
                    s.updateMedia(0, " ", " ", " ", "", SOURCE)
                    s.onAction(2, SOURCE)
                    Log.i(TAG, "已清掉仪表上的曲目（$label）")
                }
            }.onFailure { Log.w(TAG, "清仪表曲目出错：${it}") }
        }
    }

    /** 投屏彻底结束：清屏、收广播、解绑。之后 [update] 不再发。 */
    fun release() {
        if (!released.compareAndSet(false, true)) return
        clear()
        executor.execute {
            runCatching { if (receiverRegistered) appContext.unregisterReceiver(audioRequireReceiver) }
            receiverRegistered = false
            for (ep in endpoints) {
                if (ep.bound) runCatching { appContext.unbindService(ep.connection!!) }
                ep.bound = false
                ep.binder?.let { b -> ep.death?.let { runCatching { b.unlinkToDeath(it, 0) } } }
                ep.binder = null
                ep.listener = null
            }
            executor.shutdown()
        }
    }

    private fun bind() {
        runCatching {
            if (!receiverRegistered) {
                appContext.registerReceiver(audioRequireReceiver, IntentFilter(ACTION_AUDIO_REQUIRE))
                receiverRegistered = true
            }
        }.onFailure { Log.w(TAG, "收不到仪表的播放信息请求：${it}") }
        for (ep in endpoints) {
            if (ep.bound) continue
            val resolvable = runCatching { appContext.packageManager.resolveService(intentFor(ep.component), 0) != null }.getOrDefault(false)
            if (!resolvable) continue
            ep.bound = runCatching { appContext.bindService(intentFor(ep.component), ep.connection!!, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
            if (!ep.bound) Log.w(TAG, "绑不上仪表媒体服务 ${ep.component}")
        }
    }

    private fun intentFor(component: ComponentName): Intent = Intent(ACTION_MEDIA_SERVICE).setComponent(component)

    private fun live(): List<Pair<String, IDimTransListener>> = endpoints.mapNotNull { ep ->
        val l = ep.listener
        if (l != null) "${ep.component.packageName}" to l else null
    }

    private fun ensureBtAudio(): Boolean {
        val before = runCatching { Settings.System.getString(appContext.contentResolver, KEY_BT_AUDIO) }.getOrNull()
        if (before == BT_AUDIO_CONNECTED) return true
        val ok = runCatching { Settings.System.putString(appContext.contentResolver, KEY_BT_AUDIO, BT_AUDIO_CONNECTED) }.getOrDefault(false)
        val after = runCatching { Settings.System.getString(appContext.contentResolver, KEY_BT_AUDIO) }.getOrNull()
        Log.i(TAG, "BTAudio before='$before' after='$after' 写入${if (ok) "成功" else "失败（音源 2 可能被丢）"}")
        return ok || after == BT_AUDIO_CONNECTED
    }

    private inline fun eachService(block: (String, IDimTransListener) -> Unit) {
        for ((label, s) in live()) {
            try {
                block(label, s)
            } catch (e: Exception) {
                Log.w(TAG, "仪表媒体服务 $label 调用失败：$e")
            }
        }
        if (live().isEmpty()) {
            Log.i(TAG, "仪表媒体服务还没连上，这条先不发")
            bind()
        }
    }

    private fun send(p: Pending, force: Boolean = false) {
        if (released.get()) return
        val key = "${p.title}|${p.artist}|${p.album}|${p.playing}"
        synchronized(lock) {
            if (!force && key == lastSentKey) return
        }
        // 两次之间至少隔 [MIN_SEND_INTERVAL_MS]：进度刷新不需要这么密，CAN 也发不了这么快。
        val wait = MIN_SEND_INTERVAL_MS - (SystemClock.uptimeMillis() - lastSentAtMs)
        if (wait > 0) {
            try {
                Thread.sleep(wait)
            } catch (_: InterruptedException) {
                return
            }
        }
        if (live().isEmpty()) {
            Log.i(TAG, "仪表媒体服务还没连上，${p.title} - ${p.artist} 先记着，连上再发")
            synchronized(lock) { pending = p }
            bind()
            return
        }
        val btOk = ensureBtAudio()
        eachService { label, s ->
            s.onSourceChanged(SOURCE)
            s.updateMedia(0, p.title, p.album, p.artist, ClusterMediaText.PLAYING_MEDIA_PATH, SOURCE)
            s.onAction(if (p.playing) ACTION_PLAY else ACTION_PAUSE, SOURCE)
            Log.i(TAG, "已送仪表（$label，音源 $SOURCE，${if (p.playing) "播放" else "暂停"}，BTAudio ${if (btOk) "Connected" else "没写成"}）：${p.title} - ${p.artist} / ${p.album}")
        }
        synchronized(lock) {
            lastSentKey = key
        }
        lastSentAtMs = SystemClock.uptimeMillis()
    }

    private companion object {
        const val TAG = "OpenHC-ClusterMedia"
        const val PKG_INSTRUMENT_SERVER = "com.neusoft.shockwave.instrumentserver"
        const val PKG_EXTRA_SERVICE = "com.neusoft.extraservice"
        const val CLS_MEDIA_SERVICE = "com.ecarx.xui.adaptapi.diminteraction.MediaService"
        const val ACTION_MEDIA_SERVICE = "com.ecarx.xui.adaptapi.diminteraction.MediaService"
        const val ACTION_AUDIO_REQUIRE = "com.neusoft.optimus.mmi.AudioRequireAction"
        const val EXTRA_BROADCAST_ACTION = "broadcastAction"
        const val ACTION_GET_PLAY_INFO = 3
        const val KEY_BT_AUDIO = "BTAudio"
        const val BT_AUDIO_CONNECTED = "Connected"
        const val SOURCE = 2
        const val ACTION_PLAY = 1
        const val ACTION_PAUSE = 2
        const val MIN_SEND_INTERVAL_MS = 2_000L
        const val DEBOUNCE_MS = 400L
    }

    private var unsupportedLogged = false
}
