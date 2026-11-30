package com.pdfocus.app.protocol

import java.util.Locale

/**
 * Pure Kotlin protocol codec & telemetry parser for PDMOVIE Motor Mini (HW VXP3.0 / FW VXP1.5).
 * Verified against physical hardware (BLEProbe + macOS HCI PacketLogger capture).
 */
object PdProtocol {
    const val SERVICE_UUID = "0000fff0-0000-1000-8000-00805f9b34fb"
    const val NOTIFY_CHAR_UUID = "0000fff1-0000-1000-8000-00805f9b34fb"
    const val WRITE_CHAR_UUID = "0000fff2-0000-1000-8000-00805f9b34fb"
    const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"

    const val MIN_POS = 0
    const val MAX_POS = 7200

    private fun ascii(s: String): ByteArray = s.toByteArray(Charsets.US_ASCII)

    fun xorAscii(body: String): Int =
        ascii(body).fold(0) { acc, b -> acc xor (b.toInt() and 0xFF) }

    // --- Layer 1: ASCII Control & Configuration Commands ---

    /** Standard 9-packet handshake from Av32000/pdmotor (verified on VXP1.5). */
    fun handshake(): List<ByteArray> =
        listOf("@00070\n", "@13F04\n", "@83F0D\n")
            .flatMap { packet -> List(3) { ascii(packet) } }

    /** Enable binary streaming mode as sent by REMOTE AIR.app. */
    fun enableBinaryStream(): ByteArray = ascii("@83f2d\r\n")

    /** Hardware auto-calibration command (explicit operator action only!). */
    fun calibration(): ByteArray = ascii("@0FF70\r\n")

    /** Single-axis ASCII position command: @100<LE16><XOR>\n (0..7200). */
    fun positionAscii(pos: Int): ByteArray {
        require(pos in MIN_POS..MAX_POS) { "Position $pos out of range $MIN_POS..$MAX_POS" }
        val body = String.format(Locale.ROOT, "@100%02X%02X", pos and 0xFF, (pos shr 8) and 0xFF)
        val chk = xorAscii(body)
        return ascii(body + String.format(Locale.ROOT, "%02X\n", chk))
    }

    /** Hardware direction reverse for Channel 1 (Focus), captured from REMOTE AIR.app. */
    fun reverseDirection(reversed: Boolean): ByteArray =
        if (reversed) ascii("@401010074\r\n") else ascii("@402010077\r\n")

    /** Hardware A/B travel limits for Channel 1 (Focus), captured from REMOTE AIR.app. */
    fun setAbLimits(pointA: Int, pointB: Int): ByteArray {
        require(pointA in MIN_POS..MAX_POS) { "Point A out of range: $pointA" }
        require(pointB in MIN_POS..MAX_POS) { "Point B out of range: $pointB" }
        val lo = minOf(pointA, pointB)
        val hi = maxOf(pointA, pointB)
        val body = String.format(
            Locale.ROOT,
            "@301%02x%02x%02x%02x",
            lo and 0xFF, (lo shr 8) and 0xFF,
            hi and 0xFF, (hi shr 8) and 0xFF,
        )
        val chk = xorAscii(body)
        return ascii(body + String.format(Locale.ROOT, "%02x\r\n", chk))
    }

    /** Clear hardware A/B limits (restores full 0..7200 range). */
    fun clearAbLimits(): ByteArray = setAbLimits(MIN_POS, MAX_POS)

    // --- Layer 2: High-Speed 27 Hz Binary Streaming Protocol ({0 ... }) ---

    /** Poll live 6-axis motor positions (5 bytes: 7B 30 80 B0 7D). */
    fun pollBinaryPositions(): ByteArray = byteArrayOf(0x7B, 0x30, 0x80.toByte(), 0xB0.toByte(), 0x7D)

