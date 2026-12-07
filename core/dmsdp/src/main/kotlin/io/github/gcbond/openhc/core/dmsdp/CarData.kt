package io.github.gcbond.openhc.core.dmsdp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 车机与手机 HiCar App 之间的「车辆数据」消息：设备记录 module 1、type = DataType，数据是 JSON
 * （华为《数据交互》：`HiCarAdapter::sendCarData(dataType, data)` / `CarListener::onDataReceive(deviceId, dataType, data)`）。
 * 手机发来的 503 导航焦点、518 isUserDisconnect、519 isVoicePromptSupport 都走这里。
 */
object CarData {
    const val MODULE: Long = 1L

    /** 514：请求「AA」元数据授权。车机 → 手机，`{"RequestAAData": <位掩码>}`；手机回 `{"ResponseAAData":{"MEDIA":true,"CALL":false,"NAVIGATION":true}}`。 */
    const val TYPE_AA_DATA_REQUEST = 514

    /** 515：音频元数据。手机 → 车机，播放状态变了就发（前提是 514 拿到授权）。给仪表/HUD 显示用。 */
    const val TYPE_AUDIO_METADATA = 515

    /** 517：导航元数据（目的地、剩余距离、时间等），手机 → 车机，给仪表 / HUD 显示用。我们只回确认，内容进诊断原文。 */
    const val TYPE_NAVIGATION_METADATA = 517

    /** 502：品牌图标。手机每次连接都发 `{"brandIconData":"PNG"}` 来要，车机把 PNG 二进制原样回过去（不是 JSON）；不回就是默认的蓝色车标。 */
    const val TYPE_BRAND_ICON = 502

    /**
     * 品牌图标（一条设备记录）最多多少字节。再大手机收不了：2026-12-04 实车一张 5239 字节的图标回过去之后，
     * 整次连接手机都收不到车机发的设备数据（514、声音的 SETUP 全没回应）。应用层给的图超过它就不要回。
     */
    const val MAX_BRAND_ICON_BYTES: Int = DeviceRecords.MAX_SEND_DATA

    /**
     * 515 / 517 的确认（车机 → 手机，同一条 type 回）：华为要求车机逐条确认，`RespCode` 100000 表示成功；
     * 不回的话手机后续不再推送（OpenHC-4.4 在 ECARX 车机上跑通的做法，2026-12-03 对照后补上）。
     */
    val MEDIA_METADATA_ACK: ByteArray = "{\"MediaDataResp\":{\"RespCode\":100000}}".toByteArray(Charsets.UTF_8)
    val NAVIGATION_METADATA_ACK: ByteArray = "{\"NavigationDataResp\":{\"RespCode\":100000}}".toByteArray(Charsets.UTF_8)
    /** 518「用户主动断开」：手机发 `{"isUserDisconnect":0}`（车主在手机上点了「返回原车」这类）。 */
    const val TYPE_USER_DISCONNECT: Int = 518

    /**
     * 518 的应答 `{"isUserDisconnect":1}`（华为《数据交互》文档：手机发 isUserDisconnect:0，车机要回 isUserDisconnect:1）。
     * 2026-12-07 实车：没回，手机 1.2 秒后就把整个连接拆了。
     */
    val USER_DISCONNECT_ACK: ByteArray = "{\"isUserDisconnect\":1}".toByteArray(Charsets.UTF_8)

    /** 请求位掩码：媒体 | 通话 | 导航（线上见过的值是 7，三样一起要；只要媒体时手机怎么回还没实测）。 */
    const val REQUEST_ALL = 7

    /** [caller]：华为文档里的 `RequestCaller`（当前车型编号，8 位十六进制）。手机按车型记授权；OpenHC-4.4 的请求带着它。 */
    fun requestAudioMetadata(mask: Int = REQUEST_ALL, caller: String? = null): ByteArray =
        (if (caller.isNullOrBlank()) "{\"RequestAAData\":$mask}" else "{\"RequestAAData\":$mask,\"RequestCaller\":\"$caller\"}").toByteArray(Charsets.UTF_8)

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * 解析 515 的 JSON（`{"MediaData":{"Name":…,"Artist":…,"TotalTime":…,"ElapsedTime":…,"AlbumName":…,"AlbumArtURL":…}}`，
     * 文档表 1 还列了 `MediaDataResp`，是车机回的）。认不出时返回 null，原文留给诊断。
     */
    fun parseAudioMetadata(data: ByteArray): AudioMetadataInfo? = try {
        val root = json.parseToJsonElement(String(data, Charsets.UTF_8)).jsonObject
        val body = (root["MediaData"] as? JsonObject) ?: root
        fun str(key: String) = (body[key] as? JsonPrimitive)?.contentOrNull
        fun num(key: String) = (body[key] as? JsonPrimitive)?.let { if (it.isString) it.content.toDoubleOrNull() else it.doubleOrNull }
        AudioMetadataInfo(
            name = str("Name"),
            artist = str("Artist"),
            album = str("AlbumName"),
            totalSeconds = num("TotalTime")?.toLong(),
            elapsedSeconds = num("ElapsedTime")?.toLong(),
            albumArtUrl = str("AlbumArtURL"),
            status = body["Status"]?.jsonPrimitive?.contentOrNull ?: body["PlayStatus"]?.jsonPrimitive?.contentOrNull,
        )
    } catch (_: Exception) {
        null
    }
}

/** 一条音频元数据（515）。字段都按文档叫法；手机没给的为 null。 */
data class AudioMetadataInfo(
    val name: String?,
    val artist: String?,
    val album: String?,
    val totalSeconds: Long?,
    val elapsedSeconds: Long?,
    val albumArtUrl: String?,
    /** 文档说「音频的基础信息和状态」，状态字段叫什么没写；先把可能的名字抓出来。 */
    val status: String?,
) {
    val title: String get() = name?.takeIf { it.isNotBlank() } ?: ""
    val by: String get() = artist?.takeIf { it.isNotBlank() } ?: ""
}
