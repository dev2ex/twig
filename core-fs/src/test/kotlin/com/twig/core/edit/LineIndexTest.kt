package com.twig.core.edit

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.random.Random

class LineIndexTest {
    @get:Rule val temp = TemporaryFolder()
    private class Reader(val bytes: ByteArray) : ByteReader {
        var readBytes = 0L
        override val size get() = bytes.size.toLong()
        override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            val count = minOf(length.toLong(), size - position).toInt()
            if (count == 0) return -1
            bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
            readBytes += count
            return count
        }
    }
    private fun locate(index: LineIndex, doc: ByteDocument, at: Long, bom: Int = 0): LineIndex.Location {
        repeat(1000) {
            val location = index.locate(doc.snapshot(), at, bom)
            if (!location.pending) return location
        }
        error("Line query did not converge")
    }
    @Test fun `known total count including partial final block needs no IO`() {
        val source = Reader(("line\n".repeat(20000)).toByteArray())
        EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(source, spool); val index = LineIndex(Charsets.UTF_8, source)
            assertNull(index.locate(doc.snapshot(), doc.size, 0, readBudget = 0, readLineStart = false).number)
            index.observe(source, 0, source.bytes)
            val total = index.locate(doc.snapshot(), doc.size, 0, readBudget = 0, readLineStart = false)
            assertEquals(20001L, total.number)
            assertFalse(total.pending)
            assertEquals(0L, source.readBytes)
        }
    }
    @Test fun `unknown eight GiB prefix does not read or infer line numbers from an isolated tail`() {
        val source = object : ByteReader {
            override val size = 8L * 1024 * 1024 * 1024
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int = error("Unexpected prefix download")
        }
        EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(source, spool); val index = LineIndex(Charsets.UTF_8, source)
            index.observe(source, source.size - LineIndex.BLOCK_BYTES, ByteArray(LineIndex.BLOCK_BYTES) { 10 })
            val location = locate(index, doc, source.size)
            assertNull(location.number); assertFalse(location.pending)
            assertEquals(1L, locate(index, doc, 0).number)
            doc.replace(0, 0, "a\n".toByteArray())
            assertNull(locate(index, doc, doc.size).number)
            assertEquals(2L, locate(index, doc, 2).number)
        }
    }
    @Test fun `observed pages become accurate only when the prefix is complete without rereading full pages`() {
        val source = Reader(ByteArray(4 * LineIndex.BLOCK_BYTES) { if (it % 17 == 0) 10 else 120 })
        EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(source, spool); val index = LineIndex(Charsets.UTF_8, source)
            fun observe(block: Int) = index.observe(source, block * LineIndex.BLOCK_BYTES.toLong(),
                source.bytes.copyOfRange(block * LineIndex.BLOCK_BYTES, (block + 1) * LineIndex.BLOCK_BYTES))
            observe(3); observe(0); observe(2)
            assertNull(locate(index, doc, source.size).number)
            assertEquals(0, source.readBytes)
            observe(1)
            assertTrue(index.scanStep()) // Known contiguous pages skip in one turn, without IO.
            assertEquals(0, source.readBytes)
            assertEquals(source.bytes.count { it == 10.toByte() }.toLong() + 1, locate(index, doc, source.size).number)
            // Only the preceding character is inspected; block counts need no prefix rescan.
            assertEquals(1, source.readBytes)
        }
    }
    @Test fun `UTF16 counts code units rather than bytes resembling LF and empty files have one line`() {
        for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            EditSpool(temp.root).use { spool ->
                val source = Reader("\u0A00\u010A\n\r\n".toByteArray(charset))
                val doc = ByteDocument(source, spool); val index = LineIndex(charset, source)
                assertTrue(index.scanStep())
                assertEquals(3L, locate(index, doc, doc.size).number)
                doc.replace(0, doc.size, byteArrayOf())
                assertEquals(1L, locate(index, doc, 0).number)
            }
        }
    }
    @Test fun `seeded edits undo redo and saved snapshots agree with independent flat Unicode lines`() {
        for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            val bom = if (charset == Charsets.UTF_8) byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte())
                else if (charset == Charsets.UTF_16LE) byteArrayOf(0xff.toByte(), 0xfe.toByte()) else byteArrayOf(0xfe.toByte(), 0xff.toByte())
            var text = "ab\r\n中文😀\nx".repeat(7000)
            val source = Reader(bom + text.toByteArray(charset))
            EditSpool(temp.root).use { spool ->
                val doc = ByteDocument(source, spool); val index = LineIndex(charset, source)
                while (!index.scanStep()) { /* cooperative steps */ }
                val random = Random(8192)
                val history = ArrayList<String>()
                repeat(70) { step ->
                    fun boundary(): Int {
                        var i = random.nextInt(text.length + 1)
                        if (i < text.length && Character.isLowSurrogate(text[i])) i--
                        return i
                    }
                    val a = boundary(); val b = (a + random.nextInt(12)).coerceAtMost(text.length).let {
                        if (it < text.length && Character.isLowSurrogate(text[it])) it + 1 else it
                    }
                    val insert = listOf("", "\n", "\r", "\r\n", "中😀\n", "x")[step % 6]
                    history.add(text)
                    val revision = doc.revision
                    val start = bom.size + text.substring(0, a).toByteArray(charset).size.toLong()
                    doc.replace(start, text.substring(a, b).toByteArray(charset).size.toLong(), insert.toByteArray(charset))
                    text = text.substring(0, a) + insert + text.substring(b)
                    if (step % 9 == 0 && doc.revision != revision) {
                        doc.markSaved(doc.snapshot()); assertTrue(doc.undo())
                        val before = history.last()
                        assertEquals("$charset undo step=$step", before.count { it == '\n' }.toLong() + 1, locate(index, doc, doc.size, bom.size).number)
                        assertTrue(doc.redo()); assertFalse(doc.dirty)
                    }
                    repeat(8) {
                        val at = boundary()
                        val byte = bom.size + text.substring(0, at).toByteArray(charset).size.toLong()
                        val location = locate(index, doc, byte, bom.size)
                        assertEquals("$charset step=$step at=$at", text.substring(0, at).count { it == '\n' }.toLong() + 1, location.number)
                        assertEquals(at == 0 || text[at - 1] == '\n', location.startsLine)
                    }
                }
            }
        }
    }
    @Test fun `splitting CRLF at a source block or piece boundary counts LF once`() {
        val text = "a".repeat(LineIndex.BLOCK_BYTES - 1) + "\r\nlast\n"
        val source = Reader(text.toByteArray())
        EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(source, spool); val index = LineIndex(Charsets.UTF_8, source)
            while (!index.scanStep()) {}
            val lf = LineIndex.BLOCK_BYTES.toLong()
            assertEquals(1L, locate(index, doc, lf).number)
            assertFalse(locate(index, doc, lf).startsLine)
            assertEquals(2L, locate(index, doc, lf + 1).number)
            doc.replace(lf, 0, "\n".toByteArray())
            assertEquals(3L, locate(index, doc, lf + 2).number)
            doc.replace(lf - 1, 2, byteArrayOf())
            assertEquals(2L, locate(index, doc, lf).number)
            assertTrue(doc.undo()); assertEquals(4L, locate(index, doc, doc.size).number)
        }
    }
    @Test fun `batch replacement and append growth reuse source summaries and historical roots`() {
        val source = Reader("a\n".repeat(100000).toByteArray())
        EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(source, spool); val index = LineIndex(Charsets.UTF_8, source)
            while (!index.scanStep()) {}
            assertEquals(100001L, locate(index, doc, doc.size).number)
            val result = BatchReplace.prepare(doc.snapshot(), doc.batchBuilder(), Charsets.UTF_8, 0,
                ReplaceRequest("a", "b\nc"), JavaRegexRunner, { true })
            assertTrue(doc.commitBatch(doc.revision, result.snapshot))
            assertEquals(200001L, locate(index, doc, doc.size).number)
            repeat(30) {
                doc.replace(doc.size, 0, "\r\n中".toByteArray())
                assertEquals(200002L + it, locate(index, doc, doc.size).number)
            }
            repeat(30) { assertTrue(doc.undo()) }
            assertEquals(200001L, locate(index, doc, doc.size).number)
            assertTrue(doc.undo()); assertEquals(100001L, locate(index, doc, doc.size).number)
        }
    }
    @Test fun `editing near BOF queries EOF with bounded reads instead of rescanning the file`() {
        val source = Reader("a\n".repeat(8 * 1024 * 1024).toByteArray())
        EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(source, spool); val index = LineIndex(Charsets.UTF_8, source)
            while (!index.scanStep()) {}
            val first = locate(index, doc, doc.size).number!!
            source.readBytes = 0
            doc.replace(1, 0, "\n\n".toByteArray())
            assertEquals(first + 2, locate(index, doc, doc.size).number)
            assertTrue("Head edit must not rescan the original", source.readBytes <= 2 * LineIndex.BLOCK_BYTES + 1)
            val bytes = source.readBytes
            source.readBytes = 0
            assertEquals(first + 2, locate(index, doc, doc.size).number)
            assertEquals(1, source.readBytes)
            val cached = source.readBytes
            source.readBytes = 0
            val snapshot = doc.snapshot(); val buffer = ByteArray(65536)
            var at = 0L; var baseline = 1L
            while (at < snapshot.size) {
                val count = minOf(buffer.size.toLong(), snapshot.size - at).toInt()
                snapshot.readFully(at, buffer, 0, count)
                for (i in 0 until count) if (buffer[i] == 10.toByte()) baseline++
                at += count
            }
            assertEquals(first + 2, baseline)
            assertEquals(source.size, source.readBytes)
            println("LINE_INDEX head_edit_original_bytes=$bytes cached_query_bytes=$cached full_rescan_bytes=${source.readBytes}")
        }
    }

    @Test fun `jump skips indexed blocks and stops at the target`() {
        val n = LineIndex.BLOCK_BYTES
        val source = Reader(ByteArray(n * 5) { 10 })
        EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(source, spool)
            val index = LineIndex(Charsets.UTF_8, source)
            val target = 3L * n + 2
            assertEquals(LineIndex.Jump.NeedsScan, index.lineStart(doc.snapshot(), 0, target, false))
            assertEquals(LineIndex.Jump.Cancelled, index.lineStart(doc.snapshot(), 0, target) { it <= n })
            assertEquals(n.toLong(), source.readBytes)
            assertEquals(LineIndex.Jump.Found(target - 1), index.lineStart(doc.snapshot(), 0, target))
            assertEquals(4L * n, source.readBytes)
            assertEquals(LineIndex.Jump.Found(target - 1), index.lineStart(doc.snapshot(), 0, target, false))
            assertEquals(5L * n, source.readBytes)
        }
    }

    @Test fun `jump respects BOM edits CRLF and trailing empty line`() {
        for (charset in listOf(Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            val source = Reader("\uFEFF中\r\nb\n".toByteArray(charset))
            EditSpool(temp.root).use { spool ->
                val doc = ByteDocument(source, spool)
                val index = LineIndex(charset, source)
                doc.replace(2, 0, "x\n".toByteArray(charset))
                listOf(2L, 6L, 12L, 16L).forEachIndexed { i, offset ->
                    assertEquals(LineIndex.Jump.Found(offset), index.lineStart(doc.snapshot(), 2, i + 1L))
                }
                assertEquals(LineIndex.Jump.PastEnd(4), index.lineStart(doc.snapshot(), 2, Long.MAX_VALUE))
            }
        }
    }
}
