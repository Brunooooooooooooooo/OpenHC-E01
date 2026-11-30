package io.github.gcbond.openhc.startup

import android.app.Application
import android.os.SystemClock
import io.github.gcbond.openhc.platform.log.Log
import java.util.ArrayList

/**
 * 应用崩了以后自动重新打开（车机上没人去点图标：不重开，车机侧蓝牙组件一会儿就会被脚本换回原车的）。
 *
 * 2026-11-29 实车三次闪退（都是车机安卓 5.1 缺新接口），每次都要人到车机前重开，重开前蓝牙组件已经恢复成原车的、
 * 手机也掉出了连接，再插一次线才连上。现在：没拦到的异常先记下来，2 秒后把界面重新拉起来，再把异常交给系统原来那个
 * 处理者（该杀进程照杀）。2 分钟内最多重开 2 次，省得反复崩反复弹。
 *
 * 重开后 [io.github.gcbond.openhc.OpenHcApp] 照常启动：车机侧蓝牙组件还在就接管（脚本认新的应用进程），
 * 「自动连接手机」开着的话自己接着连。
 */
object CrashRestart {
    private const val TAG = "OpenHC-CrashRestart"
    private const val MAX_RESTARTS = 2
    private const val WINDOW_MILLIS = 120_000L
    private const val DELAY_MILLIS = 2_000L

    private val restarts = ArrayList<Long>()

    fun install(app: Application) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                Log.e(TAG, "应用崩了（线程 ${thread.name}）：${error.javaClass.simpleName}：${error.message}", error)
                if (schedule(app)) Log.i(TAG, "2 秒后自动重新打开（2 分钟内第 ${synchronized(restarts) { restarts.size }} 次）")
            } catch (_: Throwable) {
                // 记不记、拉不拉得起都不能再抛：下面还要交给系统收尾。
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** 排一次重开；短时间内重开太多次返回 false（不再拉起，等人来）。 */
    private fun schedule(app: Application): Boolean {
        val now = SystemClock.elapsedRealtime()
        synchronized(restarts) {
            restarts.removeAll { now - it > WINDOW_MILLIS }
            if (restarts.size >= MAX_RESTARTS) return false
            restarts.add(now)
        }
        return AppExit.scheduleRelaunch(app, DELAY_MILLIS)
    }
}
