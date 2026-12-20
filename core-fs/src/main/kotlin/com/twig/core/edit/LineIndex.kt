package com.twig.core.edit

import java.nio.charset.Charset
import java.util.WeakHashMap

/** Single-worker, sparse LF index over immutable piece sources. CRLF has exactly one LF.
 * Counts follow the viewport's LF/CRLF logical lines; a lone CR is ordinary text.
 * No per-line offsets: one count per 64 KiB source block, plus persistent-rope aggregates.
 */
class LineIndex(private val charset: Charset, private val original: ByteReader) {
    companion object { const val BLOCK_BYTES = 64 * 1024 }
    init { require(TextWindow.supports(charset)) }
    data class Location(val number: Long?, val startsLine: Boolean, val pending: Boolean)
    private class Sum(var known: Long = 0, var lines: Long = 0, var left: Sum? = null, var right: Sum? = null)
    private class Blocks {
        val root = Sum()
        var partial: Long = -1
        var partialSize = 0L
        fun put(key: Long, lines: Long?) {
            fun set(node: Sum, low: Long, high: Long) {
                if (high - low == 1L) { node.known = if (lines == null) 0 else 1; node.lines = lines ?: 0; return }
                val mid = (low + high) ushr 1
                if (key < mid) set(node.left ?: Sum().also { node.left = it }, low, mid)
                else set(node.right ?: Sum().also { node.right = it }, mid, high)
                node.known = (node.left?.known ?: 0) + (node.right?.known ?: 0)
                node.lines = (node.left?.lines ?: 0) + (node.right?.lines ?: 0)
            }
            set(root, 0, 1L shl 47)
        }
        fun sum(start: Long, end: Long): Pair<Long, Long> {
            fun get(node: Sum?, low: Long, high: Long): Pair<Long, Long> {
                if (node == null || end <= low || start >= high) return 0L to 0L
                if (start <= low && high <= end) return node.known to node.lines
                val mid = (low + high) ushr 1
                val a = get(node.left, low, mid); val b = get(node.right, mid, high)
                return a.first + b.first to a.second + b.second
            }
            return get(root, 0, 1L shl 47)
        }
        fun missing(start: Long, end: Long): Long? {
            fun find(node: Sum?, low: Long, high: Long): Long? {
                if (end <= low || start >= high || node?.known == high - low) return null
                if (high - low == 1L) return low
                val mid = (low + high) ushr 1
                return find(node?.left, low, mid) ?: find(node?.right, mid, high)
            }
            return find(root, 0, 1L shl 47)
        }
        fun refresh(size: Long) {
            if (partial >= 0 && partialSize != size) { put(partial, null); partial = -1 }
        }
    }
    private val sources = WeakHashMap<ByteReader, Blocks>()
    private val aggregates = WeakHashMap<PieceNode, Long>()
    private data class Slice(val source: ByteReader, val start: Long, val length: Int)
    private val slices = object : LinkedHashMap<Slice, Long>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Slice, Long>) = size > 128
    }
    private val unit = TextEncoding.unitBytes(charset)
    private fun count(bytes: ByteArray, offset: Int, length: Int): Long {
        var lines = 0L
        var at = offset
        while (at + unit <= offset + length) {
            val value = if (unit == 1) bytes[at].toInt() and 255
                else if (charset == Charsets.UTF_16LE) (bytes[at].toInt() and 255) or ((bytes[at + 1].toInt() and 255) shl 8)
                else ((bytes[at].toInt() and 255) shl 8) or (bytes[at + 1].toInt() and 255)
            if (value == 10) lines++
            at += unit
        }
        return lines
    }
    /** Observe complete source blocks already read by another consumer; never performs IO. */
    fun observe(source: ByteReader, position: Long, bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        require(position >= 0 && length >= 0 && position <= source.size - length)
        val blocks = sources.getOrPut(source) { Blocks() }.also { it.refresh(source.size) }
        var at = position + (BLOCK_BYTES - position % BLOCK_BYTES) % BLOCK_BYTES
        val end = position + length
        while (at < end) {
            val size = minOf(BLOCK_BYTES.toLong(), source.size - at).toInt()
            if (size > end - at) break
            if (size == BLOCK_BYTES) TextEncoding.observe(source, at, bytes, offset + (at - position).toInt(), charset)
            if (blocks.missing(at / BLOCK_BYTES, at / BLOCK_BYTES + 1) != null)
                blocks.put(at / BLOCK_BYTES, count(bytes, offset + (at - position).toInt(), size))
            if (size < BLOCK_BYTES) { blocks.partial = at / BLOCK_BYTES; blocks.partialSize = source.size }
            at += size
        }
    }
    private class Budget(var bytes: Int, var pending: Boolean = false)
    private fun range(source: ByteReader, start: Long, length: Long, budget: Budget): Long? {
        if (length == 0L) return 0
        val end = start + length
        val blocks = sources.getOrPut(source) { Blocks() }.also { it.refresh(source.size) }
        val first = start / BLOCK_BYTES; val last = (end - 1) / BLOCK_BYTES + 1
        while (true) {
            val missing = blocks.missing(first, last) ?: break
            if (source === original) return null // Only explicit scanning/observed reads may fill originals.
            val at = missing * BLOCK_BYTES
            val size = minOf(BLOCK_BYTES.toLong(), source.size - at).toInt()
            if (budget.bytes < size) { budget.pending = true; return null }
            val bytes = ByteArray(size).also { source.readFully(at, it) }
            observe(source, at, bytes); budget.bytes -= size
        }
        fun partial(at: Long, size: Int): Long? {
            if (size == 0) return 0
            val key = Slice(source, at, size)
            slices[key]?.let { return it }
            if (budget.bytes < size) { budget.pending = true; return null }
            budget.bytes -= size
            return count(ByteArray(size).also { source.readFully(at, it) }, 0, size).also { slices[key] = it }
        }
        var at = start; var result = 0L
        if (at % BLOCK_BYTES != 0L) {
            val size = minOf(end - at, BLOCK_BYTES - at % BLOCK_BYTES).toInt()
            result += partial(at, size) ?: return null; at += size
        }
        val fullEnd = end / BLOCK_BYTES * BLOCK_BYTES
        if (at < fullEnd) { result += blocks.sum(at / BLOCK_BYTES, fullEnd / BLOCK_BYTES).second; at = fullEnd }
        if (at < end) {
            result += if (end == source.size && at % BLOCK_BYTES == 0L && blocks.partial == at / BLOCK_BYTES)
                blocks.sum(at / BLOCK_BYTES, at / BLOCK_BYTES + 1).second
            else partial(at, (end - at).toInt()) ?: return null
        }
        return result
    }
    /** Query a byte boundary. Unknown original prefixes stay unknown; added/spooled bytes get bounded IO.
     * Set readLineStart=false for counts alone, avoiding a read of the preceding character.
     */
    fun locate(snapshot: ByteSnapshot, position: Long, bom: Int, readBudget: Int = 256 * 1024, readLineStart: Boolean = true): Location {
        require(position in bom.toLong()..snapshot.size && position % unit == 0L)
        val budget = Budget(readBudget)
        fun prefix(node: PieceNode?, length: Long): Long? {
            if (node == null || length == 0L) return 0
            if (length == node.size) aggregates[node]?.let { return it }
            val count = node.piece?.let { range(it.source, it.offset, length, budget) } ?: if (node.piece == null) {
                val left = node.left!!
                if (length <= left.size) prefix(left, length)
                else prefix(left, left.size)?.let { a -> prefix(node.right, length - left.size)?.let { a + it } }
            } else null
            if (length == node.size && count != null) aggregates[node] = count
            return count
        }
        val lines = prefix(snapshot.root, position)
        val begins = if (position == bom.toLong()) true else if (lines == null || !readLineStart) false else {
            val previous = ByteArray(unit).also { snapshot.readFully(position - unit, it) }
            count(previous, 0, unit) == 1L
        }
        return Location(lines?.plus(1), begins, budget.pending)
    }
    sealed interface Jump {
        data class Found(val offset: Long) : Jump
        data class PastEnd(val total: Long) : Jump
        object NeedsScan : Jump
        object Cancelled : Jump
    }

    /** Skip indexed runs, reading only missing blocks and the block containing the target LF. */
    fun lineStart(snapshot: ByteSnapshot, bom: Int, line: Long, allowScan: Boolean = true,
                  proceed: (Long) -> Boolean = { true }): Jump {
        require(line > 0)
        if (line == 1L) return Jump.Found(bom.toLong())
        var number = 1L
        var position = 0L
        val buffer = ByteArray(BLOCK_BYTES)
        for (piece in snapshot.pieces()) {
            val source = piece.source
            val blocks = sources.getOrPut(source) { Blocks() }.also { it.refresh(source.size) }
            var at = piece.offset
            val end = at + piece.length
            while (at < end) {
                if (!proceed(number)) return Jump.Cancelled
                val key = at / BLOCK_BYTES
                val base = key * BLOCK_BYTES
                val limit = end / BLOCK_BYTES
                if (at == base && key < limit) {
                    // Binary search only when the known run contains the target.
                    var high = blocks.missing(key, limit) ?: limit
                    var low = key
                    if (blocks.sum(key, high).second < line - number) low = high
                    while (high - low > 1) {
                        val mid = (low + high) ushr 1
                        if (blocks.sum(key, mid).second < line - number) low = mid else high = mid
                    }
                    if (low > key) {
                        number += blocks.sum(key, low).second
                        val skipped = (low - key) * BLOCK_BYTES
                        position += skipped
                        at += skipped
                        continue
                    }
                }
                if (!allowScan && source === original && blocks.missing(key, key + 1) != null)
                    return Jump.NeedsScan
                val size = minOf(BLOCK_BYTES.toLong(), source.size - base).toInt()
                source.readFully(base, buffer, 0, size)
                observe(source, base, buffer, 0, size)
                val start = (at - base).toInt()
                val length = minOf(end - at, (size - start).toLong()).toInt()
                val lines = count(buffer, start, length)
                if (lines >= line - number) {
                    for (i in 0 until length step unit) {
                        if (count(buffer, start + i, unit) == 1L && ++number == line)
                            return Jump.Found(position + i + unit)
                    }
                }
                number += lines
                at += length
                position += length
            }
        }
        return Jump.PastEnd(number)
    }

    private var scanned = 0L
    val scanComplete get() = scanned == original.size
    val scannedBytes get() = scanned
    /** One cooperative background step. A caller must serialize this with editing and saving. */
    fun scanStep(byteBudget: Int = 256 * 1024): Boolean {
        require(byteBudget >= BLOCK_BYTES)
        var remaining = byteBudget
        val blocks = sources.getOrPut(original) { Blocks() }
        while (scanned < original.size && remaining >= BLOCK_BYTES) {
            val endBlock = original.size / BLOCK_BYTES + if (original.size % BLOCK_BYTES == 0L) 0 else 1
            val missing = blocks.missing(scanned / BLOCK_BYTES, endBlock)
            if (missing == null) { scanned = original.size; break }
            scanned = missing * BLOCK_BYTES
            val size = minOf(BLOCK_BYTES.toLong(), original.size - scanned).toInt()
            val bytes = ByteArray(size).also { original.readFully(scanned, it) }
            observe(original, scanned, bytes)
            scanned += size; remaining -= BLOCK_BYTES
        }
        return scanComplete
    }
}
