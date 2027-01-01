package cn.silverdragon.draarl.poc.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset

/**
 * Standard DraARLv1 physical-device wire protocol implementation.
 *
 * Mirrors DraARL-Server (`internal/protocol/draarl.go`) and DraARL-Box32
 * (`main/server/protocol.cpp`) so low-spec PoC handsets register and stay
 * online as ordinary physical devices without JWT/Ghost multi-receive overhead.
 */
object DraarlProtocol {
    const val MAGIC = "DraA"
    const val HEADER_SIZE = 90
    const val MAX_PACKET_SIZE = 800
    const val MAX_PAYLOAD_SIZE = MAX_PACKET_SIZE - HEADER_SIZE
    const val RESERVED_OFFSET = 86

    /**
     * NetRadio (public network PoC handheld) device model registered in DraARL-Server.
     */
    const val DEFAULT_DEV_MODEL = 5

    const val TYPE_HEARTBEAT = 2
    const val TYPE_CONFIG = 3
    const val TYPE_TEXT = 4
    const val TYPE_OPUS_16K = 5

    const val CONFIG_TYPE_QUERY = 0x01
    const val CONFIG_TYPE_SET = 0x02
    const val CONFIG_TYPE_TIME_SYNC = 0x03

    const val TLV_DAC_VOLUME = 0x13
    const val TLV_PTT_TOGGLE_MODE = 0x1A
    const val TLV_VOL_DOWN_AS_PTT = 0x1B
    const val TLV_SPEAKERPHONE = 0x1C
    const val TLV_ROGER_BEEP = 0x1D
    const val TLV_TTS_ENABLED = 0x1E
    const val TLV_TOT_SECONDS = 0x1F

    const val HEARTBEAT_OK = 0
    const val HEARTBEAT_CONFLICT = 1
    const val HEARTBEAT_RESERVED_SSID = 2
    const val HEARTBEAT_AUTH_FAILED = 3

    private const val GPS_PAYLOAD_SIZE = 24
    private const val MAC_TEXT_SIZE = 17
    private const val UINT32_MAX = 0xffff_ffffL
    private const val MAX_DMR_ID = 0xff_ffff
    private const val MAX_SINGLE_OPUS_FRAME = 1_000

    fun isValidNormalSsid(ssid: Int): Boolean = ssid in 1..99 || ssid in 106..254

    fun encode(
        type: Int,
        username: String,
        devicePassword: String,
        ssid: Int,
        devModel: Int = DEFAULT_DEV_MODEL,
        dmrId: Int = 0,
        callsign: String = "",
        data: ByteArray = ByteArray(0),
        reserved: Long = 0L
    ): ByteArray {
        require(type in TYPE_HEARTBEAT..TYPE_OPUS_16K) { "Unsupported packet type: $type" }
        require(data.size <= MAX_PAYLOAD_SIZE) { "Payload exceeds $MAX_PAYLOAD_SIZE bytes: ${data.size}" }
        require(dmrId in 0..MAX_DMR_ID) { "DMR ID out of uint24 range: $dmrId" }
        require(reserved in 0..UINT32_MAX) { "Reserved value exceeds uint32" }

        val totalSize = HEADER_SIZE + data.size
        val packet = ByteArray(totalSize)
        MAGIC.toByteArray(Charsets.US_ASCII).copyInto(packet, 0)
        packet[4] = ((totalSize shr 8) and 0xff).toByte()
        packet[5] = (totalSize and 0xff).toByte()
        putFixedUtf8(packet, 6, 32, username)
        putFixedAscii(packet, 38, 10, devicePassword)
        packet[48] = type.toByte()
        packet[49] = (devModel and 0xff).toByte()
        packet[50] = (ssid and 0xff).toByte()
        packet[51] = ((dmrId shr 16) and 0xff).toByte()
        packet[52] = ((dmrId shr 8) and 0xff).toByte()
        packet[53] = (dmrId and 0xff).toByte()
        putFixedUtf8(packet, 54, 32, callsign)
        packet[RESERVED_OFFSET] = ((reserved shr 24) and 0xff).toByte()
        packet[RESERVED_OFFSET + 1] = ((reserved shr 16) and 0xff).toByte()
        packet[RESERVED_OFFSET + 2] = ((reserved shr 8) and 0xff).toByte()
        packet[RESERVED_OFFSET + 3] = (reserved and 0xff).toByte()
        if (data.isNotEmpty()) {
            data.copyInto(packet, HEADER_SIZE)
        }
        return packet
    }

