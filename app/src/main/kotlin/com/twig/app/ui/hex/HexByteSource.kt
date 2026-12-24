package com.twig.app.ui.hex

import android.util.LruCache
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.Closeable

/** Bounded byte access shared by file and database hex panes; no filesystem registration required. */
interface HexByteSource : Closeable {
    val size: Long
    val truncated: Boolean get() = false
    fun peek(off: Long, len: Int): ByteArray?
    fun changeKinds(off: Long, len: Int): ByteArray = ByteArray(0)
    suspend fun load(ci: Int)

    companion object { const val CHUNK = 64 * 1024 }
}

/** A range reader with at most eight chunks resident, filled only for visible hex rows. */
internal class ChunkedHexSource(override val size: Long,
    private val readChanges: suspend (Long, ByteArray) -> ByteArray,
    private val read: suspend (Long, Int) -> ByteArray,
) : HexByteSource {
    constructor(size: Long, read: suspend (Long, Int) -> ByteArray) : this(size, { _, _ -> ByteArray(0) }, read)

    private data class Chunk(val bytes: ByteArray, val changes: ByteArray)
    private val cache = LruCache<Int, Chunk>(8)
    private val mutex = Mutex()
    @Volatile private var closed = false

    init { require(size >= 0) }

    override fun peek(off: Long, len: Int): ByteArray? {
        if (closed) return null
        if (off < 0 || len <= 0 || off >= size) return ByteArray(0)
        val result = ByteArray(minOf(len.toLong(), size - off).toInt())
        var copied = 0
        while (copied < result.size) {
            val position = off + copied
            val chunk = cache.get((position / HexByteSource.CHUNK).toInt())?.bytes ?: return null
            val start = (position % HexByteSource.CHUNK).toInt()
            val count = minOf(result.size - copied, chunk.size - start)
            check(count > 0)
            chunk.copyInto(result, copied, start, start + count)
            copied += count
        }
        return result
    }

    override fun changeKinds(off: Long, len: Int): ByteArray {
        if (closed || off < 0 || len <= 0 || off >= size) return ByteArray(0)
        val result = ByteArray(minOf(len.toLong(), size - off).toInt())
        var copied = 0
        while (copied < result.size) {
            val position = off + copied
            val chunk = cache.get((position / HexByteSource.CHUNK).toInt()) ?: return ByteArray(0)
            val start = (position % HexByteSource.CHUNK).toInt()
            val count = minOf(result.size - copied, chunk.bytes.size - start)
            if (chunk.changes.isNotEmpty()) chunk.changes.copyInto(result, copied, start, start + count)
            copied += count
        }
        return result
    }

    override suspend fun load(ci: Int) {
        require(ci >= 0)
        val offset = ci.toLong() * HexByteSource.CHUNK
        if (offset >= size) return
        mutex.withLock {
            check(!closed)
            if (cache.get(ci) != null) return
            val count = minOf(HexByteSource.CHUNK.toLong(), size - offset).toInt()
            val bytes = read(offset, count)
            check(bytes.size == count) { "Incomplete hex range" }
            val changes = readChanges(offset, bytes)
            check(changes.isEmpty() || changes.size == bytes.size) { "Incomplete hex change range" }
            if (!closed) cache.put(ci, Chunk(bytes, changes))
        }
    }

    override fun close() { closed = true; cache.evictAll() }
}
