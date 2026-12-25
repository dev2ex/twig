package com.twig.core.edit

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.Charset

class UnicodeDocumentTest {
    @get:Rule val temp = TemporaryFolder()
    private fun spool() = EditSpool(temp.root)
    private fun bytes(source: ByteReader) = ByteArray(source.size.toInt()).also { source.readFully(0, it) }

    @Test fun `stateful and legacy encodings round trip a Unicode rope across display pages`() {
        for (name in listOf("UTF-8", "UTF-16LE", "UTF-16BE", "GBK", "GB18030", "Big5", "Shift_JIS", "ISO-2022-JP", "windows-1252")) {
            val cs = Charset.forName(name)
            val text = (if (name == "windows-1252") "café\r\n" else "日本\r\n").repeat(3000)
            spool().use { additions ->
                val doc = ByteDocument(UnicodeDocument.source(text), additions)
                doc.replace(4, 0, TextEncoding.encode("!", UnicodeDocument.charset))
                val expected = text.substring(0, 2) + "!" + text.substring(2)
                assertArrayEquals(name, TextEncoding.encode(expected, cs), UnicodeDocument.encode(doc.snapshot(), cs, byteArrayOf()))
                assertTrue(doc.undo())
                assertArrayEquals(TextEncoding.encode(text, cs), UnicodeDocument.encode(doc.snapshot(), cs, byteArrayOf()))
            }
        }
    }
    @Test fun `encoded plans retain fixed changes append truncate and common tails`() {
        val cases = listOf("abcdEfghIj" to SaveKind.OVERWRITE, "abcdefghij++" to SaveKind.APPEND,
            "abcdef" to SaveKind.TRUNCATE, "abc++defghij" to SaveKind.REWRITE)
        for ((next, kind) in cases) spool().use { additions ->
            val before = ByteDocument(MemoryBytes("abcdefghij".toByteArray()), additions).snapshot()
            val after = UnicodeDocument.encodedSnapshot(before, next.toByteArray(), additions)
            assertArrayEquals(next.toByteArray(), bytes(after))
            val plan = SavePlan.between(before, after)
            assertEquals(kind, plan.kind)
            if (kind == SaveKind.OVERWRITE) {
                assertEquals(listOf(WriteRange(4, 1), WriteRange(8, 1)), plan.ranges)
            }
        }
    }
    @Test fun `BOM and CRLF survive output while unmappable content fails before mutation`() {
        spool().use { additions ->
            val doc = ByteDocument(UnicodeDocument.source("café\r\n"), additions)
            val bom = byteArrayOf(-17, -69, -65)
            assertArrayEquals(bom + "café\r\n".toByteArray(), UnicodeDocument.encode(doc.snapshot(), Charsets.UTF_8, bom))
            doc.replace(doc.size, 0, TextEncoding.encode("😀", UnicodeDocument.charset))
            val snapshot = bytes(doc.snapshot())
            try { UnicodeDocument.encode(doc.snapshot(), Charset.forName("windows-1252"), byteArrayOf()); fail() }
            catch (_: java.nio.charset.CharacterCodingException) { }
            assertArrayEquals(snapshot, bytes(doc.snapshot()))
        }
    }
    @Test fun `clipboard limit counts UTF8 bytes and stops reading a huge selection early`() {
        val payload = "中".repeat(EditorLimits.CLIPBOARD_BYTES / 3)
        assertEquals(payload, UnicodeDocument.selectedText(UnicodeDocument.source(payload), 0, payload.length * 2L, UnicodeDocument.charset))
        var read = 0L
        val source = object : ByteReader {
            override val size = 10_000_000L
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                read += length
                java.util.Arrays.fill(buffer, offset, offset + length, 'a'.code.toByte()); return length
            }
        }
        try { UnicodeDocument.selectedText(source, 0, source.size, Charsets.UTF_8); fail() }
        catch (_: IllegalArgumentException) { }
        assertTrue(read < 512 * 1024)
    }
    @Test fun `discard restores saved Unicode content after saving without resetting undo`() {
        spool().use { additions ->
            val doc = ByteDocument(UnicodeDocument.source("first"), additions)
            doc.replace(0, 10, TextEncoding.encode("saved", UnicodeDocument.charset))
            doc.markSaved(doc.snapshot())
            assertTrue(doc.undo()); assertTrue(doc.dirty)
            doc.discardChanges()
            assertFalse(doc.dirty)
            assertEquals("saved", String(bytes(doc.snapshot()), UnicodeDocument.charset))
        }
    }
}
