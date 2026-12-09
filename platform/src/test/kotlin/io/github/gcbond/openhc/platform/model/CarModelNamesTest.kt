package io.github.gcbond.openhc.platform.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CarModelNamesTest {

    @Test
    fun knownModelCodesGiveTheirCarName() {
        // 实车（SX12QJ）和车友的车机（FS11GQJ）：后缀不同，按前 4 位认。
        assertEquals("ICON", CarModelNames.nameFor("SX12QJ"))
        assertEquals("ICON", CarModelNames.nameFor(" sx12qj "))
        assertEquals("ICON", CarModelNames.nameFor("SX12"))
        assertEquals("星瑞", CarModelNames.nameFor("FS11GQJ"))
        assertEquals("嘉际", CarModelNames.nameFor("VF11"))
        assertEquals("嘉际", CarModelNames.nameFor("vf11xxxx"))
        assertEquals("豪越", CarModelNames.nameFor("VF12"))
        assertEquals("星越", CarModelNames.nameFor("FY11"))
        assertEquals("缤越", CarModelNames.nameFor("SX11"))
        assertEquals("博瑞", CarModelNames.nameFor("KC2A"))
        assertEquals("领克06", CarModelNames.nameFor("BX11"))
        assertEquals("几何C", CarModelNames.nameFor("GE13"))
        // 车友的车机（2026-12-08）：几何A Pro 自报 GE1ABQJ。
        assertEquals("几何A Pro", CarModelNames.nameFor("GE1ABQJ"))
        assertEquals("几何A Pro", CarModelNames.nameForDevice("GE1ABQJ", "E01"))
    }

    /** 实车（2026-12-05）：车型代码在 Build.DEVICE（SX12QJ），Build.MODEL 是平台名 E01。 */
    @Test
    fun theCodeIsLookedUpInDeviceFirstThenModel() {
        assertEquals("ICON", CarModelNames.nameForDevice("SX12QJ", "E01"))
        assertEquals("星瑞", CarModelNames.nameForDevice("FS11GQJ", "E01"))
        assertEquals("嘉际", CarModelNames.nameForDevice(null, "VF11"))
        assertEquals("星越", CarModelNames.nameForDevice("unknown", "FY11"))
        assertNull(CarModelNames.nameForDevice("E01", "E01"))
        assertNull(CarModelNames.nameForDevice(null, null))
    }

    @Test
    fun onlyTheFirstFourCharactersCount() {
        assertEquals("ICON", CarModelNames.nameFor("SX12QJ-2020"))
        assertEquals("星瑞", CarModelNames.nameFor("FS11ABCDEF"))
    }

    @Test
    fun unknownCodesFallBack() {
        assertNull(CarModelNames.nameFor("VF13"))
        assertNull(CarModelNames.nameFor("E01"))
        assertNull(CarModelNames.nameFor("SX1"))
        assertNull(CarModelNames.nameFor(""))
        assertNull(CarModelNames.nameFor("  "))
        assertNull(CarModelNames.nameFor(null))
        assertEquals("OpenHC Car", CarModelNames.displayName("E01", "OpenHC Car"))
        assertEquals("OpenHC Car", CarModelNames.displayName(null, "OpenHC Car"))
        assertEquals("ICON", CarModelNames.displayName("SX12QJ", "OpenHC Car"))
    }
}
