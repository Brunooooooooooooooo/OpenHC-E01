package io.github.gcbond.openhc.startup

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.platform.bluetooth.E01BtBridge
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.wifi.LegacyHotspotCleanup

/**
 * 退出和重启（E01 车机上测试用：2026-11-29 实车出了问题退不出去，只能重启车机）。
 *
 * - **退出**：停有线、停无线、让替换脚本把原车蓝牙进程换回来（脚本 5 秒内看到停止文件），然后结束进程。
 *   车机蓝牙要过几秒才回到原车的，这期间蓝牙电话、音乐不通。
 * - **重启**：排一个 1 秒后的闹钟把界面拉起来，马上结束进程。替换脚本不等应用、只看进程号：它发现应用没了会等 3 秒再看一眼，
 *   新进程在这之前把新的进程号写进去，车机侧蓝牙组件和车机蓝牙都不断。
 * 两个都结束进程而不是只关界面：投屏服务、热点、音频线程都跟着进程走，不留尾巴。
 */
object AppExit {
    private const val TAG = "OpenHC-AppExit"
    private const val REQUEST_CODE = 7101

    /** 退出。要在主线程调（停有线、无线看的就是主线程上的状态）。 */
    fun exit(app: OpenHcApp) {
        Log.i(TAG, "用户退出：停有线、停无线，脚本会把原车蓝牙进程换回来")
        quiet { app.connection.stop() }
        quiet { app.wirelessIfCreated?.stop() }
        quiet { E01BtBridge.stop(app) }
        finish(app, 1_500L)
    }

    /** 重启。[delayMillis] 结束进程后隔这么久拉起界面。 */
    fun restart(app: OpenHcApp, delayMillis: Long = 1_500L) {
        Log.i(TAG, "用户重启应用：${delayMillis / 1000} 秒后重新打开")
        if (!scheduleRelaunch(app, delayMillis)) {
            Log.w(TAG, "排不了重启的闹钟，只结束进程")
        }
        // 不写停止文件：脚本等着认新的应用进程。
        finish(app, 500L)
    }

    /** 排一个「把界面拉起来」的闹钟；排不了返回 false。 */
    fun scheduleRelaunch(app: Application, delayMillis: Long): Boolean {
        val intent = app.packageManager.getLaunchIntentForPackage(app.packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        // FLAG_IMMUTABLE 是编译期常量，老系统不认这个位也不管。
        val pending = PendingIntent.getActivity(app, REQUEST_CODE, intent, PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val alarm = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        alarm.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delayMillis, pending)
        return true
    }

    /**
     * 结束进程前把本应用开的热点关掉（老式热点是系统级设置，进程没了不会自己关，车机 WiFi 回不来），
     * 再等 [settleMillis]（让刚停的连接把「已结束」写到界面上、日志多刷出去几行）结束进程。
     */
    private fun finish(app: Application, settleMillis: Long) {
        val closer = Thread({
            try {
                if (LegacyHotspotCleanup.disableIfStartedByUs(app)) Log.i(TAG, "本应用开的热点已关")
            } catch (e: RuntimeException) {
                Log.w(TAG, "关热点出错（不影响退出）：${e.javaClass.simpleName}：${e.message}")
            }
        }, "OpenHC-Exit").apply { isDaemon = true; start() }
        Handler(Looper.getMainLooper()).postDelayed(
            {
                try {
                    closer.join(1_000)
                } catch (_: InterruptedException) {
                }
                Log.i(TAG, "结束进程")
                Process.killProcess(Process.myPid())
                Runtime.getRuntime().exit(0)
            },
            settleMillis,
        )
    }

    private inline fun quiet(run: () -> Unit) {
        try {
            run()
        } catch (e: RuntimeException) {
            Log.w(TAG, "停的时候出错（不影响退出）：${e.javaClass.simpleName}：${e.message}")
        }
    }
}
