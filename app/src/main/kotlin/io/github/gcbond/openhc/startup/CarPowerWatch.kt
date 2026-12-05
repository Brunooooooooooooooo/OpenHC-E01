package io.github.gcbond.openhc.startup

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.provider.Settings
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.platform.bluetooth.E01BtBridge
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.usb.E01UsbWatch
import io.github.gcbond.openhc.platform.wifi.LegacyHotspotCleanup
import kotlin.concurrent.thread

/**
 * E01 适配：车机熄屏 / 关机时让应用「睡下去」，别撑着车机不断电。
 *
 * 2026-11-30 实车：用过本应用之后有几次锁车一个多小时，车机屏幕还亮着，新换的蓄电池提示亏电。
 * 查下来本应用自己不抓唤醒锁（PowerManager 的锁、WiFi 锁都没有），`extra_utils`、替换版 `车机蓝牙组件` 也不抓
 * （替换版和原车是同一份代码，只改了 9 个字节），但停车之后有两处东西一直在：
 * 1. **界面常亮**：只要界面在前台（待机页也是）就带着 `FLAG_KEEP_SCREEN_ON`；
 * 2. **车机侧蓝牙组件和 root 脚本**一直在跑，USB 巡检每 2 秒两条 root 命令。
 * 这台车 ACC OFF 之后是强制休眠还是靠熄屏超时，从固件里没法完全确认（框架里有 `IPowerService`、MTK 的 IPO 关机），
 * 所以两头都做：
 * - 界面只在投屏中、或车主 2 分钟内操作过时常亮（见 `MainActivity`）；
 * - 熄屏（`ACTION_SCREEN_OFF`）、关机（`ACTION_SHUTDOWN`、MTK 的 `ACTION_SHUTDOWN_IPO`）：停有线、停无线、
 *   关本应用开的热点、让替换脚本把原车蓝牙进程换回来，USB 巡检也停。
 * - 亮屏以后不自动重新换蓝牙组件：车主再打开本应用时才换（[resume]）；有线不靠它。
 *
 * 另外每 10 分钟记一行「电源巡检」（屏幕亮/灭、本应用界面在前台还是后台、熄屏超时设置），再出这种事，
 * 导出的日志能看出车机到底熄没熄屏、本应用当时在干什么。
 */
internal object CarPowerWatch {
    private const val TAG = "OpenHC-Power"
    private const val PATROL_MILLIS = 10 * 60_000L

    /** MTK 的 IPO 关机（这台车的关机流程）会先发这条广播。 */
    private const val ACTION_SHUTDOWN_IPO = "android.intent.action.ACTION_SHUTDOWN_IPO"

    /** 车机熄火（ACC OFF）时车机系统（嘉际固件 `AlfusPowerService`）发的有序广播；这一步安卓侧不灭屏也不关机，开主驾车门才走关机流程。 */
    private const val ACTION_POWER_OFF = "android.intent.action.POWER_OFF"
    private const val EXTRA_POWER_FLAG = "android.intent.extra.c3_power_flag"

    @Volatile
    private var screenOffAt = 0L

