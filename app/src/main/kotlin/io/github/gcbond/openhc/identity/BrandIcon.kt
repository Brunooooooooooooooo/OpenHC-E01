package io.github.gcbond.openhc.identity

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.ByteArrayOutputStream

/**
 * 车机品牌图标（HiCar dataType 502）：手机每次连上都会用 `{"brandIconData":"PNG"}` 来要，车机把 PNG 原样回过去，
 * 手机 HiCar 界面上就显示它（不回就是默认的蓝色车标）。2026-12-04 之前没回过。
 *
 * 图是安装包 `assets/brands/geely.png`（96×96，取自 OpenHC-4.4，GPL-3.0）。OpenHC-4.4 里是设置页选品牌；E01 这几台车
 * 都是吉利，这里先固定用吉利车标。读一次记在内存里；读不到就回 null（照旧不回传，手机显示默认车标）。
 */
internal object BrandIcon {

    private const val TAG = "OpenHC-BrandIcon"
    private const val ASSET = "brands/geely.png"

    /**
     * 单条设备记录的数据上限，与 core/dmsdp 的 `DeviceRecords.MAX_SEND_DATA`
     * （`ControlFrames.MAX_PAYLOAD(10240) - IV(16) - HEADER(11)`）保持一致；超了整次连接在配置校验处直接失败。
     */
    private const val MAX_ICON_BYTES = 10_240 - 16 - 11

    @Volatile
    private var loaded = false

    @Volatile
    private var cached: ByteArray? = null

    fun load(context: Context): ByteArray? {
        if (loaded) return cached
        synchronized(this) {
            if (!loaded) {
                cached = read(context.applicationContext)
                loaded = true
            }
            return cached
        }
    }

    private fun read(appContext: Context): ByteArray? {
        val bytes = try {
            appContext.assets.open(ASSET).use { it.readBytes() }
        } catch (e: java.io.IOException) {
            Log.w(TAG, "读不到车标 $ASSET：${e.javaClass.simpleName}，手机显示默认车标")
            return null
        } catch (e: RuntimeException) {
            Log.w(TAG, "读不到车标 $ASSET：${e.javaClass.simpleName}，手机显示默认车标")
            return null
        }
        val dims = try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            "${opts.outWidth}x${opts.outHeight}"
        } catch (_: RuntimeException) {
            "?"
        } catch (_: LinkageError) {
            "?"
        }
        if (bytes.size <= MAX_ICON_BYTES) {
            Log.i(TAG, "车标 $ASSET $dims ${bytes.size} 字节")
            return bytes
        }
        // 超限兜底：逐级缩小并重新编码 PNG，仍超限就放弃（不回车标，不拖垮连接）。
        Log.w(TAG, "车标 $ASSET $dims ${bytes.size} 字节超过单条记录上限，试着压小")
        return shrink(bytes)
    }

    private fun shrink(bytes: ByteArray): ByteArray? {
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        var edge = maxOf(source.width, source.height)
        try {
            while (edge > 32) {
                edge = edge * 3 / 4
                val scale = edge.toFloat() / maxOf(source.width, source.height)
                val width = (source.width * scale).toInt().coerceAtLeast(1)
                val height = (source.height * scale).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(source, width, height, true)
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
                if (scaled !== source) scaled.recycle()
                if (out.size() <= MAX_ICON_BYTES) {
                    Log.i(TAG, "车标压到 ${width}x${height} ${out.size()} 字节")
                    return out.toByteArray()
                }
            }
        } finally {
            source.recycle()
        }
        Log.w(TAG, "车标压小后仍超过上限，不回传")
        return null
    }
}
