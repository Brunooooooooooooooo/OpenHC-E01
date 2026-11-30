package io.github.gcbond.openhc.platform.instrument

import android.os.IBinder
import android.os.Parcel
import io.github.gcbond.openhc.platform.wifi.E01RootShell

/**
 * 车机「导航在前 / 在后」等几条 MCU 指令（移植自 DiPlay-Geely-E01 的 ClusterFlyMcu，GPL-3.0，提交 473fdc8）。
 *
 * Extraservice 经 RpcManager.sendMessage 发 opcode 1887 等指令。那个方法固定用控制字节 0，标记 67 在 25 字节正文的
 * 第一字节。那个类不在本应用的 classpath 上，所以照代理写的 Parcel 直接跟 RpcService binder 说话。
 * 在嘉际 VF11 固件里核对过；本车（SX12QJ）固件是否一样，要靠诊断页的「仪表」一节实车验证。
 */
object ClusterFlyMcu {
    const val SERVICE = "RpcService"
    const val DESCRIPTOR = "com.neusoft.alfus.os.IRpcService"
    const val TRANSACTION_SEND = 5
    const val CONTROL: Byte = 0
    const val OPCODE = 1887
    const val OPCODE_1885 = 1885
    const val OPCODE_1900 = 1900
    const val OPCODE_1899 = 1899
    const val PAYLOAD_LENGTH = 25
    private const val MARKER: Byte = 67
    private const val MARKER_1885: Byte = 74
    private const val MARKER_1900: Byte = 1

    /** 「导航在前」那条：标记 67，1 在前 / 0 在后。 */
    fun payload(front: Boolean): ByteArray {
        val bytes = ByteArray(PAYLOAD_LENGTH)
        bytes[0] = MARKER
        bytes[1] = if (front) 1 else 0
        return bytes
    }

    /** 标记 74；1 掀开仪表的地图层，2 盖回去。正式流程里不自己写这一条，只经 Extraservice 的三指接收器。 */
    fun payload1885(open: Boolean): ByteArray {
        val bytes = ByteArray(PAYLOAD_LENGTH)
        bytes[0] = MARKER_1885
        bytes[1] = if (open) 1 else 2
        return bytes
    }

    /** 标记 1；1 开导航模式，0 关。 */
    fun payload1900(on: Boolean): ByteArray {
        val bytes = ByteArray(PAYLOAD_LENGTH)
        bytes[0] = MARKER_1900
        bytes[1] = if (on) 1 else 0
        return bytes
    }

    /** 第一字节 6（IPKServer 的 NavigationStatus）；1 在导航，0 不在。 */
    fun payload1899(active: Boolean): ByteArray = byteArrayOf(6, if (active) 1 else 0)

    /** IPKServer 在 NavigationStatus 之后跟着发的几帧 TBT，仪表 MCU 借它们看到「正在导航」，状态跟高德一样。 */
    fun guideFrames1899(active: Boolean): List<ByteArray> = if (active) {
        listOf(
            byteArrayOf(7, 3),
            byteArrayOf(8, 0),
            byteArrayOf(9, 0, 0),
            byteArrayOf(10, 1),
            byteArrayOf(11, 0, 0),
            byteArrayOf(12, 0, 1),
            byteArrayOf(15, 0),
        )
    } else {
        listOf(
            byteArrayOf(7, 0),
            byteArrayOf(15, 0),
        )
    }

    fun send(front: Boolean, binder: IBinder? = lookup()): Boolean =
        send(OPCODE, payload(front), binder)

    fun send1885(open: Boolean, binder: IBinder? = lookup()): Boolean =
        send(OPCODE_1885, payload1885(open), binder)

    fun send1900(on: Boolean, binder: IBinder? = lookup()): Boolean =
        send(OPCODE_1900, payload1900(on), binder)

    fun send1899(active: Boolean, binder: IBinder? = lookup()): Boolean =
        send(OPCODE_1899, payload1899(active), binder)

    fun send1899Guide(active: Boolean, binder: IBinder? = lookup()): Boolean {
        val resolved = binder ?: return false
        return guideFrames1899(active).all { frame -> send(OPCODE_1899, frame, resolved) }
    }

    /** Sends NavigationStatus and TBT guidance frames while reusing one RpcService binder lookup. */
    fun send1899Batch(active: Boolean, binder: IBinder? = lookup()): Boolean {
        val resolved = binder ?: return false
        return send1899(active, resolved) && send1899Guide(active, resolved)
    }

    private fun send(opcode: Int, payload: ByteArray, binder: IBinder?): Boolean {
        if (binder == null) return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeByte(CONTROL)
            data.writeInt(opcode)
            data.writeByteArray(payload)
            if (!binder.transact(TRANSACTION_SEND, data, reply, 0)) return false
            reply.readException()
            reply.readInt() != 0
        } catch (_: Throwable) {
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /** 和 USB 口保护、热点用的是同一个查法（[E01RootShell.service]），这里对准 RpcService。 */
    fun lookup(): IBinder? = E01RootShell.service(SERVICE)
}
