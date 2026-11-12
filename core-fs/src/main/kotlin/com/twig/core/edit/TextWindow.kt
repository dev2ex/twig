package com.twig.core.edit

import java.nio.charset.Charset

/** A bounded decoded window. The BOM belongs to the byte document, never to the editable text.
 * UTF-16 indices inside surrogate pairs are not valid edit boundaries.
 */
class TextWindow private constructor(val start: Long, val text: String, private val offsets: IntArray) {
    val end: Long get() = start + offsets.last()
    fun isBoundary(index: Int) = index in offsets.indices && (index == 0 || offsets[index] != offsets[index - 1])
    fun byteAt(index: Int): Long {
        require(isBoundary(index)) { "Position splits a surrogate pair" }
        return start + offsets[index]
    }
    fun indexAt(byte: Long): Int {
        val relative = (byte - start).coerceIn(0, offsets.last().toLong()).toInt()
        var low = 0; var high = offsets.lastIndex
        while (low < high) {
            val middle = (low + high + 1) ushr 1
            if (offsets[middle] <= relative) low = middle else high = middle - 1
        }
        while (low > 0 && offsets[low] == offsets[low - 1]) low--
        return low
    }

    companion object {
        const val WINDOW_BYTES = 16 * 1024
        fun supports(charset: Charset) = charset == Charsets.UTF_8 || charset == Charsets.UTF_16LE || charset == Charsets.UTF_16BE

        fun fromText(start: Long, text: String, charset: Charset): TextWindow {
            require(supports(charset))
            val offsets = IntArray(text.length + 1)
            var index = 0; var at = 0
            while (index < text.length) {
                val cp = Character.codePointAt(text, index)
                require(cp !in 0xD800..0xDFFF) { "Incomplete surrogate pair" }
                val units = Character.charCount(cp)
                if (units == 2) offsets[index + 1] = at
                at += if (charset != Charsets.UTF_8) units * 2 else when {
                    cp < 0x80 -> 1
                    cp < 0x800 -> 2
                    cp < 0x10000 -> 3
                    else -> 4
                }
                index += units; offsets[index] = at
            }
            return TextWindow(start, text, offsets)
        }

        /** decode is injected so Android continues using TextCodec's strict decoding entry point. */
        fun load(source: ByteReader, requested: Long, charset: Charset, bom: Int,
            decode: (ByteArray, Int, Int, Charset) -> String?): TextWindow {
            require(supports(charset) && bom in 0..3 && source.size >= bom)
            var start = requested.coerceIn(bom.toLong(), source.size)
            if (charset != Charsets.UTF_8) start -= (start - bom) % 2
            val count = minOf((WINDOW_BYTES + 4).toLong(), source.size - start).toInt()
            val bytes = ByteArray(count).also { source.readFully(start, it) }
            var skip = 0
            if (charset == Charsets.UTF_8 && start > bom) {
                while (skip < minOf(3, bytes.size) && bytes[skip].toInt() and 0xC0 == 0x80) skip++
            } else if (charset != Charsets.UTF_8 && bytes.size >= 2 && start > bom) {
                val unit = if (charset == Charsets.UTF_16LE) (bytes[0].toInt() and 255) or ((bytes[1].toInt() and 255) shl 8)
                    else ((bytes[0].toInt() and 255) shl 8) or (bytes[1].toInt() and 255)
                if (unit in 0xDC00..0xDFFF) skip = 2
            }
            start += skip
            var length = minOf(WINDOW_BYTES, bytes.size - skip)
            val truncated = start + length < source.size
            if (charset != Charsets.UTF_8 && truncated) length -= length % 2
            var decoded = decode(bytes, skip, length, charset)
            if (truncated) {
                val step = if (charset == Charsets.UTF_8) 1 else 2
                var cut = step
                while (decoded == null && cut <= 3 && length >= cut) {
                    decoded = decode(bytes, skip, length - cut, charset)
                    if (decoded != null) length -= cut
                    cut += step
                }
            }
            val text = decoded ?: throw java.nio.charset.CharacterCodingException()
            val offsets = IntArray(text.length + 1)
            var index = 0; var at = 0
            while (index < text.length) {
                val cp = Character.codePointAt(text, index)
                val units = Character.charCount(cp)
                if (units == 2) offsets[index + 1] = at
                at += if (charset != Charsets.UTF_8) units * 2 else when {
                    cp < 0x80 -> 1
                    cp < 0x800 -> 2
                    cp < 0x10000 -> 3
                    else -> 4
                }
                index += units; offsets[index] = at
            }
            check(at == length)
            return TextWindow(start, text, offsets)
        }
    }
}
