package cn.silverdragon.draarl.poc.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DraarlProtocolTest {
    @Test
    fun heartbeatRoundTripMatches90ByteHeaderAnd41BytePayload() {
        val mac = "02:aa:bb:cc:dd:ee"
        val raw = DraarlProtocol.heartbeat(
            username = "d11user",
            devicePassword = "Pass1234",
            ssid = 12,
            mac = mac,
            dmrId = 0x123456,
            callsign = "BG5POC"
        )
        assertEquals(DraarlProtocol.HEADER_SIZE + 41, raw.size)
        val decoded = DraarlProtocol.decode(raw)
        assertNotNull(decoded)
        decoded!!
        assertEquals(DraarlProtocol.TYPE_HEARTBEAT, decoded.type)
        assertEquals("d11user", decoded.username)
        assertEquals("Pass1234", decoded.devicePassword)
        assertEquals(12, decoded.ssid)
        assertEquals(DraarlProtocol.DEFAULT_DEV_MODEL, decoded.devModel)
        assertEquals(5, decoded.devModel)
        assertEquals(0x123456, decoded.dmrId)
        assertEquals("BG5POC", decoded.callsign)
        val macText = decoded.data.copyOfRange(24, 41).toString(Charsets.US_ASCII)
        assertEquals("02:AA:BB:CC:DD:EE", macText)
    }

    @Test
    fun validNormalSsidExcludesGhostAndInterconnectRanges() {
        assertTrue(DraarlProtocol.isValidNormalSsid(1))
        assertTrue(DraarlProtocol.isValidNormalSsid(99))
        assertFalse(DraarlProtocol.isValidNormalSsid(0))
        assertFalse(DraarlProtocol.isValidNormalSsid(100))
        assertFalse(DraarlProtocol.isValidNormalSsid(101))
        assertFalse(DraarlProtocol.isValidNormalSsid(105))
        assertTrue(DraarlProtocol.isValidNormalSsid(106))
        assertTrue(DraarlProtocol.isValidNormalSsid(254))
        assertFalse(DraarlProtocol.isValidNormalSsid(255))
    }

    @Test
    fun mergeAndSplitOpusFramesPreserveBoundaries() {
        val f1 = byteArrayOf(0x01, 0x02, 0x03)
        val f2 = byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50)
        val merged = DraarlProtocol.mergeOpusFrames(listOf(f1, f2))
        val split = DraarlProtocol.splitOpusFrames(merged)
        assertEquals(2, split.size)
        assertArrayEquals(f1, split[0])
        assertArrayEquals(f2, split[1])
    }

    @Test
    fun decodeRejectsBadMagicOrLengthMismatch() {
        val raw = DraarlProtocol.text("hi", username = "u", ssid = 1)
        val badMagic = raw.copyOf().apply { this[0] = 'X'.code.toByte() }
        assertNull(DraarlProtocol.decode(badMagic))
        assertNull(DraarlProtocol.decode(raw, raw.size - 1))
    }

    @Test
    fun utf8UsernameTruncationDoesNotSplitMultiByteChar() {
        val longName = "测试用户名超长一二三四五六"
        val raw = DraarlProtocol.text("ok", username = longName, ssid = 1)
        val decoded = DraarlProtocol.decode(raw)!!
        assertTrue(decoded.username.toByteArray(Charsets.UTF_8).size <= 32)
        assertFalse(decoded.username.contains('\uFFFD'))
    }

    @Test
    fun netRadioTlvConfigRoundTripsFullAndPartialUpdates() {
        val full = NetRadioTlvConfig(
            dacVolume = 65,
            pttToggleMode = true,
            volDownAsPtt = false,
            speakerphone = true,
            rogerBeep = false,
            ttsEnabled = true,
            totSeconds = 90
        )
        val encoded = DraarlProtocol.encodeConfigSet(full)
        assertEquals(2 + 7 * 3, encoded.size)
        val decoded = DraarlProtocol.decodeConfigPacket(encoded)
        assertEquals(ConfigPacket.Set(full), decoded)

        val partial = NetRadioTlvConfig(dacVolume = 40, totSeconds = 120)
        val partialWire = DraarlProtocol.configPacket(
            data = DraarlProtocol.encodeConfigSet(partial),
            username = "u",
            ssid = 7
        )
        val pkt = DraarlProtocol.decode(partialWire)!!
        assertEquals(DraarlProtocol.TYPE_CONFIG, pkt.type)
        assertEquals(5, pkt.devModel)
        assertEquals(ConfigPacket.Set(partial), DraarlProtocol.decodeConfigPacket(pkt.data))

        assertEquals(ConfigPacket.Query, DraarlProtocol.decodeConfigPacket(byteArrayOf(0x01)))
        val tsBytes = byteArrayOf(0x03, 0x00, 0x00, 0x00, 0x01, 0x90.toByte(), 0x00, 0x00, 0x01, 0x02)
        val ts = DraarlProtocol.decodeConfigPacket(tsBytes)
        assertTrue(ts is ConfigPacket.TimeSync)
    }
}
