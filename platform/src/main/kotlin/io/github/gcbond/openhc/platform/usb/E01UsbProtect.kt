package io.github.gcbond.openhc.platform.usb

import android.os.Parcel
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.wifi.E01RootShell

/**
 * E01：把被车机「USB 过电保护」屏蔽掉的 USB 口放开（不用重启车机）。
 *
 * 2026-11-29 实车：带外接供电的集线器一插就弹「USB过电保护」，连弹三次后这个口只供电、不认设备（U 盘也没反应），
 * 只能重启车机。从固件 `popview.apk` 反编译（UsbOverCurrent）看明白了：
 * - 内部集线器 1-1（0424:4715）的每个口各自向内核报过流，popview 监听 `hub1-1:1.0:over-current`：
 *   1 号口 = TBox，2 号口 = usb2，4 号口 = usb1；
 * - 每次过流都发一条「关」给厂商的 ExtraUtilsService（usb1：EVENT_USB_PORTECT / ACTION_RESET_OTG，
 *   usb2：EVENT_USB_PORTECT / ACTION_RESET_HOST，数据 `[0]`），前三次同时弹窗，点「确定」再发一条 `[1]`（开）；
 * - 第 4 次过流只发「关」、不弹窗，计数器到 4 以后再也不动，只在 popview 进程重启（车机重启）时清零——
 *   所以被屏蔽后没有任何界面能恢复。
 *
 * 这里直接走同一条 binder 事务（`IExtraUtilsService.TRANSACTION_sendMessage`，事务码 5），发和「确定」一样的 `[1]`。
 * ExtraUtils 的 Stub 只核对描述符、不查调用方权限，和 [E01RootShell] 用的是同一个服务、同一个身份。
 * 别的车机、AVD、单元测试里拿不到这个服务时返回失败。
 */
object E01UsbProtect {
    private const val TAG = "OpenHC-E01UsbProtect"
    private const val DESCRIPTOR = "com.neusoft.alfus.os.IExtraUtilsService"
    private const val TRANSACTION_SEND_MESSAGE = 5

    /** `ExtraUtils.EVENT_USB_PORTECT`（厂商拼写如此）。 */
    private const val EVENT_USB_PROTECT = 1

    /** `ExtraUtils.ACTION_RESET_OTG`：popview 叫它 usb1，集线器 1-1 的 4 号口。 */
    const val ACTION_RESET_OTG = 0

    /** `ExtraUtils.ACTION_RESET_HOST`：popview 叫它 usb2，集线器 1-1 的 2 号口。 */
    const val ACTION_RESET_HOST = 1

    class Port(val action: Int, val name: String, val hubPort: String)

    /** 车主能插到的两个口（TBox 那个口不对外）。 */
    val PORTS = listOf(
        Port(ACTION_RESET_OTG, "usb1", "集线器 1-1 的 4 号口"),
        Port(ACTION_RESET_HOST, "usb2", "集线器 1-1 的 2 号口"),
    )

    /** 集线器口号 → 供电开关（4 = usb1，2 = usb2）；对不上返回 null。 */
    fun forHubPort(port: Int): Port? = PORTS.firstOrNull { it.hubPort.endsWith("$port 号口") }

    /** 一次调用的结果：[ok] 为 null 表示服务没应答（拿不到服务、事务失败），否则是服务答应不答应；[detail] 给人看。 */
    data class Result(val port: Port, val ok: Boolean?, val detail: String) {
        val success: Boolean get() = ok == true
    }

    /**
     * 这个口供电开关的内核节点。`/system/bin/extra_utils`（ExtraUtilsService 的后端，`USBProtectDevice::writeMessage`）
     * 收到 EVENT_USB_PROTECT 后就是往这两个节点写值——断数据 = 断这个口的 5V 供电开关。有 root 通道时直接读写也行。
     */
    fun powerNode(action: Int): String =
        if (action == ACTION_RESET_OTG) "/sys/class/otg_peripheral/power" else "/sys/class/host_peripheral/power"

    /** 读供电开关现在的值（root）；读不到返回 null。 */
    fun readPower(port: Port): String? = E01RootShell.execute("cat ${powerNode(port.action)}").second.trim().ifEmpty { null }

    /**
     * 直接写供电开关（root），返回命令返回码和输出。值先按读到的格式对上：读到 `on`/`off` 就写 `on`，否则写 `1`。
     * 服务不肯放开时才用这一招；写进去的车机内核认不认，看写完再读一次。
     */
    fun writePower(port: Port, enable: Boolean): Pair<Int?, String> {
        val current = readPower(port)
        val onOff = current.equals("off", ignoreCase = true) || current.equals("on", ignoreCase = true)
        val value = when {
            onOff && enable -> "on"
            onOff -> "off"
            enable -> "1"
            else -> "0"
        }
        return E01RootShell.execute("echo $value > ${powerNode(port.action)}")
    }

