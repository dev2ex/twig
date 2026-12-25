package com.twig.core.edit

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class TextLineRangeTest {
    @Test fun `line bounds follow LF CRLF BOM and supported encoded units`() {
        for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE, charset("GB18030"))) {
            val bom = if (charset == Charsets.UTF_16LE) byteArrayOf(-1, -2) else byteArrayOf()
            val text = "head\r\n中文😀 value\nlast\rremaining"
            val bytes = bom + text.toByteArray(charset)
            val source = object : ByteReader {
                override val size = bytes.size.toLong()
                override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                    bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + length); return length
                }
            }
            fun byte(index: Int) = bom.size + text.substring(0, index).toByteArray(charset).size.toLong()
            for ((at, start, end) in listOf(Triple(1, 0, 4), Triple(6, 6, text.indexOf('\n', 6)),
                Triple(text.indexOf("last"), text.indexOf("last"), text.length))) {
                assertEquals("$charset at=$at", TextLineRange(byte(start), byte(end)), TextLineRange.find(source, byte(at), charset, bom.size))
            }
        }
    }

    @Test fun `sixteen MiB line is scanned with bounded buffers and cooperative cancellation`() {
        var largestRead = 0
        var reads = 0
        val source = object : ByteReader {
            override val size = 16L * 1024 * 1024
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                largestRead = maxOf(largestRead, length); reads++
                buffer.fill(120, offset, offset + length); return length
            }
        }
        assertEquals(TextLineRange(0, source.size), TextLineRange.find(source, source.size / 2, Charsets.UTF_8, 0))
        assertTrue(largestRead <= 64 * 1024)
        reads = 0
        try {
            TextLineRange.find(source, 0, Charsets.UTF_8, 0) { reads < 3 }
            fail("Expected cancellation")
        } catch (_: CancellationException) { assertEquals(3, reads) }
    }
}
