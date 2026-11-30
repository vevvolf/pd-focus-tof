package com.pdfocus.app.protocol

import org.junit.Assert.*
import org.junit.Test

class PdProtocolTest {

    private fun ByteArray.toHex(): String = joinToString(" ") { "%02X".format(it) }
    private fun hex(s: String): ByteArray = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun goldenVectorsPositionAscii() {
        val vectors = listOf(
            0 to "@100000071\n",
            1 to "@100010070\n",
            1800 to "@10008077E\n",
            3600 to "@100100E05\n",
            4200 to "@10068107E\n",
            5400 to "@10018157C\n",
            7200 to "@100201C01\n",
        )
        for ((pos, expected) in vectors) {
            val actual = PdProtocol.positionAscii(pos)
            assertEquals("Length for pos=$pos", 11, actual.size)
            assertEquals("ASCII for pos=$pos", expected, String(actual, Charsets.US_ASCII))
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNegativePosition() {
        PdProtocol.positionAscii(-1)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsOutOfRangePosition() {
        PdProtocol.positionAscii(7201)
    }

    @Test
    fun handshakeHasNineExactPackets() {
        val hs = PdProtocol.handshake()
        assertEquals(9, hs.size)
        assertEquals("40 30 30 30 37 30 0A", hs[0].toHex())
        assertEquals("40 31 33 46 30 34 0A", hs[3].toHex())
        assertEquals("40 38 33 46 30 44 0A", hs[6].toHex())
    }

    @Test
    fun capturedReverseAndAbCommandsMatchHciTrace() {
        assertEquals("@401010074\r\n", String(PdProtocol.reverseDirection(true), Charsets.US_ASCII))
        assertEquals("@402010077\r\n", String(PdProtocol.reverseDirection(false), Charsets.US_ASCII))
        assertEquals("@3010000201c22\r\n", String(PdProtocol.clearAbLimits(), Charsets.US_ASCII))
        assertEquals("@301100ea9157a\r\n", String(PdProtocol.setAbLimits(3600, 5545), Charsets.US_ASCII))
    }

    @Test
    fun capturedBinaryFramesEncodeAndDecodeExactly() {
        // Poll packet
        assertEquals("7B 30 80 B0 7D", PdProtocol.pollBinaryPositions().toHex())

        // TX stream packet captured in bt_capture.pklg: pos=3114, others=7200
        val tx = PdProtocol.streamBinaryPositions(focus = 3114)
        assertEquals("7B 30 FE AA 98 A0 B8 A0 B8 A0 B8 A0 B8 A0 B8 E4 7D", tx.toHex())

        // RX telemetry 0x81 captured in bt_capture.pklg
        val tel = PdProtocol.decodeBinaryFrame(hex("7B 30 81 80 81 D8 9E 91 86 E1 7D"))
        assertEquals(PdProtocol.Telemetry.Status(0, 1, 3928, 7.85f), tel)

        // RX live positions 0xFE captured in bt_capture.pklg
        val pos = PdProtocol.decodeBinaryFrame(hex("7B 30 FE F7 8C A0 B8 A0 B8 A0 B8 A0 B8 A0 B8 AD 7D"))
        assertEquals(PdProtocol.Telemetry.LivePositions(listOf(1655, 7200, 7200, 7200, 7200, 7200)), pos)
    }

    @Test
    fun capturedAsciiRepliesDecodeCorrectly() {
        assertEquals(
            PdProtocol.Telemetry.ReportedPosition(3600),
            PdProtocol.decodeAsciiLine("#A02100E14\r\n"),
        )
        assertEquals(
            PdProtocol.Telemetry.ReportedPosition(4200),
            PdProtocol.decodeAsciiLine("#A0268106F\r\n"),
        )
        assertEquals(
            PdProtocol.Telemetry.Status(0, 1, 0, 7.90f),
            PdProtocol.decodeAsciiLine("#A0100016B0F160364\r\n"),
        )
        assertEquals(
            PdProtocol.Telemetry.LivePositions(listOf(3600, 3600, 3600, 3600, 3600, 3600)),
            PdProtocol.decodeAsciiLine("#A7E100E100E100E100E100E100E10\r\n"),
        )
    }
}
