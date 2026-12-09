package io.github.gcbond.openhc.platform.usb

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 设备树每一行算不算「车主口上认出了设备」（2026-12-01 傍晚实车：内部集线器开机就在，之前把它算进去了）。 */
class E01UsbWatchPluggedTest {

    @Test
    fun internalDevicesNeverCount() {
        // 开机就在树上的四个：内部集线器 1-1.5、切换开关后面的内部设备、TBox、RNDIS、根集线器。
        assertFalse(E01UsbWatch.isPlugged("1-1.5 0424:4940 USB2 Controller Hub"))
        assertFalse(E01UsbWatch.isPlugged("1-1.2 346d:5678 USB Device"))
        assertFalse(E01UsbWatch.isPlugged("1-1.1 05c6:9627 MDM9607-MTP _SN:3D0A5EEB"))
        assertFalse(E01UsbWatch.isPlugged("1-1.3 1234:0005 RNDIS Communications Device"))
        assertFalse(E01UsbWatch.isPlugged("1-1 0424:4715 USB4715"))
        assertFalse(E01UsbWatch.isPlugged("usb1 1d6b:0002 MUSB HDRC host driver"))
    }

    @Test
    fun phoneOnTheDataPortCounts() {
        assertTrue(E01UsbWatch.isPlugged("1-1.2 12d1:107e HDC Device"))
        assertTrue(E01UsbWatch.isPlugged("1-1.2 12d1:107e"))
    }

    @Test
    fun devicesBehindHubsCount() {
        assertTrue(E01UsbWatch.isPlugged("1-1.5.1 12d1:107e HDC Device"), "外接集线器下面的")
        assertTrue(E01UsbWatch.isPlugged("1-1.4 12d1:107e HDC Device"), "usb1 直插")
        assertTrue(E01UsbWatch.isPlugged("1-1.5 1a2b:3c4d External Hub"), "1-1.5 上换成了别的集线器也算")
    }

    @Test
    fun huaweiAnywhereCounts_xingruiLayout() {
        // 星瑞 2021：集线器 04b8:0910，没有 1-1.2；手机插哪个口还不知道，任何一层的华为 / 荣耀设备都算
        assertTrue(E01UsbWatch.isPlugged("1-1.1 12d1:107e HDC Device"), "1-1.1 换成手机")
        assertTrue(E01UsbWatch.isPlugged("1-1.3.2 12d1:107e HDC Device"), "外接集线器下面")
        assertTrue(E01UsbWatch.isPlugged("1-1.2 339b:1234 Honor Device"), "荣耀 339b")
        assertFalse(E01UsbWatch.isPlugged("1-1.3 19d2:0303 ZTE Mobile Board"), "星锐上的 ZTE 模块不算")
        assertFalse(E01UsbWatch.isPlugged("1-1.4 1234:0005 RNDIS Communications Device"), "星锐上的内部 RNDIS 挂在 1-1.4，不算")
        assertFalse(E01UsbWatch.isPlugged("1-1.4 05c6:9015 RNDIS"), "RNDIS 网卡不算")
        assertTrue(E01UsbWatch.isPlugged("1-1.4 12d1:107e HDC Device"), "ICON 的 usb1 直插手机照算")
        assertFalse(E01UsbWatch.isPlugged("2-1.1 12d1:107e HDC Device"), "别的根集线器不算")
    }

    /** 充电模式的读、改、恢复命令都要过得去车机的调试通道（超过会被截断）。 */
    @Test
    fun chargeModeCommandsFit() {
        val node = io.github.gcbond.openhc.platform.usb.E01UsbChargeMode.DATA_PORT_NODE
        val other = io.github.gcbond.openhc.platform.usb.E01UsbChargeMode.OTHER_PORT_NODE
        val commands = listOf(
            "cat $node 2>&1; echo -; cat $other 2>&1",
            "echo cdp > $node; cat $node",
            "echo dcp > $node; cat $node",
        )
        for (command in commands) {
            val size = io.github.gcbond.openhc.platform.wifi.E01RootShell.wrap(command).toByteArray(Charsets.UTF_8).size
            assertTrue(size <= 220, "太长（$size 字节）：$command")
        }
    }
}
