package com.twig.core.edit

import java.io.File
import java.io.RandomAccessFile
import java.util.TreeMap

/** Sparse, disk-backed immutable pages. Sequential fills merge metadata into one interval. */
class CachedByteReader(private val source: ByteReader, directory: File,
    private val closeSource: () -> Unit = {}) : ByteReader, java.io.Closeable {
    override val size = source.size
    private val file = File.createTempFile("editor-original-", ".cache", directory)
    private val disk = RandomAccessFile(file, "rw")
    private val present = TreeMap<Long, Long>()
    private var sourceClosed = false
    private var verified = TreeMap<Long, Long>()
    private var changedSinceCheckpoint = false
    private val pageSize = 64 * 1024
    /** Immutable pages already fetched for normal IO; observers must not initiate another read. */
    var onPageRead: ((Long, ByteArray) -> Unit)? = null

    @Synchronized override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        require(position in 0..size && offset >= 0 && length >= 0 && length <= buffer.size - offset)
        if (length == 0) return 0
        if (position == size) return -1
        val count = minOf(length.toLong(), size - position).toInt()
        var at = position
        while (at < position + count) {
            val start = at / pageSize * pageSize
            ensurePage(start)
            at = minOf(position + count, start + minOf(pageSize.toLong(), size - start))
        }
        disk.seek(position); disk.readFully(buffer, offset, count)
        return count
    }

    private fun ensurePage(start: Long) {
        if ((present.floorEntry(start)?.value ?: -1) > start) return
        check(!sourceClosed) { "Original source closed before all pages were retained" }
        val end = start + minOf(pageSize.toLong(), size - start)
        val bytes = ByteArray((end - start).toInt())
        source.readFully(start, bytes)
        disk.seek(start); disk.write(bytes)
        onPageRead?.invoke(start, bytes)
        val previous = present.floorEntry(start)
        val begin = if (previous?.value == start) previous.key.also { present.remove(it) } else start
        val next = present[end]
        if (next != null) present.remove(end)
        present[begin] = next ?: end
        changedSinceCheckpoint = true
    }

    /** Stop fetching immediately after an external conflict. Retained pages remain usable. */
    @Synchronized fun checkpoint() {
        if (changedSinceCheckpoint) { verified = TreeMap(present); changedSinceCheckpoint = false }
    }
    @Synchronized fun sealCached() {
        present.clear(); present.putAll(verified); changedSinceCheckpoint = false
        if (!sourceClosed) { sourceClosed = true; closeSource() }
    }
    @Synchronized fun contains(start: Long, length: Long): Boolean =
        length == 0L || (present.floorEntry(start)?.value ?: -1) >= start + length

    @Synchronized fun retainedRanges(start: Long, length: Long): List<WriteRange> {
        val end = Math.addExact(start, length)
        return present.entries.asSequence().filter { it.key < end && it.value > start }
            .map { WriteRange(maxOf(start, it.key), minOf(end, it.value) - maxOf(start, it.key)) }.toList()
    }

    /** Page-aligned union, clipped to the original size, without enumerating individual pages. */
    private fun affected(ranges: List<WriteRange>): List<WriteRange> {
        val out = ArrayList<WriteRange>()
        for (range in ranges.sortedBy { it.start }) {
            require(range.start >= 0 && range.length >= 0 && range.length <= Long.MAX_VALUE - range.start)
            if (range.start >= size || range.length == 0L) continue
            val start = range.start / pageSize * pageSize
            val last = minOf(size, range.start + range.length)
            val end = last + minOf(size - last, (pageSize - last % pageSize) % pageSize)
            val previous = out.lastOrNull()
            if (previous != null && start <= previous.start + previous.length)
                out[out.lastIndex] = WriteRange(previous.start, maxOf(end, previous.start + previous.length) - previous.start)
            else out.add(WriteRange(start, end - start))
        }
        return out
    }

    /** Estimate additional retained original pages using interval metadata only. */
    @Synchronized fun bytesToRetain(ranges: List<WriteRange>): Long {
        var total = 0L
        for (range in affected(ranges)) {
            val end = range.start + range.length
            var at = range.start
            while (at < end) {
                val existing = present.floorEntry(at)?.value
                if (existing != null && existing > at) at = minOf(end, existing)
                else {
                    val next = minOf(end, present.ceilingKey(at) ?: end)
                    total += next - at; at = next
                }
            }
        }
        return total
    }

    /** Keep complete affected pages before positional mutation, including their untouched edges. */
    @Synchronized fun retain(ranges: List<WriteRange>, active: () -> Boolean = { true }) {
        for (range in affected(ranges)) {
            var at = range.start
            val end = range.start + range.length
            while (at < end) {
                if (!active()) throw java.io.InterruptedIOException("Original retention cancelled")
                val existing = present.floorEntry(at)?.value
                if (existing != null && existing > at) at = minOf(end, existing)
                else { ensurePage(at); at += minOf(pageSize.toLong(), size - at) }
            }
        }
    }

    /** Retain every original byte before a remote path can change; keep undo independent of that path. */
    @Synchronized fun freeze(active: () -> Boolean = { true }) {
        var at = 0L
        while (at < size) {
            if (!active()) throw java.io.InterruptedIOException("Original download cancelled")
            val end = present.floorEntry(at)?.value
            if (end != null && end > at) at = end
            else { ensurePage(at); at += minOf(pageSize.toLong(), size - at) }
        }
        if (!sourceClosed) { closeSource(); sourceClosed = true }
    }

    @Synchronized override fun close() {
        try { if (!sourceClosed) closeSource() } finally { sourceClosed = true; disk.close(); file.delete() }
    }
}
