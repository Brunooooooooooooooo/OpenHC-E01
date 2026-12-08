package io.github.gcbond.openhc.platform.media

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import java.io.Closeable

/**
 * 车机麦克风采集：AudioRecord 单声道 16 位。音源优先 `VOICE_COMMUNICATION`（系统按通话处理，常自带回声消除），
 * 开不了退到 `MIC`；系统有回声消除（AcousticEchoCanceler）、降噪（NoiseSuppressor）就打开。
 *
 * 每 20ms 经 [Sink] 交出一块 [Format] 格式的 PCM（16 位小端交错）。设备开不了要的采样率时，按 [CAPTURE_RATES]
 * 依次试，用能开的采、重采样到要的（[PcmResampler]）；要双声道时把单声道复制成两个声道。
 *
 * 线程：[start] 在调用线程上开 AudioRecord（要几十毫秒，别在协议线程上调），之后在自己的线程上阻塞读；
 * [Sink] 和 [Listener] 都在采集线程上回调，交出的数组会复用，要留就复制。[close] 可以在任意线程调用，等采集线程退出。
 * 要有录音权限（调用方先检查）；没有时 [start] 返回 false。
 */
class MicCapture(
    val format: Format,
    private val sink: Sink,
    private val listener: Listener = Listener { },
) : Closeable {

    /** 交出的格式：采样率和声道（16 位）。 */
    class Format(val sampleRate: Int, val channels: Int) {
        init {
            require(sampleRate in 8_000..48_000) { "麦克风采样率超出范围: $sampleRate" }
            require(channels in 1..2) { "只支持单声道和双声道: $channels" }
        }

        /** 20ms 一块的帧数和字节数。 */
        val chunkFrames: Int get() = sampleRate / CHUNKS_PER_SECOND
        val chunkBytes: Int get() = chunkFrames * channels * BYTES_PER_SAMPLE

        override fun toString() = "${sampleRate}Hz/${channels}声道/16位"
    }

    /** 一块 20ms 的 PCM：`data[0, length)`，数组会复用。 */
    fun interface Sink {
        fun onPcm(data: ByteArray, length: Int)
    }

    sealed class Event {
        /**
         * 开好了：实际音源、实际采样率（与 [Format] 不同时要重采样）、AudioRecord 缓冲；
         * 回声消除、降噪：null 表示系统没有，true 已打开，false 有但没打开。
         */
        class Opened(
            val source: String,
            val captureRate: Int,
            val bufferBytes: Int,
            val echoCanceler: Boolean?,
            val noiseSuppressor: Boolean?,
        ) : Event() {
            override fun toString() = "麦克风开好：音源 $source，采 ${captureRate}Hz 单声道，缓冲 $bufferBytes 字节，" +
                "回声消除 ${effect(echoCanceler)}，降噪 ${effect(noiseSuppressor)}"
        }

        class OpenFailed(val reason: String) : Event() {
            override fun toString() = "麦克风开不了：$reason"
        }

        class ReadFailed(val code: Int) : Event() {
            override fun toString() = "读麦克风出错（$code）"
        }

        /**
         * 一段时间里的电平：最大的采样绝对值（0～32767）和全零的块数。开头 1 秒报一次，之后每 10 秒一次。
         * 一直是全零多半是被系统静音（例如应用不在前台）或麦克风被别的应用占着。
         */
        class Level(val chunks: Long, val peak: Int, val silentChunks: Long) : Event() {
            override fun toString() = "麦克风电平：最近 ${chunks * 1000 / CHUNKS_PER_SECOND}ms 峰值 ${describePeak(peak)}，" +
                "全零的块 $silentChunks/$chunks"
        }

        class Stopped(
            val chunks: Long,
            val readErrors: Long,
            val sinkErrors: Long,
            val peak: Int,
            val silentChunks: Long,
        ) : Event() {
            override fun toString() = "麦克风停止：交出 $chunks 块（${chunks * 1000 / CHUNKS_PER_SECOND}ms），读错 $readErrors 次，" +
                "下游出错 $sinkErrors 次；全程峰值 ${describePeak(peak)}，全零的块 $silentChunks"
        }

        internal fun effect(state: Boolean?) = when (state) {
            null -> "系统没有"
            true -> "已开"
            false -> "没开成"
        }

        /**
         * 实测的交出速率：2026-12-06 实车（E01，VOICE_COMMUNICATION 16000Hz）每秒交出 100 块（正常 50），微信语音消息
         * 快一倍、被切成碎片，语音助手开头几个字认不出。[nominalRate] 是向系统要的采样率，[frames] 是 [elapsedNanos] 里读到的帧数。
         */
        class Rate(val nominalRate: Int, val frames: Long, val elapsedNanos: Long, val effectiveRate: Int, val repair: String = "") : Event() {
            val ratio: Double get() = frames * 1e9 / (elapsedNanos * nominalRate)
            override fun toString() =
                "麦克风实测：标称 ${nominalRate}Hz，${elapsedNanos / 1_000_000} 毫秒读到 $frames 帧（${"%.2f".format(java.util.Locale.US, ratio)} 倍）" +
                    if (effectiveRate == nominalRate) "，速率正常，不重采样" else "，实际按 ${effectiveRate}Hz 交出：重采样成手机要的采样率" +
                    if (repair.isEmpty()) "" else "；$repair"
        }

        internal fun describePeak(peak: Int): String =
            if (peak == 0) "0（全是静音）" else "$peak（${"%.1f".format(java.util.Locale.ROOT, 20 * Math.log10(peak / 32768.0))} dBFS）"
    }

    fun interface Listener {
        fun onEvent(event: Event)
    }

    private class Opened(val record: AudioRecord, val source: String, val rate: Int, val bufferBytes: Int)

    private val lock = Any()

    @Volatile
    private var running = false
    private var record: AudioRecord? = null
    private var echo: AcousticEchoCanceler? = null
    private var noise: NoiseSuppressor? = null
    private var thread: Thread? = null
    private var started = false

    /** 开 AudioRecord、开始采集。只能调用一次；开不了返回 false（原因经 [Listener] 报出）。 */
    fun start(): Boolean {
        synchronized(lock) {
            check(!started) { "start 只能调用一次" }
            started = true
        }
        val opened = open() ?: return false
        val rec = opened.record
        val echoState = if (effectsEnabled) enableEchoCanceler(rec.audioSessionId) else null
        val noiseState = if (effectsEnabled) enableNoiseSuppressor(rec.audioSessionId) else null
        try {
            rec.startRecording()
        } catch (e: RuntimeException) {
            releaseAll(rec)
            listener.onEvent(Event.OpenFailed("开始录音失败：${e.javaClass.simpleName}：${e.message}"))
            return false
        }
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            releaseAll(rec)
            listener.onEvent(Event.OpenFailed("开始录音后状态不对（多半被别的应用占着）"))
            return false
        }
        synchronized(lock) {
            record = rec
            running = true
        }
        listener.onEvent(Event.Opened(opened.source, opened.rate, opened.bufferBytes, echoState, noiseState))
        val worker = Thread({ loop(rec, opened.rate) }, "OpenHC-MicCapture")
        thread = worker
        worker.start()
        return true
    }

    /** 停止采集、释放 AudioRecord 和音效，等采集线程退出（最多 [JOIN_MILLIS]）。可以重复调用。 */
    override fun close() {
        val rec: AudioRecord?
        synchronized(lock) {
            running = false
            rec = record
        }
        try {
            rec?.stop()
        } catch (e: IllegalStateException) {
            // 没在录音也没关系。
        }
        thread?.let { if (it !== Thread.currentThread()) it.join(JOIN_MILLIS) }
        synchronized(lock) {
            if (record != null) {
                releaseAll(record!!)
                record = null
            }
        }
    }

    // 权限由调用方事先检查；没有权限时构造或开始录音会抛异常，下面按开不了处理。
    @SuppressLint("MissingPermission")
    private fun open(): Opened? {
        val failures = ArrayList<String>()
        for ((source, sourceName) in SOURCES) {
            for (rate in (listOf(format.sampleRate) + CAPTURE_RATES).distinct()) {
                val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (minimum <= 0) {
                    failures += "${rate}Hz 不支持"
                    continue
                }
                val bufferBytes = maxOf(minimum, rate / CHUNKS_PER_SECOND * BYTES_PER_SAMPLE * BUFFER_CHUNKS)
                val rec = try {
                    AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes)
                } catch (e: IllegalArgumentException) {
                    failures += "$sourceName ${rate}Hz：${e.message}"
                    continue
                } catch (e: SecurityException) {
                    listener.onEvent(Event.OpenFailed("没有录音权限"))
                    return null
                }
                if (rec.state == AudioRecord.STATE_INITIALIZED) return Opened(rec, sourceName, rate, bufferBytes)
                rec.release()
                failures += "$sourceName ${rate}Hz 初始化失败"
            }
        }
        listener.onEvent(Event.OpenFailed(failures.joinToString("；")))
        return null
    }

    private fun enableEchoCanceler(session: Int): Boolean? {
        if (!AcousticEchoCanceler.isAvailable()) return null
        return try {
            val effect = AcousticEchoCanceler.create(session) ?: return false
            echo = effect
            effect.setEnabled(true) == android.media.audiofx.AudioEffect.SUCCESS
        } catch (e: RuntimeException) {
            false
        }
    }

    private fun enableNoiseSuppressor(session: Int): Boolean? {
        if (!NoiseSuppressor.isAvailable()) return null
        return try {
            val effect = NoiseSuppressor.create(session) ?: return false
            noise = effect
            effect.setEnabled(true) == android.media.audiofx.AudioEffect.SUCCESS
        } catch (e: RuntimeException) {
            false
        }
    }

    private fun releaseAll(rec: AudioRecord) {
        echo?.release()
        echo = null
        noise?.release()
        noise = null
        rec.release()
    }

    private fun loop(rec: AudioRecord, captureRate: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val inputFrames = captureRate / CHUNKS_PER_SECOND
        val input = ShortArray(inputFrames)
        // 2026-12-06 实车（E01）：按 16000Hz 开的 AudioRecord 每秒交出 32000 帧（车机音频那层按 2 倍速给）。
        // 每段开头先量 [MEASURE_MILLIS]：交出速率是标称的 2 倍就把它当成 2 倍采样率重采样（每两个采样取一个半）。
        // 这个进程里量到过一次 2 倍，后面的段一上来就按 2 倍处理，不再等。
        var factor = rateFactor
        var resampler: PcmResampler? = null
        var converted = ShortArray(inputFrames)
        // 2026-12-07：两倍帧数的来历有三种（见 MicRepair），修法不同。量到 2 倍之后按数据的形状挑；这个进程里挑过的记着，后面的段直接用。
        var dropper: MicRepair.BlockDropper? = null
        val retained = ShortArray(inputFrames)
        var effectiveRate = captureRate * factor

        fun buildPipeline(mode: MicRepair.Mode, period: Int) {
            dropper = null
            if (factor == 1) {
                resampler = if (captureRate != format.sampleRate) PcmResampler(captureRate, format.sampleRate) else null
                effectiveRate = captureRate
            } else {
                when (mode) {
                    MicRepair.Mode.SAMPLES -> resampler = PcmResampler(captureRate * 2, format.sampleRate)
                    MicRepair.Mode.AVERAGE -> resampler = PcmResampler(captureRate * 2, format.sampleRate, format.sampleRate / 2L)
                    MicRepair.Mode.BLOCKS -> {
                        // 隔一段丢一段之后，留下的就是按标称速率的原始信号。
                        dropper = MicRepair.BlockDropper(period)
                        resampler = if (captureRate != format.sampleRate) PcmResampler(captureRate, format.sampleRate) else null
                    }
                }
                effectiveRate = captureRate * factor
            }
            converted = ShortArray(resampler?.maxOutputFrames(inputFrames) ?: inputFrames)
        }
        lastRepair?.let { (mode, period) -> if (factor == 2) buildPipeline(mode, period) else buildPipeline(MicRepair.Mode.SAMPLES, 0) }
        if (resampler == null && dropper == null) buildPipeline(MicRepair.Mode.SAMPLES, 0)
        val chunkFrames = format.chunkFrames
        // 重采样后每次产出的帧数不固定，攒够 20ms 再交出。
        val pending = ShortArray(chunkFrames + inputFrames + 2)
        var pendingFrames = 0
        val out = ByteArray(format.chunkBytes)
        var chunks = 0L
        var readErrors = 0L
        var sinkErrors = 0L
        var peak = 0
        var silent = 0L
        var windowChunks = 0L
        var windowPeak = 0
        var windowSilent = 0L

        fun accept(count: Int) {
            val kept = dropper?.process(input, count, retained) ?: count
            val source = if (dropper != null) retained else input
            val produced = resampler?.process(source, kept, converted) ?: kept
            System.arraycopy(if (resampler != null) converted else source, 0, pending, pendingFrames, produced)
            pendingFrames += produced
            while (pendingFrames >= chunkFrames) {
                val chunkPeak = peakOf(pending, chunkFrames)
                if (chunkPeak == 0) {
                    silent++
                    windowSilent++
                }
                if (chunkPeak > peak) peak = chunkPeak
                if (chunkPeak > windowPeak) windowPeak = chunkPeak
                windowChunks++
                PcmResampler.toLittleEndian(pending, chunkFrames, format.channels, out, 0)
                try {
                    sink.onPcm(out, format.chunkBytes)
                } catch (e: RuntimeException) {
                    sinkErrors++
                }
                System.arraycopy(pending, chunkFrames, pending, 0, pendingFrames - chunkFrames)
                pendingFrames -= chunkFrames
                chunks++
                // 开头 1 秒报一次电平，之后每 10 秒一次：分得清「采到的是静音」和「送出去了对方没收」。
                if (chunks == LEVEL_FIRST_CHUNKS || windowChunks >= LEVEL_EVERY_CHUNKS) {
                    listener.onEvent(Event.Level(windowChunks, windowPeak, windowSilent))
                    windowChunks = 0
                    windowPeak = 0
                    windowSilent = 0
                }
            }
        }

        var measuring = factor == 1
        val probe = ShortArray(captureRate)   // 量的这段时间读到的原始帧（最多一秒的量）
        var probeFrames = 0
        var measuredFrames = 0L
        var measureStart = 0L                 // 第一次读到数据时起算：不算 AudioRecord 起播那几十毫秒
        while (running) {
            val n = rec.read(input, 0, inputFrames)
            if (n < 0) {
                // close() 先 stop() 再等线程：被 stop 叫醒的 read 回 -3，那不是出错（2026-11-29 实车：上一段的 -3 报到了
                // 刚开的新一段头上，新一段被当成采集出错关掉了）。
                if (!running) break
                readErrors++
                if (readErrors <= MAX_READ_ERROR_EVENTS) listener.onEvent(Event.ReadFailed(n))
                if (n == AudioRecord.ERROR_INVALID_OPERATION || n == ERROR_DEAD_OBJECT) break
                Thread.sleep(READ_ERROR_PAUSE_MILLIS)
                continue
            }
            if (n == 0) continue
            if (measuring) {
                val now = android.os.SystemClock.elapsedRealtimeNanos()
                if (measureStart == 0L) measureStart = now
                val room = minOf(n, probe.size - probeFrames)
                if (room > 0) {
                    System.arraycopy(input, 0, probe, probeFrames, room)
                    probeFrames += room
                }
                measuredFrames += n
                val elapsed = now - measureStart
                if (elapsed < MEASURE_NANOS) continue
                measuring = false
                val measured = decideRateFactor(measuredFrames, elapsed, captureRate)
                factor = measured
                rateFactor = measured
                // 2 倍的时候看数据的形状挑修法；量的这半秒里没有声音（全是 0）就按老办法，下一段再量。
                val analysis = if (factor == 2) MicRepair.analyze(probe, probeFrames) else null
                if (factor == 2 && peakOf(probe, probeFrames) == 0) {
                    MicRepair.decide(MicRepair.EVEN_ODD_THRESHOLD, 0, 0.0, 0)
                } else {
                    analysis
                }?.let {
                    if (factor == 2) lastRepair = it.mode to it.lag
                }
                buildPipeline(lastRepair?.first ?: MicRepair.Mode.SAMPLES, lastRepair?.second ?: 0)
                listener.onEvent(Event.Rate(captureRate, measuredFrames, elapsed, effectiveRate, analysis?.toString() ?: ""))
                // 量过的这段原样交出去（只是晚了这半秒），之后按量出来的速率处理。
                var offset = 0
                while (offset < probeFrames && running) {
                    val count = minOf(inputFrames, probeFrames - offset)
                    System.arraycopy(probe, offset, input, 0, count)
                    accept(count)
                    offset += count
                }
                continue
            }
            accept(n)
        }
        listener.onEvent(Event.Stopped(chunks, readErrors, sinkErrors, peak, silent))
    }

    private fun peakOf(samples: ShortArray, frames: Int): Int {
        var max = 0
        for (i in 0 until frames) {
            val v = samples[i].toInt()
            val a = if (v < 0) -v else v
            if (a > max) max = a
        }
        return minOf(max, Short.MAX_VALUE.toInt())
    }

    companion object {
        /**
         * 回声消除、降噪开不开（设置页「麦克风音效」）。2026-12-08 实车测量（MicProbe，同一段话各录 3 秒）：
         * 两个都开 峰值 479、平均 -54 dBFS；只开回声消除 峰值 3371、平均 -37 dBFS，而且交出来的是 2 倍的帧（按 32k 给）；
         * 都不开 峰值 1707、平均 -41 dBFS，交出速率正常（1.02 倍）。降噪把音量压掉了 17 dB，回声消除让帧数翻倍。
         */
        @Volatile
        var effectsEnabled: Boolean = true

        const val CHUNKS_PER_SECOND = 50
        private const val BYTES_PER_SAMPLE = 2

        /**
         * 这个进程里量到的交出速率倍数（1 或 2）。2026-12-06 实车：E01 上按 16000Hz 开的 AudioRecord 每秒交出 32000 帧。
         * 量到过 2 倍以后，后面的麦克风段一上来就按 2 倍处理，不再等那半秒。
         */
        @Volatile
        var rateFactor: Int = 1
            private set

        /** 每段开头量的时长（从第一次读到数据起算）。 */
        private val MEASURE_NANOS = 500_000_000L

        /** 这个进程里给两倍帧数挑过的修法和重复周期（采样）；没挑过为 null。 */
        @Volatile
        internal var lastRepair: Pair<MicRepair.Mode, Int>? = null
            private set

        /** 读到的帧数折成速率是标称的 1.5 倍以上，就当 2 倍。 */
        fun decideRateFactor(frames: Long, elapsedNanos: Long, nominalRate: Int): Int {
            if (elapsedNanos <= 0L || nominalRate <= 0) return 1
            val ratio = frames.toDouble() * 1e9 / (elapsedNanos.toDouble() * nominalRate)
            return if (ratio >= 1.5) 2 else 1
        }

        /** 开不了要的采样率时依次试的采样率。 */
        val CAPTURE_RATES = listOf(48_000, 16_000, 44_100, 32_000, 8_000)

        private val SOURCES = listOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION to "VOICE_COMMUNICATION",
            MediaRecorder.AudioSource.MIC to "MIC",
        )

        /** AudioRecord 缓冲至少放得下这么多块（20ms 一块）。 */
        private const val BUFFER_CHUNKS = 4
        private const val MAX_READ_ERROR_EVENTS = 3
        private const val READ_ERROR_PAUSE_MILLIS = 10L
        private const val JOIN_MILLIS = 1_000L

        /** 电平统计：第一次在 1 秒（50 块）时报，之后每 10 秒（500 块）。 */
        private const val LEVEL_FIRST_CHUNKS = 50L
        private const val LEVEL_EVERY_CHUNKS = 500L

        /** `AudioRecord.ERROR_DEAD_OBJECT`（安卓 7.0 才有这个名字，值在老系统上一样）：录音服务没了，不用再读。 */
        private const val ERROR_DEAD_OBJECT = -6
    }
}
