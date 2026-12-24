package com.twig.core.edit

import java.io.InterruptedIOException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.regex.Pattern

/** Streaming output builder. Dense edits materialize once; untouched outer ranges remain source references. */
class BatchBuilder internal constructor(private val source: ByteSnapshot, private val spool: EditSpool,
    private val maxBytes: Long = Long.MAX_VALUE) {
    private var outputSize = 0L
    private fun reserve(length: Long) {
        require(length <= maxBytes - outputSize) { "Text capacity exceeded" }
        outputSize += length
    }
    private var pending: PieceNode? = null
    private var prefix: PieceNode? = null
    private var outputStarted = false
    private var changedBytes = 0L
    private var dense: EditSpool? = null
    private var copied = 0L
    private var reusedBytes: ByteArray? = null
    private var reusedOffset = 0L
    private val buffer = ByteArray(64 * 1024)
    private val denseBuffer = ByteArray(64 * 1024)
    private var denseBytes = 0
    private val sourceCache = ByteArray(64 * 1024)
    private var cacheStart = -1L
    private var cacheLength = 0
    private var active: () -> Boolean = { true }
    var materializedBytes = 0L
        private set
    private fun flushDense() {
        if (denseBytes == 0) return
        ensureActive(active)
        dense!!.append(if (denseBytes == denseBuffer.size) denseBuffer else denseBuffer.copyOf(denseBytes))
        denseBytes = 0
    }
    private fun writeDense(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        var at = offset; var left = length
        while (left > 0) {
            val n = minOf(left, denseBuffer.size - denseBytes)
            bytes.copyInto(denseBuffer, denseBytes, at, at + n)
            denseBytes += n; at += n; left -= n
            if (denseBytes == denseBuffer.size) flushDense()
        }
    }
    private fun copy(reader: ByteReader, start: Long, length: Long) {
        var at = 0L
        while (at < length) {
            ensureActive(active)
            val position = start + at
            if (reader === source && length < sourceCache.size) {
                if (position < cacheStart || position >= cacheStart + cacheLength) {
                    cacheStart = position
                    cacheLength = minOf(sourceCache.size.toLong(), source.size - position).toInt()
                    source.readFully(position, sourceCache, 0, cacheLength)
                }
                val offset = (position - cacheStart).toInt()
                val n = minOf((length - at).toInt(), cacheLength - offset)
                writeDense(sourceCache, offset, n); at += n
            } else {
                val n = minOf(buffer.size.toLong(), length - at).toInt()
                reader.readFully(position, buffer, 0, n)
                writeDense(buffer, 0, n); at += n
            }
        }
        materializedBytes = Math.addExact(materializedBytes, length)
    }
    fun original(start: Long, length: Long) {
        require(start >= copied && length >= 0 && start <= source.size - length)
        if (length == 0L) return
        reserve(length)
        val out = dense
        if (out != null) copy(source, start, length) else {
            val (_, tail) = PieceNode.split(source.root, start)
            val (part, _) = PieceNode.split(tail, length)
            if (!outputStarted && start == 0L) prefix = part else pending = PieceNode.join(pending, part)
        }
        outputStarted = true
        copied = start + length
    }
    fun changed(length: Long) {
        changedBytes = if (length > Long.MAX_VALUE - changedBytes) Long.MAX_VALUE else changedBytes + length
    }
    fun bytes(bytes: ByteArray) {
        reserve(bytes.size.toLong())
        outputStarted = true
        if (bytes.isEmpty()) return
        val out = dense
        if (out != null) { writeDense(bytes); materializedBytes += bytes.size; return }
        if (reusedBytes !== bytes) { reusedOffset = spool.append(bytes); reusedBytes = bytes }
        pending = PieceNode.join(pending, PieceNode.leaf(Piece(spool, reusedOffset, bytes.size.toLong())))
    }
    /** Dense output switches once to a dedicated sequential source; it never repeatedly copies its prefix. */
    fun checkpoint(active: () -> Boolean) {
        this.active = active
        if (dense != null) return
        var pieces = 0
        for (unused in ByteSnapshot(pending).pieces()) {
            pieces++
            val denseEnough = (pending?.size ?: 0L) / 8 <= changedBytes
            if (pieces >= 65536 || (pieces >= 4096 && denseEnough)) {
                dense = spool.child()
                val snapshot = ByteSnapshot(pending)
                copy(snapshot, 0, snapshot.size)
                pending = null; reusedBytes = null
                return
            }
        }
    }
    fun finish(tailStart: Long = source.size): ByteSnapshot {
        require(tailStart in copied..source.size)
        reserve(source.size - tailStart)
        flushDense()
        val middle = dense?.let { PieceNode.leaf(Piece(it, 0, it.size)) } ?: pending
        val (_, tail) = PieceNode.split(source.root, tailStart)
        return ByteSnapshot(PieceNode.join(PieceNode.join(prefix, middle), tail))
    }
}

