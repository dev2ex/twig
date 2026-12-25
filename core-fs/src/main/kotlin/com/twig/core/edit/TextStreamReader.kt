package com.twig.core.edit

import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.concurrent.CancellationException

/** Sequential strict decoding for bounded previews and conversion, including stateful charsets.
 * A bad sequence is reported at its original byte offset; it is never replaced or skipped.
 */
class TextStreamReader(private val source: ByteReader, charset: Charset, start: Int = 0,
    private val active: () -> Boolean = { true }) {
    class InvalidBytes(val offset: Long) : Exception("Invalid text bytes at offset $offset")
    data class Page(val text: String, val consumed: Long, val end: Boolean, val invalidAt: Long?)
    private val decoder = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    private val bytes = ByteBuffer.allocate(64 * 1024).apply { limit(0) }
    private var base = start.toLong()
    private var readAt = base
    private var decoding = true
    private var finished = false
    private var invalid: Long? = null
    init { require(base in 0..source.size) }

    fun next(): Page {
        val chars = CharBuffer.allocate(4096)
        val initialReadAt = readAt
        while (!finished && invalid == null && chars.hasRemaining()) {
            if (!active() || Thread.currentThread().isInterrupted) throw CancellationException("Text decoding cancelled")
            if (!decoding) {
                val result = decoder.flush(chars)
                if (result.isError) invalid = base + bytes.position()
                else if (result.isUnderflow) finished = true
                if (result.isOverflow) break
            } else {
                val eof = readAt == source.size
                val result = decoder.decode(bytes, chars, eof)
                if (result.isError) { invalid = base + bytes.position(); break }
                if (result.isOverflow) break
                if (eof) decoding = false
                else {
                    // Escape-only stateful input must not turn one preview into a full-file scan.
                    val budget = 64 * 1024 - (readAt - initialReadAt)
                    if (budget == 0L) break
                    base += bytes.position()
                    bytes.compact()
                    check(bytes.hasRemaining()) { "Decoder made no progress" }
                    val count = minOf(bytes.remaining().toLong(), source.size - readAt, budget).toInt()
                    // Keep cancellation responsive even for short-reading network sources.
                    val got = source.read(readAt, bytes.array(), bytes.position(), count)
                    check(got in 1..count) { "Incomplete document range at $readAt" }
                    readAt += got; bytes.position(bytes.position() + got); bytes.flip()
                }
            }
        }
        chars.flip()
        return Page(chars.toString(), base + bytes.position(), finished, invalid)
    }

    companion object {
        /** UTF-8 without BOM; writer state spans pages so split surrogate pairs remain intact.
         * The caller owns cleanup of any partial destination after cancellation or failure.
         */
        fun convert(source: ByteReader, charset: Charset, bom: Int, output: OutputStream,
            active: () -> Boolean = { true }, progress: (Long) -> Unit = {}) {
            val reader = TextStreamReader(source, charset, bom, active)
            val writer = OutputStreamWriter(output, Charsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT))
            while (true) {
                val page = reader.next()
                page.invalidAt?.let { throw InvalidBytes(it) }
                if (!active()) throw CancellationException("Text conversion cancelled")
                writer.write(page.text)
                progress(page.consumed)
                if (page.end) break
            }
            if (!active()) throw CancellationException("Text conversion cancelled")
            writer.flush()
        }
    }
}
