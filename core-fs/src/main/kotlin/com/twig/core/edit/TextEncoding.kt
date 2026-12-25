package com.twig.core.edit

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.TreeMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/** Stateless editor encodings only. Legacy byte boundaries are not necessarily self-synchronizing. */
object TextEncoding {
    private enum class Kind { UTF8, UTF16, GBK, GB18030, SINGLE, UNSUPPORTED }
    private val kinds = ConcurrentHashMap<String, Kind>()
    private fun kind(charset: Charset) = kinds.getOrPut(charset.name()) {
        when (charset) {
            Charsets.UTF_8 -> Kind.UTF8
            Charsets.UTF_16LE, Charsets.UTF_16BE -> Kind.UTF16
            else -> when (charset.name().uppercase(java.util.Locale.ROOT)) {
                "GBK" -> Kind.GBK
                "GB18030" -> Kind.GB18030
                else -> {
                    val ascii = ByteArray(128) { it.toByte() }
                    val single = runCatching {
                        // Android ICU may report maxCharsPerByte=2 even for ISO-8859-1.
                        // Decoder capacity is an upper bound, not the encoded character width.
                        charset.newEncoder().maxBytesPerChar() == 1f &&
                            charset.newDecoder().decode(ByteBuffer.wrap(ascii)).toString() == String(CharArray(128) { it.toChar() })
                    }.getOrDefault(false)
                    if (single) Kind.SINGLE else Kind.UNSUPPORTED
                }
            }
        }
    }
    fun supports(charset: Charset) = kind(charset) != Kind.UNSUPPORTED
    fun legacy(charset: Charset) = when (kind(charset)) {
        Kind.GBK, Kind.GB18030, Kind.SINGLE -> true
        else -> false
    }
    fun unitBytes(charset: Charset) = if (kind(charset) == Kind.UTF16) 2 else 1
    fun encode(text: String, charset: Charset): ByteArray {
        val buffer = charset.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(text))
        return ByteArray(buffer.remaining()).also { buffer.get(it) }
    }
    /** Encoded token length; the decoder remains responsible for validating mappings. */
    internal fun tokenBytes(bytes: ByteArray, at: Int, charset: Charset): Int = when (kind(charset)) {
        Kind.GBK -> if (bytes[at].toInt() and 255 in 0x81..0xfe) 2 else 1
        Kind.GB18030 -> if (bytes[at].toInt() and 255 in 0x81..0xfe) {
            if (at + 1 < bytes.size && bytes[at + 1].toInt() and 255 in 0x30..0x39) 4 else 2
        } else 1
        Kind.SINGLE -> 1
        else -> error("Not a legacy encoding")
    }
    private class State {
        // One latest known character boundary per source block; values never retain the reader.
        val checkpoints = TreeMap<Long, Long>()
        val transitions = HashMap<Long, IntArray>()
    }
    private val states = WeakHashMap<ByteReader, MutableMap<String, State>>()
    private fun state(source: ByteReader, charset: Charset): State = synchronized(states) {
        states.getOrPut(source) { HashMap() }.getOrPut(charset.name()) { State() }
    }
    private const val BLOCK = 64 * 1024L
    private data class Point(val source: ByteReader, val offset: Long, val base: Long, val limit: Long)
    private fun point(source: ByteReader, position: Long): Point {
        if (source !is ByteSnapshot || source.root == null) return Point(source, position, 0, source.size)
        var node: PieceNode = source.root; var at = position
        while (node.piece == null) {
            val left = node.left!!
            if (at < left.size) node = left else { at -= left.size; node = node.right!! }
        }
        val p = node.piece
        return Point(p.source, p.offset + at, p.offset, p.offset + p.length)
    }
    private fun remember(state: State, position: Long) {
        val key = position / BLOCK
        state.checkpoints[key] = maxOf(state.checkpoints[key] ?: 0, position)
    }
    fun remember(source: ByteReader, position: Long, charset: Charset) {
        if (kind(charset) != Kind.GBK && kind(charset) != Kind.GB18030) return
        val p = point(source, position); val state = state(p.source, charset)
        synchronized(state) { remember(state, p.offset) }
    }
    private fun next(phase: Int, byte: Int, gb18030: Boolean): Int = when (phase) {
        0 -> if (byte in 0x81..0xfe) 1 else if (byte <= if (gb18030) 0x7f else 0x80) 0 else -1
        1 -> if (gb18030 && byte in 0x30..0x39) 2 else if (byte in 0x40..0xfe && byte != 0x7f) 0 else -1
        2 -> if (byte in 0x81..0xfe) 3 else -1
        3 -> if (byte in 0x30..0x39) 0 else -1
        else -> -1
    }
    private fun transition(bytes: ByteArray, offset: Int, length: Int, gb18030: Boolean): IntArray =
        IntArray(if (gb18030) 4 else 2) { initial ->
            var value = initial
            for (i in offset until offset + length) {
                value = next(value, bytes[i].toInt() and 255, gb18030)
                if (value < 0) break
            }
            value
        }
    /** Reuse original cache fills/local line-index scans; no additional source reads or byte retention. */
    internal fun observe(source: ByteReader, position: Long, bytes: ByteArray, offset: Int, charset: Charset) {
        val kind = kind(charset)
        if (kind != Kind.GBK && kind != Kind.GB18030) return
        val state = state(source, charset)
        synchronized(state) {
            if (state.transitions.containsKey(position)) return
            state.transitions[position] = transition(bytes, offset, BLOCK.toInt(), kind == Kind.GB18030)
        }
    }
    /** Find phase at an arbitrary offset, composing finite-state transitions backwards until
     * synchronization or a known boundary. A long ambiguous first seek can require prefix IO.
     * Complete-block transitions/checkpoints are shared by immutable piece sources across edits.
     */
    fun align(source: ByteReader, position: Long, charset: Charset, active: () -> Boolean = { true }): Long {
        val kind = kind(charset)
        if (kind != Kind.GBK && kind != Kind.GB18030 || position == source.size) return position
        val p = point(source, position)
        if (p.offset == p.base) return position
        val state = state(p.source, charset)
        return synchronized(state) {
            var checkpoint = state.checkpoints.floorEntry(p.offset / BLOCK)
            if (checkpoint != null && checkpoint.value > p.offset) checkpoint = state.checkpoints.lowerEntry(checkpoint.key)
            val lower = maxOf(p.base, checkpoint?.value ?: 0)
            val phases = if (kind == Kind.GB18030) 4 else 2
            var tail = IntArray(phases) { it }
            var end = p.offset
            var phase = 0
            while (end > lower) {
                if (!active() || Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("Character alignment cancelled")
                val start = maxOf(lower, (end - 1) / BLOCK * BLOCK)
                val whole = end - start == BLOCK
                val transition = if (whole) state.transitions[start] else null
                val map = transition ?: run {
                    val bytes = ByteArray((end - start).toInt()).also { p.source.readFully(start, it) }
                    transition(bytes, 0, bytes.size, kind == Kind.GB18030)
                        .also { if (whole) state.transitions[start] = it }
                }
                tail = IntArray(phases) { initial -> if (map[initial] < 0) -1 else tail[map[initial]] }
                end = start
                val possible = tail.filter { it >= 0 }.distinct()
                if (possible.isEmpty()) throw CharacterCodingException()
                if (possible.size == 1) { phase = possible.single(); break }
                if (end == lower) phase = tail[0]
            }
            if (phase < 0) throw CharacterCodingException()
            var aligned = p.offset
            if (phase != 0) {
                val needed = if (kind == Kind.GBK || phase == 3) 1L else if (phase == 2) 2L else 3L
                val bytes = ByteArray(minOf(needed, p.limit - aligned).toInt()).also { p.source.readFully(aligned, it) }
                var i = 0
                while (phase != 0) {
                    if (i == bytes.size) throw CharacterCodingException()
                    phase = next(phase, bytes[i++].toInt() and 255, kind == Kind.GB18030)
                    if (phase < 0) throw CharacterCodingException()
                }
                aligned += i
            }
            remember(state, aligned)
            position + aligned - p.offset
        }
    }
}
