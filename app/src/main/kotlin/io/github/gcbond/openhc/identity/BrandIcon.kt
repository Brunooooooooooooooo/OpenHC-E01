package io.github.gcbond.openhc.identity

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import io.github.gcbond.openhc.core.dmsdp.CarData
import java.io.ByteArrayOutputStream

/**
 * 车机品牌图标（HiCar dataType 502）：手机每次连上都会用 `{"brandIconData":"PNG"}` 来要，车机把 PNG 原样回过去。
 * 华为文档（场景说明）：这个图标显示在手机 HiCar 界面首页的应用图标区，点它回到车机原车界面，图标下面一行是认证握手里的
 * `CAR_BRAND` 文字；连接过程中的发现弹窗也用它。不回就是 HiCar 默认的蓝色车标。
 *
 * **默认不回**。2026-12-04～12-05 实车（鸿蒙 NEXT 15.2.0.255，0.2.40～0.2.49）：回了一张 5239 字节的吉利车标之后，
 * 整次连接里手机收不到车机发的任何设备数据——514 要三次一次不回（12-04 早上 0.2.38 不回车标时 140 毫秒就回），声音的 SETUP
 * 也不回（TCP、UDP 都不回），8 秒后手机拆掉数据会话，音乐、导航全没声。0.2.39 同时还给 514 加过 `RequestCaller` 字段，这两件事
 * 哪个是原因在车上分不开，0.2.50 都退回 0.2.38 的样子；再动车标之前，先确认「不回」时声音已经回来。
 * 手机自己往控制连接上送数据时一帧不超过约 1400 字节，真实上限没条件试，
 * 所以 [CarData.MAX_BRAND_ICON_BYTES] 按 1024 字节的整帧算（数据 997 字节以内）。
 *
 * 诊断页「车标」一排可以当场换着发，选一个变体就立刻给手机重发一次，下次连接手机来要时也回这个变体：
 * 0 = 不回；1 = 吉利小图（64×64 索引色，安装包里只有 896 字节）；2 = 纯红测试图（手机上出现红块说明图标通道是通的）。
 * 回完车标手机要是不再理车机（见 `ConnectionController` 里的 9 秒检查），车标自动改回「不回」，下次连接生效。
 *
 * 吉利小图由 OpenHC-4.4 的 96×96 车标（`assets/brands/geely.png`，GPL-3.0）缩成 64×64、量化到 10 个颜色另存，
 * 文件在 `tools/e01/make_brand_icon.py`。E01 这几台车都是吉利，先固定用吉利车标。
 */
internal object BrandIcon {

    private const val TAG = "OpenHC-BrandIcon"
    private const val ASSET = "brands/geely.png"
    private const val PREFS = "brand_icon"

    /** 换过一轮变体（下标含义变了），键名跟着换，老版本存的选择全部作废、回到「不回」。 */
    private const val KEY_VARIANT = "variant_v2"

    /** HiCar「车辆数据」里品牌图标的编号。 */
    const val TYPE_BRAND_ICON = CarData.TYPE_BRAND_ICON

    /** 「不回」的下标。 */
    const val NONE = 0

    /** 车标变体（诊断页「车标」一排，下标存 preferences）。 */
    val VARIANTS = listOf("不回", "吉利小图 64", "纯红测试图")

    /** 各变体做好的字节，下标 = [VARIANTS] 的下标；在 `this` 上同步。 */
    private val made = arrayOfNulls<ByteArray>(VARIANTS.size)

    /** 诊断页选中的变体下标（读不到 preferences 时是「不回」）。 */
    fun selected(context: Context): Int = try {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_VARIANT, NONE).coerceIn(0, VARIANTS.lastIndex)
    } catch (_: RuntimeException) {
        NONE
    }

    fun select(context: Context, index: Int) {
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_VARIANT, index).apply()
        } catch (e: RuntimeException) {
            Log.w(TAG, "车标选择没存下：${e.javaClass.simpleName}")
        }
    }

    /** 连接开始时交给协议层的图标：手机来要 502 时回它。「不回」是 null；读不到图、或图超过上限也是 null（宁可不回，不能让连接失败）。 */
    fun load(context: Context): ByteArray? {
        val appContext = context.applicationContext
        val index = selected(appContext)
        if (index == NONE) return null
        val bytes = variant(appContext, index)
        if (bytes != null && bytes.size > CarData.MAX_BRAND_ICON_BYTES) {
            // 不该发生（变体都在上限内做），真碰上就不回：协议层对超限的图直接判配置非法，整次连接起不来。
            Log.w(TAG, "车标 ${bytes.size} 字节超过单条记录上限 ${CarData.MAX_BRAND_ICON_BYTES}，这次不回")
            return null
        }
        return bytes
    }

    /** 某个变体的字节（第一次用到时做出来并记在内存里）；「不回」是 null，读不到原文件时吉利小图也是 null。 */
    fun variant(context: Context, index: Int): ByteArray? = synchronized(this) {
        made[index]?.let { return it }
        val bytes = make(context.applicationContext, index)
        made[index] = bytes
        return bytes
    }

    /**
     * 回过车标之后手机一直没回 514（或点诊断页按钮后手机没回探一下的 514）：车标自动改回「不回」（已经在「不回」就什么都不做），
     * 返回 true 表示改了。
     */
    fun giveUp(context: Context, iconBytes: Int, why: String): Boolean {
        val appContext = context.applicationContext
        if (selected(appContext) == NONE) return false
        select(appContext, NONE)
        Log.w(TAG, "回车标（$iconBytes 字节）之后$why：手机收不到车机发的设备数据了（这次连接里声音起不来就是这个原因）。车标已自动改回「不回」，下次连接生效")
        return true
    }

    private fun make(appContext: Context, index: Int): ByteArray? {
        val bytes = when (index) {
            NONE -> null
            1 -> read(appContext)
            2 -> solid(96)
            else -> null
        }
        if (bytes != null) Log.i(TAG, "车标变体「${VARIANTS[index]}」：${bytes.size} 字节")
        return bytes
    }

    private fun read(appContext: Context): ByteArray? = try {
        appContext.assets.open(ASSET).use { it.readBytes() }
            .takeIf { it.size in 9..CarData.MAX_BRAND_ICON_BYTES && it[0] == 0x89.toByte() && it[1] == 0x50.toByte() && it[2] == 0x4E.toByte() }
    } catch (e: java.io.IOException) {
        Log.w(TAG, "读不到车标 $ASSET：${e.javaClass.simpleName}，手机显示默认车标")
        null
    } catch (e: RuntimeException) {
        Log.w(TAG, "读不到车标 $ASSET：${e.javaClass.simpleName}，手机显示默认车标")
        null
    }

    /** 纯色测试图（红底），一眼能认出来；超过单条记录上限就不用（不用它冒那个险）。 */
    private fun solid(edge: Int): ByteArray? {
        val bitmap = try {
            Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888)
        } catch (_: RuntimeException) {
            null
        } catch (_: LinkageError) {
            null
        } ?: return null
        try {
            bitmap.eraseColor(Color.rgb(0xE3, 0x00, 0x1B))
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            return out.toByteArray().takeIf { it.size <= CarData.MAX_BRAND_ICON_BYTES }
        } catch (_: RuntimeException) {
            return null
        } finally {
            bitmap.recycle()
        }
    }
}
