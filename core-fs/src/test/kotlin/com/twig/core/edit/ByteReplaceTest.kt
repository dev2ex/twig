package com.twig.core.edit

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InterruptedIOException
import java.nio.file.Files
import kotlin.random.Random

class ByteReplaceTest {
    private fun withDocument(bytes: ByteArray, block: (ByteDocument, EditSpool) -> Unit) {
        val dir = Files.createTempDirectory("hex-replace-test").toFile()
        try { EditSpool(dir).use { block(ByteDocument(MemoryBytes(bytes), it), it) } }
        finally { dir.deleteRecursively() }
    }
    private fun ByteSnapshot.bytes() = ByteArray(size.toInt()).also { readFully(0, it) }
    private fun prepare(doc: ByteDocument, pattern: ByteArray, replacement: ByteArray,
        spool: EditSpool): ReplaceResult = ByteReplace.prepare(doc.snapshot(), doc.batchBuilder(spool = spool), pattern, replacement)

    @Test fun `cross page and edited piece matches use original nonoverlapping bytes`() {
        val original = ByteArray(65535) + byteArrayOf(-1, 7, -1, 7, -1)
        withDocument(original) { doc, spool ->
            doc.replace(65536, 1, byteArrayOf(7))
            val before = doc.snapshot().bytes()
            val revision = doc.revision
            val result = prepare(doc, byteArrayOf(-1, 7, -1), byteArrayOf(9), spool)
            assertEquals(1L, result.count)
            assertArrayEquals(before, doc.snapshot().bytes())
            doc.commitBatch(revision, result.snapshot)
            assertArrayEquals(ByteArray(65535) + byteArrayOf(9, 7, -1), doc.snapshot().bytes())
            assertTrue(doc.undo()); assertArrayEquals(before, doc.snapshot().bytes())
            assertTrue(doc.redo()); assertArrayEquals(result.snapshot.bytes(), doc.snapshot().bytes())
        }
    }
    @Test fun `dense replacement has no search hit cap and is one undoable edit`() {
        withDocument(ByteArray(200000) { 1 }) { doc, spool ->
            val result = prepare(doc, byteArrayOf(1), byteArrayOf(1, 2), spool)
            assertEquals(200000L, result.count)
            assertTrue(result.snapshot.pieces().count() < 10)
            doc.commitBatch(doc.revision, result.snapshot)
            assertArrayEquals(ByteArray(400000) { if (it % 2 == 0) 1 else 2 }, doc.snapshot().bytes())
            assertTrue(doc.undo()); assertEquals(200000L, doc.size)
            assertFalse(doc.undo())
        }
    }
    @Test fun `random binary replacements agree with a simple reference including deletion`() {
        val random = Random(42)
        repeat(100) {
            val bytes = ByteArray(2000) { random.nextInt(5).toByte() }
            val pattern = ByteArray(random.nextInt(1, 5)) { random.nextInt(5).toByte() }
            val replacement = random.nextBytes(random.nextInt(0, 6))
            val expected = ByteArrayOutputStream()
            var offset = 0
            while (offset < bytes.size) {
                if (offset <= bytes.size - pattern.size && pattern.indices.all { bytes[offset + it] == pattern[it] }) {
                    expected.write(replacement); offset += pattern.size
                } else expected.write(bytes[offset++].toInt())
            }
            withDocument(bytes) { doc, spool ->
                assertArrayEquals(expected.toByteArray(), prepare(doc, pattern, replacement, spool).snapshot.bytes())
            }
        }
    }
    @Test fun `cancelled dense construction leaves document and undo history untouched`() {
        withDocument(ByteArray(200000) { 1 }) { doc, spool ->
            var active = true
            try {
                ByteReplace.prepare(doc.snapshot(), doc.batchBuilder(spool = spool), byteArrayOf(1), byteArrayOf(2),
                    active = { active }, progress = { _, _ -> active = false })
                fail("Expected cancellation")
            } catch (_: InterruptedIOException) { }
            assertEquals(0L, doc.revision)
            assertFalse(doc.dirty); assertFalse(doc.undo())
            assertArrayEquals(ByteArray(200000) { 1 }, doc.snapshot().bytes())
        }
    }
    @Test fun `folded text replacement also changes differently cased identical query bytes`() {
        withDocument("AB ab Ab aB".toByteArray()) { doc, _ ->
            val result = ByteReplace.prepare(doc.snapshot(), doc.batchBuilder(), "ab".toByteArray(), "ab".toByteArray(), fold = true)
            assertEquals(4L, result.count)
            assertArrayEquals("ab ab ab ab".toByteArray(), result.snapshot.bytes())
        }
    }
    @Test fun `range replacement preserves outer bytes and identical replacement is a noop`() {
        withDocument(byteArrayOf(1, 1, 1, 1)) { doc, spool ->
            val result = ByteReplace.prepare(doc.snapshot(), doc.batchBuilder(), byteArrayOf(1), byteArrayOf(), 1, 3)
            assertEquals(2L, result.count); assertArrayEquals(byteArrayOf(1, 1), result.snapshot.bytes())
            assertSame(doc.snapshot().root, prepare(doc, byteArrayOf(1), byteArrayOf(1), spool).snapshot.root)
            assertEquals(0L, prepare(doc, byteArrayOf(9), byteArrayOf(1), spool).count)
        }
    }
    @Test fun `scanning supports long offsets without reading the prefix`() {
        val start = 5L * 1024 * 1024 * 1024
        var reads = 0
        val source = object : ByteReader {
            override val size = start + 4
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                assertTrue(position >= start); reads++
                repeat(length) { buffer[offset + it] = if (position + it == start + 3) 2 else 1 }
                return length
            }
        }
        val hits = ArrayList<Long>()
        ByteSearch.scan(source, byteArrayOf(1, 2), start = start) { hits.add(it); true }
        assertEquals(listOf(start + 2), hits); assertEquals(1, reads)
    }
}
