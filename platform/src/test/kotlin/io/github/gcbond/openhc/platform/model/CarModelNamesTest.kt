package io.github.gcbond.openhc.platform.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CarModelNamesTest {

    @Test
    fun knownModelCodesGiveTheirCarName() {
        assertEquals("ICON", CarModelNames.nameFor("SX12QJ"))
        assertEquals("ICON", CarModelNames.nameFor(" sx12qj "))
        assertEquals("星瑞", CarModelNames.nameFor("FS11GQJ"))
    }

    @Test
    fun unknownCodesFallBack() {
        assertNull(CarModelNames.nameFor("VF11"))
        assertNull(CarModelNames.nameFor(""))
        assertNull(CarModelNames.nameFor("  "))
        assertNull(CarModelNames.nameFor(null))
        assertEquals("OpenHC Car", CarModelNames.displayName("E01", "OpenHC Car"))
        assertEquals("OpenHC Car", CarModelNames.displayName(null, "OpenHC Car"))
        assertEquals("ICON", CarModelNames.displayName("SX12QJ", "OpenHC Car"))
    }
}
