package com.twig.core.edit

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import org.junit.Assert.*
import org.junit.Test

class TextWindowTest {
    private fun source(bytes: ByteArray) = object : ByteReader {
        override val size = bytes.size.toLong()
        override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            val n = minOf(length, bytes.size - position.toInt())
            bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + n); return n
        }
    }
    private fun decode(b: ByteArray, start: Int, length: Int, cs: Charset): String? = try {
        cs.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(b, start, length)).toString()
    } catch (_: java.nio.charset.CharacterCodingException) { null }

    @Test fun `UTF8 and UTF16 windows round trip exact original bytes at arbitrary seek offsets`() {
        for (cs in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            val body = "中文😀 abc\r\nمرحبا é\n".repeat(3000)
            val bom = if (cs == Charsets.UTF_8) byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
                else if (cs == Charsets.UTF_16LE) byteArrayOf(0xFF.toByte(), 0xFE.toByte())
                else byteArrayOf(0xFE.toByte(), 0xFF.toByte())
            val bytes = bom + body.toByteArray(cs)
            val reader = source(bytes)
            for (at in listOf(0L, 1L, 2L, 3L, 4L, 7L, 15L, 16383L, 16384L, bytes.size - 1L, bytes.size.toLong())) {
                val w = TextWindow.load(reader, at, cs, bom.size, ::decode)
                assertTrue(w.text.length <= TextWindow.WINDOW_BYTES)
                assertArrayEquals(bytes.copyOfRange(w.start.toInt(), w.end.toInt()), w.text.toByteArray(cs))
                for (i in 0..w.text.length) if (w.isBoundary(i)) {
                    assertEquals(i, w.indexAt(w.byteAt(i)))
                    assertEquals(w.start + w.text.substring(0, i).toByteArray(cs).size, w.byteAt(i))
                }
            }
        }
    }

    @Test fun `window boundaries preserve every byte including CRLF and supplementary characters`() {
        for (cs in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            val text = "a".repeat(16382) + "😀中\r\n" + "z".repeat(19000)
            val bytes = text.toByteArray(cs); val reader = source(bytes)
            val joined = StringBuilder(); var at = 0L
            while (at < reader.size) {
                val w = TextWindow.load(reader, at, cs, 0, ::decode)
                assertEquals(at, w.start); assertTrue(w.end > at)
                joined.append(w.text); at = w.end
            }
            assertEquals(text, joined.toString())
        }
    }

    @Test fun `surrogate interiors cannot become byte edit boundaries`() {
        val bytes = "😀x".toByteArray()
        val w = TextWindow.load(source(bytes), 0, Charsets.UTF_8, 0, ::decode)
        assertFalse(w.isBoundary(1))
        assertThrows(IllegalArgumentException::class.java) { w.byteAt(1) }
        assertEquals(0, w.indexAt(1))
        assertEquals(2, w.indexAt(4))
    }

    @Test fun `non EOF window trimming rejects malformed suffix bytes while accepting incomplete characters`() {
        for ((name, bad) in listOf("UTF-8" to byteArrayOf(0xff.toByte()), "GBK" to byteArrayOf(0x81.toByte(), 0x7f),
            "GB18030" to byteArrayOf(0x81.toByte(), 0x7f), "UTF-16LE" to byteArrayOf(0, 0xdc.toByte()),
            "UTF-16BE" to byteArrayOf(0xdc.toByte(), 0))) {
            val charset = Charset.forName(name)
            val bytes = "a".repeat((TextWindow.WINDOW_BYTES - bad.size) / if (name.startsWith("UTF-16")) 2 else 1)
                .toByteArray(charset) + bad + "rest".toByteArray(charset)
            assertThrows(name, java.nio.charset.CharacterCodingException::class.java) {
                TextWindow.load(source(bytes), 0, charset, 0, ::decode)
            }
        }
        // A genuine split at the 16 KiB edge still trims only the incomplete character.
        val bytes = "a".repeat(TextWindow.WINDOW_BYTES - 1).toByteArray() + "中tail".toByteArray()
        val window = TextWindow.load(source(bytes), 0, Charsets.UTF_8, 0, ::decode)
        assertEquals(TextWindow.WINDOW_BYTES - 1L, window.end)
    }

    @Test fun `malformed data is rejected rather than silently dropped`() {
        for (bytes in listOf(byteArrayOf(0x80.toByte(), 65), byteArrayOf(65, 0xE4.toByte()))) {
            assertThrows(java.nio.charset.CharacterCodingException::class.java) {
                TextWindow.load(source(bytes), 0, Charsets.UTF_8, 0, ::decode)
            }
        }
    }
}