    fun decode(bytes: ByteArray, size: Int = bytes.size): DraarlPacket? {
        if (size < HEADER_SIZE || size > bytes.size || size > MAX_PACKET_SIZE) return null
        if (bytes[0] != 'D'.code.toByte() ||
            bytes[1] != 'r'.code.toByte() ||
            bytes[2] != 'a'.code.toByte() ||
            bytes[3] != 'A'.code.toByte()
        ) {
            return null
        }
        val declaredLen = ((bytes[4].toInt() and 0xff) shl 8) or (bytes[5].toInt() and 0xff)
        if (declaredLen != size) return null
        val type = bytes[48].toInt() and 0xff
        if (type !in TYPE_HEARTBEAT..TYPE_OPUS_16K) return null
        val reserved = ((bytes[RESERVED_OFFSET].toLong() and 0xffL) shl 24) or
            ((bytes[RESERVED_OFFSET + 1].toLong() and 0xffL) shl 16) or
            ((bytes[RESERVED_OFFSET + 2].toLong() and 0xffL) shl 8) or
            (bytes[RESERVED_OFFSET + 3].toLong() and 0xffL)
        return DraarlPacket(
            username = readFixed(bytes, 6, 32, Charsets.UTF_8),
            devicePassword = readFixed(bytes, 38, 10, Charsets.US_ASCII),
            type = type,
            devModel = bytes[49].toInt() and 0xff,
            ssid = bytes[50].toInt() and 0xff,
            dmrId = ((bytes[51].toInt() and 0xff) shl 16) or
                ((bytes[52].toInt() and 0xff) shl 8) or
                (bytes[53].toInt() and 0xff),
            callsign = readFixed(bytes, 54, 32, Charsets.UTF_8),
            reserved = reserved,
            data = if (size > HEADER_SIZE) bytes.copyOfRange(HEADER_SIZE, size) else ByteArray(0)
        )
    }

