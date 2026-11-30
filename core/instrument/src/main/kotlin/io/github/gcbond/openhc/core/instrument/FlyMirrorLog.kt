/*
 * 移植自 DiPlay-Geely-E01（https://github.com/MarioZero99/DiPlay-Geely-E01，GPL-3.0，提交 473fdc8）
 * 的 instrument/fly 同名文件，只换了包名、按 OpenHC 的需要有改动。设计见 docs/CLUSTER-FLY-PORT-PLAN.md。
 */
package io.github.gcbond.openhc.core.instrument

/** The mirror's lines in the session log. Fixed words, no picture, no names. */
object FlyMirrorLog {
    fun mirror(): String = "fly.display mirror"

    fun frame(): String = "fly.display frame"

    fun failed(reason: String): String = "fly.display mirror failed $reason"
}
