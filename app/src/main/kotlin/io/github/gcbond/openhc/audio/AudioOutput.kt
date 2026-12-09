package io.github.gcbond.openhc.audio

import android.content.Context
import android.os.SystemClock
import io.github.gcbond.openhc.core.dmsdp.audio.AudioBus
import io.github.gcbond.openhc.core.dmsdp.audio.AudioCodec
import io.github.gcbond.openhc.core.dmsdp.audio.AudioEndReason
import io.github.gcbond.openhc.core.dmsdp.audio.AudioEvent
import io.github.gcbond.openhc.core.dmsdp.audio.AudioPacket
import io.github.gcbond.openhc.core.dmsdp.audio.AudioRoute
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamInfo
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamListener
import io.github.gcbond.openhc.core.dmsdp.audio.AudioTransport
import io.github.gcbond.openhc.core.dmsdp.audio.CarAudioFocus
import io.github.gcbond.openhc.core.dmsdp.audio.PcmByteOrder
import io.github.gcbond.openhc.core.dmsdp.audio.PhoneAudioFocus
import io.github.gcbond.openhc.core.dmsdp.audio.PhoneCallPhase
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.media.AudioFocusController
import io.github.gcbond.openhc.platform.media.AudioFocusPolicy
import io.github.gcbond.openhc.platform.media.AudioPlayer
import io.github.gcbond.openhc.platform.media.AudioTuning
import io.github.gcbond.openhc.platform.media.AudioUsage
import io.github.gcbond.openhc.settings.AudioPreferences
import java.io.Closeable
import java.util.EnumMap
import kotlin.concurrent.thread

/**
 * 一次连接的声音出口：接会话的音频回调（都在协议线程上），按数据会话里的每一路（SSRC）和它该放的通道各建一个
 * [AudioPlayer]：媒体、导航、提示与语音、通话各用各的音轨用途，导航放完不影响音乐。调试构建顺带把原始字节和识别结果
 * 写进抓包文件（[AudioCapture]）。日志标签 `OpenHC-Audio`。
 *
 * - 播放器在这一路第一包音频到来时才建（采样参数取自那次数据会话，编码按载荷判断的实际编码），数据会话结束或数据连接断开就关。
 *   识别时判为「不像声音」的载荷不放，免得放出噪声。缓冲参数在连接开始时读一次设置。
 * - 音频焦点（[AudioFocusController]）：手机的焦点消息、各路开始和停止出声、手机的通话状态（来电 / 通话中 / 挂断）和
 *   语音助手状态交给它，它决定申请和放弃；车机别的应用抢走焦点时它让我们压低或静音，并经 [tellPhone] 告诉手机暂停或恢复；
 *   来电和通话中媒体在本地静音，挂断后恢复。
 * - 声明 PCM 时的判定（[AudioEvent.CodecVerdict]）按手机记进设置（[AudioPreferences.recordPcmVerdict]），
 *   「不出声」的手机下次连接改声明 AAC。
 * - 每一路每 [STATS_EVERY] 包记一行统计，带我们这边的延迟拆分。
 */
