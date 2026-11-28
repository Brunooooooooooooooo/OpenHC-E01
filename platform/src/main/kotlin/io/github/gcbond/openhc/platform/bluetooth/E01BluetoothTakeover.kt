package io.github.gcbond.openhc.platform.bluetooth

import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.github.gcbond.openhc.platform.wifi.E01RootShell

/**
 * E01 蓝牙临时接管：HiCar 认证阶段临时停 车机蓝牙组件 蓝牙组件，让标准 Android BT 服务（Bluedroid）
 * 接管蓝牙芯片，使 RFCOMM 监听能正常工作。认证完成后（数据改走 WiFi）立即重启 车机蓝牙组件，
 * 车机蓝牙电话/音乐恢复。
 *
 * 原理（从 DiPlay-Geely-E01 和系统全量包分析得出）：
 * - E01 的蓝牙由 车机蓝牙组件 蓝牙组件（车机蓝牙组件）通过 /dev/goc_serial 串口管理
 * - 标准 Android BT 服务（Bluedroid）存在但被 车机蓝牙组件 挡在中间，RFCOMM 返回 Error: -1
 * - 停止 车机蓝牙组件 后，Bluedroid 直接控制蓝牙芯片，RFCOMM 正常工作
 * - HiCar 蓝牙只用于认证阶段（几秒），认证后数据走 WiFi，可以重启 车机蓝牙组件
 *
 * 车机蓝牙电话/音乐影响：
 * - 车机蓝牙组件 停止期间（约 10-30 秒）蓝牙电话/音乐暂时不可用
 * - 认证完成后 车机蓝牙组件 重启，蓝牙电话/音乐自动恢复
 * - 如果此时没人用蓝牙电话，完全无感知
 *
 * 服务名：车机蓝牙组件（从 /system/bin/车机蓝牙组件 二进制推断，init 服务名通常与二进制同名）
 */
class E01BluetoothTakeover(private val context: Context) {

    companion object {
        private const val TAG = "OpenHC-BTTakeover"
        private const val E01BT_SERVICE = "车机蓝牙组件"
        private const val WAIT_AFTER_STOP_MS = 3000L
        private const val WAIT_AFTER_START_MS = 2000L
        private const val BT_ENABLE_TIMEOUT_MS = 10_000L
    }

    @Volatile private var tookOver = false

    /**
     * 临时接管蓝牙：停 车机蓝牙组件 → 等 Bluedroid 接管 → 确认 BT 可用。
     * 在 WirelessController 的工作线程上调用，不阻塞主线程。
     *
     * @return true 接管成功（RFCOMM 可以用了），false 失败
     */
    fun takeOver(): Boolean {
        if (tookOver) {
            Log.i(TAG, "已经接管过了，不重复操作")
            return true
        }

        val root = E01RootShell.isAvailable()
        if (!root) {
            Log.e(TAG, "ExtraUtilsService root 不可用，无法停 GOC")
            return false
        }

        // 1. 停止 车机蓝牙组件 蓝牙组件
        Log.i(TAG, "停止 车机蓝牙组件 蓝牙组件（$E01BT_SERVICE）…")
        val (stopRc, stopOut) = E01RootShell.execute("setprop ctl.stop $E01BT_SERVICE")
        if (stopRc != 0) {
            Log.w(TAG, "setprop ctl.stop 返回 rc=$stopRc: $stopOut")
            // 不一定失败——setprop 可能返回非零但不影响执行
        }

        // 2. 等 车机蓝牙组件 完全停止
        SystemClock.sleep(WAIT_AFTER_STOP_MS)

        // 3. 确认 车机蓝牙组件 进程已停（可选检查）
        val (_, psOut) = E01RootShell.execute("ps | grep $E01BT_SERVICE")
        if (psOut.contains(E01BT_SERVICE) && !psOut.contains("grep")) {
            Log.w(TAG, "GOC 进程仍在运行，尝试 kill")
            E01RootShell.execute("killall $E01BT_SERVICE 2>/dev/null")
            SystemClock.sleep(1000)
        }

        // 4. 启动/确认 Bluedroid
        Log.i(TAG, "启用标准 Android BT 服务（Bluedroid）…")
        E01RootShell.execute("svc bluetooth enable")

        // 5. 等待 BT 服务就绪
        val adapter = waitForBluetoothReady()
        if (adapter == null) {
            Log.e(TAG, "Bluedroid 启动失败，BT 服务不可用")
            // 尝试恢复 车机蓝牙组件
            restoreGoc()
            return false
        }

        tookOver = true
        Log.i(TAG, "蓝牙适配成功：车机蓝牙组件 已停，Bluedroid 已接管，RFCOMM 可用")
        return true
    }

    /**
     * 释放蓝牙：重启 车机蓝牙组件 蓝牙组件，恢复车机蓝牙电话/音乐。
     * 在 HiCar 认证完成或断开连接时调用。
     */
    fun release() {
        if (!tookOver) return
        restoreGoc()
        tookOver = false
    }

    private fun restoreGoc() {
        Log.i(TAG, "重启 车机蓝牙组件 蓝牙组件，恢复车机蓝牙…")
        E01RootShell.execute("setprop ctl.start $E01BT_SERVICE")
        SystemClock.sleep(WAIT_AFTER_START_MS)
        Log.i(TAG, "GOC 已重启，车机蓝牙电话/音乐恢复")
    }

    private fun waitForBluetoothReady(): android.bluetooth.BluetoothAdapter? {
        val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) {
            Log.e(TAG, "BluetoothAdapter.getDefaultAdapter() 返回 null")
            return null
        }

        // 如果 BT 没开，尝试开启
        if (!adapter.isEnabled) {
            Log.i(TAG, "BT 未开启，尝试 adapter.enable()…")
            adapter.enable()
        }

        // 等待 BT 状态变成 ON
        var waited = 0
        while (waited < BT_ENABLE_TIMEOUT_MS) {
            if (adapter.isEnabled) {
                Log.i(TAG, "BT 已就绪（等待了 ${waited}ms）")
                return adapter
            }
            SystemClock.sleep(500)
            waited += 500
        }

        Log.e(TAG, "BT 启动超时（${BT_ENABLE_TIMEOUT_MS}ms）")
        return null
    }

    /** 当前是否已接管蓝牙。 */
    fun isActive(): Boolean = tookOver
}
