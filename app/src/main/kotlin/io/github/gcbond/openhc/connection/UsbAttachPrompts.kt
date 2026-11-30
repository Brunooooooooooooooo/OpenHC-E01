package io.github.gcbond.openhc.connection

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.wifi.E01RootShell

/**
 * 车机「要在连接此 USB 设备时打开 XX 吗」的弹窗：车主装了会抢 USB 设备的应用（2026-11-30 实车：ES 文件浏览器，
 * 每次插 U 盘、插手机都弹）。这不是本应用的弹窗，是安卓系统自己的：凡是清单里声明了
 * `android.hardware.usb.action.USB_DEVICE_ATTACHED` 的应用，插上它认的设备时系统就问一次，没有「不再提示」可勾。
 *
 * 这里把这些应用的这个入口停掉（root：`pm disable 包名/入口类名`），系统就不再把它们列进弹窗；本应用自己的不碰，
 * 要的时候再恢复（`pm enable`）。只停那一个入口，不动应用别的部分；车机没有 root 通道时做不了。
 */
internal object UsbAttachPrompts {
    private const val TAG = "OpenHC-UsbPrompt"

    /** 一个抢 USB 设备的入口。 */
    class Entry(val component: ComponentName, val label: String, val enabled: Boolean)

    /** 声明了「USB 设备插上」入口的应用（不含本应用）。 */
    fun entries(context: Context): List<Entry> {
        val pm = context.packageManager
        val intent = Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        val resolved = try {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        } catch (e: RuntimeException) {
            return emptyList()
        }
        return resolved.map { it.activityInfo }
            .filter { it.packageName != context.packageName && it.name != null }
            .distinctBy { it.packageName to it.name }
            .map { info ->
                val component = ComponentName(info.packageName, info.name)
                val state = try {
                    pm.getComponentEnabledSetting(component)
                } catch (e: RuntimeException) {
                    PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                }
                val appLabel = try {
                    pm.getApplicationLabel(info.applicationInfo).toString()
                } catch (e: RuntimeException) {
                    info.packageName
                }
                Entry(component, "$appLabel（${info.name.substringAfterLast('.')}）", state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
            }
            .sortedBy { it.component.packageName }
    }

    /**
     * 停掉 / 恢复一个入口，返回命令返回码（null = 没有 root 通道）。`pm disable` 停的是一个组件，应用本身照常能用。
     * 组件默认是启用的，没有单独的状态记录时先停；已经停了的再点恢复。
     */
    fun setEnabled(entry: Entry, enable: Boolean): Pair<Int?, String> {
        val verb = if (enable) "enable" else "disable"
        val (rc, out) = E01RootShell.execute("pm $verb ${entry.component.flattenToString()}")
        Log.i(TAG, "$verb ${entry.component.flattenToString()}：rc=$rc ${out.trim().take(120)}")
        return rc to out.trim()
    }

    /** 给人看的一行（结果追加在 USB 窗口里）。 */
    fun describe(context: Context, afterToggle: Entry? = null): String {
        val list = entries(context)
        if (list.isEmpty()) return "没有别的应用抢 USB 设备的入口（弹窗如果还有，把这段发给开发者）。"
        return buildString {
            appendLine("会抢 USB 设备（插上就问要不要打开）的应用：")
            for (e in list) appendLine("  ${e.label}：${if (e.enabled) "开着（会弹）" else "已停（不弹）"}")
        }
    }
}
