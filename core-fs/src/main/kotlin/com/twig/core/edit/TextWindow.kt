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

    fun replacing(from: Int, to: Int, value: String, charset: Charset): TextWindow {
        require(isBoundary(from) && isBoundary(to) && from <= to)
        val inserted = fromText(0, value, charset)
        val updated = text.substring(0, from) + value + text.substring(to)
        val mapped = IntArray(updated.length + 1)
        for (i in 0..from) mapped[i] = offsets[i]
        for (i in 0..value.length) mapped[from + i] = offsets[from] + inserted.offsets[i]
        val delta = inserted.offsets.last() - (offsets[to] - offsets[from])
        for (i in to..text.length) mapped[from + value.length + i - to] = offsets[i] + delta
        return TextWindow(start, updated, mapped)
    }

    companion object {
        const val WINDOW_BYTES = 16 * 1024
        fun supports(charset: Charset) = TextEncoding.supports(charset)

        fun fromText(start: Long, text: String, charset: Charset): TextWindow {
            require(supports(charset))
            val bytes = if (TextEncoding.legacy(charset)) TextEncoding.encode(text, charset) else null
            return mapped(start, text, charset, bytes)
        }

        private fun mapped(start: Long, text: String, charset: Charset, bytes: ByteArray?): TextWindow {
            val offsets = IntArray(text.length + 1)
            var index = 0; var at = 0
            while (index < text.length) {
                val cp = Character.codePointAt(text, index)
                require(cp !in 0xD800..0xDFFF) { "Incomplete surrogate pair" }
                val units = Character.charCount(cp)
                if (units == 2) offsets[index + 1] = at
                at += if (bytes != null) TextEncoding.tokenBytes(bytes, at, charset)
                    else if (charset != Charsets.UTF_8) units * 2 else when {
                    cp < 0x80 -> 1
                    cp < 0x800 -> 2
                    cp < 0x10000 -> 3
                    else -> 4
                }
                index += units; offsets[index] = at
            }
            if (bytes != null) check(at == bytes.size)
            return TextWindow(start, text, offsets)
        }

        fun fromBytes(start: Long, bytes: ByteArray, charset: Charset,
            decode: (ByteArray, Int, Int, Charset) -> String?): TextWindow {
            require(supports(charset))
            val text = decode(bytes, 0, bytes.size, charset) ?: throw java.nio.charset.CharacterCodingException()
            return mapped(start, text, charset, if (TextEncoding.legacy(charset)) bytes else null).also {
                check(it.end == start + bytes.size)
            }
        }

        /** decode is injected so Android continues using TextCodec's strict decoding entry point. */
        fun load(source: ByteReader, requested: Long, charset: Charset, bom: Int,
            decode: (ByteArray, Int, Int, Charset) -> String?, limit: Long = source.size,
            active: () -> Boolean = { true }): TextWindow {
            require(supports(charset) && bom in 0..3 && source.size >= bom)
            require(limit in bom.toLong()..source.size)
            var start = requested.coerceIn(bom.toLong(), limit)
            val legacy = TextEncoding.legacy(charset)
            if (legacy) {
                start = TextEncoding.align(source, start, charset, active)
                if (start > limit) throw java.nio.charset.CharacterCodingException()
            }
            else if (charset != Charsets.UTF_8) start -= (start - bom) % 2
            val count = minOf((WINDOW_BYTES + 4).toLong(), limit - start).toInt()
            val bytes = ByteArray(count).also { source.readFully(start, it) }
            var skip = 0
            if (charset == Charsets.UTF_8 && start > bom) {
                while (skip < minOf(3, bytes.size) && bytes[skip].toInt() and 0xC0 == 0x80) skip++
            } else if (!legacy && charset != Charsets.UTF_8 && bytes.size >= 2 && start > bom) {
                val unit = if (charset == Charsets.UTF_16LE) (bytes[0].toInt() and 255) or ((bytes[1].toInt() and 255) shl 8)
                    else ((bytes[0].toInt() and 255) shl 8) or (bytes[1].toInt() and 255)
                if (unit in 0xDC00..0xDFFF) skip = 2
            }
            start += skip
            var length = minOf(WINDOW_BYTES, bytes.size - skip)
            val truncated = start + length < limit
            if (!legacy && charset != Charsets.UTF_8 && truncated) length -= length % 2
            var decoded = decode(bytes, skip, length, charset)
            if (truncated && decoded == null) {
                // Trimming may repair only an incomplete suffix, never an actual malformed byte.
                val decoder = charset.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                val capacity = kotlin.math.ceil(length * decoder.maxCharsPerByte().toDouble()).toInt().coerceAtLeast(1)
                val probe = decoder.decode(java.nio.ByteBuffer.wrap(bytes, skip, length), java.nio.CharBuffer.allocate(capacity), false)
                if (probe.isError) throw java.nio.charset.CharacterCodingException()
                val step = if (legacy || charset == Charsets.UTF_8) 1 else 2
                var cut = step
                while (decoded == null && cut <= 3 && length >= cut) {
                    decoded = decode(bytes, skip, length - cut, charset)
                    if (decoded != null) length -= cut
                    cut += step
                }
            }
            val text = decoded ?: throw java.nio.charset.CharacterCodingException()
            val window = mapped(start, text, charset, if (legacy) bytes.copyOfRange(skip, skip + length) else null)
            check(window.end == start + length)
            TextEncoding.remember(source, start, charset)
            TextEncoding.remember(source, window.end, charset)
            return window
        }
    }
}
