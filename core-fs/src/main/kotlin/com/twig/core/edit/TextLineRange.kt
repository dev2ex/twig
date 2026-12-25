package com.twig.core.edit

import java.nio.charset.Charset
import java.util.concurrent.CancellationException

/** LF-delimited logical line, excluding CRLF. Bounds are byte offsets, never a decoded whole line. */
data class TextLineRange(val start: Long, val end: Long) {
    companion object {
        fun find(source: ByteReader, at: Long, charset: Charset, bom: Int,
            active: () -> Boolean = { true }): TextLineRange {
            val width = TextEncoding.unitBytes(charset)
            require(at in bom.toLong()..source.size && (at - bom) % width == 0L)
            val buffer = ByteArray(64 * 1024)
            fun read(position: Long, length: Int) {
                if (!active()) throw CancellationException()
                source.readFully(position, buffer, 0, length)
            }
            fun unit(index: Int): Int = if (width == 1) buffer[index].toInt() and 255
                else if (charset == Charsets.UTF_16LE) (buffer[index].toInt() and 255) or ((buffer[index + 1].toInt() and 255) shl 8)
                else ((buffer[index].toInt() and 255) shl 8) or (buffer[index + 1].toInt() and 255)
            var start = bom.toLong()
            var cursor = at
            backward@ while (cursor > bom) {
                val count = minOf(buffer.size.toLong(), cursor - bom).toInt()
                read(cursor - count, count)
                for (i in count - width downTo 0 step width) if (unit(i) == 10) {
                    start = cursor - count + i + width; break@backward
                }
                cursor -= count
            }
            var end = source.size
            cursor = at
            forward@ while (cursor < source.size) {
                val count = minOf(buffer.size.toLong(), source.size - cursor).toInt()
                read(cursor, count)
                for (i in 0 until count step width) if (unit(i) == 10) {
                    end = cursor + i; break@forward
                }
                cursor += count
            }
            if (end > start && end < source.size) {
                read(end - width, width)
                if (unit(0) == 13) end -= width
            }
            return TextLineRange(start, end)
        }
    }
}
