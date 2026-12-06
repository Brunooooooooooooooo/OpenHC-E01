package io.github.gcbond.openhc.settings

import android.content.Context
import androidx.core.content.edit
import io.github.gcbond.openhc.connection.DisplayPlan

/**
 * 应用设置（SharedPreferences）。改动在下一次连接时生效。任意线程可读写。
 */
class AppSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 声明给手机的帧率；0 表示按屏幕刷新率。 */
    var fps: Int
        get() = prefs.getInt(KEY_FPS, 0).coerceAtLeast(0)
        set(value) = prefs.edit { putInt(KEY_FPS, value.coerceAtLeast(0)) }

    /** 「界面大小」：声明给手机的 DPI 按这个百分比缩小，只认设置页列出的档位，别的值按默认。下次连接生效。 */
    var uiScalePercent: Int
        get() = prefs.getInt(KEY_UI_SCALE, DisplayPlan.DEFAULT_UI_SCALE).takeIf { it in DisplayPlan.UI_SCALE_CHOICES }
            ?: DisplayPlan.DEFAULT_UI_SCALE
        set(value) = prefs.edit { putInt(KEY_UI_SCALE, value) }

    /** 「画布大小」：按屏幕实际尺寸的百分之多少声明给手机（[DisplayPlan.RESOLUTION_PERCENTS]），只认列出的档位。下次连接生效。 */
    var resolutionPercent: Int
        get() = prefs.getInt(KEY_RESOLUTION_PERCENT, 100).takeIf { it in DisplayPlan.RESOLUTION_PERCENTS } ?: 100
        set(value) = prefs.edit { putInt(KEY_RESOLUTION_PERCENT, value) }

    /** 用户手填的车机蓝牙地址（原样保存，用的时候再校验）；没填为 null。 */
    var manualBluetoothAddress: String?
        get() = prefs.getString(KEY_MANUAL_BT, null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit {
            if (value.isNullOrBlank()) remove(KEY_MANUAL_BT) else putString(KEY_MANUAL_BT, value.trim())
        }

    /**
     * 应用被「设备接入」拉起过：用户在系统框里同意过用本应用打开手机（勾了「默认」之后系统会自动授权）。
     * 这之后（「插线时不再弹窗」开着时）有线会话先等一会儿看系统会不会自动授权，再自己弹授权框，免掉一个多余的框。
     */
    var usbAttachAccepted: Boolean
        get() = prefs.getBoolean(KEY_USB_ATTACH_ACCEPTED, false)
        set(value) = prefs.edit { putBoolean(KEY_USB_ATTACH_ACCEPTED, value) }

    /**
     * 「全屏显示」：开（默认）时投屏藏起状态栏和底部导航栏、铺满整屏；关时保留底部导航栏，画面让出它的位置，
     * 声明给手机的尺寸也随之变小。下次连接生效。
     */
    var fullScreen: Boolean
        get() = prefs.getBoolean(KEY_FULL_SCREEN, true)
        set(value) = prefs.edit { putBoolean(KEY_FULL_SCREEN, value) }

    /** 安卓 13 起的通知权限问过一次了（拒绝了也不再追问）。 */
    var notificationPermissionAsked: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_ASKED, false)
        set(value) = prefs.edit { putBoolean(KEY_NOTIFICATION_ASKED, value) }

    /**
     * 「仪表飞屏」：投屏画面可以推到车机的仪表上（三指左滑 / 投屏页的「仪表」按钮），默认关。
     * 开着时解码器多走一道 GL 镜像，车机弱一点时可能掉帧，所以只给需要的人开。下次连接生效。
     */
    var clusterFly: Boolean
        get() = prefs.getBoolean(KEY_CLUSTER_FLY, false)
        set(value) = prefs.edit { putBoolean(KEY_CLUSTER_FLY, value) }

    /**
     * 「仪表音乐卡片」：手机送来的曲目 / 歌手 / 专辑 / 播放状态写到车机仪表上（东软仪表媒体服务），默认开。
     * 车机没有这个服务时什么都不做。手机第一次会弹「音频元数据」授权，不同意就没有曲目。
     */
    var clusterMedia: Boolean
        get() = prefs.getBoolean(KEY_CLUSTER_MEDIA, true)
        set(value) = prefs.edit { putBoolean(KEY_CLUSTER_MEDIA, value) }

    /**
     * 「飞屏预置」（诊断页）：投屏一开始就把仪表置成「导航状态」（导航标志、1900、1899、1887），滑动时直接翻页。
     * 这是 DiPlay 的做法；OpenHC 默认关，因为没用飞屏时仪表也会亮着一张导航卡片。2026-12-04 起作为实车对照的开关。
     */
    var flyPreArm: Boolean
        get() = prefs.getBoolean(KEY_FLY_PRE_ARM, false)
        set(value) = prefs.edit { putBoolean(KEY_FLY_PRE_ARM, value) }

    private companion object {
        const val FILE = "openhc-settings"
        const val KEY_FPS = "fps"
        const val KEY_UI_SCALE = "ui_scale_percent"
        const val KEY_RESOLUTION_PERCENT = "resolution_percent"
        const val KEY_MANUAL_BT = "manual_bluetooth_address"
        const val KEY_USB_ATTACH_ACCEPTED = "usb_attach_accepted"
        const val KEY_NOTIFICATION_ASKED = "notification_permission_asked"
        const val KEY_FULL_SCREEN = "full_screen"
        const val KEY_CLUSTER_FLY = "cluster_fly"
        const val KEY_CLUSTER_MEDIA = "cluster_media"
        const val KEY_FLY_PRE_ARM = "fly_pre_arm"
    }
}
