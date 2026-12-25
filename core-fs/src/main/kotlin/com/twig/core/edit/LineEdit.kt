package com.twig.core.edit

import java.nio.charset.Charset

data class LineEditResult(val snapshot: ByteSnapshot, val caret: Long, val changedFrom: Long)

/** Reuse document pieces so even a long logical line needs no decoded copy. */
fun ByteSnapshot.editLine(at: Long, charset: Charset, bom: Int, ending: String,
    duplicate: Boolean, down: Boolean): LineEditResult? {
    val width = TextEncoding.unitBytes(charset)
    fun line(position: Long) = TextLineRange.find(this, position, charset, bom)
    val current = line(at)
    val column = minOf(at, current.end) - current.start
    val next = if (current.end == size) null else {
        val unit = ByteArray(width)
        readFully(current.end, unit)
        current.end + if (unit.contentEquals("\r".toByteArray(charset))) 2 * width else width
    }
    val first = if (duplicate || down) current else {
        if (current.start == bom.toLong()) return null
        line(current.start - width)
    }
    val last = if (duplicate || !down) current else line(next ?: return null)
    val (prefix, rest) = PieceNode.split(root, first.start)
    val (a, tail) = PieceNode.split(rest, first.end - first.start)
    val separator: PieceNode?
    val b: PieceNode?
    val suffix: PieceNode?
    if (duplicate) {
        val bytes = if (next == null) ending.toByteArray(charset)
            else ByteArray((next - current.end).toInt()).also { readFully(current.end, it) }
        separator = PieceNode.leaf(Piece(MemoryBytes(bytes), 0, bytes.size.toLong()))
        b = a
        suffix = tail
    } else {
        val (gap, remaining) = PieceNode.split(tail, last.start - first.end)
        val (second, after) = PieceNode.split(remaining, last.end - last.start)
        separator = gap
        b = second
        suffix = after
    }
    val result = listOf(prefix, b, separator, a, suffix).reduce { left, right -> PieceNode.join(left, right) }
    val offset = if (down) (b?.size ?: 0L) + checkNotNull(separator).size else 0L
    return LineEditResult(ByteSnapshot(result), first.start + offset + column, first.start)
}
