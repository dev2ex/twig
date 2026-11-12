package com.twig.core.edit

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.concurrent.CancellationException

class TextStreamReaderTest {
    private class Bytes(private val data: ByteArray, private val maxRead: Int = Int.MAX_VALUE) : ByteReader {
        override val size get() = data.size.toLong()
        var requested = 0L
        override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            requested += length
            val count = minOf(length, maxRead, data.size - position.toInt())
            if (count == 0) return -1
            data.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
            return count
        }
    }
    @Test fun `stateful and multibyte encodings survive short reads and preview page boundaries`() {
        for (name in listOf("UTF-8", "UTF-16LE", "UTF-16BE", "GB18030", "GBK", "Big5", "Shift_JIS", "ISO-2022-JP", "windows-1252")) {
            val cs = Charset.forName(name)
            val text = when (name) {
                "windows-1252" -> "café €\r\n"
                "Shift_JIS", "ISO-2022-JP" -> "abc日本語あいう\r\n"
                "GB18030", "UTF-8", "UTF-16LE", "UTF-16BE" -> "abc中文😀\r\n"
                else -> "abc中文\r\n"
            }.repeat(9000)
            val bytes = text.toByteArray(cs)
            for (shortRead in listOf(1, 65536)) {
                val reader = TextStreamReader(Bytes(bytes, shortRead), cs)
                val actual = StringBuilder()
                var offset = 0L
                do {
                    val page = reader.next()
                    assertNull("$name at ${page.invalidAt}", page.invalidAt)
                    assertTrue(page.text.length <= 4096)
                    assertTrue(page.consumed >= offset); offset = page.consumed
                    actual.append(page.text)
                } while (!page.end)
                assertEquals(name, text, actual.toString())
                assertEquals(bytes.size.toLong(), offset)
            }
            val output = ByteArrayOutputStream()
            var done = 0L
            TextStreamReader.convert(Bytes(bytes), cs, 0, output, progress = { assertTrue(it >= done); done = it })
            assertArrayEquals(name, text.toByteArray(), output.toByteArray())
            assertEquals(bytes.size.toLong(), done)
        }
    }
    @Test fun `invalid bytes retain valid prefix and report exact original offsets including BOM`() {
        for ((cs, bom, prefix, bad) in listOf(
            listOf(Charsets.UTF_8, byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()), "中".repeat(23000), byteArrayOf(0xff.toByte())),
            listOf(Charsets.UTF_16LE, byteArrayOf(0xff.toByte(), 0xfe.toByte()), "文".repeat(33000), byteArrayOf(0)),
            listOf(Charset.forName("GB18030"), byteArrayOf(), "中".repeat(33000), byteArrayOf(0x81.toByte(), 0x30))
        )) {
            cs as Charset; bom as ByteArray; prefix as String; bad as ByteArray
            val bytes = bom + prefix.toByteArray(cs) + bad
            val at = bytes.size.toLong() - bad.size
            val reader = TextStreamReader(Bytes(bytes, 17), cs, bom.size)
            val actual = StringBuilder()
            var page: TextStreamReader.Page
            do { page = reader.next(); actual.append(page.text) } while (!page.end && page.invalidAt == null)
            assertEquals(prefix, actual.toString()); assertEquals(at, page.invalidAt)
            assertEquals(at, reader.next().invalidAt)
            val output = ByteArrayOutputStream()
            val error = assertThrows(TextStreamReader.InvalidBytes::class.java) {
                TextStreamReader.convert(Bytes(bytes), cs, bom.size, output)
            }
            assertEquals(at, error.offset)
        }
    }
    @Test fun `conversion removes only the leading matching BOM and preserves embedded BOM`() {
        val value = "hello\uFEFF😀"
        for ((cs, bom) in listOf(Charsets.UTF_8 to byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()),
            Charsets.UTF_16LE to byteArrayOf(0xff.toByte(), 0xfe.toByte()))) {
            val output = ByteArrayOutputStream()
            TextStreamReader.convert(Bytes(bom + value.toByteArray(cs)), cs, bom.size, output)
            assertArrayEquals(value.toByteArray(), output.toByteArray())
        }
    }
    @Test fun `multi gigabyte preview has bounded IO and cancellation stops conversion promptly`() {
        var reads = 0L
        val source = object : ByteReader {
            override val size = 5L * 1024 * 1024 * 1024
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                reads += length
                java.util.Arrays.fill(buffer, offset, offset + length, 65.toByte())
                return length
            }
        }
        val page = TextStreamReader(source, Charsets.UTF_8).next()
        assertEquals(4096, page.text.length); assertFalse(page.end); assertEquals(65536L, reads)
        var active = true
        val output = ByteArrayOutputStream()
        assertThrows(CancellationException::class.java) {
            TextStreamReader.convert(source, Charsets.UTF_8, 0, output, { active }) { active = false }
        }
        assertTrue(output.size() <= 4096)
        assertEquals(131072L, reads)
    }
    @Test fun `escape only stateful preview never scans the whole file waiting for visible text`() {
        var read = 0L
        val pattern = byteArrayOf(0x1b, 0x28, 0x42) // ISO-2022-JP ASCII designation, no emitted characters
        val source = object : ByteReader {
            override val size = 5L * 1024 * 1024 * 1024
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                read += length
                for (i in 0 until length) buffer[offset + i] = pattern[((position + i) % 3).toInt()]
                return length
            }
        }
        val reader = TextStreamReader(source, Charset.forName("ISO-2022-JP"))
        val first = reader.next()
        assertEquals("", first.text); assertNull(first.invalidAt); assertFalse(first.end)
        assertEquals(65536L, read); assertEquals(65535L, first.consumed)
        val next = reader.next()
        assertEquals("", next.text); assertNull(next.invalidAt); assertFalse(next.end)
        assertTrue(next.consumed > first.consumed); assertEquals(131072L, read)
    }

    @Test fun `empty and BOM only files produce empty UTF8 output`() {
        for (data in listOf(byteArrayOf(), byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()))) {
            val output = ByteArrayOutputStream()
            TextStreamReader.convert(Bytes(data), Charsets.UTF_8, data.size, output)
            assertEquals(0, output.size())
        }
    }
}
