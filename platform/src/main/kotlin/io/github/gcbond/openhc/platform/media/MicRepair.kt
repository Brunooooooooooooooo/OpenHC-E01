package io.github.gcbond.openhc.platform.media

/**
 * 车机麦克风交出两倍帧数时的修法选择（2026-12-07 实车：E01 上按 16000Hz 开的 AudioRecord 每秒交出 32000 帧）。
 *
 * 「两倍」有三种来历，修法各不相同，光看帧数分不出来，要看数据本身：
 * - [Mode.SAMPLES]：每个采样重复了一遍（`s0 s0 s1 s1 …`）。隔一个取一个，得到的就是原始信号。
 *   0.2.54 起用的这一种；要是来历不是它，听感就出问题。
 * - [Mode.BLOCKS]：每一小段声音重复了一遍（`A A B B …`，每段 [Analysis.lag] 个采样）。隔一个取一个会把每段的
 *   前半、后半拼错位，听着像变声（2026-12-07 车主：微信语音「像变声」）。修法是隔一段丢一段。
 * - [Mode.AVERAGE]：真的是两倍采样率采的。直接隔一个取一个会把高频折回来，要先把相邻两个平均（最简单的去高频）再取。
 *
 * 判断不靠「像不像」（相关）：语音本身有周期性，隔一个音高周期也很像，会误判。重复出来的数据是逐个采样**完全相同**的，
 * 所以数的是「相同的比例」：相邻两个采样相同的比例（[Analysis.evenOdd]），和隔了 [Analysis.lag] 个采样之后相同的比例
 * （[Analysis.lagEqual]），而且相同的位置要连成一整段（信号本身有周期时在周期的整数倍处也逐个相同，但那是全部位置都相同）。
 * 纯逻辑，由 JVM 单元测试覆盖。
 */
internal object MicRepair {

    enum class Mode(val label: String) {
        SAMPLES("每个采样重复：隔一个取一个"),
        BLOCKS("每一段重复：隔一段丢一段"),
        AVERAGE("两倍采样率：相邻两个取平均"),
    }

    class Analysis(val evenOdd: Double, val lag: Int, val lagEqual: Double, val mode: Mode) {
        override fun toString() =
            "相邻采样相同的比例 %.2f，周期 %d 隔一段相同的比例 %.2f → %s".format(java.util.Locale.US, evenOdd, lag, lagEqual, mode.label)
    }

    /** 偶数位和它后面一个完全相同的比例高过它，就是每个采样重复了一遍（重复的话几乎全是 1.0；正常音频不到 0.1）。 */
    const val EVEN_ODD_THRESHOLD = 0.5

    /**
     * 隔一段之后完全相同的比例，落在 [LAG_MIN]～[LAG_MAX] 之间才是每一段重复了一遍：重复的话约 0.5（落在一半的位置上）。
     * 接近 1.0 的不是重复，是信号本身有周期（正弦、浊音的音高在周期的整数倍处逐个相同）。
     */
    const val LAG_MIN = 0.25
    const val LAG_MAX = 0.75

    /** 找重复周期的范围（采样）：比 32 个还小的不算，最大到 1200。 */
    const val MIN_LAG = 32
    const val MAX_LAG = 1200

    /**
     * 看 [x] 的前 [n] 个采样是哪一种来历；数据太少（不够一个最长周期的两倍）时按 [Mode.SAMPLES]（以前的做法）。
     * [Analysis.lag] 是找到的重复周期（采样），没有找到是 0。
     */
    fun analyze(x: ShortArray, n: Int): Analysis {
        if (n < MAX_LAG * 2) return Analysis(0.0, 0, 0.0, Mode.SAMPLES)
        val evenOdd = evenOddFraction(x, n)
        if (evenOdd >= EVEN_ODD_THRESHOLD) return Analysis(evenOdd, 0, 0.0, Mode.SAMPLES)
        var bestLag = 0
        var best = 0.0
        var lag = MIN_LAG
        while (lag <= MAX_LAG) {
            val e = equalFraction(x, n, lag)
            if (e > best) {
                best = e
                bestLag = lag
            }
            lag += 4
        }
        // 粗找是每 4 个采样看一次，再在最好那一点前后 3 个里细找。
        for (fine in maxOf(MIN_LAG, bestLag - 3)..minOf(MAX_LAG, bestLag + 3)) {
            val e = equalFraction(x, n, fine)
            if (e > best) {
                best = e
                bestLag = fine
            }
        }
        // 相同的位置还得连成一整段（至少一段的 90%）：重复是一段一段抄的；零散相同的只是巧合。
        val run = if (bestLag > 0 && best >= LAG_MIN && best <= LAG_MAX) longestEqualRun(x, n, bestLag) else 0
        return decide(evenOdd, bestLag, best, run)
    }