internal class AudioOutput(
    context: Context,
    private val attemptId: Int,
    /** 无线连接：音乐和导航多垫 [WIRELESS_CUSHION_MILLIS]（[AudioTuning.withCushion]），电话、提示与语音、铃声不垫。 */
    private val wireless: Boolean = false,
    /** 我们是不是在替手机拿着媒体焦点，变化时在焦点线程上回调（媒体按钮会话跟着它建和关）。 */
    private val mediaFocusChanged: (Boolean) -> Unit = {},
    /** 把车机的焦点变化告诉手机（实现方投到协议线程上发）。 */
    private val tellPhone: (CarAudioFocus) -> Unit,
) : AudioStreamListener, Closeable {
    private val app: Context = context.applicationContext ?: context
    private val lock = Any()
    private val prefs = AudioPreferences(app)

    /** 连接开始时读一次；设置页「声道测试」改了音乐 / 导航行道时在 [channelListener] 里重读，当场生效。 */
    private var tuning: AudioTuning = prefs.playbackTuning()

    /**
     * 声道设置改了：重读设置，把这一用途正在放声音的播放器关掉，下一包声音到来时 [streamFor] 按新设置重建。
     * 在锁里只做摘除，关播放器出锁再做（同 [stopSession]）。连接关掉后 [closed] 为真，什么都不动。
     */
    private val channelListener: (AudioUsage) -> Unit = { usage ->
        val gone = synchronized(lock) {
            tuning = prefs.playbackTuning()
            if (closed) {
                emptyList()
            } else {
                streams.values.filter { it.usage == usage }.also { list -> for (stream in list) streams.remove(stream.key) }
            }
        }
        for (stream in gone) {
            Log.i(TAG, "[$attemptId] 声道设置改了（${usage.label}），关掉旧播放器重建：${stream.label()}")
            stream.finish()
        }
    }

    /** 「导航出声时压低音乐」改了：焦点控制已经建了的话当场重算音量（没建的话建的时候按新设置来）。 */
    private val duckListener: () -> Unit = {
        val duck = prefs.navDuckMedia
        val controller = synchronized(lock) { focus }
        controller?.setDuckOwnTransient(duck)
        Log.i(TAG, "[$attemptId] 导航出声时压低音乐：${if (duck) "开" else "关"}${if (controller == null) "（还没放声音，下次按这个来）" else ""}")
    }

    init {
        AudioChannelLive.listen(channelListener)
        AudioChannelLive.listenDuck(duckListener)
    }

    /** 抓包到第一次有音频回调时才建（没声明扬声器、手机没要声音的连接不用开线程和文件）。 */
    private var capture: AudioCapture? = null

    /** 一路一个播放器：键是（数据会话、SSRC、通道）。 */
    private val streams = LinkedHashMap<StreamKey, Stream>()
    private val unsupportedSessions = HashSet<String>()

    /** 焦点决定的各用途音量（新建的播放器也照这个设）。 */
    private val volumes = EnumMap<AudioUsage, Float>(AudioUsage::class.java)

    /** 这次连接里见过音乐那一路（第 [AudioBus.MUSIC] 路）的包：手机在分流，「媒体」里别的路号的就不是音乐。 */
    private var musicLaneSeen = false

    /**
     * 焦点给的音量要不要落到这一路上：不要的只有一种——手机分流之后，用途「媒体」但不是第 [AudioBus.MUSIC] 路的那一路。
     * 2026-12-05 实车（鸿蒙 NEXT）：小艺的声音挂在一个没见过的源号上（「媒体（源 1512）」），用途算媒体；小艺一说话，
     * 焦点按「语音助手在用」把媒体压到三成，把小艺自己也压小了（车主：小艺声很小，调大车机音量音乐又太吵）。
     * 没看出手机分流（没见过第 8 路）时一律照旧，免得不分流的手机上音乐不压。
     */
    private fun isDucked(stream: Stream): Boolean =
        stream.usage != AudioUsage.MEDIA || !musicLaneSeen || AudioBus.ofLane(stream.key.lane) == AudioBus.MUSIC

    /** 最近一次收到控制连接上的声音的时间（elapsedRealtime）；在 [lock] 里读写。 */
    private var lastControlAudioAt = Long.MIN_VALUE / 2

    /** 最近一次收到数据连接上声音的时间（elapsedRealtime），从没收到过是 [io.github.gcbond.openhc.core.dmsdp.audio.ControlAudioSupersede.NEVER]；在 [lock] 里读写。 */
    private var lastDataAudioAt = io.github.gcbond.openhc.core.dmsdp.audio.ControlAudioSupersede.NEVER

    /** 因为控制连接那一路是重复的、被丢掉的包数（统计行里显示）。 */
    private var supersededPackets = 0L
    private var focus: AudioFocusController? = null
    private var closed = false
    private var muted = 0L

    /**
     * 一个播放器对应的一路声音。[lane] 是这一路的编号（[AudioPacket.lane]，见 [AudioBus.lane]）：手机往一路声音里混进
     * 提示音之类时，SSRC 高 16 位的用途会变（例如 1 → 4097、1 → 0），SSRC 的附加标志位也会来回换，这些都还是同一路，
     * 要接着用原来的播放器，不然会同时有两个播放器交替放空。载荷带包尾路号时只按包尾分路。用途变了要换声道时 [route]
     * 不同，照样分开。
     */
    private data class StreamKey(val dataSessionId: String, val lane: Long, val route: AudioRoute)

    /** 一路声音。[sounding] 跟着播放器的「开始出声 / 放空」走，焦点按它算这个用途还在不在响。 */
    private inner class Stream(val key: StreamKey, val usage: AudioUsage) : AudioPlayer.Listener {
        lateinit var player: AudioPlayer
        var packets = 0L
        private var sounding = false
        private var finished = false

        override fun onAudioPlayerEvent(event: AudioPlayer.Event) {
            Log.i(TAG, "[$attemptId] ${label()}播放器：$event")
            when (event) {
                is AudioPlayer.Event.Started, is AudioPlayer.Event.Resumed -> {
                    AudioSummary.started(summaryKey)
                    sound(true)
                }
                is AudioPlayer.Event.Starved -> {
                    AudioSummary.starved(summaryKey)
                    sound(false)
                }
                is AudioPlayer.Event.Failed -> {
                    if (event.fatal) sound(false)
                    AudioSummary.failed(summaryKey)
                }
                else -> Unit
            }
        }

        /** 进程内汇总用的键：连接号 + 这一路。 */
        val summaryKey: String get() = "#$attemptId ${label()}"

        /**
         * 播放器线程和关闭它的线程都会调：在这一路的锁里翻状态并交给焦点控制（它只是投递，不阻塞），保证同一路的
         * 开始、停止按顺序到。锁的先后固定是「这一路 → [lock]」，持有 [lock] 时不碰这一路的锁。关掉之后不再算出声。
         */
        @Synchronized
        fun sound(on: Boolean) {
            if (on == sounding || (on && finished)) return
            sounding = on
            val controller = focusController() ?: return
            if (on) controller.soundStarted(usage) else controller.soundStopped(usage)
        }

        /** 关掉这一路。不要在持有 [lock] 时调用。 */
        fun finish() {
            synchronized(this) { finished = true }
            sound(false)
            player.close()
        }

        fun label(): String = "${key.route.label}（${AudioBus.laneLabel(key.lane)}）"
    }

    override fun onAudioEvent(event: AudioEvent) {
        Log.i(TAG, "[$attemptId] $event")
        capture()?.onEvent(event)
        when (event) {
            is AudioEvent.PhoneFocus -> onPhoneFocus(event.message)
            is AudioEvent.PhoneCallState -> {
                val phase = when (event.phase) {
                    PhoneCallPhase.IDLE -> AudioFocusPolicy.CallPhase.IDLE
                    PhoneCallPhase.RINGING -> AudioFocusPolicy.CallPhase.RINGING
                    PhoneCallPhase.ACTIVE -> AudioFocusPolicy.CallPhase.ACTIVE
                    null -> null
                }
                if (phase != null) focusController()?.callStateChanged(phase)
                callTrace(event.toString())
            }
            is AudioEvent.PhoneVoiceState -> focusController()?.assistantStateChanged(event.active)
            is AudioEvent.StreamRouted ->
                if (event.unknownUsage) Log.w(TAG, "[$attemptId] SSRC ${event.ssrc} 带的用途 ${event.usage} 不认识，按媒体放")
            is AudioEvent.CodecVerdict -> onVerdict(event)
            is AudioEvent.TransportFallback -> onTransportFallback(event)
            is AudioEvent.TransportConfirmed -> onTransportConfirmed(event)
            is AudioEvent.Ended -> {
                stopSession(event.stream.dataSessionId, "数据会话结束（${event.reason.label}）")
                // 手机拆掉数据会话就是不放了：焦点一并放掉（通话中的通话焦点除外），它重新出声时会再要；被新的替换时不放。
                // 例外：声音正在走控制连接时（老鸿蒙），手机每隔几秒就拆一次没连上的数据会话，声音却一直在放，这时不放焦点，
                // 焦点跟着控制连接那一路的出声、停声走。只看最近 [CONTROL_AUDIO_ACTIVE_MS] 内有没有收到：纯血鸿蒙只在数据连接
                // 连上前从控制连接送一点，之后照常放焦点。
                if (event.reason == AudioEndReason.PEER_TEARDOWN || event.reason == AudioEndReason.LISTEN_FAILED) {
                    val since = SystemClock.elapsedRealtime() - synchronized(lock) { lastControlAudioAt }
                    if (since > CONTROL_AUDIO_ACTIVE_MS) synchronized(lock) { focus }?.dataSessionEnded()
                }
            }
            is AudioEvent.PeerClosed -> stopSession(event.stream.dataSessionId, "数据连接断开")
            else -> Unit
        }
    }

    override fun onAudioRawData(stream: AudioStreamInfo, data: ByteArray, offset: Int, length: Int) {
        capture()?.onRawData(stream, data, offset, length)
    }

    override fun onAudioPacket(packet: AudioPacket) {
        val stale = ArrayList<Stream>(0)
        try {
            deliver(packet, stale)
        } finally {
            for (stream in stale) stream.finish()
        }
    }

    /** 在 [lock] 里找到（或建好）这一路、送进播放器；要关掉的旧播放器放进 [stale]，由调用方出锁之后关。 */
    private fun deliver(packet: AudioPacket, stale: MutableList<Stream>) {
        synchronized(lock) {
            if (closed) return
            if (!packet.playable) {
                muted++
                if (muted == 1L) Log.w(TAG, "[$attemptId] 载荷不像声音（多半还有一层没解开），静音不放；看分帧识别的日志和抓包")
                return
            }
            val control = packet.stream.dataSessionId.startsWith(AudioStreamInfo.CONTROL_SESSION_ID)
            val now = SystemClock.elapsedRealtime()
            if (control) lastControlAudioAt = now else lastDataAudioAt = now
            // 数据连接已经在送声音时，控制连接那一路送的是同一份声音，丢掉，免得两个播放器各放一遍（见 ControlAudioSupersede）。
            if (io.github.gcbond.openhc.core.dmsdp.audio.ControlAudioSupersede.drop(control, now, lastDataAudioAt)) {
                supersededPackets++
                if (supersededPackets == 1L) {
                    // 之前从控制连接建出来的播放器也一起关掉：它里面还攒着同一份声音的旧数据，留着会继续放一遍。
                    val dup = streams.values.filter { it.key.dataSessionId.startsWith(AudioStreamInfo.CONTROL_SESSION_ID) }
                    for (stream in dup) streams.remove(stream.key)
                    stale += dup
                    Log.i(TAG, "[$attemptId] 数据连接已经在送声音，控制连接那一路是重复的，丢掉不放" + if (dup.isEmpty()) "" else "（关掉控制连接的 ${dup.size} 个播放器）")
                }
                return
            }
            val stream = streamFor(packet, stale) ?: return
            val target = stream.player
            when (packet.codec) {
                AudioCodec.PCM -> target.queuePcm(
                    packet.data, packet.offset, packet.length, packet.byteOrder == PcmByteOrder.BIG_ENDIAN,
                )
                AudioCodec.AAC -> target.queueAac(packet.data, packet.offset, packet.length)
            }
            stream.packets++
            AudioSummary.packet(stream.summaryKey, packet.length, System.currentTimeMillis())
            if (stream.packets % STATS_EVERY == 0L) {
                val underruns = target.trackUnderruns?.let { "，音轨欠载 $it 次" } ?: ""
                Log.i(
                    TAG,
                    "[$attemptId] ${stream.label()}已送进播放器 ${stream.packets} 包（静音 $muted${if (supersededPackets > 0) "，控制连接重复丢 $supersededPackets 包" else ""}）；${target.latency ?: "延迟还没测到"}；" +
                        "起播压回丢 ${target.startTrimmedMillis}ms，削峰丢 ${target.trimmedMillis}ms（${target.trimmedChunks} 块），" +
                        "突发超限丢 ${target.droppedMillis}ms，放空 ${target.starvations} 次$underruns",
                )
            }
        }
    }

    /** 连接结束：停掉播放、放掉焦点、写完抓包。只在调度线程上调用（执行器已经停了，不会再有回调）。 */
    override fun close() {
        val all = synchronized(lock) {
            if (closed) return
            closed = true
            streams.values.toList().also { streams.clear() }
        }
        AudioChannelLive.ignore(channelListener)
        for (stream in all) stream.finish()
        // 每一路收了多少、放出来没有，写进日志文件：进程之后挂了、没来得及导出，这几行也还在。
        for (line in AudioSummary.report("#$attemptId ")) Log.i(TAG, "[$attemptId] 会话声音汇总 $line")
        // 各路的「停止出声」已经投给焦点控制；它在这些之后放掉全部焦点、停线程。
        synchronized(lock) { focus.also { focus = null } }?.close()
        synchronized(lock) { capture }?.close()
    }

    // ---------------- 内部 ----------------

    private fun capture(): AudioCapture? = synchronized(lock) {
        if (closed) return null
        capture ?: AudioCaptureFactory.create(app, attemptId).also { capture = it }
    }

    /** 焦点控制在第一次用到时才建（没有声音的连接不开线程）。连接关掉之后为 null。 */
    private fun focusController(): AudioFocusController? = synchronized(lock) {
        focus ?: if (closed) null else AudioFocusController(app, FocusListener(), prefs.navDuckMedia).also { focus = it }
    }

    private inner class FocusListener : AudioFocusController.Listener {
        override fun onVolume(usage: AudioUsage, volume: Float) {
            synchronized(lock) {
                volumes[usage] = volume
                for (stream in streams.values) {
                    if (stream.usage != usage || !isDucked(stream)) continue
                    stream.player.setVolume(volume)
                }
            }
        }

        override fun onPhoneChange(change: AudioFocusPolicy.PhoneChange) {
            val message = when (change) {
                AudioFocusPolicy.PhoneChange.GAINED -> CarAudioFocus.GAINED
                AudioFocusPolicy.PhoneChange.LOST -> CarAudioFocus.LOST
                AudioFocusPolicy.PhoneChange.LOST_TRANSIENT -> CarAudioFocus.LOST_TRANSIENT
                AudioFocusPolicy.PhoneChange.DUCK -> CarAudioFocus.DUCK
            }
            if (synchronized(lock) { closed }) return
            tellPhone(message)
        }

        override fun onLog(message: String) {
            Log.i(TAG, "[$attemptId] $message")
        }

        override fun onMediaFocus(held: Boolean) {
            mediaFocusChanged(held)
        }
    }

    /**
     * 手机的焦点消息交给焦点控制，带着手机要的焦点类型（不分流的手机播报导航时要的是「短暂、压低别人」，
     * 不能因此长期拿走车机收音机的焦点）。分流消息按它的用途。老式消息（type 1～5）：通话、铃声按各自的用途
     * （它们本来就是单独一路）；别的用途手机不分流时混在媒体里，一律当媒体——只有说的确实是媒体（或用途不明）的放弃
     * 才放媒体焦点，免得别的用途的放弃把音乐的焦点放掉。
     */
    private fun onPhoneFocus(message: PhoneAudioFocus) {
        val route = message.route
        val usage = when {
            message.split -> route?.let { usageOf(it) } ?: return
            route == AudioRoute.CALL || route == AudioRoute.RINGTONE -> usageOf(route)
            else -> AudioUsage.MEDIA
        }
        val controller = focusController() ?: return
        when (message.action) {
            PhoneAudioFocus.Action.REQUEST ->
                controller.phoneRequested(usage, AudioFocusPolicy.Gain.ofPhoneFocusType(message.focusType))
            PhoneAudioFocus.Action.ABANDON ->
                if (message.split || usage != AudioUsage.MEDIA || route == null || route == AudioRoute.MEDIA) {
                    controller.phoneAbandoned(usage)
                }
            PhoneAudioFocus.Action.ABANDON_ALL -> controller.phoneAbandonedAll()
            PhoneAudioFocus.Action.POLICY, PhoneAudioFocus.Action.OTHER -> Unit
        }
    }

    /**
     * 通话状态变了：把车机侧蓝牙守护进程（HFP 也在它里面）这几秒的行抄进来。2026-12-02 车主「用车机打电话双向无声」的导出里
     * 一条音频日志都没有，分不清电话是走了车机自己的 HFP（SCO 音频）、还是手机经 HiCar 送了通话那一路、还是两边都没送。
     * 抄两次（立刻、3 秒后），只留和通话 / 音频通道有关的行；root 命令放后台线程，不占协议线程。不是 E01 上什么都不做。
     */
    private fun callTrace(why: String) {
        if (io.github.gcbond.openhc.platform.bluetooth.E01BtBridge.knownE01() != true) return
        val since = CALL_TIME.format(java.util.Date(System.currentTimeMillis() - 2000L))
        thread(name = "OpenHC-CallTrace", isDaemon = true) {
            for (wait in longArrayOf(0L, CALL_TRACE_SECOND_MILLIS)) {
                if (wait > 0) try { Thread.sleep(wait) } catch (_: InterruptedException) { return@thread }
                val lines = try {
                    io.github.gcbond.openhc.platform.bluetooth.E01BtDaemonLog.after(
                        io.github.gcbond.openhc.platform.bluetooth.E01BtDaemonLog.tail(CALL_TRACE_LINES) ?: emptyList(), since,
                    ).filter { CALL_KEYS.containsMatchIn(it) && !CALL_NOISE.containsMatchIn(it) }
                } catch (e: RuntimeException) {
                    listOf("抓守护进程日志出错：${e.javaClass.simpleName}")
                }
                Log.i(TAG, "[$attemptId] 通话时守护进程（$why，${if (wait > 0) "3 秒后" else "立刻"}）${lines.size} 行")
                lines.take(CALL_TRACE_SHOW).forEach { Log.i(TAG, "[$attemptId]   守护进程：${io.github.gcbond.openhc.platform.bluetooth.E01BtDaemonLog.body(it)}") }
            }
        }
    }

    private val CALL_TIME = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
    private val CALL_KEYS = Regex("hf|HF|sco|SCO|call|CALL|clip|CLIP|audio|Audio|voice|VOICE|hsp|HSP|aec|AEC|bsir|BVRA|route|Route")
    private val CALL_NOISE = Regex("xdsn|imei|jar check|no sn|select error")

    private fun onVerdict(event: AudioEvent.CodecVerdict) {
        val phone = event.phone ?: return
        val record = prefs.recordPcmVerdict(phone.key, phone.name, event.verdict, System.currentTimeMillis())
        val outcome = when {
            record.useAac -> "这台手机下次连接改声明 AAC（设置页「声音」里能看到、能恢复）"
            event.verdict.failure -> "连续不出声 ${record.failures} 次，出过声的手机要连续 2 次才改用 AAC"
            else -> "记下：这台手机能用 PCM"
        }
        Log.i(TAG, "[$attemptId] $phone：${event.verdict.label}；$outcome")
    }

    /**
     * 声音的传输方式换了（TCP ↔ UDP）。依据硬（手机应答了 SETUP 却不走数据连接）才当场把这台手机记成「要用 UDP」；
     * 只是没应答的不记：电话挂断、语音助手退出这类情况，手机也会放弃刚开始的那一次数据会话，一次没应答不代表它不会走 TCP
     * （2026-12-04 实车：一通电话挂断后手机被记成 UDP，这台纯血鸿蒙不应答 UDP 的 SETUP，之后三次连接全没声）。
     * 换成 UDP 之后真的出声了，由 [onTransportConfirmed] 记。
     */
    private fun onTransportFallback(event: AudioEvent.TransportFallback) {
        val phone = event.phone
        val remember = event.remember && event.transport == AudioTransport.UDP
        if (phone != null && remember) {
            prefs.addUdpPhone(phone)
            Log.i(TAG, "[$attemptId] $event；记下这台手机，下次连接直接用 UDP")
        } else {
            Log.i(TAG, "[$attemptId] $event" + if (phone == null) "（认不出是哪台手机，不记）" else "")
        }
    }

    /** 这台手机用这种方式真的把声音连到了数据端口：UDP 通了才把它记成「要用 UDP」；TCP 通了就把那条记录去掉。 */
    private fun onTransportConfirmed(event: AudioEvent.TransportConfirmed) {
        val phone = event.phone
        if (phone == null) {
            Log.i(TAG, "[$attemptId] $event（认不出是哪台手机，不记）")
            return
        }
        when (event.transport) {
            AudioTransport.UDP -> {
                prefs.addUdpPhone(phone)
                Log.i(TAG, "[$attemptId] $event；记下这台手机，下次连接直接用 UDP")
            }
            AudioTransport.TCP -> {
                val removed = prefs.forgetUdpPhone(phone)
                Log.i(TAG, "[$attemptId] $event" + if (removed) "；去掉「要用 UDP」的记录，下次连接用 TCP" else "")
            }
            AudioTransport.FILLP -> Unit
        }
    }

    /**
     * 这一路的播放器：没有就建（格式取自数据会话，编码按载荷判断）。放不了的数据会话返回 null。
     * 编码变了的旧播放器从表里拿掉、放进 [stale]（持有 [lock] 时不关它）。
     */
    private fun streamFor(packet: AudioPacket, stale: MutableList<Stream>): Stream? {
        val info = packet.stream
        val key = StreamKey(info.dataSessionId, packet.lane, packet.route)
        streams[key]?.let { existing ->
            if (existing.player.format.encoding == encodingOf(packet.codec)) return existing
            streams.remove(key)
            stale += existing
        }
        if (info.dataSessionId in unsupportedSessions) return null
        val encoding = encodingOf(packet.codec)
        if (encoding == AudioPlayer.Encoding.PCM_16 && info.bitsPerSample != 16) {
            return unsupported(info, "只支持 16 位 PCM，手机给的是 ${info.bitsPerSample} 位")
        }
        val format = try {
            AudioPlayer.Format(info.sampleRate, info.channels, encoding)
        } catch (e: IllegalArgumentException) {
            return unsupported(info, e.message ?: "格式不支持")
        }
        val usage = usageOf(packet.route)
        val stream = Stream(key, usage)
        val cushioned = wireless && (usage == AudioUsage.MEDIA || usage == AudioUsage.NAVIGATION)
        stream.player = AudioPlayer(format, stream, e01Tuning(if (cushioned) tuning.withCushion(WIRELESS_CUSHION_MILLIS) else tuning, usage), usage)
        if (usage == AudioUsage.MEDIA && AudioBus.ofLane(stream.key.lane) == AudioBus.MUSIC) musicLaneSeen = true
        if (usage == AudioUsage.MEDIA && musicLaneSeen && !isDucked(stream)) {
            Log.i(TAG, "[$attemptId] ${stream.label()}不是音乐那一路（音乐在第 ${AudioBus.MUSIC} 路），压低音乐时它不跟着压")
        }
        volumes[usage]?.let { if (isDucked(stream)) stream.player.setVolume(it) }
        streams[key] = stream
        Log.i(
            TAG,
            "[$attemptId] 建播放器：${stream.label()}，$format，音轨用途 ${usage.label}" +
                "（按载荷判断是 ${packet.codec.label}，声明的是 ${info.codec.label}）；声道设置 媒体 ${CarStreamNames.label(tuning.mediaStream)}、" +
                "导航 ${CarStreamNames.label(tuning.navigationStream)}；${stream.player.tuning}",
        )
        return stream
    }

    private fun unsupported(stream: AudioStreamInfo, why: String): Stream? {
        unsupportedSessions += stream.dataSessionId
        Log.w(TAG, "[$attemptId] 放不了这次的声音：$why")
        return null
    }

    /**
     * E01 适配（2026-12-01 实车）：这台车 AudioTrack 最小缓冲 170ms、硬件再压约 180ms。按默认策略「放空就暂停音轨、
     * 攒够 80ms 再 play」，暂停期间硬件缓冲放空，重新 play 后新写的 85ms 被一口气吸进硬件，「播放头位置」立刻追上
     * 写入位置又判放空——一句导航被切成 50ms 一段、每秒暂停 5～10 次，几乎听不见（放空 200 多次/15 分钟）。
     * 所以在 E01 上：各路放空都不暂停音轨（[AudioTuning.withoutPauseOnStarve]）；导航一句话一顿，起播门槛抬到
     * [E01_NAVIGATION_START_MILLIS]，少放空。别的车机不变。
     */
    private fun e01Tuning(base: AudioTuning, usage: AudioUsage): AudioTuning {
        if (io.github.gcbond.openhc.platform.bluetooth.E01BtBridge.knownE01() != true) return base
        var t = base.withoutPauseOnStarve()
        if (usage == AudioUsage.NAVIGATION) t = t.withStartAtLeast(E01_NAVIGATION_START_MILLIS)
        return t
    }

    private fun stopSession(dataSessionId: String, why: String) {
        val stopped = synchronized(lock) {
            val gone = streams.values.filter { it.key.dataSessionId == dataSessionId }
            for (stream in gone) streams.remove(stream.key)
            gone
        }
        for (stream in stopped) {
            stream.finish()
            Log.i(TAG, "[$attemptId] 关播放器：${stream.label()}，$why")
        }
    }

    private companion object {
        const val TAG = "OpenHC-Audio"

        /** 每一路每这么多包记一行统计（媒体 AAC 约 10 秒）。 */
        const val STATS_EVERY = 500L

        /** 无线时音乐和导航多攒的毫秒数：车机扫描 WiFi 时投屏信道一次停 0.1～0.3 秒，留点余量。 */
        const val WIRELESS_CUSHION_MILLIS = 300

        /** E01 上导航那一路的起播门槛（含放空后重新起播）：默认 80ms 在这台车上每句都放空。 */
        const val E01_NAVIGATION_START_MILLIS = 200

        /** 控制连接上的声音这么久之内收到过，就算还在放。 */
        private const val CONTROL_AUDIO_ACTIVE_MS = 1_500L

        /** 通话状态变化后抄守护进程日志：3 秒后再抄一次（SCO 音频通道要那么久才建得起来），每次最多看、最多抄这么多行。 */
        const val CALL_TRACE_SECOND_MILLIS = 3_000L
        const val CALL_TRACE_LINES = 200
        const val CALL_TRACE_SHOW = 16

        fun encodingOf(codec: AudioCodec): AudioPlayer.Encoding =
            if (codec == AudioCodec.PCM) AudioPlayer.Encoding.PCM_16 else AudioPlayer.Encoding.AAC

        fun usageOf(route: AudioRoute): AudioUsage = when (route) {
            AudioRoute.MEDIA -> AudioUsage.MEDIA
            AudioRoute.NAVIGATION -> AudioUsage.NAVIGATION
            AudioRoute.VOICE -> AudioUsage.ASSISTANT
            AudioRoute.CALL -> AudioUsage.CALL
            AudioRoute.RINGTONE -> AudioUsage.RINGTONE
        }
    }
}
