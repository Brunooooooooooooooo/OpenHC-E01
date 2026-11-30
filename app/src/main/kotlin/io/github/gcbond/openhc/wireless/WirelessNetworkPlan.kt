package io.github.gcbond.openhc.wireless

import io.github.gcbond.openhc.core.nearby.NearbySession
import io.github.gcbond.openhc.core.session.WirelessTimeouts

/**
 * 无线连接里 WiFi 那一段：车机开本地热点，手机像连普通 WiFi 一样连上来。纯逻辑，不引用安卓类，由 JVM 单元测试覆盖；
 * 接线见 WirelessController。
 *
 * - 系统要求：本地热点的系统接口安卓 8.0 起才有；E01 适配：安卓 5.0～7.x 走老式热点
 *   （反射 `setWifiApEnabled`，root 兜底，见 platform/wifi/LegacyHotspot.kt），所以最低支持到安卓 5.0。
 * - 开始前不要求车机 WiFi 开着：开热点时单射频车机自己连着的 WiFi 本来就会断。
 * - 手机认证通过以后才开热点：等扫码、等回连、没通过认证的连接都不动车机的 WiFi。
 * - 开热点的时限 15 秒：含两次开热点之间至少 3.5 秒的间隔、等热点网卡出现地址。
 */
object WirelessNetworkPlan {
    /** 本地热点的系统接口从安卓 8.0（API 26）起才有；更早的系统走老式热点（LegacyHotspot）。 */
    const val HOTSPOT_MIN_SDK = 26

    /** E01 适配：老式热点支持的最低系统版本（安卓 5.0）。 */
    const val LEGACY_HOTSPOT_MIN_SDK = 21

    /** 开热点的时限：间隔最多 3.5 秒 + 系统开热点（实测一两秒）+ 等网卡地址最多 3 秒，再留余量。 */
    const val HOTSPOT_NETWORK_START_MILLIS = 15_000L

    /**
     * E01 适配：车机主动回连（蓝牙组件代拨）时蓝牙控制通道的握手时限。
     * 2026-11-30 实车：握手后 10 秒里手机一直没回音。蓝牙组件要先把 SDP 查完、RFCOMM 连上，之后应用写的帧才到得了手机，
     * 它连上之前写出去的都被丢掉；10 秒里只来得及发 4 遍。放宽到 30 秒、每 2.5 秒重发一遍，把这段不确定的时间盖住。
     */
    const val E01BT_BLUETOOTH_HANDSHAKE_MILLIS = 30_000L

    /** 这个系统版本能不能开热点；不能就用不了无线连接。API 26+ 走系统接口，21+ 走老式热点。 */
    fun hotspotSupported(sdkInt: Int): Boolean = sdkInt >= LEGACY_HOTSPOT_MIN_SDK

    /**
     * 各步时限：开热点的时限放宽到 [HOTSPOT_NETWORK_START_MILLIS]，其余用会话的默认值。
     * [daemonDial]（E01：蓝牙由车机侧蓝牙组件代拨）时蓝牙握手的时限和重发按 [E01BT_BLUETOOTH_HANDSHAKE_MILLIS] 放宽。
     */
    fun timeouts(daemonDial: Boolean = false): WirelessTimeouts = WirelessTimeouts(
        networkStartMillis = HOTSPOT_NETWORK_START_MILLIS,
        bluetoothHandshakeMillis = if (daemonDial) E01BT_BLUETOOTH_HANDSHAKE_MILLIS else NearbySession.HANDSHAKE_TIMEOUT_MILLIS,
        // 时限内每 2.5 秒重发一遍（最后一遍落在时限前 2.5 秒内）。
        bluetoothOpeningMaxResends = if (daemonDial) (E01BT_BLUETOOTH_HANDSHAKE_MILLIS / NearbySession.OPENING_RESEND_MILLIS - 1).toInt() else NearbySession.OPENING_MAX_RESENDS,
    )
}
