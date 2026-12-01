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
}
