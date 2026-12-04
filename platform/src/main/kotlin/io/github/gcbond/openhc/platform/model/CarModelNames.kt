package io.github.gcbond.openhc.platform.model

/**
 * 车型识别：车机固件的车型代码 → 车名。
 *
 * 代码就是系统属性 `ro.product.model`（安卓的 `Build.MODEL`），开机就能读，不用等手机连上。同一个平台（E01）装在不同车上，
 * 这个代码不一样：吉利 ICON 2020 是 `SX12QJ`，吉利星瑞 2021 是 `FS11GQJ`。表里没有的代码返回 null，调用方照旧用安装包里的名字。
 */
object CarModelNames {

    /** 车型代码（大写）→ 车名。只收实车诊断里确认过的。 */
    val NAMES: Map<String, String> = mapOf(
        // 吉利 ICON 2020（实车，诊断自报 SX12QJ）
        "SX12QJ" to "ICON",
        // 吉利星瑞 2021（车友的车机，同为 E01 平台）
        "FS11GQJ" to "星瑞",
    )

    /** 车型代码对应的车名；不认识（或没给代码）为 null。大小写、首尾空白不计。 */
    fun nameFor(model: String?): String? {
        val code = model?.trim()?.uppercase() ?: return null
        return if (code.isEmpty()) null else NAMES[code]
    }

    /** 手机上显示的车机名：认得出车型就用车名，否则用 [fallback]（安装包身份文件里的名字）。 */
    fun displayName(model: String?, fallback: String): String = nameFor(model) ?: fallback
}
