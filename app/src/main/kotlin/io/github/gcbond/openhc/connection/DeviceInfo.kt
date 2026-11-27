package io.github.gcbond.openhc.connection

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import io.github.gcbond.openhc.platform.media.DisplayRefreshRate

/** 从系统读车机的蓝牙地址属性和屏幕参数。 */
internal object DeviceInfo {

    /** 应用 Context（蓝牙地址全自动探测里 [platformBluetoothAddressProbe] 用）。 */
    @Volatile private var appContext: Context? = null

    /** 缓存探测出的蓝牙地址（探测慢，一次连接用一次就够）。 */
    @Volatile private var bluetoothAddressCache: String? = null

    /** 由 Application 在启动时调一次，给探测留个 Context。 */
    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    /**
     * 读车机自己的蓝牙地址。先试系统属性 `persist.sys.bt_addr`；读不到就调
     * [BluetoothAddressProbe.resolve] 全自动探测——覆盖标准 API、Settings、
     * 反射、root（ExtraUtilsService）。给车友用时不需手填。
     */
    @SuppressLint("PrivateApi")
    fun systemBluetoothAddress(): String? {
        // 原来的路：系统属性。快、不需权限。
        val fromProp = try {
            val get = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            (get.invoke(null, BluetoothAddressPolicy.SYSTEM_PROPERTY_KEY) as? String)?.takeIf { it.isNotBlank() }
        } catch (e: ReflectiveOperationException) {
            null
        } catch (e: RuntimeException) {
            null
        }
        if (fromProp != null) {
            BluetoothAddressPolicy.normalize(fromProp)?.let { return it }
        }
        // E01 适配：系统属性读不到时，全自动探测（标准 API → Settings → 反射 → root）。
        // 不缓存 null：蓝牙没开时 mService 为 null，等蓝牙开了重试就能读到。
        val cached = bluetoothAddressCache
        if (cached != null) return cached
        return synchronized(BluetoothAddressProbeLock) {
            bluetoothAddressCache ?: io.github.gcbond.openhc.platform.bluetooth.BluetoothAddressProbe
                .resolve(appContext ?: return null)
                ?.also { bluetoothAddressCache = it }
        }
    }

    private object BluetoothAddressProbeLock

    /** 默认屏幕（车机主屏）的实际像素、DPI 和按刷新率算出的帧率。 */
    fun screen(context: Context): ScreenSpec {
        val display = (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        val size = Point()
        if (display != null) {
            // getRealSize/getRealMetrics 在安卓 12 被标为过时（新接口要界面 Context），但仍然返回整块屏幕的实际像素，
            // 应用 Context 上也能用。
            @Suppress("DEPRECATION")
            display.getRealSize(size)
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
        }
        if (size.x <= 0 || size.y <= 0) {
            val fallback = context.resources.displayMetrics
            size.set(fallback.widthPixels, fallback.heightPixels)
            metrics.densityDpi = fallback.densityDpi
        }
        val dpi = if (metrics.densityDpi > 0) metrics.densityDpi else DisplayMetrics.DENSITY_DEFAULT
        return ScreenSpec(size.x, size.y, dpi, DisplayRefreshRate.declaredFps(context))
    }
}