internal fun ensureActive(active: () -> Boolean) {
    if (!active()) throw InterruptedIOException("Replacement cancelled")
}

enum class ReplaceMode {
    LITERAL, REGEX_LINES, REGEX_RANGE;

    companion object {
        // Prefer complete context for constructs that can consume a line break or
        // depend on document boundaries. Leave syntax validation to the regex worker.
        fun forRegex(pattern: String): ReplaceMode {
            var quoted = false
            var i = 0
            while (i < pattern.length) {
                val c = pattern[i++]
                if (c == '\n' || c == '\r') return REGEX_RANGE
                if (quoted) {
                    if (c == '\\' && pattern.getOrNull(i) == 'E') {
                        quoted = false
                        i++
                    }
                    continue
                }
                when (c) {
                    '\\' -> if (i < pattern.length) {
                        when (pattern[i++]) {
                            'Q' -> quoted = true
                            in "nrRsvVDWHPAXZz" -> return REGEX_RANGE
                            'p' -> if (pattern.startsWith("{Space}", i) || pattern.startsWith("{Cc}", i) ||
                                pattern.startsWith("{javaWhitespace}", i)) return REGEX_RANGE
                            'x', 'u', '0', 'c' -> return REGEX_RANGE
                        }
                    }
                    '[' -> if (pattern.getOrNull(i) == '^') return REGEX_RANGE
                    '(' -> if (pattern.getOrNull(i) == '?') {
                        var flag = i + 1
                        while (flag < pattern.length && pattern[flag] in "idmsuxU-") {
                            if (pattern[flag++] == 's') return REGEX_RANGE
                        }
                    }
                }
            }
            return REGEX_LINES
        }
    }
}
data class ReplaceRequest(val find: String, val replacement: String, val mode: ReplaceMode = ReplaceMode.LITERAL,
    val start: Long = 0, val end: Long = Long.MAX_VALUE, val matchCase: Boolean = true)
data class ReplacePreview(val start: Long, val end: Long, val before: String, val after: String)
data class ReplaceResult(val snapshot: ByteSnapshot, val count: Long, val previews: List<ReplacePreview>,
    val materializedBytes: Long)

/** Implementations must enumerate ordered, non-overlapping UTF-16 ranges and expanded replacements.
 * Android runs the backtracking engine in a killable service process, never in the editor worker.
 */
fun interface RegexRunner {
    fun matches(text: String, pattern: String, replacement: String, emit: (Int, Int, String) -> Unit)
    fun first(lines: List<String>, pattern: String, replacement: String, from: Int, skipEmpty: Boolean,
        emit: (Int, Int, Int, String) -> Unit) {
        var found = false
        batch(lines, pattern, replacement) { line, start, end, value ->
            if (!found && (line > 0 || start >= from && !(skipEmpty && start == from && end == from))) {
                found = true
                emit(line, start, end, value)
            }
        }
    }
    fun batch(lines: List<String>, pattern: String, replacement: String, emit: (Int, Int, Int, String) -> Unit) {
        lines.forEachIndexed { line, text -> matches(text, pattern, replacement) { a, b, value -> emit(line, a, b, value) } }
    }
}