    /** 把 usb1、usb2 两个口都放开，返回每个口的结果（按 [PORTS] 顺序）。 */
    fun enableAll(): List<Result> = PORTS.map { setEnabled(it, true) }

    /**
     * 先走服务；服务没答应再有 root 直接写内核节点；每种都读回开关的实际值，写进 [Result.detail]。
     * 结果里 [Result.ok] 为 false 或 null 的口就是没放开。
     */
    fun enableAllBestEffort(): List<Result> = PORTS.map { port ->
        val before = readPower(port)
        val viaService = setEnabled(port, true)
        if (viaService.success) {
            Result(port, true, "${viaService.detail}；供电开关 ${before ?: "?"} → ${readPower(port) ?: "读不到"}")
        } else {
            val (rc, out) = writePower(port, true)
            val after = readPower(port)
            val powered = rc == 0 && powered(after)
            Log.i(TAG, "${port.name} 服务没答应，root 直接写 ${powerNode(port.action)}：rc=$rc $out → ${after ?: "读不到"}")
            Result(
                port,
                powered,
                "服务没答应（${viaService.detail}）；root 直接写 ${powerNode(port.action)} rc=$rc ${out.trim()}；供电开关 ${before ?: "?"} → ${after ?: "读不到"}",
            )
        }
    }

    /** 写完以后开关算不算打开：读到了值，而且不是 0/off。 */
    private fun powered(after: String?): Boolean {
        val v = after?.lowercase() ?: return false
        return v != "0" && v != "off"
    }

    /** 断电再上电：供电断掉多久。够手机 / 集线器掉电复位，又不至于让车主等太久。 */
    const val CUT_MILLIS = 1_500L

    /** 两个口都做一次「断电再上电」，结果按 [PORTS] 顺序。 */
    fun cycleAllBestEffort(cutMillis: Long = CUT_MILLIS): List<Result> = PORTS.map { powerCycle(it, cutMillis) }

    /**
     * 真正的断电再上电：先发「关」（服务不答应就 root 写节点），等 [cutMillis]，再发「开」，最后读回开关的值。
     *
     * 2026-12-01 实车：过流后只发「开」、供电开关回到 on，插着的手机并不重新认出；11-30 那次是开关断→上电之后 1 秒手机就认出来了。
     * 所以「恢复 USB 口」一律走这里：插着的设备掉一次电，内核才会当它重新插入去认。
     */
    fun powerCycle(port: Port, cutMillis: Long = CUT_MILLIS): Result {
        val before = readPower(port)
        val cut = setEnabled(port, false)
        val cutHow = if (cut.success) "服务答应" else "服务没答应（${cut.detail}）；root 写 ${powerNode(port.action)} ${writePower(port, false).second.trim()}".trim()
        Log.i(TAG, "${port.name}（${port.hubPort}）断电再上电：断（$cutHow）→ 等 $cutMillis 毫秒")
        if (cutMillis > 0) try {
            Thread.sleep(cutMillis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val on = setEnabled(port, true)
        val after = readPower(port)
        val onHow = if (on.success) "服务答应" else "服务没答应（${on.detail}）；root 写 ${powerNode(port.action)} ${writePower(port, true).second.trim()}".trim()
        val ok = powered(after)
        Log.i(TAG, "${port.name}（${port.hubPort}）上电：$onHow；供电开关 ${before ?: "?"} → ${after ?: "读不到"}")
        return Result(port, ok, "断（$cutHow）→ 等 $cutMillis 毫秒 → 开（$onHow）；供电开关 ${before ?: "?"} → ${after ?: "读不到"}")
    }

    fun setEnabled(port: Port, enable: Boolean): Result {
        val binder = E01RootShell.service()
        if (binder == null) {
            return Result(port, null, "拿不到车机的 ExtraUtilsService（不是 E01？）")
        }
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            request.writeInterfaceToken(DESCRIPTOR)
            request.writeInt(EVENT_USB_PROTECT)
            request.writeInt(port.action)
            request.writeByteArray(byteArrayOf(if (enable) 1 else 0))
            val transacted = binder.transact(TRANSACTION_SEND_MESSAGE, request, reply, 0)
            if (!transacted) {
                Result(port, null, "服务不认这个事务（事务码 5）")
            } else {
                reply.readException()
                val ok = reply.readInt() != 0
                Log.i(TAG, "${port.name}（${port.hubPort}）过电保护：${if (enable) "放开" else "关掉"} → 服务${if (ok) "答应" else "拒绝"}")
                Result(port, ok, if (ok) "服务答应了" else "服务拒绝（数据不对或车机不支持）")
            }
        } catch (e: Throwable) {
            Log.w(TAG, "${port.name} 过电保护放开失败：${e.javaClass.simpleName}：${e.message}")
            Result(port, null, "失败：${e.javaClass.simpleName}：${e.message}")
        } finally {
            reply.recycle()
            request.recycle()
        }
    }
}
