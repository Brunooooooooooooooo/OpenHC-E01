package io.github.gcbond.openhc.core.instrument

/**
 * 仪表音乐卡片的文字整理（照 DiPlay-Geely-E01 的 XingruiClusterMediaFormatter，GPL-3.0，提交 473fdc8，去掉了封面和日/韩文那部分）。
 * 仪表那一路 CAN 一帧 31 个字，东软按字截；字库只有 ASCII + GBK。
 */
object ClusterMediaText {
    const val MAX_LENGTH = 31

    /** 东软见到 http 开头就跳过封面图层（这台车仪表不显示封面）。 */
    const val PLAYING_MEDIA_PATH = "http://carplay"

    private val RE_WHITESPACE = Regex("\\s+")

    /** 把手机送来的任意文本收成仪表能吃的单行：换行、全角空格折成半角空格，再折叠连续空白。空的就是一个空格。 */
    fun clean(raw: String?): String {
        if (raw.isNullOrBlank()) return " "
        val cleaned = raw
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace('　', ' ')
            .replace('～', '~')
            .replace('〜', '~')
            .replace('／', '/')
            .replace("・", " · ")
            .replace(RE_WHITESPACE, " ")
            .trim()
        return if (cleaned.isEmpty()) " " else cleaned
    }

    /** 截到 31 字。 */
    fun format(raw: String?): String {
        val cleaned = clean(raw)
        return if (cleaned.length > MAX_LENGTH) cleaned.substring(0, MAX_LENGTH) else cleaned
    }
}
