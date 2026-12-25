package com.twig.app.ui.hex

import com.twig.core.edit.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HexDocumentChangesTest {
    @get:Rule val temp = TemporaryFolder()
    private fun read(snapshot: ByteSnapshot, at: Long, count: Int) = ByteArray(count).also { snapshot.readFully(at, it) }
    private fun flags(document: ByteDocument): ByteArray {
        val current = document.snapshot()
        return HexDocumentChanges(document.savedSnapshot(), current).kinds(0, read(current, 0, current.size.toInt()), ::read)
            .let { if (it.isEmpty()) ByteArray(current.size.toInt()) else it }
    }
    @Test fun `modified added and shifted original bytes are classified against the saved snapshot`() {
        EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(MemoryBytes("abcdefgh".toByteArray()), spool)
            doc.replace(2, 1, "X".toByteArray())
            assertArrayEquals(byteArrayOf(0, 0, 3, 0, 0, 0, 0, 0), flags(doc))
            doc.replace(4, 0, "YZ".toByteArray())
            assertArrayEquals(byteArrayOf(0, 0, 3, 0, 1, 1, 0, 0, 0, 0), flags(doc))
            doc.replace(7, 1, byteArrayOf())
            assertArrayEquals(byteArrayOf(0, 0, 3, 0, 1, 1, 0, 0, 0), flags(doc))
            assertTrue(doc.undo())
            assertArrayEquals(byteArrayOf(0, 0, 3, 0, 1, 1, 0, 0, 0, 0), flags(doc))
            assertTrue(doc.redo())
            assertArrayEquals(byteArrayOf(0, 0, 3, 0, 1, 1, 0, 0, 0), flags(doc))
        }
    }
    @Test fun `deletions have no display markers and restored bytes lose their marks`() {
        EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(MemoryBytes("abcdefgh".toByteArray()), spool)
            doc.replace(2, 3, byteArrayOf())
            assertTrue(flags(doc).all { it == HexEditDiff.SAME })
            doc.undo()
            doc.replace(0, 8, "abcdefgh".toByteArray())
            assertTrue(flags(doc).all { it == HexEditDiff.SAME })
        }
    }
    @Test fun `saving resets the baseline and undo through a save is still compared correctly`() {
        EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(MemoryBytes("abcdefgh".toByteArray()), spool)
            doc.replace(2, 1, "X".toByteArray())
            doc.markSaved(doc.snapshot())
            assertTrue(flags(doc).all { it == HexEditDiff.SAME })
            doc.replace(4, 0, "YZ".toByteArray())
            assertArrayEquals(byteArrayOf(0, 0, 0, 0, 1, 1, 0, 0, 0, 0), flags(doc))
            doc.undo(); doc.undo()
            assertArrayEquals(byteArrayOf(0, 0, 3, 0, 0, 0, 0, 0), flags(doc))
        }
    }
    @Test fun `opening a changed large document never scans its unchanged original`() {
        var reads = 0
        val original = object : ByteReader {
            override val size = 1L shl 40
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                reads++; buffer.fill(0, offset, offset + length); return length
            }
        }
        EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(original, spool)
            doc.replace(1L shl 39, 0, byteArrayOf(1, 2, 3))
            val map = HexDocumentChanges(doc.savedSnapshot(), doc.snapshot())
            assertEquals(0, reads)
            assertTrue(map.kinds(0, ByteArray(32)) { _, _, _ -> error("Unchanged data must not be read") }.isEmpty())
            assertArrayEquals(byteArrayOf(1, 1, 1), map.kinds(1L shl 39, byteArrayOf(1, 2, 3)) { _, _, _ -> error("Insertion must not read the old file") })
            assertEquals(0, reads)
        }
    }
    @Test fun `only changed blocks intersecting the viewport are read and cached`() {
        EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(MemoryBytes(ByteArray(200_000)), spool)
            doc.replace(100, 3, byteArrayOf(1, 2, 3))
            doc.replace(150_000, 3, byteArrayOf(4, 5, 6))
            val current = doc.snapshot()
            val map = HexDocumentChanges(doc.savedSnapshot(), current)
            val requests = ArrayList<Pair<Long, Int>>()
            val visible = read(current, 90, 30)
            fun probe() = map.kinds(90, visible) { snapshot, at, count -> requests.add(at to count); read(snapshot, at, count) }
            assertEquals(3, probe().count { it == HexEditDiff.MODIFIED })
            assertEquals(listOf(100L to 3), requests)
            probe()
            assertEquals(1, requests.size)
        }
    }
    @Test fun `large inherited replacements compare only the visible bytes`() {
        EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(MemoryBytes(ByteArray(200_000)), spool)
            doc.replace(0, 200_000, ByteArray(210_000) { 1 })
            val current = doc.snapshot()
            val map = HexDocumentChanges(doc.savedSnapshot(), current)
            val reads = ArrayList<Int>()
            val kinds = map.kinds(199_990, ByteArray(30) { 1 }) { snapshot, at, count -> reads.add(count); read(snapshot, at, count) }
            assertEquals(10, kinds.count { it == HexEditDiff.MODIFIED })
            assertEquals(20, kinds.count { it == HexEditDiff.ADDED })
            assertEquals(listOf(10), reads)
        }
    }
}
