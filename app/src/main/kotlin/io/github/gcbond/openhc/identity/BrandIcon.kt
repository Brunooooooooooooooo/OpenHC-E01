package io.github.gcbond.openhc.identity

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Base64
import android.util.Log
import java.io.ByteArrayOutputStream

/**
 * 车机品牌图标（HiCar dataType 502）：手机每次连上都会用 `{"brandIconData":"PNG"}` 来要，车机把 PNG 原样回过去。
 * 华为文档（场景说明）：这个图标显示在手机 HiCar 界面首页的应用图标区，点它回到车机原车界面，图标下面一行是认证握手里的
 * `CAR_BRAND` 文字；连接过程中的发现弹窗也用它。不回就是 HiCar 默认的蓝色车标。
 *
 * 2026-12-04 实车（0.2.40）：吉利车标 5239 字节已经回传（日志「品牌图标已回传」），车主说手机上没效果。
 * 原因没查清（华为文档站抓不到正文，应答格式是照 OpenHC-4.4 的做法），所以诊断页「车标」一排可以当场换着发：
 * 选一个变体就立刻给手机重发一次，下次连接手机来要时也回这个变体。纯红测试图最直观——手机上出现红块说明图标通道是通的，
 * 只是吉利那张图手机不认（尺寸 / 格式）；红块也不出现就是鸿蒙 NEXT 这版 HiCar 不显示车标。
 *
 * 图是安装包 `assets/brands/geely.png`（96×96，取自 OpenHC-4.4，GPL-3.0）。E01 这几台车都是吉利，先固定用吉利车标。
 */
internal object BrandIcon {

    private const val TAG = "OpenHC-BrandIcon"
    private const val ASSET = "brands/geely.png"
    private const val PREFS = "brand_icon"
    private const val KEY_VARIANT = "variant"

    /** HiCar「车辆数据」里品牌图标的编号（[DmsdpConfig.brandIcon] 由手机这条请求触发回传）。 */
    const val TYPE_BRAND_ICON = 502

    /**
     * 车标变体（诊断页「车标」一排，下标存 preferences）：
     * 0 = 吉利原文件 96×96；1 = 吉利缩到 48×48；2 = 纯红 96×96 测试图；3 = JSON base64（只能手动重发，见 [variant]）；
     * 4 = 不回（手机显示默认车标）。
     */
    val VARIANTS = listOf("吉利 96", "吉利 48", "纯红测试图", "JSON base64", "不回")

    /**
     * 单条设备记录的数据上限，与 core/dmsdp 的 `DeviceRecords.MAX_SEND_DATA`
     * （`ControlFrames.MAX_PAYLOAD(10240) - IV(16) - HEADER(11)`）保持一致；超了整次连接在配置校验处直接失败。
     */
    private const val MAX_ICON_BYTES = 10_240 - 16 - 11

    /** 原文件（读一次）。 */
    @Volatile
    private var original: ByteArray? = null

    @Volatile
    private var originalRead = false

    /** 各变体做好的字节，下标 = [VARIANTS] 的下标；在 `this` 上同步。 */
    private val made = arrayOfNulls<ByteArray>(VARIANTS.size)

    /** 诊断页选中的变体下标（读不到 preferences 时是 0）。 */
    fun selected(context: Context): Int = try {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_VARIANT, 0).coerceIn(0, VARIANTS.lastIndex)
    } catch (_: RuntimeException) {
        0
    }

    fun select(context: Context, index: Int) {
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_VARIANT, index).apply()
        } catch (e: RuntimeException) {
            Log.w(TAG, "车标选择没存下：${e.javaClass.simpleName}")
        }
    }

    /**
     * 连接开始时交给协议层的图标：手机来要 502 时回它。JSON base64 变体不是 PNG，过不了协议层的校验，
     * 所以连接开始时按「不回」处理，只能用诊断页的按钮手动发。
     */
    fun load(context: Context): ByteArray? {
        val appContext = context.applicationContext
        val index = selected(appContext)
        return if (index == 3) null else variant(appContext, index)
    }

    /** 某个变体的字节（第一次用到时做出来并记在内存里）；「不回」是 null，读不到原文件时除了测试图都是 null。 */
    fun variant(context: Context, index: Int): ByteArray? = synchronized(this) {
        made[index]?.let { return it }
        val bytes = make(context.applicationContext, index)
        made[index] = bytes
        return bytes
    }

    private fun make(appContext: Context, index: Int): ByteArray? {
        val bytes = when (index) {
            0 -> read(appContext)
            1 -> read(appContext)?.let { resize(it, 48) }
            2 -> solid(96)
            3 -> read(appContext)?.let {
                "{\"brandIconData\":\"${Base64.encodeToString(it, Base64.NO_WRAP)}\"}".toByteArray(Charsets.UTF_8)
            }
            else -> null
        }
        if (bytes != null) Log.i(TAG, "车标变体 ${VARIANTS[index]}：${bytes.size} 字节")
        return bytes
    }

    private fun read(appContext: Context): ByteArray? {
        if (originalRead) return original
        synchronized(this) {
            if (originalRead) return original
            val bytes = try {
                appContext.assets.open(ASSET).use { it.readBytes() }
            } catch (e: java.io.IOException) {
                Log.w(TAG, "读不到车标 $ASSET：${e.javaClass.simpleName}，手机显示默认车标")
                null
            } catch (e: RuntimeException) {
                Log.w(TAG, "读不到车标 $ASSET：${e.javaClass.simpleName}，手机显示默认车标")
                null
            }
            original = bytes?.takeIf { it.size <= MAX_ICON_BYTES } ?: bytes?.let { shrink(it) }
            originalRead = true
            return original
        }
    }

    private fun dims(bytes: ByteArray): String = try {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        "${opts.outWidth}x${opts.outHeight}"
    } catch (_: RuntimeException) {
        "?"
    } catch (_: LinkageError) {
        "?"
    }

    /** 原样能用就用原文件；超限兜底：逐级缩小并重新编码 PNG，仍超限就放弃（不回车标，不拖垮连接）。 */
    private fun shrink(bytes: ByteArray): ByteArray? {
        Log.w(TAG, "车标 $ASSET ${dims(bytes)} ${bytes.size} 字节超过单条记录上限，试着压小")
        return resize(bytes, 48) ?: resize(bytes, 32)
    }

    /** 缩到最长边不超过 [edge]，重新编码 PNG；仍超限返回 null。 */
    private fun resize(bytes: ByteArray, edge: Int): ByteArray? {
        val source = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: RuntimeException) {
            null
        } catch (_: LinkageError) {
            null
        } ?: return null
        try {
            val scale = edge.toFloat() / maxOf(source.width, source.height).coerceAtLeast(1)
            val width = (source.width * scale).toInt().coerceAtLeast(1)
            val height = (source.height * scale).toInt().coerceAtLeast(1)
            val scaled = try {
                Bitmap.createScaledBitmap(source, width, height, true)
            } catch (_: RuntimeException) {
                null
            } ?: return null
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
            if (scaled !== source) scaled.recycle()
            return out.toByteArray().takeIf { it.size <= MAX_ICON_BYTES }
        } finally {
            source.recycle()
        }
    }

    /** 纯色测试图（红底白边），一眼能认出来。 */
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
            return out.toByteArray()
        } catch (_: RuntimeException) {
            return null
        } finally {
            bitmap.recycle()
        }
    }
}
