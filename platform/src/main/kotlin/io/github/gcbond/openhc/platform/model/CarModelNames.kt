package io.github.gcbond.openhc.platform.model

/**
 * 车型识别：车机固件的车型代码 → 车名。
 *
 * 代码就是系统属性 `ro.product.model`（安卓的 `Build.MODEL`），开机就能读，不用等手机连上。同一个平台装在不同车上这个代码
 * 不一样：前 4 位是车型（吉利 ICON 2020 是 `SX12QJ`、吉利星瑞 2021 是 `FS11GQJ`，后面跟的是配置后缀），所以按前 4 位认。
 * 表里没有的代码返回 null，调用方照旧用安装包里的名字。
 */
object CarModelNames {

    /** 车型代码的前 4 位（大写）→ 车名。 */
    val PREFIXES: Map<String, String> = linkedMapOf(
        "VF11" to "嘉际",
        "VF12" to "豪越",
        "FY11" to "星越",
        "SX11" to "缤越",
        "SX12" to "ICON",   // 实车：诊断自报 SX12QJ
        "KC2A" to "博瑞",
        "FS11" to "星瑞",   // 车友的车机：FS11GQJ
        "BX11" to "领克06",
        "GE13" to "几何C",
    )

    const val CODE_LENGTH = 4

    /** 车型代码对应的车名；不认识（或没给代码）为 null。大小写、首尾空白不计，只看前 [CODE_LENGTH] 位。 */
    fun nameFor(model: String?): String? {
        val code = model?.trim()?.uppercase() ?: return null
        if (code.length < CODE_LENGTH) return null
        return PREFIXES[code.substring(0, CODE_LENGTH)]
    }

    /** 手机上显示的车机名：认得出车型就用车名，否则用 [fallback]（安装包身份文件里的名字）。 */
    fun displayName(model: String?, fallback: String): String = nameFor(model) ?: fallback
}