    fun decide(evenOdd: Double, lag: Int, lagEqual: Double, equalRun: Int = lag): Analysis {
        val mode = when {
            evenOdd >= EVEN_ODD_THRESHOLD -> Mode.SAMPLES
            lag > 0 && lagEqual >= LAG_MIN && lagEqual <= LAG_MAX && equalRun >= lag * 9 / 10 -> Mode.BLOCKS
            else -> Mode.AVERAGE
        }
        return Analysis(evenOdd, lag, lagEqual, mode)
    }

    /** `x[2i]` 和 `x[2i + 1]`（`2i + 1 < n`）完全相同的比例；两头都是 0 的不算；没有声音返回 0。 */
    fun evenOddFraction(x: ShortArray, n: Int): Double {
        var equal = 0
        var voiced = 0
        var i = 0
        while (i + 1 < n) {
            val a = x[i].toInt()
            val b = x[i + 1].toInt()
            if (a != 0 || b != 0) {
                voiced++
                if (a == b) equal++
            }
            i += 2
        }
        return if (voiced == 0) 0.0 else equal.toDouble() / voiced
    }

    /** 最长的一段连着多少个 `i` 满足 `x[i] == x[i + lag]`（两头都是 0 的不算相同）。 */
    fun longestEqualRun(x: ShortArray, n: Int, lag: Int): Int {
        var best = 0
        var run = 0
        for (i in 0 until n - lag) {
            val a = x[i].toInt()
            val b = x[i + lag].toInt()
            if (a == b && (a != 0 || b != 0)) {
                run++
                if (run > best) best = run
            } else {
                run = 0
            }
        }
        return best
    }

    /**
     * `x[i]` 和 `x[i + lag]`（`i < n - lag`）完全相同的比例。两头都是 0 的位置不算（静音里谁跟谁都相同）；
     * 没有声音（全是这样）返回 0。
     */
    fun equalFraction(x: ShortArray, n: Int, lag: Int): Double {
        val count = n - lag
        if (count <= 0 || lag <= 0) return 0.0
        var equal = 0
        var voiced = 0
        for (i in 0 until count) {
            val a = x[i].toInt()
            val b = x[i + lag].toInt()
            if (a == 0 && b == 0) continue
            voiced++
            if (a == b) equal++
        }
        return if (voiced == 0) 0.0 else equal.toDouble() / voiced
    }

    /**
     * [Mode.BLOCKS] 的修法：每 [period] 个采样一段，奇数段丢掉、偶数段留下（取先到的那一段）。
     * 跨块记得现在落在哪一段的哪个位置。不是线程安全的。
     */
    class BlockDropper(val period: Int) {
        private var at = 0

        init {
            require(period > 0) { "周期必须为正: $period" }
        }

        /** [input] 的 [frames] 个采样里该留的拷到 [output]（从 0 起），返回留了多少个。[output] 至少 [frames] 那么长。 */
        fun process(input: ShortArray, frames: Int, output: ShortArray): Int {
            var written = 0
            var i = 0
            while (i < frames) {
                val p = at % (2 * period)          // 在「两段」一个周期里的位置：前半段留，后半段丢
                val run = if (p < period) minOf(frames - i, period - p) else minOf(frames - i, 2 * period - p)
                if (p < period) {
                    System.arraycopy(input, i, output, written, run)
                    written += run
                }
                i += run
                at = (at + run) % (2 * period)
            }
            return written
        }
    }
}
