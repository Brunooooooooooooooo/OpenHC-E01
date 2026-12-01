package io.github.gcbond.openhc

import android.app.Application
import io.github.gcbond.openhc.connection.ConnectionController
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.diagnostics.LogRecorder
import io.github.gcbond.openhc.platform.bluetooth.E01BtPhones
import io.github.gcbond.openhc.platform.bluetooth.E01BtBridge
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.startup.CrashRestart
import io.github.gcbond.openhc.startup.ProjectionSurfacer
import io.github.gcbond.openhc.wireless.LePairingNames
import io.github.gcbond.openhc.wireless.WirelessController
import kotlin.concurrent.thread

class OpenHcApp : Application() {

    /** 有线投屏的总调度，进程内唯一。 */
    val connection: ConnectionController by lazy { ConnectionController(this) }

    private val wirelessLazy = lazy {
        WirelessController(
            this,
            wiredActive = { connection.state.value.active },
            // 有线在准备或等插线、车机上又没插着手机：只是在等插线，认识的手机蓝牙连上时让给无线。
            wiredWaitingForPhone = {
                connection.state.value.phase in WIRED_WAITING_PHASES && !BootStart.phonePlugged(this)
            },
            stopWiredWaiting = { connection.stop() },
            resumeWiredWaiting = { connection.start() },
            phoneOnCable = { BootStart.phonePlugged(this) },
        ).also { controller ->
            controller.addHostListener { surfacer.onStateChanged() }
        }
    }

    /** 无线投屏的总调度，进程内唯一；和有线互斥（有线在进行时不开始）。 */
    val wireless: WirelessController by wirelessLazy

    /** 无线调度已经建了才返回它：只想看一眼状态时不为此去建。 */
    internal val wirelessIfCreated: WirelessController? get() = if (wirelessLazy.isInitialized()) wireless else null

    /** 本应用有没有界面在前台。 */
    internal val uiVisibility = UiVisibility()

    /** 开机静默连接：手机连上时把界面带到前台（静默关着时什么都不做）。 */
    private val surfacer by lazy { ProjectionSurfacer(this) }

    override fun onCreate() {
        super.onCreate()
        // 一启动就开始记自己的日志（「设置 → 诊断 → 导出诊断日志」用），越早越能把启动过程记全。
        LogRecorder.start(this)
        // 崩了 2 秒后自动重开（2 分钟内最多 2 次）：车机上没人点图标，不重开蓝牙组件就会被换回原车的。
        CrashRestart.install(this)
        // E01 适配：给蓝牙地址探测留一个应用 Context（探测要查系统属性、Settings、root）。
        io.github.gcbond.openhc.connection.DeviceInfo.init(this)
        registerActivityLifecycleCallbacks(uiVisibility)
        // E01 适配：车机熄屏 / 关机时停连接、换回原车蓝牙进程，别撑着车机不断电（2026-11-30 实车锁车后屏幕不灭、蓄电池亏电）。
        io.github.gcbond.openhc.startup.CarPowerWatch.install(this)
        // 有线开始时无线让出等回连，有线结束后无线再回到等待。
        connection.addHostListener {
            wireless.onWiredChanged()
            surfacer.onStateChanged()
        }
        // 「补全手机蓝牙配对」上次没改回去的车机蓝牙名称（进程中途没了）：现在改回去，蓝牙关着就等它打开。
        LePairingNames.restoreIfNeeded(this, "应用启动")
        // E01（DiPlay 路线）：一启动就把车机原装蓝牙组件换成替换版，无线连接靠它去拨手机。放在后台线程：
        // 释放文件、root 命令都要一点时间；换蓝牙组件时车机蓝牙会断几秒再连回，所以越早开始越好。
        thread(name = "OpenHC-E01Bt", isDaemon = true) {
            val app = this@OpenHcApp
            if (!E01BtBridge.isE01(app)) return@thread
            // 盯着 USB 口的供电开关和设备树：车机弹「USB接口过电流」前后各记一笔，看出是插的那一下还是之后触发的。
            io.github.gcbond.openhc.platform.usb.E01UsbWatch.start(this@OpenHcApp)
            // 上一次进程没了（闪退、被收掉）时本应用开的热点还开着：先关掉，车机 WiFi 才能回来。
            if (io.github.gcbond.openhc.platform.wifi.LegacyHotspotCleanup.disableIfStartedByUs(app)) {
                Log.i("OpenHC-E01Bt", "上次本应用开的热点还开着，已关掉")
            }
            E01BtPhones.warmup(app)
            // 车机蓝牙关着时车机侧蓝牙组件就绪不了（要它开着才会开 车机蓝牙拨号）：先替车友试着把蓝牙打开，
            // 开不了就让脚本去跑，界面会说明在等车机蓝牙（2026-11-29 实车蓝牙关着时白等了 60 秒）。
            if (io.github.gcbond.openhc.platform.bluetooth.E01BluetoothPower.ensureOn() != true) {
                Log.i("OpenHC-E01Bt", "车机蓝牙没开：车机侧蓝牙组件要等车机蓝牙打开才会就绪")
            }
            E01BtBridge.startIfE01(app)
            if (E01BtBridge.isStarted()) {
                Log.i("OpenHC-E01Bt", "车机侧蓝牙组件：${E01BtBridge.awaitReady(app, 60_000)}")
            }
        }
    }

    private companion object {
        /** 有线还没接上手机的阶段：准备中、等插线。 */
        val WIRED_WAITING_PHASES = setOf(Phase.PREPARING, Phase.WAITING_FOR_PHONE)
    }
}
