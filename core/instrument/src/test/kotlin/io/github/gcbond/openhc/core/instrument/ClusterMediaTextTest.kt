package io.github.gcbond.openhc.core.instrument

import kotlin.test.Test
import kotlin.test.assertEquals

/** 仪表那一路一帧 31 字：文字要收成单行并截断。 */
class ClusterMediaTextTest {

    @Test
    fun blankBecomesASingleSpace() {
        assertEquals(" ", ClusterMediaText.format(null))
        assertEquals(" ", ClusterMediaText.format("   "))
        assertEquals(" ", ClusterMediaText.format("\n\r　"))
    }

    @Test
    fun newlinesAndWideSpacesCollapse() {
        assertEquals("A B C", ClusterMediaText.clean("A\nB　 C"))
        assertEquals("a~b/c", ClusterMediaText.clean("a～b／c"))
        assertEquals("x · y", ClusterMediaText.clean("x・y"))
    }

    @Test
    fun cutsAtThirtyOne() {
        val long = "一二三四五六七八九十一二三四五六七八九十一二三四五六七八九十一二三四五"
        assertEquals(31, ClusterMediaText.format(long).length)
        assertEquals(long.substring(0, 31), ClusterMediaText.format(long))
        assertEquals("short", ClusterMediaText.format(" short "))
        assertEquals("http://carplay", ClusterMediaText.PLAYING_MEDIA_PATH)
    }
}