/** JVM reference runner, also used inside the Android regex service. Never run untrusted patterns on UI. */
object JavaRegexRunner : RegexRunner {
    const val MAX_REPLACEMENT_UNITS = 1024 * 1024
    private val compiled = ThreadLocal<Pair<String, Pattern>>()
    override fun matches(text: String, pattern: String, replacement: String, emit: (Int, Int, String) -> Unit) {
        scanMatches(text, pattern, replacement, 0, false, false, emit)
    }

    override fun first(lines: List<String>, pattern: String, replacement: String, from: Int, skipEmpty: Boolean,
        emit: (Int, Int, Int, String) -> Unit) {
        for ((line, text) in lines.withIndex()) {
            if (scanMatches(text, pattern, replacement, if (line == 0) from else 0, line == 0 && skipEmpty, true) {
                    a, b, value -> emit(line, a, b, value)
                }) return
        }
    }

    private fun scanMatches(text: String, pattern: String, replacement: String, from: Int, skipEmpty: Boolean,
        firstOnly: Boolean, emit: (Int, Int, String) -> Unit): Boolean {
        val cached = compiled.get()
        val regex = if (cached?.first == pattern) cached.second else Pattern.compile(pattern).also { compiled.set(pattern to it) }
        val matcher = regex.matcher(text)
        // Keep navigation aligned with the non-overlapping matches used for counting.
        while (matcher.find()) {
            val start = matcher.start()
            val end = matcher.end()
            if (start >= from && !(skipEmpty && start == from && end == from) &&
                !(start == end && start in 1 until text.length && text[start].isLowSurrogate() && text[start - 1].isHighSurrogate())) {
                emit(start, end, expand(matcher, replacement))
                if (firstOnly) return true
            }
        }
        return false
    }
    private fun expand(m: java.util.regex.Matcher, template: String): String {
        val out = StringBuilder()
        var i = 0
        fun add(value: String) {
            require(value.length <= MAX_REPLACEMENT_UNITS - out.length) { "Expanded replacement is too large" }
            out.append(value)
        }
        while (i < template.length) {
            when (val c = template[i++]) {
                '\\' -> { require(i < template.length) { "Dangling replacement escape" }; add(template[i++].toString()) }
                '$' -> {
                    require(i < template.length) { "Missing capture group after $" }
                    val value: String?
                    if (template[i] == '{') {
                        val end = template.indexOf('}', i + 1)
                        require(end > i + 1) { "Invalid named capture reference" }
                        value = m.group(template.substring(i + 1, end)); i = end + 1
                    } else {
                        require(template[i] in '0'..'9') { "Invalid capture reference" }
                        var group = template[i++].digitToInt()
                        require(group <= m.groupCount()) { "Unknown capture group" }
                        while (i < template.length && template[i] in '0'..'9') {
                            val next = group.toLong() * 10 + template[i].digitToInt()
                            if (next > m.groupCount()) break
                            group = next.toInt(); i++
                        }
                        value = m.group(group)
                    }
                    if (value != null) add(value)
                }
                else -> add(c.toString())
            }
        }
        return out.toString().also { TextWindow.fromText(0, it, Charsets.UTF_8) }
    }
}

