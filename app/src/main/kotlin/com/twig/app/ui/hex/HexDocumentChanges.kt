package com.twig.app.ui.hex

import com.twig.core.edit.ByteReader
import com.twig.core.edit.ByteSnapshot
import java.util.IdentityHashMap

/** Snapshot adapter for the shared byte diff: inspect pieces first, read only visible changed blocks. */
internal class HexDocumentChanges(private val saved: ByteSnapshot, private val current: ByteSnapshot) {
    private data class SavedRange(val sourceOffset: Long, val at: Long, val length: Long)
    private data class Block(val old: Long, val oldLength: Long, val at: Long, val length: Long)
    private val blocks: List<Block>
    private val cache = LinkedHashMap<Int, ByteArray>()

    init {
        val sources = IdentityHashMap<ByteReader, MutableList<SavedRange>>()
        var at = 0L
        for (range in saved.ranges()) {
            sources.getOrPut(range.source) { ArrayList() }.add(SavedRange(range.offset, at, range.length))
            at += range.length
        }
        sources.values.forEach { it.sortBy { range -> range.sourceOffset } }
        val result = ArrayList<Block>()
        var oldCursor = 0L
        var newCursor = 0L
        fun anchor(old: Long, new: Long, length: Long) {
            val skip = (oldCursor - old).coerceAtLeast(0)
            if (skip >= length) return
            val a = old + skip
            val b = new + skip
            if (b < newCursor) return
            if (a > oldCursor || b > newCursor) result.add(Block(oldCursor, a - oldCursor, newCursor, b - newCursor))
            oldCursor = a + length - skip
            newCursor = b + length - skip
        }
        at = 0L
        for (range in current.ranges()) {
            val candidates = sources[range.source]
            if (candidates != null) {
                var low = 0
                var high = candidates.size
                while (low < high) {
                    val mid = (low + high) ushr 1
                    if (candidates[mid].sourceOffset + candidates[mid].length <= range.offset) low = mid + 1 else high = mid
                }
                var i = low
                while (i < candidates.size && candidates[i].sourceOffset < range.offset + range.length) {
                    val previous = candidates[i++]
                    val start = maxOf(range.offset, previous.sourceOffset)
                    val end = minOf(range.offset + range.length, previous.sourceOffset + previous.length)
                    if (end > start) anchor(previous.at + start - previous.sourceOffset, at + start - range.offset, end - start)
                }
            }
            at += range.length
        }
        if (oldCursor < saved.size || newCursor < current.size)
            result.add(Block(oldCursor, saved.size - oldCursor, newCursor, current.size - newCursor))
        // Deletions have no current byte to color. Keeping offsets in the current document
        // means search, selection, copying and editing never address synthetic history bytes.
        blocks = result.filter { it.length > 0 }
    }

    /** Called on the session's serialized IO worker, never from a row bind. */
    fun kinds(start: Long, bytes: ByteArray, read: (ByteSnapshot, Long, Int) -> ByteArray): ByteArray {
        if (blocks.isEmpty() || bytes.isEmpty()) return ByteArray(0)
        val end = start + bytes.size
        var low = 0
        var high = blocks.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (blocks[mid].at + blocks[mid].length <= start) low = mid + 1 else high = mid
        }
        if (low >= blocks.size || blocks[low].at >= end) return ByteArray(0)
        val result = ByteArray(bytes.size)
        var index = low
        while (index < blocks.size && blocks[index].at < end) {
            val block = blocks[index]
            val from = maxOf(start, block.at)
            val until = minOf(end, block.at + block.length)
            if (block.oldLength == 0L) result.fill(HexEditDiff.ADDED, (from - start).toInt(), (until - start).toInt())
            else if (maxOf(block.oldLength, block.length) <= HexEditData.MAX_BYTES) {
                val kinds = cache[index] ?: HexEditDiff.compare(
                    read(saved, block.old, block.oldLength.toInt()),
                    if (block.at >= start && block.at + block.length <= end)
                        bytes.copyOfRange((block.at - start).toInt(), (block.at + block.length - start).toInt())
                    else read(current, block.at, block.length.toInt())).edited.also {
                    cache[index] = it
                    if (cache.size > 8) cache.remove(cache.keys.first())
                }
                kinds.copyInto(result, (from - start).toInt(), (from - block.at).toInt(), (until - block.at).toInt())
            } else {
                // Changes inherited from the text editor can exceed one dialog's limit.
                // Compare just the visible intersection, without materializing the entire block.
                val pairedEnd = minOf(until, block.at + minOf(block.oldLength, block.length))
                if (from < pairedEnd) {
                    val old = read(saved, block.old + from - block.at, (pairedEnd - from).toInt())
                    for (i in old.indices) if (old[i] != bytes[(from - start).toInt() + i])
                        result[(from - start).toInt() + i] = HexEditDiff.MODIFIED
                }
                if (pairedEnd < until) result.fill(HexEditDiff.ADDED,
                    (maxOf(from, pairedEnd) - start).toInt(), (until - start).toInt())
            }
            index++
        }
        return result
    }
}
