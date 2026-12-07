package io.github.gcbond.openhc.core.dmsdp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** 514 请求的字节和 515 音频元数据的解析（华为《数据交互》《音频元数据》的字段名）。 */
class CarDataTest {

    @Test
    fun requestIsTheDocumentedJson() {
        assertEquals("{\"RequestAAData\":7}", String(CarData.requestAudioMetadata(), Charsets.UTF_8))
        assertEquals("{\"RequestAAData\":1}", String(CarData.requestAudioMetadata(1), Charsets.UTF_8))
        assertEquals("{\"RequestAAData\":7,\"RequestCaller\":\"ABCDEF01\"}", String(CarData.requestAudioMetadata(caller = "ABCDEF01"), Charsets.UTF_8))
        assertEquals("{\"RequestAAData\":7}", String(CarData.requestAudioMetadata(caller = " "), Charsets.UTF_8))
        assertEquals(514, CarData.TYPE_AA_DATA_REQUEST)
        assertEquals(515, CarData.TYPE_AUDIO_METADATA)
        assertEquals(517, CarData.TYPE_NAVIGATION_METADATA)
    }

    @Test
    fun metadataAcksAreTheDocumentedReplies() {
        assertEquals("{\"MediaDataResp\":{\"RespCode\":100000}}", String(CarData.MEDIA_METADATA_ACK, Charsets.UTF_8))
        assertEquals("{\"NavigationDataResp\":{\"RespCode\":100000}}", String(CarData.NAVIGATION_METADATA_ACK, Charsets.UTF_8))
    }

    @Test
    fun parsesTheMediaDataObject() {
        val json = """{"MediaData":{"Name":"歌","Artist":"人","TotalTime":245,"ElapsedTime":31,"AlbumName":"专辑","AlbumArtURL":"http://x/y.jpg"}}"""
        val m = CarData.parseAudioMetadata(json.toByteArray(Charsets.UTF_8))!!
        assertEquals("歌", m.title)
        assertEquals("人", m.by)
        assertEquals("专辑", m.album)
        assertEquals(245L, m.totalSeconds)
        assertEquals(31L, m.elapsedSeconds)
        assertEquals("http://x/y.jpg", m.albumArtUrl)
        assertNull(m.status)
    }

    @Test
    fun toleratesFlatJsonStringsAndUnknownFields() {
        val json = """{"Name":"A","Artist":"B","TotalTime":"12","ElapsedTime":3,"PlayStatus":1,"Extra":{"x":1}}"""
        val m = CarData.parseAudioMetadata(json.toByteArray(Charsets.UTF_8))!!
        assertEquals("A", m.title)
        assertEquals(12L, m.totalSeconds)
        assertEquals("1", m.status)
    }

    @Test
    fun garbageGivesNullNotAnException() {
        assertNull(CarData.parseAudioMetadata("not json".toByteArray()))
        assertNull(CarData.parseAudioMetadata("[1,2]".toByteArray()))
        assertNull(CarData.parseAudioMetadata(ByteArray(0)))
    }

    /** 518：手机说车主离开了手机投屏，车机要按文档回 isUserDisconnect:1（2026-12-07 实车：没回，手机 1.2 秒后拆连接）。 */
    @Test
    fun userDisconnectAckIsWhatTheDocumentSays() {
        assertEquals(518, CarData.TYPE_USER_DISCONNECT)
        assertEquals("{\"isUserDisconnect\":1}", String(CarData.USER_DISCONNECT_ACK, Charsets.UTF_8))
    }

}
