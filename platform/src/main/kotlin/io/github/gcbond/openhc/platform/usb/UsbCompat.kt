package io.github.gcbond.openhc.platform.usb

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler

/** 不同安卓版本上 USB 授权与广播的写法差异，集中放在这里。 */
internal object UsbCompat {

    /**
     * USB 授权结果用的 PendingIntent。系统要往里面填设备和结果，所以本来就是可变的；
     * 指定本应用包名（安卓 14 起可变的不能用隐式 Intent，上游为了兼容才加的，对 5.1 无害）。
     * 安卓 12 起要显式写 FLAG_MUTABLE，E01（安卓 5.1）不用。
     */
    fun permissionIntent(context: Context, action: String): PendingIntent {
        val intent = Intent(action).setPackage(context.packageName)
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** 在 [handler] 的线程上接收广播。安卓 13 起动态注册要声明是否接收别的应用的广播，E01（安卓 5.1）没有这个参数。 */
    fun register(context: Context, receiver: BroadcastReceiver, filter: IntentFilter, handler: Handler) {
        context.registerReceiver(receiver, filter, null, handler)
    }

    /** 取广播里的设备。（安卓 14 起才有带类型的版本，E01 用老写法。） */
    fun deviceExtra(intent: Intent): UsbDevice? {
        @Suppress("DEPRECATION")
        return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
    }
}
