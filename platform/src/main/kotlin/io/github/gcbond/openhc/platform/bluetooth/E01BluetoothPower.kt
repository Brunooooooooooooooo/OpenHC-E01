package io.github.gcbond.openhc.platform.bluetooth

import android.bluetooth.BluetoothAdapter
import android.os.SystemClock
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.wifi.E01RootShell

/**
 * E01：车机蓝牙开没开，以及试着替车主打开它。
 *
 * 这台车的蓝牙不走安卓自带的栈：[BluetoothAdapter.getDefaultAdapter] 拿到的适配器没有后台（`mService` 为 null），
 * `isEnabled` 恒为 false、`state` 恒为 `STATE_OFF`——2026-11-29/30 两天的日志里一直是这样，哪怕手机正连着车机蓝牙。
 * 0.2.15/16 就是因为信了它，横幅一直写「在等车机蓝牙」、替换蓝牙组件 10 秒就报「车机蓝牙关着」，其实蓝牙开着，
 * 蓝牙组件只是需要五六十秒才就绪。
 *
 * 现在按这个顺序问：
 * 1. 原车蓝牙应用 `com.nforetek.bt` 的 `isBtEnabled`（和车机厂商设置里那个开关同一个接口，见 [E01BtPhones]）；
 * 2. 安卓自带适配器——只在它有后台时才信；
 * 3. 都不知道：有手机连着车机蓝牙就一定是开着的，否则返回 null（不知道）。调用方只在拿到 false 时才说「关着」。
 *
 * 打开：先 `setBtEnable(true)`（厂商接口），再 root 的 `svc bluetooth enable`，再适配器的 `enable()`。
 * 结果缓存 1 秒：横幅、替换蓝牙组件、等手机三处都在轮询，不必每次都发 binder。
 */
object E01BluetoothPower {
    private const val TAG = "OpenHC-E01BluetoothPower"
    private const val CACHE_MILLIS = 1_000L

    @Volatile
    private var cachedAt = 0L

    @Volatile
    private var cached: Boolean? = null

    private fun adapter(): BluetoothAdapter? = try {
        BluetoothAdapter.getDefaultAdapter()
    } catch (_: RuntimeException) {
        null
    } catch (_: LinkageError) {
        null
    }

    /** 适配器有没有连上系统蓝牙服务；没有时它报的一切都不算。 */
    private fun adapterHasService(adapter: BluetoothAdapter): Boolean = try {
        val field = BluetoothAdapter::class.java.getDeclaredField("mService")
        field.isAccessible = true
        field.get(adapter) != null
    } catch (_: Throwable) {
        // 看不到字段就当没有：宁可说不知道，也不把假的 STATE_OFF 当成关着。
        false
    }

    /** 车机蓝牙开没开（正在打开也算开）；不知道为 null。不发 root 命令，主线程可以调。 */
    fun on(): Boolean? {
        val now = SystemClock.elapsedRealtime()
        if (now - cachedAt < CACHE_MILLIS) return cached
        val answer = query()
        cached = answer
        cachedAt = now
        return answer
    }

    private fun query(): Boolean? {
        E01BtPhones.isBtEnabled()?.let { return it }
        val adapter = adapter() ?: return phoneConnectedOrNull()
        if (!adapterHasService(adapter)) return phoneConnectedOrNull()
        return try {
            adapter.isEnabled || adapter.state == BluetoothAdapter.STATE_TURNING_ON
        } catch (_: RuntimeException) {
            phoneConnectedOrNull()
        }
    }

    private fun phoneConnectedOrNull(): Boolean? =
        if (E01BtPhones.last.any { it.connected }) true else null

    /** 诊断里的一行：各条路各报各的，方便对照车机上实际看到的。 */
    fun stateText(): String {
        val nf = E01BtPhones.isBtEnabled()
        val nfState = E01BtPhones.btState()
        val adapter = adapter()
        val hasService = adapter?.let { adapterHasService(it) } ?: false
        val android = if (adapter == null) "没有适配器" else if (!hasService) "适配器没有后台（它报的关着不算）" else runCatching { stateName(adapter.state) }.getOrElse { "读不了" }
        return "原车蓝牙应用：${when (nf) {
            true -> "开着"
            false -> "关着"
            null -> "没问到"
        }}（状态码 ${nfState ?: "?"}）；安卓自带：$android；连着车机蓝牙的手机 ${E01BtPhones.last.count { it.connected }} 台；结论 ${when (on()) {
            true -> "开着"
            false -> "关着"
            null -> "不知道"
        }}"
    }

    private fun stateName(state: Int): String = when (state) {
        BluetoothAdapter.STATE_OFF -> "关着"
        BluetoothAdapter.STATE_TURNING_ON -> "正在打开"
        BluetoothAdapter.STATE_ON -> "开着"
        BluetoothAdapter.STATE_TURNING_OFF -> "正在关闭"
        else -> "状态 $state"
    }

    /**
     * 试着打开车机蓝牙。返回 true 表示有一条路收下了请求（不保证真开上了，要等几秒再看 [on]）。
     * 会发 binder 和 root 命令，别在主线程调。
     */
    fun requestOn(): Boolean {
        val viaVendor = try {
            E01BtPhones.requestBtEnable(true)
        } catch (_: RuntimeException) {
            null
        } catch (_: LinkageError) {
            null
        }
        Log.i(TAG, "原车蓝牙应用 setBtEnable(true) → ${when (viaVendor) {
            true -> "答应了"
            false -> "拒绝"
            null -> "没问到（服务没连上或没权限）"
        }}")
        if (viaVendor == true) return true
        val viaRoot = try {
            val (rc, out) = E01RootShell.execute("svc bluetooth enable")
            Log.i(TAG, "root：svc bluetooth enable → rc=$rc${if (out.isBlank()) "" else "，回显「${out.take(60)}」"}")
            rc == 0 && !out.contains("Available commands", ignoreCase = true)
        } catch (e: RuntimeException) {
            Log.w(TAG, "root 的 svc bluetooth enable 调不了：${e.javaClass.simpleName}：${e.message}")
            false
        }
        if (viaRoot) return true
        val viaApi = try {
            adapter()?.enable() == true
        } catch (e: RuntimeException) {
            Log.w(TAG, "系统接口打开蓝牙不行：${e.javaClass.simpleName}：${e.message}")
            false
        } catch (_: LinkageError) {
            false
        }
        return viaApi
    }

    /** 车机蓝牙关着就试着打开，最多等 [waitMillis] 看它开没开。不知道（null）时不折腾，直接返回 null。后台线程调。 */
    fun ensureOn(waitMillis: Long = 8_000L): Boolean? {
        cachedAt = 0L
        val before = on()
        if (before != false) return before
        Log.i(TAG, "车机蓝牙关着（${stateText()}），试着打开")
        if (!requestOn()) return on()
        val deadline = SystemClock.elapsedRealtime() + waitMillis
        while (SystemClock.elapsedRealtime() < deadline) {
            cachedAt = 0L
            if (on() == true) {
                Log.i(TAG, "车机蓝牙开起来了")
                return true
            }
            try {
                Thread.sleep(500)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                cachedAt = 0L
                return on()
            }
        }
        cachedAt = 0L
        Log.w(TAG, "请求打开车机蓝牙后 ${waitMillis / 1000} 秒还没开（${stateText()}）")
        return on()
    }
}
