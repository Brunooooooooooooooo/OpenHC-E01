package io.github.gcbond.openhc.core.dmsdp

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 品牌图标（HiCar dataType 502）：手机每次连接都发 `{"brandIconData":"PNG"}` 来要，车机把 PNG 二进制原样回过去。
 * 2026-12-04 之前没回，手机一直显示默认的蓝色车标。
 */
class BrandIconTest {

    private val phone = Phone()
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x01, 0x02)

    @Test
    fun brandIconReplyIsRawPng() {
        val (session, _) = encryptedSession(Synthetic.config())
        val request = phone.encryptedRecord(1, 502, "{\"brandIconData\":\"PNG\"}".toByteArray())

        // 配了图标：回一条 module 1 / type 502 的原始 PNG（不是 JSON）。
        val withIcon = DmsdpConfig(
            host = Synthetic.host(),
            deviceId = Synthetic.SELF_ID,
            bluetoothMac = Synthetic.MAC,
            localIp = Synthetic.LOCAL_IP,
            phoneIp = Synthetic.PHONE_IP,
            brandIcon = png,
        )
        val (iconSession, _) = encryptedSession(withIcon)
        val out = iconSession.feed(DmsdpChannel.CONTROL, request)
        val reply = out.sends(DmsdpChannel.CONTROL).single()
        val record = DeviceRecords.parseAll(phone.openControlFrame(reply)).single()
        assertEquals(1L, record.module)
        assertEquals(502, record.type)
        assertContentEquals(png, record.data, "回的是原始 PNG，不是 JSON")
        assertEquals(png.size, assertIs<DmsdpEvent.BrandIconReplied>(out.events().last()).size)

        // 没有图标时按未处理数据交出，不回包（原来的行为）。
        val bareOut = session.feed(DmsdpChannel.CONTROL, request)
        assertTrue(bareOut.sends(DmsdpChannel.CONTROL).isEmpty())
        assertEquals(502, assertIs<DmsdpEvent.UnhandledDeviceData>(bareOut.events().last()).type)
    }

    @Test
    fun brandIconMustBeAPngWithinOneRecord() {
        assertFailsWith<IllegalArgumentException> {
            DmsdpConfig(
                host = Synthetic.host(), deviceId = Synthetic.SELF_ID, bluetoothMac = Synthetic.MAC,
                localIp = Synthetic.LOCAL_IP, phoneIp = Synthetic.PHONE_IP,
                brandIcon = byteArrayOf(0x00, 0x01),
            )
        }
        val header = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        assertFailsWith<IllegalArgumentException> {
            DmsdpConfig(
                host = Synthetic.host(), deviceId = Synthetic.SELF_ID, bluetoothMac = Synthetic.MAC,
                localIp = Synthetic.LOCAL_IP, phoneIp = Synthetic.PHONE_IP,
                brandIcon = header + ByteArray(DeviceRecords.MAX_SEND_DATA),
            )
        }
        DmsdpConfig(
            host = Synthetic.host(), deviceId = Synthetic.SELF_ID, bluetoothMac = Synthetic.MAC,
            localIp = Synthetic.LOCAL_IP, phoneIp = Synthetic.PHONE_IP,
            brandIcon = header + ByteArray(DeviceRecords.MAX_SEND_DATA - header.size),
        )
    }
}
