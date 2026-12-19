package com.kiamonitor.app.obd

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Elm327ParserTest {

    @Test
    fun parsesMode01WithoutHeaders() {
        val payload = Elm327Parser.parseMode01Payload("\r\r41 0C 1A F8\r\r>", 0x0C)
        assertArrayEquals(byteArrayOf(0x1A, 0xF8.toByte()), payload)
    }

    @Test
    fun parsesSingleFrameWithHeadersAndPci() {
        val frames = Elm327Parser.parseFrames(
            raw = "\r7E8 06 41 00 BE 3E B8 13\r\r>",
            headersEnabled = true,
        )

        assertEquals(1, frames.size)
        assertEquals("7E8", frames[0].header)
        assertArrayEquals(
            byteArrayOf(0x41, 0x00, 0xBE.toByte(), 0x3E, 0xB8.toByte(), 0x13),
            frames[0].payload,
        )
    }

    @Test
    fun parsesDataAlreadyFormattedByElm() {
        val frames = Elm327Parser.parseFrames(
            raw = "7E8 41 0C 1A F8",
            headersEnabled = true,
        )

        assertEquals(1, frames.size)
        assertArrayEquals(byteArrayOf(0x41, 0x0C, 0x1A, 0xF8.toByte()), frames[0].payload)
    }

    @Test
    fun reassemblesMultiFrameEgt() {
        val raw = """
            7E8 10 0B 41 78 0F 00 64 00
            7E8 21 64 00 64 00 00 00 00
        """.trimIndent()

        val frames = Elm327Parser.parseFrames(raw, headersEnabled = true)

        assertEquals(1, frames.size)
        assertEquals(11, frames[0].payload.size)
        assertEquals(0x41, u8(frames[0].payload[0]))
        assertEquals(0x78, u8(frames[0].payload[1]))
    }

    @Test
    fun splitsSeveralMessagesWithSameHeader() {
        val raw = """
            7E8 03 41 05 7B
            7E8 03 41 0D 32
        """.trimIndent()

        val frames = Elm327Parser.parseMessagePayloads(raw)

        assertEquals(2, frames.size)
        assertArrayEquals(byteArrayOf(0x41, 0x05, 0x7B), frames[0].payload)
        assertArrayEquals(byteArrayOf(0x41, 0x0D, 0x32), frames[1].payload)
    }

    @Test
    fun keepsMultiFrameAndNextSingleSeparate() {
        val raw = """
            7E8 10 0B 41 78 0F 00 64 00
            7E8 21 64 00 64 00 00 00 00
            7E8 03 41 05 7B
        """.trimIndent()

        val frames = Elm327Parser.parseMessagePayloads(raw)

        assertEquals(2, frames.size)
        assertEquals(11, frames[0].payload.size)
        assertEquals(0x78, u8(frames[0].payload[1]))
        assertArrayEquals(byteArrayOf(0x41, 0x05, 0x7B), frames[1].payload)
    }

    @Test
    fun parsesMode22WithHeaders() {
        val frames = Elm327Parser.parseMode22Frames(
            raw = "7E8 05 62 21 80 00 00",
            pid = 0x2180,
        )

        assertEquals(1, frames.size)
        assertEquals("7E8", frames[0].header)
        assertArrayEquals(
            byteArrayOf(0x62, 0x21, 0x80.toByte(), 0x00, 0x00),
            frames[0].payload,
        )
    }

    @Test
    fun returnsNothingForNoData() {
        val frames = Elm327Parser.parseFrames("NO DATA", headersEnabled = false)
        assertTrue(frames.isEmpty())
        assertNull(Elm327Parser.parseMode01Payload("NO DATA", 0x0C))
    }

    @Test
    fun skipsSearchingBanner() {
        val raw = "SEARCHING...\r\r41 0D 32\r\r>"
        val payload = Elm327Parser.parseMode01Payload(raw, 0x0D)
        assertArrayEquals(byteArrayOf(0x32), payload)
    }

    @Test
    fun rejectsIncompleteMultiFrame() {
        val raw = "7E8 10 0B 41 78 0F 00 64 00"

        val frames = Elm327Parser.parseMessagePayloads(raw)

        assertTrue(frames.isEmpty())
    }

    @Test
    fun rejectsWrongConsecutiveFrameSequence() {
        val raw = """
            7E8 10 0B 41 78 0F 00 64 00
            7E8 22 64 00 64 00 00 00 00
        """.trimIndent()

        val frames = Elm327Parser.parseMessagePayloads(raw)

        assertTrue(frames.isEmpty())
    }

    @Test
    fun ignoresOrphanConsecutiveFrame() {
        val frames = Elm327Parser.parseMessagePayloads("7E8 21 64 00 64 00 00 00 00")

        assertTrue(frames.isEmpty())
    }

    @Test
    fun detectsNegativeResponseCode() {
        val code = Elm327Parser.negativeResponseCode(
            raw = "7E9 03 7F 22 11",
            service = 0x22,
        )

        assertEquals(0x11, code)
    }
}