    /** Stream 6-axis target positions (17 bytes: 7B 30 FE <6x14bit> <XOR> 7D). */
    fun streamBinaryPositions(
        focus: Int,
        ch2: Int = MAX_POS,
        ch3: Int = MAX_POS,
        ch4: Int = MAX_POS,
        ch5: Int = MAX_POS,
        ch6: Int = MAX_POS,
    ): ByteArray {
        val channels = intArrayOf(focus, ch2, ch3, ch4, ch5, ch6)
        channels.forEach { require(it in MIN_POS..MAX_POS) { "Channel pos $it out of range" } }
        val out = ByteArray(17)
        out[0] = 0x7B
        out[1] = 0x30
        out[2] = 0xFE.toByte()
        var idx = 3
        for (v in channels) {
            out[idx++] = ((v and 0x7F) or 0x80).toByte()
            out[idx++] = (((v shr 7) and 0x7F) or 0x80).toByte()
        }
        var xor = 0
        for (i in 1..14) xor = xor xor (out[i].toInt() and 0xFF)
        out[15] = xor.toByte()
        out[16] = 0x7D
        return out
    }

    // --- Telemetry Decoding (FFF1 Notify) ---

    sealed class Telemetry {
        data class LivePositions(val channels: List<Int>) : Telemetry()
        data class Status(
            val signalLevel: Int,
            val radioChannel: Int,
            val txVoltageMv: Int,
            val motorVoltageV: Float,
        ) : Telemetry()
        data class ReportedPosition(val position: Int) : Telemetry()
        data class PingReply(val raw: String) : Telemetry()
        data class Unknown(val rawHex: String) : Telemetry()
    }

    fun decodeBinaryFrame(frame: ByteArray): Telemetry? {
        if (frame.size < 5 || frame.first() != 0x7B.toByte() || frame.last() != 0x7D.toByte()) return null
        var xor = 0
        for (i in 1 until frame.size - 2) xor = xor xor (frame[i].toInt() and 0xFF)
        if (xor != (frame[frame.size - 2].toInt() and 0xFF)) return null

        return when (frame[2].toInt() and 0xFF) {
            0xFE -> if (frame.size == 17) {
                val vals = (0 until 6).map { ch ->
                    val lo = frame[3 + ch * 2].toInt() and 0x7F
                    val hi = frame[4 + ch * 2].toInt() and 0x7F
                    lo or (hi shl 7)
                }
                Telemetry.LivePositions(vals)
            } else null

            0x81 -> if (frame.size == 11) {
                val sig = frame[3].toInt() and 0x7F
                val ch = frame[4].toInt() and 0x7F
                val txMv = (frame[5].toInt() and 0x7F) or ((frame[6].toInt() and 0x7F) shl 7)
                val rxCv = (frame[7].toInt() and 0x7F) or ((frame[8].toInt() and 0x7F) shl 7)
                Telemetry.Status(sig, ch, txMv, rxCv / 100f)
            } else null

            else -> Telemetry.Unknown(frame.joinToString(" ") { "%02X".format(it) })
        }
    }

    fun decodeAsciiLine(line: String): Telemetry? {
        val trimmed = line.trimEnd('\r', '\n')
        if (trimmed.length < 4 || !trimmed.startsWith("#")) return null
        val body = trimmed.dropLast(2)
        val expectedChk = trimmed.takeLast(2).toIntOrNull(16) ?: return null
        if (xorAscii(body) != expectedChk) return null

        return when {
            body.startsWith("#A02") && body.length == 8 -> {
                val lo = body.substring(4, 6).toInt(16)
                val hi = body.substring(6, 8).toInt(16)
                Telemetry.ReportedPosition(lo or (hi shl 8))
            }
            body.startsWith("#A01") && body.length >= 16 -> {
                val rxLo = body.substring(12, 14).toInt(16)
                val rxHi = body.substring(14, 16).toInt(16)
                Telemetry.Status(0, 1, 0, (rxLo or (rxHi shl 8)) / 100f)
            }
            body.startsWith("#A7E") && body.length == 28 -> {
                val chs = (0 until 6).map { i ->
                    val lo = body.substring(4 + i * 4, 6 + i * 4).toInt(16)
                    val hi = body.substring(6 + i * 4, 8 + i * 4).toInt(16)
                    lo or (hi shl 8)
                }
                Telemetry.LivePositions(chs)
            }
            body.startsWith("#005") -> Telemetry.PingReply(trimmed)
            else -> Telemetry.Unknown(trimmed)
        }
    }
}
