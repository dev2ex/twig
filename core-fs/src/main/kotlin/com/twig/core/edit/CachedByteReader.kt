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
    private val pageSize = 64 * 1024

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
        val previous = present.floorEntry(start)
        val begin = if (previous?.value == start) previous.key.also { present.remove(it) } else start
        val next = present[end]
        if (next != null) present.remove(end)
        present[begin] = next ?: end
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
