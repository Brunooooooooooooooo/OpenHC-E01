package io.github.gcbond.openhc.platform.model

/**
 * 车型识别：车机固件的车型代码 → 车名。
 *
 * 代码在车机固件的系统属性里，开机就能读，不用等手机连上。同一个平台装在不同车上这个代码不一样：前 4 位是车型
 * （吉利 ICON 2020 是 `SX12QJ`、吉利星瑞 2021 是 `FS11GQJ`，后面跟的是配置后缀），所以按前 4 位认。
 * 实车（2026-12-05）：这个代码在 `Build.DEVICE` 里；`Build.MODEL` 是 `E01`（平台名），不是车型代码。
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
        "GE1A" to "几何A Pro",   // 车友的车机（2026-12-08）：GE1ABQJ，固件 SWGE1AB1014H7007.00012
    )

    const val CODE_LENGTH = 4

    /** 车型代码对应的车名；不认识（或没给代码）为 null。大小写、首尾空白不计，只看前 [CODE_LENGTH] 位。 */
    fun nameFor(model: String?): String? {
        val code = model?.trim()?.uppercase() ?: return null
        if (code.length < CODE_LENGTH) return null
        return PREFIXES[code.substring(0, CODE_LENGTH)]
    }

    /**
     * 按车机固件里报的两个代码认车型：先看 `Build.DEVICE`（实车：`SX12QJ`），再看 `Build.MODEL`（实车：`E01`，不是车型代码；
     * 有的固件可能把它当车型代码用）。都不认识返回 null。
     */
    fun nameForDevice(device: String?, model: String?): String? = nameFor(device) ?: nameFor(model)

    /** 手机上显示的车机名：认得出车型就用车名，否则用 [fallback]（安装包身份文件里的名字）。 */
    fun displayName(model: String?, fallback: String): String = nameFor(model) ?: fallback
}
