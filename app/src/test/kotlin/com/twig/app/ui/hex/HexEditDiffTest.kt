package com.twig.app.ui.hex

import org.junit.Assert.*
import org.junit.Test
import java.util.Random
import java.util.concurrent.CancellationException

class HexEditDiffTest {
    private fun flags(value: ByteArray) = value.map {
        when (it) { HexEditDiff.ADDED -> 'A'; HexEditDiff.DELETED -> 'D'; HexEditDiff.MODIFIED -> 'M'; else -> 'S' }
    }.joinToString("")
    private fun compare(old: String, new: String, original: String, edited: String) {
        val diff = HexEditDiff.compare(old.toByteArray(), new.toByteArray())
        assertEquals(original, flags(diff.original))
        assertEquals(edited, flags(diff.edited))
    }
    @Test fun `insertions and deletions leave the shifted suffix unchanged`() {
        compare("abcdef", "abXYcdef", "SSSSSS", "SSAASSSS")
        compare("abXYcdef", "abcdef", "SSDDSSSS", "SSSSSS")
        compare("00000000", "000x00000", "SSSSSSSS", "SSSASSSSS")
        compare("abc", "XYZabc", "SSS", "AAASSS")
        compare("abcXYZ", "abc", "SSSDDD", "SSS")
    }
    @Test fun `replacements and separated changes have distinct classifications`() {
        compare("abcdef", "abXYef", "SSMMSS", "SSMMSS")
        compare("abcDEFghiJKL", "ab+cXYZghi", "SSSMMMSSSDDD", "SSASMMMSSS")
        compare("abcdef", "abXef", "SSMDSS", "SSMSS")
        compare("abXef", "abcdef", "SSMSS", "SSMASS")
    }
    @Test fun `empty and unchanged buffers have exact counts`() {
        val added = HexEditDiff.compare(byteArrayOf(), "abc".toByteArray())
        assertEquals(3, added.added); assertEquals(0, added.deleted); assertEquals(0, added.modified)
        val deleted = HexEditDiff.compare("abc".toByteArray(), byteArrayOf())
        assertEquals(3, deleted.deleted); assertEquals(0, deleted.added)
        compare("abc", "abc", "SSS", "SSS")
        compare("", "", "", "")
    }
    @Test fun `alignment follows matching bytes and anchors inserted or deleted spans`() {
        val inserted = HexEditDiff.compare("abcdef".toByteArray(), "abXYZcdef".toByteArray()).alignment()
        assertEquals(5.0, inserted.editedOffset(2.0), 0.0)
        assertEquals(2.0, inserted.originalOffset(5.0), 0.0)
        for (at in 2..4) assertEquals(2.0, inserted.originalOffset(at.toDouble()), 0.0)
        assertEquals(3.5, inserted.originalOffset(6.5), 0.0)
        val deleted = HexEditDiff.compare("abXYZcdef".toByteArray(), "abcdef".toByteArray()).alignment()
        for (at in 2..4) assertEquals(2.0, deleted.editedOffset(at.toDouble()), 0.0)
        assertEquals(5.0, deleted.originalOffset(2.0), 0.0)
        assertEquals(6.0, deleted.editedOffset(999.0), 0.0)
        assertEquals(0.0, deleted.originalOffset(-1.0), 0.0)
        assertEquals(0.0, HexEditDiff.compare(byteArrayOf(), byteArrayOf(1, 2)).alignment().originalOffset(1.5), 0.0)
        assertEquals(0.0, HexEditDiff.compare(byteArrayOf(1, 2), byteArrayOf()).alignment().editedOffset(1.5), 0.0)
    }
    @Test fun `large unrelated buffers and large pure insertions stay bounded`() {
        val old = ByteArray(HexEditData.MAX_BYTES) { 1 }
        val new = ByteArray(HexEditData.MAX_BYTES) { 2 }
        val replacement = HexEditDiff.compare(old, new)
        assertEquals(old.size, replacement.modified)
        assertEquals(0, replacement.added); assertEquals(0, replacement.deleted)
        val insertion = HexEditDiff.compare(old.copyOf(32000), old)
        assertEquals(old.size - 32000, insertion.added)
        assertEquals(0, insertion.modified)
    }
    @Test fun `small ambiguous buffers retain a longest common byte subsequence`() {
        val random = Random(15)
        repeat(300) {
            val old = ByteArray(random.nextInt(16)) { random.nextInt(4).toByte() }
            val new = ByteArray(random.nextInt(16)) { random.nextInt(4).toByte() }
            val diff = HexEditDiff.compare(old, new)
            val map = diff.alignment()
            for (a in old.indices) if (diff.original[a] != HexEditDiff.DELETED) {
                val b = map.editedOffset(a.toDouble()).toInt()
                assertEquals(a.toDouble(), map.originalOffset(b.toDouble()), 0.0)
                if (diff.original[a] == HexEditDiff.SAME) assertEquals(old[a], new[b])
            }
            for (a in old.indices) assertTrue(map.editedOffset(a.toDouble()) <= map.editedOffset(a + 1.0))
            for (b in new.indices) assertTrue(map.originalOffset(b.toDouble()) <= map.originalOffset(b + 1.0))
            val sameOld = old.indices.filter { diff.original[it] == HexEditDiff.SAME }.map { old[it] }
            val sameNew = new.indices.filter { diff.edited[it] == HexEditDiff.SAME }.map { new[it] }
            assertEquals(sameOld, sameNew)
            val lengths = Array(old.size + 1) { IntArray(new.size + 1) }
            for (a in old.indices) for (b in new.indices) lengths[a + 1][b + 1] =
                if (old[a] == new[b]) lengths[a][b] + 1 else maxOf(lengths[a][b + 1], lengths[a + 1][b])
            assertEquals(lengths[old.size][new.size], sameOld.size)
        }
    }
    @Test fun `a changed byte colors its multibyte character and cancellation is honored`() {
        val kinds = byteArrayOf(HexEditDiff.SAME, HexEditDiff.ADDED, HexEditDiff.MODIFIED)
        assertEquals(HexEditDiff.MODIFIED, HexEditDiff.kind(kinds, 0, 3))
        assertEquals(HexEditDiff.ADDED, HexEditDiff.kind(kinds, 0, 2))
        assertEquals(0, HexEditDiff.background(HexEditDiff.SAME))
        assertThrows(CancellationException::class.java) {
            HexEditDiff.compare(ByteArray(4096), ByteArray(4096)) { throw CancellationException() }
        }
    }
}
