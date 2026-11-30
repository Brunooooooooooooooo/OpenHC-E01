package io.github.gcbond.openhc.platform.wifi

import android.os.IBinder
import android.os.Parcel

/**
 * E01（ALFUS OS）的 root 命令通道：车机厂商的 `ExtraUtilsService` binder 服务。
 *
 * 实现照搬 DiPlay-Geely-E01（GPL-3.0）在星瑞 E01 上验证过的 RootShellBridge：
 * 服务名、描述符、事务码、事件码都一致，命令行长度上限 220 字节、超时 1.5 秒。
 * 在普通手机、AVD 或单元测试里拿不到这个服务时，返回失败，调用方走别的路。
 */
object E01RootShell {
    private const val SERVICE_NAME = "ExtraUtilsService"
    private const val DESCRIPTOR = "com.neusoft.alfus.os.IExtraUtilsService"
    private const val TRANSACTION_GET_MESSAGE = 6
    private const val EVENT_SHELL = 8
    private const val ACTION_EXEC = 0
    private const val RC_MARKER = "__RC:"
    private const val MAX_COMMAND_BYTES = 220
    const val TIMEOUT_MILLIS = 1_500L

    fun isAvailable(): Boolean = service() != null

    /**
     * 执行一条 root 命令；[command] 不能带换行，长度含包装不能超过 220 字节。
     *
     * 以 `&` 结尾的后台命令不能用 `{ …; } 2>&1; …` 包（花括号组碰到后台任务会直接结束，回显不出返回码，
     * 2026-11-29 实车：「root 通道发不出命令」就是这个原因）；照 GeekPlay 的写法只在后面接返回码。
     */
    fun execute(command: String, timeoutMillis: Long = TIMEOUT_MILLIS): Pair<Int?, String> {
        if (command.contains('\n') || command.contains('\r')) return null to ""
        val wrapped = wrap(command)
        if (wrapped.toByteArray(Charsets.UTF_8).size > MAX_COMMAND_BYTES) return null to ""
        val binder = service() ?: return null to ""
        val output = try {
            transact(binder, wrapped)
        } catch (_: Throwable) {
            return null to ""
        }
        val marker = output.lastIndexOf(RC_MARKER)
        if (marker < 0) return null to output.trim()
        val rc = output.substring(marker + RC_MARKER.length).trim().toIntOrNull()
        val body = output.substring(0, marker).trim()
        return rc to body
    }

    /** 给命令接上返回码回显；以 `&` 结尾的后台命令只接返回码，不改写命令本身。 */
    fun wrap(command: String): String =
        if (command.trimEnd().endsWith('&')) "$command rc=\$?; echo $RC_MARKER\$rc"
        else "{ $command; } 2>&1; rc=\$?; echo $RC_MARKER\$rc"

    /** 解析 `IWifiManager.Stub.TRANSACTION_setWifiApEnabled` 的 Binder 事务码；拿不到返回 null。 */
    fun wifiApTransactionCode(): Int? = try {
        val stub = Class.forName("android.net.wifi.IWifiManager\$Stub")
        val field = stub.getDeclaredField("TRANSACTION_setWifiApEnabled")
        field.isAccessible = true
        field.getInt(null)
    } catch (_: Throwable) {
        null
    }

    /** 直接在 Binder 层开/关热点：i32 0 表示 null WifiConfiguration（用系统保存的热点配置）。 */
    fun hotspotServiceCall(code: Int, enable: Boolean): Pair<Int?, String> =
        execute("/system/bin/service call wifi $code i32 0 i32 ${if (enable) 1 else 0}")

    /** 厂商 `ExtraUtilsService` 的 binder；拿不到返回 null（别的车机、AVD、单元测试）。USB 口保护（E01UsbProtect）也走它。 */
    fun service(): IBinder? = service(SERVICE_NAME)

    /** 按 ServiceManager 里的名字拿系统服务的 binder；拿不到返回 null。飞屏要用的 `RpcService` 也从这里拿。 */
    fun service(name: String): IBinder? = try {
        val serviceManager = Class.forName("android.os.ServiceManager")
        val getService = serviceManager.getMethod("getService", String::class.java)
        getService.invoke(null, name) as? IBinder
    } catch (_: Throwable) {
        null
    }

    private fun transact(binder: IBinder, command: String): String {
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            request.writeInterfaceToken(DESCRIPTOR)
            request.writeInt(EVENT_SHELL)
            request.writeInt(ACTION_EXEC)
            request.writeByteArray(command.toByteArray(Charsets.UTF_8))
            if (!binder.transact(TRANSACTION_GET_MESSAGE, request, reply, 0)) {
                ""
            } else {
                reply.readException()
                val bytes = reply.createByteArray() ?: ByteArray(0)
                String(bytes, Charsets.UTF_8)
            }
        } finally {
            reply.recycle()
            request.recycle()
        }
    }
}
