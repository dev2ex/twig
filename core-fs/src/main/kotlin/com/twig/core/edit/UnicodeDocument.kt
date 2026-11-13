package com.twig.core.edit

import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** Positions belong to a document, not necessarily to its source file's encoding. */
@JvmInline value class DocumentOffset(val value: Long)
data class DocumentSelection(val anchor: DocumentOffset, val caret: DocumentOffset) {
    fun offsets() = anchor.value to caret.value
}

object EditorLimits {
    const val SMALL_FILE_BYTES = 1024 * 1024L
    const val FULL_TEXT_BYTES = 8 * 1024 * 1024L
    const val CLIPBOARD_BYTES = 256 * 1024
}

class MemoryBytes(private val bytes: ByteArray) : ByteReader {
    override val size = bytes.size.toLong()
    fun snapshot() = ByteSnapshot(PieceNode.leaf(Piece(this, 0, size)))
    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        require(position in 0..size && offset >= 0 && length >= 0 && offset <= buffer.size - length)
        if (position == size) return -1
        val count = minOf(length.toLong(), size - position).toInt()
        bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
        return count
    }
}

/** Full Unicode content shares the byte rope/undo machinery; only display windows are mapped. */
object UnicodeDocument {
    val charset: Charset = Charsets.UTF_16LE
    fun source(text: String): ByteReader {
        require(text.length.toLong() * 2 <= EditorLimits.FULL_TEXT_BYTES)
        return MemoryBytes(TextEncoding.encode(text, charset))
    }

    /** Stateful output encoders span all pages and finish before any source mutation. */
    fun encode(source: ByteReader, encoding: Charset, bom: ByteArray,
        active: () -> Boolean = { true }): ByteArray {
        val output = ByteArrayOutputStream()
        output.write(bom)
        val writer = OutputStreamWriter(output, encoding.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT))
        val reader = TextStreamReader(source, charset, active = active)
        writer.use {
            while (true) {
                val page = reader.next()
                page.invalidAt?.let { throw TextStreamReader.InvalidBytes(it) }
                writer.write(page.text)
                if (page.end) break
            }
        }
        return output.toByteArray()
    }

    /** Keep identical byte islands at equal offsets; structural changes reuse prefix/suffix. */
    fun encodedSnapshot(before: ByteSnapshot, bytes: ByteArray, spool: EditSpool): ByteSnapshot {
        val builder = BatchBuilder(before, spool)
        val old = ByteArray(minOf(before.size, bytes.size.toLong()).toInt())
        before.readFully(0, old)
        if (before.size == bytes.size.toLong()) {
            var at = 0
            var runs = 0
            while (at < bytes.size) {
                val equal = bytes[at] == old[at]
                val start = at++
                while (at < bytes.size && (bytes[at] == old[at]) == equal) at++
                if (equal) builder.original(start.toLong(), (at - start).toLong())
                else { builder.changed((at - start).toLong()); builder.bytes(bytes.copyOfRange(start, at)) }
                if (++runs % 512 == 0) builder.checkpoint { true }
            }
        } else {
            var prefix = 0
            while (prefix < old.size && old[prefix] == bytes[prefix]) prefix++
            var suffix = 0
            val buffer = ByteArray(64 * 1024)
            // Read old suffix backwards in bounded chunks, even after the document grew.
            suffixLoop@ while (suffix.toLong() < before.size - prefix && suffix < bytes.size - prefix) {
                val count = minOf(buffer.size.toLong(), before.size - prefix - suffix,
                    (bytes.size - prefix - suffix).toLong()).toInt()
                before.readFully(before.size - suffix - count, buffer, 0, count)
                for (i in count - 1 downTo 0) {
                    if (buffer[i] != bytes[bytes.size - suffix - 1]) break@suffixLoop
                    suffix++
                }
            }
            builder.original(0, prefix.toLong())
            builder.changed((bytes.size - prefix - suffix).toLong())
            builder.bytes(bytes.copyOfRange(prefix, bytes.size - suffix))
            builder.original(before.size - suffix, suffix.toLong())
        }
        return builder.finish()
    }

    fun selectedText(source: ByteReader, start: Long, end: Long, encoding: Charset): String {
        require(start in 0..end && end <= source.size)
        // No valid encoding can produce a useful bounded clipboard from an unbounded read.
        val slice = object : ByteReader {
            override val size = end - start
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int) =
                if (position == size) -1 else source.read(start + position, buffer, offset, minOf(length.toLong(), size - position).toInt())
        }
        val reader = TextStreamReader(slice, encoding)
        val result = StringBuilder()
        var bytes = 0
        while (true) {
            val page = reader.next()
            page.invalidAt?.let { throw TextStreamReader.InvalidBytes(start + it) }
            bytes += page.text.toByteArray(Charsets.UTF_8).size
            require(bytes <= EditorLimits.CLIPBOARD_BYTES) { "Selection exceeds the clipboard limit" }
            result.append(page.text)
            if (page.end) return result.toString()
        }
    }
}