object BatchReplace {
    const val MAX_REGEX_BYTES = 256 * 1024
    const val MAX_REGEX_RANGE_BYTES = 4 * 1024 * 1024
    const val MAX_QUERY_UNITS = 16 * 1024
    private fun encode(text: String, charset: Charset): ByteArray {
        val bytes = charset.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(text))
        return ByteArray(bytes.remaining()).also { bytes.get(it) }
    }
    private fun decode(bytes: ByteArray, charset: Charset): String = charset.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(java.nio.ByteBuffer.wrap(bytes)).toString()

    fun prepare(source: ByteSnapshot, builder: BatchBuilder, charset: Charset, bom: Int,
        request: ReplaceRequest, regex: RegexRunner = JavaRegexRunner,
        active: () -> Boolean = { true }, progress: (Long, Long) -> Unit = { _, _ -> }): ReplaceResult {
        builder.checkpoint(active)
        var previous = 0L
        val previews = ArrayList<ReplacePreview>()
        var visited = 0L
        val count = scan(source, charset, bom, request, regex, active, progress) { from, to, replacement, before, after ->
            builder.changed(to - from); builder.changed(replacement.size.toLong())
            builder.original(previous, from - previous); builder.bytes(replacement)
            previous = to
            if (++visited % 1024 == 0L) builder.checkpoint(active)
            if (previews.size < 20) previews.add(ReplacePreview(from, to, before.take(160), after.take(160)))
            true
        }.also { ensureActive(active) }
        if (count == 0L) return ReplaceResult(source, 0, previews, 0)
        builder.checkpoint(active)
        return ReplaceResult(builder.finish(previous), count, previews, builder.materializedBytes)
    }

    /** Shared streaming matcher. Returning false stops before reading the rest of the document. */
    fun scan(source: ByteSnapshot, charset: Charset, bom: Int, request: ReplaceRequest,
        regex: RegexRunner = JavaRegexRunner, active: () -> Boolean = { true },
        progress: (Long, Long) -> Unit = { _, _ -> },
        firstFrom: Long? = null, skipEmptyAtStart: Boolean = false,
        hit: (Long, Long, ByteArray, String, String) -> Boolean): Long {
        require(TextWindow.supports(charset))
        require(request.find.length <= MAX_QUERY_UNITS && request.replacement.length <= MAX_QUERY_UNITS) { "Query is too large" }
        val start = maxOf(bom.toLong(), request.start)
        val end = minOf(source.size, request.end)
        require(start in bom.toLong()..end)
        // Validate byte boundaries rather than silently snapping a selection to different characters.
        fun boundary(at: Long) {
            val window = TextWindow.load(source, at, charset, bom, ::strict, active = active)
            require(window.start == at) { "Range splits a character" }
        }
        boundary(start); boundary(end)
        var count = 0L
        var previous = start
        fun emit(from: Long, to: Long, replacement: ByteArray, before: String, after: String) {
            ensureActive(active)
            require(from >= previous && to >= from && to <= end) { "Invalid match range" }
            previous = to; count = Math.addExact(count, 1)
            if (!hit(from, to, replacement, before, after)) throw StopScan()
        }
        try {
        if (request.mode == ReplaceMode.LITERAL) {
            require(request.find.isNotEmpty()) { "Find text is empty" }
            val replacement = encode(request.replacement, charset)
            if (TextEncoding.legacy(charset) || !request.matchCase) {
                LegacyLiteral.scan(source, charset, bom, start, end, request.find, false, active,
                    { progress(it, count) }, ignoreCase = !request.matchCase) { from, to ->
                    // Only the retained previews need the original case spelling.
                    val before = if (request.matchCase) request.find else if (count < 20)
                        decode(ByteArray((to - from).toInt()).also { source.readFully(from, it) }, charset) else ""
                    emit(from, to, replacement, before, request.replacement); true
                }
            } else {
                val needle = encode(request.find, charset)
                ByteSearch.scan(source, needle, start = start, end = end, overlap = false,
                    active = active, progress = progress,
                    accept = { from -> charset == Charsets.UTF_8 || (from - bom) % 2 == 0L }) { from ->
                    emit(from, from + needle.size, replacement, request.find, request.replacement)
                    true
                }
            }
        } else {
            val units = ArrayList<TextWindow>()
            var unitBytes = 0
            fun flushUnits() {
                if (units.isEmpty()) return
                ensureActive(active)
                var lastLine = -1; var lastEnd = 0
                val lines = units.map { it.text }
                val pattern = if (request.matchCase) request.find else "(?iu)" + request.find
                val receive = batch@{ line: Int, a: Int, b: Int, value: String ->
                    require(line in units.indices && line >= lastLine) { "Invalid regex line" }
                    if (line != lastLine) { lastEnd = 0; lastLine = line }
                    val map = units[line]; val text = map.text
                    require(a >= lastEnd && b >= a && b <= text.length) { "Invalid regex response" }
                    if (a == b && !map.isBoundary(a)) return@batch
                    require(map.isBoundary(a) && map.isBoundary(b)) { "Regex match splits a surrogate pair" }
                    emit(map.byteAt(a), map.byteAt(b), encode(value, charset), text.substring(a, minOf(b, a + 160)), value)
                    lastEnd = b
                }
                if (firstFrom == null) regex.batch(lines, pattern, request.replacement, receive)
                else {
                    val first = units.first()
                    regex.first(lines, pattern, request.replacement, first.indexAt(firstFrom),
                        skipEmptyAtStart && firstFrom in first.start..first.end, receive)
                }
                progress(units.last().end, count)
                units.clear(); unitBytes = 0
            }
            fun unit(from: Long, bytes: ByteArray) {
                ensureActive(active)
                if (units.size >= 512 || unitBytes + bytes.size > MAX_REGEX_BYTES) flushUnits()
                units.add(TextWindow.fromBytes(from, bytes, charset, ::strict)); unitBytes += bytes.size
            }
            if (request.mode == ReplaceMode.REGEX_RANGE) {
                require(end - start <= MAX_REGEX_RANGE_BYTES) { "Cross-line regex range exceeds 4 MiB; select a smaller range" }
                val bytes = ByteArray((end - start).toInt()).also { source.readFully(start, it) }
                unit(start, bytes)
            } else {
                // Read encoded code units so CR/LF are recognized without splitting UTF-16 byte pairs.
                val input = ByteArray(64 * 1024)
                val line = java.io.ByteArrayOutputStream()
                val width = TextEncoding.unitBytes(charset)
                var at = start; var lineStart = start; var pendingCR = false
                fun flush() { unit(lineStart, line.toByteArray()); line.reset() }
                while (at < end) {
                    ensureActive(active)
                    val n = minOf(input.size.toLong(), end - at).toInt()
                    source.readFully(at, input, 0, n)
                    var i = 0
                    while (i < n) {
                        val code = if (width == 1) input[i].toInt() and 255
                            else if (charset == Charsets.UTF_16LE) (input[i].toInt() and 255) or ((input[i + 1].toInt() and 255) shl 8)
                            else ((input[i].toInt() and 255) shl 8) or (input[i + 1].toInt() and 255)
                        val position = at + i
                        if (pendingCR) {
                            pendingCR = false
                            if (code == 10) { lineStart = position + width; i += width; continue }
                        }
                        if (code == 13 || code == 10) {
                            flush(); lineStart = position + width; pendingCR = code == 13
                        } else {
                            require(line.size() <= MAX_REGEX_BYTES - width) { "Regex line exceeds 256 KiB" }
                            line.write(input, i, width)
                        }
                        i += width
                    }
                    at += n; progress(at, count)
                }
                // Includes the final empty logical line, including an empty file.
                unit(lineStart, line.toByteArray())
            }
            flushUnits()
        }
        } catch (_: StopScan) { }
        ensureActive(active)
        return count
    }
    private class StopScan : RuntimeException(null, null, false, false)

    private fun strict(bytes: ByteArray, offset: Int, length: Int, charset: Charset): String? =
        try { decode(bytes.copyOfRange(offset, offset + length), charset) }
        catch (_: java.nio.charset.CharacterCodingException) { null }
}
