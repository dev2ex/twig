package com.twig.core.edit

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LegacyEncodingTest {
    @get:Rule val temp = TemporaryFolder()
    private class Reader(val bytes: ByteArray) : ByteReader {
        var readBytes = 0L
        override val size get() = bytes.size.toLong()
        override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            val n = minOf(length.toLong(), size - position).toInt()
            bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + n)
            readBytes += n; return if (n == 0) -1 else n
        }
    }
    private fun strict(bytes: ByteArray, at: Int, length: Int, charset: Charset): String? = try {
        charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, at, length)).toString()
    } catch (_: java.nio.charset.CharacterCodingException) { null }
    private fun cases() = listOf("GBK" to "中文x 012\r\n", "GB18030" to "中文😀\u0080 012\r\n",
        "windows-1252" to "café €\r\n", "windows-1251" to "Привет\n", "ISO-8859-2" to "Łódź\n",
        "KOI8-R" to "Привет\n", "US-ASCII" to "abc\n", "ISO-8859-1" to "café\n")
    @Test fun `single byte support does not depend on conservative decoder capacity`() {
        val codec = object : Charset("x-conservative-latin1", emptyArray()) {
            override fun contains(other: Charset) = other == Charsets.ISO_8859_1
            override fun newEncoder() = Charsets.ISO_8859_1.newEncoder()
            override fun newDecoder() = object : java.nio.charset.CharsetDecoder(this, 1f, 2f) {
                override fun decodeLoop(input: ByteBuffer, output: java.nio.CharBuffer): java.nio.charset.CoderResult {
                    while (input.hasRemaining()) {
                        if (!output.hasRemaining()) return java.nio.charset.CoderResult.OVERFLOW
                        output.put((input.get().toInt() and 255).toChar())
                    }
                    return java.nio.charset.CoderResult.UNDERFLOW
                }
            }
        }
        assertEquals(2f, codec.newDecoder().maxCharsPerByte())
        assertTrue(TextWindow.supports(codec))
        val bytes = byteArrayOf(65, -23, 10, 66)
        val window = TextWindow.load(Reader(bytes), 0, codec, 0, ::strict)
        assertEquals("Aé\nB", window.text)
        assertArrayEquals(bytes, TextEncoding.encode(window.text, codec))
        EditSpool(temp.root).use { spool ->
            val source = Reader(bytes); val doc = ByteDocument(source, spool)
            val lines = LineIndex(codec, source); lines.scanStep()
            assertEquals(2L, lines.locate(doc.snapshot(), doc.size, 0).number)
        }
    }

    @Test fun `supported stateless encodings exclude deferred multibyte and stateful formats`() {
        for ((name, _) in cases()) assertTrue(name, TextWindow.supports(Charset.forName(name)))
        for (name in listOf("windows-874", "windows-1258", "KOI8-U", "ISO-8859-15"))
            assertTrue(name, TextWindow.supports(Charset.forName(name)))
        for (name in listOf("Big5", "Shift_JIS", "ISO-2022-JP", "UTF-32LE", "UTF-16"))
            assertFalse(name, TextWindow.supports(Charset.forName(name)))
    }
    @Test fun `every tiny byte seek agrees with independently encoded character boundaries`() {
        for ((name, body) in cases()) {
            val cs = Charset.forName(name); val bytes = TextEncoding.encode(body.repeat(4), cs)
            val boundaries = sortedSetOf(0L); var pos = 0L
            val text = body.repeat(4); var i = 0
            while (i < text.length) {
                val units = Character.charCount(Character.codePointAt(text, i))
                pos += TextEncoding.encode(text.substring(i, i + units), cs).size
                boundaries.add(pos); i += units
            }
            val reader = Reader(bytes)
            for (at in 0..bytes.size) {
                val window = TextWindow.load(reader, at.toLong(), cs, 0, ::strict)
                assertEquals("$name at=$at", boundaries.first { it >= at }, window.start)
                assertEquals(strict(bytes, window.start.toInt(), bytes.size - window.start.toInt(), cs), window.text)
                for (index in 0..window.text.length) if (window.isBoundary(index)) {
                    assertEquals(window.start + TextEncoding.encode(window.text.substring(0, index), cs).size, window.byteAt(index))
                }
            }
        }
    }
    @Test fun `GB windows and line numbers cross source and window boundaries without losing bytes`() {
        for ((name, body) in cases()) {
            val cs = Charset.forName(name); val text = body.repeat(18000); val bytes = TextEncoding.encode(text, cs)
            val reader = Reader(bytes)
            val joined = StringBuilder(); var at = 0L
            while (at < reader.size) {
                val window = TextWindow.load(reader, at, cs, 0, ::strict)
                assertEquals(at, window.start); assertTrue(window.end > at)
                joined.append(window.text); at = window.end
            }
            assertEquals(name, text, joined.toString())
            for (seek in listOf(16383L, 16384L, 65535L, 65536L, reader.size - 3)) {
                val window = TextWindow.load(reader, seek, cs, 0, ::strict)
                assertArrayEquals(bytes.copyOfRange(window.start.toInt(), window.end.toInt()), TextEncoding.encode(window.text, cs))
            }
            EditSpool(temp.root).use { spool ->
                val doc = ByteDocument(reader, spool); val lines = LineIndex(cs, reader)
                while (!lines.scanStep()) {}
                assertEquals(text.count { it == '\n' }.toLong() + 1, lines.locate(doc.snapshot(), doc.size, 0).number)
                doc.replace(0, 0, TextEncoding.encode("x\n", cs))
                assertEquals(text.count { it == '\n' }.toLong() + 2, lines.locate(doc.snapshot(), doc.size, 0).number)
            }
        }
    }
    @Test fun `literal and regex replacements ignore ASCII-looking GB trail bytes in both directions`() {
        for (name in listOf("GBK", "GB18030")) {
            val cs = Charset.forName(name)
            val fake = if (name == "GBK") byteArrayOf(0x81.toByte(), 0x78) else TextEncoding.encode("\u0080😀", cs)
            val needle = if (name == "GBK") "x" else "0"
            val bytes = fake + TextEncoding.encode(needle + "\n", cs) + fake + TextEncoding.encode(needle, cs)
            val reader = Reader(bytes)
            EditSpool(temp.root).use { spool ->
                val doc = ByteDocument(reader, spool)
                val request = ReplaceRequest(needle, "Y")
                val first = fake.size.toLong(); val last = bytes.size - 1L
                assertEquals(first, TextSearch.find(doc.snapshot(), cs, 0, request, 0)?.start)
                assertEquals(last, TextSearch.find(doc.snapshot(), cs, 0, request, doc.size, true)?.start)
                assertEquals(first, TextSearch.find(doc.snapshot(), cs, 0, request, last, true)?.start)
                for (mode in listOf(ReplaceMode.LITERAL, ReplaceMode.REGEX_LINES, ReplaceMode.REGEX_RANGE)) {
                    val result = BatchReplace.prepare(doc.snapshot(), doc.batchBuilder(), cs, 0, request.copy(mode = mode), JavaRegexRunner, { true })
                    assertEquals(2L, result.count)
                    val actual = ByteArray(result.snapshot.size.toInt()).also { result.snapshot.readFully(0, it) }
                    assertArrayEquals(fake + TextEncoding.encode("Y\n", cs) + fake + TextEncoding.encode("Y", cs), actual)
                }
                assertThrows(IllegalArgumentException::class.java) {
                    BatchReplace.prepare(doc.snapshot(), doc.batchBuilder(), cs, 0, request.copy(start = 1), JavaRegexRunner, { true })
                }
            }
        }
    }
    @Test fun `reverse decoded literal handles surrogate pairs overlaps and matches across windows`() {
        for ((name, needle) in listOf("GB18030" to "😀😀", "GBK" to "中文", "windows-1252" to "éé")) {
            val cs = Charset.forName(name)
            val text = "a".repeat(16381) + needle.repeat(3)
            val bytes = TextEncoding.encode(text, cs)
            EditSpool(temp.root).use { spool ->
                val doc = ByteDocument(Reader(bytes), spool)
                val hit = TextSearch.find(doc.snapshot(), cs, 0, ReplaceRequest(needle, "z"), doc.size, true)!!
                assertEquals(bytes.size - TextEncoding.encode(needle, cs).size.toLong(), hit.start)
                val result = BatchReplace.prepare(doc.snapshot(), doc.batchBuilder(), cs, 0, ReplaceRequest(needle, "z"), JavaRegexRunner, { true })
                assertEquals(3L, result.count)
            }
        }
        EditSpool(temp.root).use { spool ->
            val cs = Charset.forName("GBK"); val doc = ByteDocument(Reader("aaaa".toByteArray()), spool)
            assertEquals(1L, TextSearch.find(doc.snapshot(), cs, 0, ReplaceRequest("aa", ""), 3, true)!!.start)
        }
    }
    @Test fun `ambiguous GB prefixes survive edits and repeated seeks without another prefix read`() {
        for (name in listOf("GBK", "GB18030")) {
            val cs = Charset.forName(name)
            val pattern = if (name == "GBK") byteArrayOf(0x81.toByte(), 0x81.toByte()) else TextEncoding.encode("\u0080", cs)
            val source = Reader(ByteArray(2 * 1024 * 1024) { pattern[it % pattern.size] })
            val first = TextEncoding.align(source, source.size - 1, cs)
            val initialReads = source.readBytes
            assertEquals(source.size, first)
            assertTrue(source.readBytes >= source.size - 1)
            source.readBytes = 0
            EditSpool(temp.root).use { spool ->
                val doc = ByteDocument(source, spool); doc.replace(0, 0, byteArrayOf(65))
                assertEquals(1024 * 1024L + 1, TextEncoding.align(doc.snapshot(), 1024 * 1024L, cs))
                assertTrue(source.readBytes.toString(), source.readBytes <= 65536)
                println("LEGACY_BOUNDARY charset=$name first_seek_bytes=$initialReads reused_seek_bytes=${source.readBytes} fixture_bytes=${source.size}")
                assertTrue(doc.undo())
                assertEquals(1024 * 1024L, TextEncoding.align(doc.snapshot(), 1024 * 1024L - 1, cs))
            }
        }
    }
    @Test fun `line index scans seed character transitions for ambiguous original blocks without another prefix read`() {
        val cs = Charset.forName("GB18030")
        val source = Reader(ByteArray(2 * 1024 * 1024) { 0x81.toByte() })
        val index = LineIndex(cs, source)
        while (!index.scanStep()) {}
        source.readBytes = 0
        assertEquals(source.size, TextEncoding.align(source, source.size - 1, cs))
        assertTrue(source.readBytes.toString(), source.readBytes <= 65538)
    }
    @Test fun `legacy boundary scanning is cancellable and malformed EOF cannot be silently trimmed`() {
        val cs = Charset.forName("GB18030")
        for (bytes in listOf(byteArrayOf(0x81.toByte()), byteArrayOf(0x81.toByte(), 0x30), byteArrayOf(0x81.toByte(), 0x30, 0x81.toByte()))) {
            assertThrows(java.nio.charset.CharacterCodingException::class.java) { TextWindow.load(Reader(bytes), 0, cs, 0, ::strict) }
        }
        val source = Reader(ByteArray(1024 * 1024) { 0x81.toByte() }); var checks = 0
        assertThrows(java.io.InterruptedIOException::class.java) {
            TextEncoding.align(source, source.size - 1, cs) { ++checks < 3 }
        }
        assertTrue(source.readBytes <= 2 * 65536)
        assertThrows(java.nio.charset.CharacterCodingException::class.java) { TextWindow.fromText(0, "😀", Charset.forName("GBK")) }
        assertThrows(java.nio.charset.CharacterCodingException::class.java) { TextWindow.fromText(0, "中", Charset.forName("windows-1252")) }
    }
}
