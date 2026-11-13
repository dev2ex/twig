package com.twig.core.edit

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import kotlin.random.Random

class ByteDocumentTest {
    @get:Rule val temp = TemporaryFolder()
    private fun reader(bytes: ByteArray) = object : ByteReader {
        override val size = bytes.size.toLong()
        override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            if (position == size) return -1
            val n = minOf(length, bytes.size - position.toInt())
            bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + n)
            return n
        }
    }
    private fun ByteReader.bytes() = ByteArray(size.toInt()).also { readFully(0, it) }

    @Test fun `conflicting retention discards only unverified ranges`() {
        val bytes = "original".toByteArray()
        EditSpool(temp.root).use { spool ->
            val original = PreservedReader(reader(bytes), spool)
            original.preserve(0, 4); original.checkpoint()
            bytes.fill('X'.code.toByte())
            original.preserve(4, 4) // Captured while the source was changing.
            original.invalidateUnverified()
            original.fallbackAvailable = { _, _ -> false }
            assertTrue(original.available(0, 4) { _, _ -> false })
            assertFalse(original.available(0, 8) { _, _ -> false })
            assertEquals(listOf(WriteRange(0, 4)), original.retainedRanges(0, 8) { _, _ -> emptyList() })
            val retained = ByteArray(4); original.readFully(0, retained)
            assertEquals("orig", String(retained))
            try { original.readFully(4, ByteArray(4)); fail() } catch (_: IllegalStateException) { }
        }
    }

    @Test fun `random edits and undo match an independent flat reference`() {
        EditSpool(temp.root).use { spool ->
            val random = Random(493)
            var expected = ByteArray(1000) { it.toByte() }
            val doc = ByteDocument(reader(expected), spool, 10000)
            val history = ArrayList<ByteArray>()
            repeat(5000) {
                val start = random.nextInt(expected.size + 1)
                val remove = random.nextInt(minOf(80, expected.size - start) + 1)
                val add = random.nextBytes(random.nextInt(60))
                if (remove == 0 && add.isEmpty()) return@repeat
                history.add(expected)
                expected = expected.copyOfRange(0, start) + add + expected.copyOfRange(start + remove, expected.size)
                doc.replace(start.toLong(), remove.toLong(), add)
                assertArrayEquals(expected, doc.snapshot().bytes())
                checkTree(doc.snapshot().root)
            }
            for (i in history.indices.reversed()) {
                assertTrue(doc.undo()); assertArrayEquals(history[i], doc.snapshot().bytes())
            }
            assertFalse(doc.dirty)
            assertFalse(doc.undo())
            repeat(history.size) { assertTrue(doc.redo()) }
            assertArrayEquals(expected, doc.snapshot().bytes())
        }
    }

    private fun checkTree(node: PieceNode?): Long {
        if (node == null) return 0
        if (node.piece != null) { assertEquals(node.piece.length, node.size); return node.size }
        assertTrue(kotlin.math.abs(node.left!!.height - node.right!!.height) <= 1)
        assertEquals(node.size, checkTree(node.left) + checkTree(node.right))
        return node.size
    }

    @Test fun `eight gigabyte document edits do not read the original`() {
        var reads = 0
        val huge = object : ByteReader {
            override val size = 8L * 1024 * 1024 * 1024
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                reads++; repeat(length) { buffer[offset + it] = ((position + it) % 251).toByte() }; return length
            }
        }
        EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(huge, spool)
            doc.replace(huge.size - 3, 1, byteArrayOf(7, 8))
            val plan = SavePlan.between(doc.savedSnapshot(), doc.snapshot())
            assertEquals(0, reads)
            assertEquals(4, plan.writeBytes)
            assertEquals(huge.size - 3, plan.ranges.single().start)
            assertArrayEquals(byteArrayOf(7, 8, ((huge.size - 2) % 251).toByte(), ((huge.size - 1) % 251).toByte()),
                ByteArray(4).also { doc.snapshot().readFully(huge.size - 3, it) })
            assertEquals(1, reads)
        }
    }

    @Test fun `ten thousand adjacent keystrokes coalesce instead of creating ten thousand pieces`() {
        EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(reader(byteArrayOf(42)), spool)
            repeat(10000) { doc.replace(doc.size, 0, byteArrayOf(65)) }
            assertEquals(2, doc.snapshot().pieces().count())
            assertEquals(10001, doc.size)
        }
    }

    @Test fun `save plan distinguishes five strategies and skips unchanged middle`() {
        fun plan(edit: (ByteDocument) -> Unit): SavePlan = EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(reader(ByteArray(1000)), spool)
            edit(doc); SavePlan.between(doc.savedSnapshot(), doc.snapshot())
        }
        assertEquals(SaveKind.UNCHANGED, plan {}.kind)
        assertEquals(SaveKind.OVERWRITE, plan { it.replace(4, 2, byteArrayOf(1, 2)) }.kind)
        assertEquals(SaveKind.APPEND, plan { it.replace(1000, 0, byteArrayOf(1, 2)) }.kind)
        val truncate = plan { it.replace(900, 100, byteArrayOf()) }
        assertEquals(SaveKind.TRUNCATE, truncate.kind); assertEquals(0, truncate.writeBytes)
        val tail = plan { it.replace(900, 0, byteArrayOf(1, 2)) }
        assertEquals(SaveKind.REWRITE, tail.kind); assertEquals(102, tail.writeBytes)
        val combined = plan { it.replace(4, 2, byteArrayOf(1, 2)); it.replace(990, 0, byteArrayOf(3)) }
        assertEquals(listOf(WriteRange(4, 2), WriteRange(990, 11)), combined.ranges)
    }

    @Test fun `opposite length changes do not make the shifted middle unchanged`() {
        EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(reader(ByteArray(1000)), spool)
            doc.replace(10, 0, byteArrayOf(1, 2)); doc.replace(500, 2, byteArrayOf())
            val p = SavePlan.between(doc.savedSnapshot(), doc.snapshot())
            assertEquals(1000, p.newSize)
            assertEquals(listOf(WriteRange(10, 490)), p.ranges)
        }
    }

    @Test fun `short source read fails rather than padding with zeros`() {
        val source = object : ByteReader {
            override val size = 20L
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int) = 0
        }
        EditSpool(temp.root).use { spool ->
            val doc = ByteDocument(source, spool)
            assertThrows(java.io.EOFException::class.java) { doc.snapshot().bytes() }
        }
    }

    private class Target(bytes: ByteArray) : EditTarget {
        var data = bytes.copyOf()
        var generation = 0
        val writes = ArrayList<WriteRange>()
        var failAt = Long.MAX_VALUE
        var maxWrite = Int.MAX_VALUE
        var failSync = false
        var failTruncate = false
        var failRead = false
        var zeroWrite = false
        override val size: Long get() = data.size.toLong()
        override fun stamp() = "$generation:${data.size}"
        override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            if (failRead) throw IOException("Injected read failure")
            if (position >= data.size) return -1
            val count = minOf(length, data.size - position.toInt())
            data.copyInto(buffer, offset, position.toInt(), position.toInt() + count); return count
        }
        override fun write(position: Long, bytes: ByteArray, offset: Int, length: Int): Int {
            if (zeroWrite) return 0
            if (position >= failAt) throw IOException("Injected write failure")
            val count = minOf(length, maxWrite, (failAt - position).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            if (position + count > data.size) data = data.copyOf((position + count).toInt())
            bytes.copyInto(data, position.toInt(), offset, offset + count)
            writes.add(WriteRange(position, count.toLong())); generation++; return count
        }
        override fun truncate(length: Long) {
            if (failTruncate) throw IOException("Injected truncate failure")
            data = data.copyOf(length.toInt()); generation++
        }
        override fun sync() { if (failSync) throw IOException("Injected sync failure") }
        override fun close() {}
    }

    @Test fun `partial writes are completed and old snapshots survive repeated saves and undo`() {
        val original = ByteArray(1000) { it.toByte() }
        val target = Target(original); target.maxWrite = 3
        EditSpool(temp.root).use { additions -> EditSpool(temp.root).use { history ->
            val retained = PreservedReader(target, history)
            val doc = ByteDocument(retained, additions)
            val initial = doc.snapshot()
            fun save() {
                val snapshot = doc.snapshot()
                InPlaceSave.save(target, retained, snapshot, SavePlan.between(doc.savedSnapshot(), snapshot), target.stamp(), temp.root)
                assertArrayEquals(snapshot.bytes(), target.data)
                doc.markSaved(snapshot)
            }
            doc.replace(10, 2, byteArrayOf(1, 2)); doc.replace(990, 1, byteArrayOf(4, 5))
            save()
            assertEquals(13, target.writes.sumOf { it.length })
            assertArrayEquals(original, initial.bytes())
            doc.replace(2, 0, byteArrayOf(8, 9, 10)); save()
            assertArrayEquals(original, initial.bytes())
            assertTrue(doc.undo()); save()
            assertTrue(doc.undo()); assertTrue(doc.undo()); save()
            assertArrayEquals(original, target.data)
        } }
    }

    @Test fun `append and truncate keep earlier bytes untouched`() {
        val target = Target(ByteArray(1000) { it.toByte() })
        EditSpool(temp.root).use { add -> EditSpool(temp.root).use { history ->
            val retained = PreservedReader(target, history); val doc = ByteDocument(retained, add)
            doc.replace(1000, 0, byteArrayOf(3, 4))
            var snap = doc.snapshot()
            InPlaceSave.save(target, retained, snap, SavePlan.between(doc.savedSnapshot(), snap), target.stamp(), temp.root)
            doc.markSaved(snap)
            assertEquals(listOf(WriteRange(1000, 2)), target.writes)
            target.writes.clear(); doc.replace(900, 102, byteArrayOf()); snap = doc.snapshot()
            InPlaceSave.save(target, retained, snap, SavePlan.between(doc.savedSnapshot(), snap), target.stamp(), temp.root)
            assertEquals(900, target.size); assertTrue(target.writes.isEmpty())
            assertTrue(doc.undo()); assertEquals(1002, doc.size)
        } }
    }

    @Test fun `failed save retains complete edited document and exposes partial target`() {
        val target = Target(ByteArray(1000) { it.toByte() })
        EditSpool(temp.root).use { add -> EditSpool(temp.root).use { history ->
            val retained = PreservedReader(target, history); val doc = ByteDocument(retained, add)
            doc.replace(20, 0, ByteArray(50) { 7 })
            val snap = doc.snapshot(); val wanted = snap.bytes()
            target.failAt = 60
            assertThrows(InPlaceSave.PartialSave::class.java) {
                InPlaceSave.save(target, retained, snap, SavePlan.between(doc.savedSnapshot(), snap), target.stamp(), temp.root)
            }
            assertArrayEquals(wanted, snap.bytes()); assertTrue(doc.dirty)
            assertFalse(wanted.contentEquals(target.data))
        } }
    }

    @Test fun `conflict cancellation and sync failure never report success`() {
        val target = Target(ByteArray(100))
        EditSpool(temp.root).use { add -> EditSpool(temp.root).use { history ->
            val retained = PreservedReader(target, history); val doc = ByteDocument(retained, add)
            doc.replace(10, 1, byteArrayOf(9)); val snap = doc.snapshot()
            val plan = SavePlan.between(doc.savedSnapshot(), snap)
            assertThrows(IllegalStateException::class.java) { InPlaceSave.save(target, retained, snap, plan, "stale", temp.root) }
            assertTrue(target.writes.isEmpty())
            assertThrows(java.io.InterruptedIOException::class.java) {
                InPlaceSave.save(target, retained, snap, plan, target.stamp(), temp.root) { false }
            }
            assertTrue(target.writes.isEmpty())
            target.failSync = true
            assertThrows(InPlaceSave.PartialSave::class.java) {
                InPlaceSave.save(target, retained, snap, plan, target.stamp(), temp.root)
            }
        } }
    }

    @Test fun `random structural edits save exactly and leave all old snapshots readable`() {
        val target = Target(ByteArray(500) { it.toByte() })
        val random = Random(782)
        EditSpool(temp.root).use { add -> EditSpool(temp.root).use { history ->
            val retained = PreservedReader(target, history); val doc = ByteDocument(retained, add)
            val snapshots = ArrayList<Pair<ByteSnapshot, ByteArray>>()
            repeat(150) {
                repeat(8) {
                    val start = random.nextLong(doc.size + 1)
                    val delete = random.nextLong(minOf(30, doc.size - start) + 1)
                    doc.replace(start, delete, random.nextBytes(random.nextInt(35)))
                }
                val snap = doc.snapshot(); val bytes = snap.bytes()
                InPlaceSave.save(target, retained, snap, SavePlan.between(doc.savedSnapshot(), snap), target.stamp(), temp.root)
                assertArrayEquals(bytes, target.data)
                doc.markSaved(snap); assertFalse(doc.dirty)
                snapshots.add(snap to bytes)
                for ((previous, expected) in snapshots) assertArrayEquals(expected, previous.bytes())
            }
        } }
    }

    @Test fun `preparation read failure leaves target untouched`() {
        val target = Target(ByteArray(100) { it.toByte() })
        val bytes = target.data.copyOf()
        EditSpool(temp.root).use { add -> EditSpool(temp.root).use { history ->
            val retained = PreservedReader(target, history); val doc = ByteDocument(retained, add)
            doc.replace(10, 0, byteArrayOf(1))
            val snapshot = doc.snapshot(); target.failRead = true
            assertThrows(IOException::class.java) {
                InPlaceSave.save(target, retained, snapshot, SavePlan.between(doc.savedSnapshot(), snapshot), target.stamp(), temp.root)
            }
            assertTrue(target.writes.isEmpty()); assertArrayEquals(bytes, target.data)
        } }
    }

    @Test fun `zero progress and truncate failures preserve the complete desired version`() {
        for (truncateFailure in listOf(true, false)) {
            val target = Target(ByteArray(100) { it.toByte() })
            EditSpool(temp.root).use { add -> EditSpool(temp.root).use { history ->
                val retained = PreservedReader(target, history); val doc = ByteDocument(retained, add)
                doc.replace(10, 1, byteArrayOf(1, 2, 3))
                val snapshot = doc.snapshot(); val wanted = snapshot.bytes()
                target.failTruncate = truncateFailure; target.zeroWrite = !truncateFailure
                assertThrows(InPlaceSave.PartialSave::class.java) {
                    InPlaceSave.save(target, retained, snapshot, SavePlan.between(doc.savedSnapshot(), snapshot), target.stamp(), temp.root)
                }
                assertArrayEquals(wanted, snapshot.bytes())
            } }
        }
    }
}