    /**
     * Exact 41-byte physical heartbeat payload:
     * 24 bytes big-endian doubles (lat, lon, alt) + 17 bytes uppercase MAC.
     */
    fun buildHeartbeatPayload(
        mac: String,
        lat: Double = 0.0,
        lon: Double = 0.0,
        alt: Double = 0.0
    ): ByteArray {
        val normalized = mac.trim().uppercase()
        val hasMac = normalized.length == MAC_TEXT_SIZE
        val payload = ByteArray(if (hasMac) GPS_PAYLOAD_SIZE + MAC_TEXT_SIZE else GPS_PAYLOAD_SIZE)
        ByteBuffer.wrap(payload, 0, GPS_PAYLOAD_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
            .putDouble(lat)
            .putDouble(lon)
            .putDouble(alt)
        if (hasMac) {
            normalized.toByteArray(Charsets.US_ASCII).copyInto(payload, GPS_PAYLOAD_SIZE)
        }
        return payload
    }

    fun heartbeat(
        username: String,
        devicePassword: String,
        ssid: Int,
        mac: String,
        dmrId: Int = 0,
        callsign: String = "",
        devModel: Int = DEFAULT_DEV_MODEL,
        lat: Double = 0.0,
        lon: Double = 0.0,
        alt: Double = 0.0
    ): ByteArray = encode(
        type = TYPE_HEARTBEAT,
        username = username,
        devicePassword = devicePassword,
        ssid = ssid,
        devModel = devModel,
        dmrId = dmrId,
        callsign = callsign,
        data = buildHeartbeatPayload(mac, lat, lon, alt)
    )

    fun voice(
        mergedOpusFrames: ByteArray,
        username: String,
        ssid: Int,
        dmrId: Int = 0,
        callsign: String = "",
        devModel: Int = DEFAULT_DEV_MODEL
    ): ByteArray = encode(
        type = TYPE_OPUS_16K,
        username = username,
        devicePassword = "",
        ssid = ssid,
        devModel = devModel,
        dmrId = dmrId,
        callsign = callsign,
        data = mergedOpusFrames
    )

    fun text(
        message: String,
        username: String,
        ssid: Int,
        dmrId: Int = 0,
        callsign: String = "",
        devModel: Int = DEFAULT_DEV_MODEL
    ): ByteArray = encode(
        type = TYPE_TEXT,
        username = username,
        devicePassword = "",
        ssid = ssid,
        devModel = devModel,
        dmrId = dmrId,
        callsign = callsign,
        data = message.toByteArray(Charsets.UTF_8)
    )

    fun configPacket(
        data: ByteArray,
        username: String,
        ssid: Int,
        dmrId: Int = 0,
        callsign: String = "",
        devModel: Int = DEFAULT_DEV_MODEL
    ): ByteArray = encode(
        type = TYPE_CONFIG,
        username = username,
        devicePassword = "",
        ssid = ssid,
        devModel = devModel,
        dmrId = dmrId,
        callsign = callsign,
        data = data
    )

    fun encodeConfigSet(cfg: NetRadioTlvConfig): ByteArray {
        val entries = ArrayList<Pair<Int, Int>>(7)
        cfg.dacVolume?.let { entries.add(TLV_DAC_VOLUME to it.coerceIn(0, 100)) }
        cfg.pttToggleMode?.let { entries.add(TLV_PTT_TOGGLE_MODE to if (it) 1 else 0) }
        cfg.volDownAsPtt?.let { entries.add(TLV_VOL_DOWN_AS_PTT to if (it) 1 else 0) }
        cfg.speakerphone?.let { entries.add(TLV_SPEAKERPHONE to if (it) 1 else 0) }
        cfg.rogerBeep?.let { entries.add(TLV_ROGER_BEEP to if (it) 1 else 0) }
        cfg.ttsEnabled?.let { entries.add(TLV_TTS_ENABLED to if (it) 1 else 0) }
        cfg.totSeconds?.let { entries.add(TLV_TOT_SECONDS to it.coerceIn(15, 180)) }

        val out = ByteArray(2 + entries.size * 3)
        out[0] = CONFIG_TYPE_SET.toByte()
        out[1] = entries.size.toByte()
        var pos = 2
        for ((type, value) in entries) {
            out[pos++] = type.toByte()
            out[pos++] = 1
            out[pos++] = value.toByte()
        }
        return out
    }

    fun decodeConfigPacket(data: ByteArray): ConfigPacket? {
        if (data.isEmpty()) return null
        return when (data[0].toInt() and 0xff) {
            CONFIG_TYPE_QUERY -> ConfigPacket.Query
            CONFIG_TYPE_TIME_SYNC -> {
                if (data.size < 10) return null
                var ts = 0L
                for (i in 2..9) {
                    ts = (ts shl 8) or (data[i].toLong() and 0xffL)
                }
                ConfigPacket.TimeSync(ts)
            }
            CONFIG_TYPE_SET -> {
                if (data.size < 2) return null
                var dacVolume: Int? = null
                var pttToggleMode: Boolean? = null
                var volDownAsPtt: Boolean? = null
                var speakerphone: Boolean? = null
                var rogerBeep: Boolean? = null
                var ttsEnabled: Boolean? = null
                var totSeconds: Int? = null
                var offset = 2
                while (offset + 2 <= data.size) {
                    val tlvType = data[offset].toInt() and 0xff
                    val len = data[offset + 1].toInt() and 0xff
                    offset += 2
                    if (offset + len > data.size) break
                    if (len == 1) {
                        val v = data[offset].toInt() and 0xff
                        when (tlvType) {
                            TLV_DAC_VOLUME -> if (v in 0..100) dacVolume = v
                            TLV_PTT_TOGGLE_MODE -> if (v in 0..1) pttToggleMode = v == 1
                            TLV_VOL_DOWN_AS_PTT -> if (v in 0..1) volDownAsPtt = v == 1
                            TLV_SPEAKERPHONE -> if (v in 0..1) speakerphone = v == 1
                            TLV_ROGER_BEEP -> if (v in 0..1) rogerBeep = v == 1
                            TLV_TTS_ENABLED -> if (v in 0..1) ttsEnabled = v == 1
                            TLV_TOT_SECONDS -> if (v in 15..180) totSeconds = v
                        }
                    }
                    offset += len
                }
                ConfigPacket.Set(
                    NetRadioTlvConfig(
                        dacVolume = dacVolume,
                        pttToggleMode = pttToggleMode,
                        volDownAsPtt = volDownAsPtt,
                        speakerphone = speakerphone,
                        rogerBeep = rogerBeep,
                        ttsEnabled = ttsEnabled,
                        totSeconds = totSeconds
                    )
                )
            }
            else -> null
        }
    }

    fun mergeOpusFrames(frames: List<ByteArray>): ByteArray {
        require(frames.isNotEmpty()) { "Opus frame list is empty" }
        var total = 0
        for (frame in frames) {
            require(frame.isNotEmpty() && frame.size <= MAX_SINGLE_OPUS_FRAME) {
                "Invalid Opus frame length: ${frame.size}"
            }
            total += 2 + frame.size
        }
        require(total <= MAX_PAYLOAD_SIZE) { "Merged Opus payload exceeds $MAX_PAYLOAD_SIZE bytes: $total" }
        val buffer = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        for (frame in frames) {
            buffer.putShort(frame.size.toShort())
            buffer.put(frame)
        }
        return buffer.array()
    }

    /**
     * Splits either length-prefixed merged Opus packets or a single raw Opus frame.
     */
    fun splitOpusFrames(data: ByteArray): List<ByteArray> {
        if (data.isEmpty()) return emptyList()
        val frames = ArrayList<ByteArray>(3)
        var offset = 0
        while (offset + 2 <= data.size) {
            val length = ((data[offset].toInt() and 0xff) shl 8) or (data[offset + 1].toInt() and 0xff)
            if (length == 0 || length > MAX_SINGLE_OPUS_FRAME || offset + 2 + length > data.size) {
                return if (offset == 0) listOf(data) else frames
            }
            frames.add(data.copyOfRange(offset + 2, offset + 2 + length))
            offset += 2 + length
        }
        return if (offset == data.size && frames.isNotEmpty()) frames else listOf(data)
    }

    fun heartbeatStatusMessage(status: Int): String = when (status) {
        HEARTBEAT_OK -> "在线"
        HEARTBEAT_CONFLICT -> "同账号 SSID 冲突"
        HEARTBEAT_RESERVED_SSID -> "SSID 属于系统保留范围"
        HEARTBEAT_AUTH_FAILED -> "设备认证失败"
        else -> "未知状态($status)"
    }

    private fun putFixedUtf8(target: ByteArray, offset: Int, maxBytes: Int, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        var end = minOf(bytes.size, maxBytes)
        // Avoid cutting in the middle of a UTF-8 multi-byte sequence.
        while (end > 0 && end < bytes.size && (bytes[end].toInt() and 0xc0) == 0x80) {
            end--
        }
        if (end > 0) {
            bytes.copyInto(target, offset, 0, end)
        }
    }

    private fun putFixedAscii(target: ByteArray, offset: Int, maxBytes: Int, value: String) {
        val bytes = value.toByteArray(Charsets.US_ASCII)
        val end = minOf(bytes.size, maxBytes)
        if (end > 0) {
            bytes.copyInto(target, offset, 0, end)
        }
    }

    private fun readFixed(source: ByteArray, offset: Int, length: Int, charset: Charset): String {
        var end = offset + length
        while (end > offset && source[end - 1] == 0.toByte()) {
            end--
        }
        return if (end > offset) source.copyOfRange(offset, end).toString(charset) else ""
    }
}

data class DraarlPacket(
    val username: String,
    val devicePassword: String,
    val type: Int,
    val devModel: Int,
    val ssid: Int,
    val dmrId: Int,
    val callsign: String,
    val reserved: Long,
    val data: ByteArray
) {
    fun heartbeatStatus(): Int? =
        if (type == DraarlProtocol.TYPE_HEARTBEAT && data.isNotEmpty()) data[0].toInt() and 0xff else null

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DraarlPacket) return false
        return username == other.username &&
            devicePassword == other.devicePassword &&
            type == other.type &&
            devModel == other.devModel &&
            ssid == other.ssid &&
            dmrId == other.dmrId &&
            callsign == other.callsign &&
            reserved == other.reserved &&
            data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = username.hashCode()
        result = 31 * result + devicePassword.hashCode()
        result = 31 * result + type
        result = 31 * result + devModel
        result = 31 * result + ssid
        result = 31 * result + dmrId
        result = 31 * result + callsign.hashCode()
        result = 31 * result + reserved.hashCode()
        result = 31 * result + data.contentHashCode()
        return result
    }
}

data class NetRadioTlvConfig(
    val dacVolume: Int? = null,
    val pttToggleMode: Boolean? = null,
    val volDownAsPtt: Boolean? = null,
    val speakerphone: Boolean? = null,
    val rogerBeep: Boolean? = null,
    val ttsEnabled: Boolean? = null,
    val totSeconds: Int? = null
)

sealed class ConfigPacket {
    object Query : ConfigPacket()
    data class Set(val config: NetRadioTlvConfig) : ConfigPacket()
    data class TimeSync(val timestampMs: Long) : ConfigPacket()
}