    /** 应用启动时装一次：注册熄火 / 熄屏 / 亮屏 / 关机广播，起巡检线程。 */
    fun install(app: OpenHcApp) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOffAt = System.currentTimeMillis()
                        Log.i(TAG, "车机熄屏：${describe(context as OpenHcApp)}")
                        dormant(app, "车机熄屏")
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        val off = screenOffAt
                        screenOffAt = 0L
                        val slept = if (off == 0L) "" else "（熄了 ${(System.currentTimeMillis() - off) / 1000} 秒）"
                        Log.i(TAG, "车机亮屏$slept：${describe(context as OpenHcApp)}")
                    }
                    // 只记一行，不收起来：这台车 ACC OFF 后车机全醒（本应用照常运行），开主驾车门才关机灭屏。有了这一行，
                    // 导出的日志里就有「ACC 关 → 关机请求 → 灭屏」三个时间点，能回答「本应用有没有拖住车机关机」。
                    ACTION_POWER_OFF -> Log.i(
                        TAG,
                        "车机 ACC 关（模式=${intent.extras?.get(EXTRA_POWER_FLAG)}）：${describe(context as OpenHcApp)}；开主驾车门后车机才关机灭屏",
                    )
                    Intent.ACTION_SHUTDOWN, ACTION_SHUTDOWN_IPO -> {
                        Log.i(TAG, "车机关机（${intent.action}）：${describe(context as OpenHcApp)}")
                        dormant(app, "车机关机")
                    }
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(ACTION_POWER_OFF)
            addAction(Intent.ACTION_SHUTDOWN)
            addAction(ACTION_SHUTDOWN_IPO)
        }
        app.registerReceiver(receiver, filter)
        thread(name = "OpenHC-PowerPatrol", isDaemon = true) {
            while (true) {
                try {
                    Thread.sleep(PATROL_MILLIS)
                } catch (e: InterruptedException) {
                    return@thread
                }
                runCatching { Log.i(TAG, "电源巡检：${describe(app)}") }
                    .onFailure { Log.w(TAG, "电源巡检出错：$it") }
            }
        }
    }

    /**
     * 收起来：停有线、停无线、关热点、换回原车蓝牙进程、停 USB 巡检。
     * 在单独的线程上做（关机广播只给接收器几秒），每一步单独兜错；和「退出应用」做的是同一套，只是不结束进程。
     */
    private fun dormant(app: OpenHcApp, why: String) {
        E01UsbWatch.paused = true
        dormantDone = true
        // 停有线、无线和「退出应用」一样在主线程上调；关热点、停蓝牙组件走文件和 root，放后台线程。
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            quiet { app.connection.stop() }
            quiet { app.wirelessIfCreated?.stop() }
        }
        thread(name = "OpenHC-Dormant", isDaemon = true) {
            quiet { if (LegacyHotspotCleanup.disableIfStartedByUs(app)) Log.i(TAG, "$why：本应用开的热点已关") }
            quiet { E01BtBridge.stop(app) }
            Log.i(TAG, "$why：已停有线、无线，脚本会把原车蓝牙进程换回来（亮屏后打开本应用时再换上）")
        }
    }

    /** 亮屏以后车主又用本应用了：USB 巡检恢复；替换版没在跑就重新换上（在后台线程上，文件和 root 操作不占主线程）。 */
    fun resume(app: OpenHcApp) {
        E01UsbWatch.paused = false
        // 没收起来过（应用刚启动）：蓝牙组件由应用启动那一段负责，这里不碰，免得两边同时发起。
        if (!dormantDone) return
        if (E01BtBridge.knownE01() != true) return
        if (E01BtBridge.isStarted() && E01BtBridge.isReady(app)) return
        dormantDone = false
        E01UsbWatch.start()
        thread(name = "OpenHC-E01Bt", isDaemon = true) {
            if (E01BtBridge.start(app)) {
                Log.i(TAG, "亮屏后车机侧蓝牙组件：${E01BtBridge.awaitReady(app, 60_000)}")
            }
        }
    }

    /** 本进程里收起来过（熄屏 / 关机）。 */
    @Volatile
    private var dormantDone = false

    /** 给日志看的一行：屏幕亮灭、本应用界面在前台还是后台、熄屏超时、插电常亮设置。 */
    fun describe(app: OpenHcApp): String {
        val power = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        @Suppress("DEPRECATION")
        val screen = when {
            power == null -> "屏幕？"
            power.isInteractive -> "屏幕亮"
            else -> "屏幕灭"
        }
        val timeout = read { Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, -2) }
        val stay = read { Settings.Global.getInt(app.contentResolver, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, -2) }
        return "$screen；本应用界面${if (app.uiVisibility.visible) "在前台" else "在后台"}；熄屏超时 ${timeout?.let {
            when (it) {
                -2 -> "读不到"
                -1 -> "不熄"
                else -> "${it / 1000} 秒"
            }
        } ?: "读不到"}；插电时屏幕常亮=$stay"
    }

    private inline fun read(get: () -> Int): Int? = try {
        get()
    } catch (e: RuntimeException) {
        null
    }

    private inline fun quiet(run: () -> Unit) {
        try {
            run()
        } catch (e: RuntimeException) {
            Log.w(TAG, "收起来的时候出错（不影响）：${e.javaClass.simpleName}：${e.message}")
        }
    }
}
