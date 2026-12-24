package com.twig.core.edit

import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** Byte ranges and expanded replacement belong to the frozen document revision, not a viewport. */
data class TextMatch(val start: Long, val end: Long, val replacement: String)

object TextSearch {
    private fun strict(bytes: ByteArray, offset: Int, length: Int, charset: Charset): String? = try {
        charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes, offset, length)).toString()
    } catch (_: java.nio.charset.CharacterCodingException) { null }

    /** Next search stops at the first hit. Previous literal search reads backwards, without a BOF scan. */
    fun find(source: ByteSnapshot, charset: Charset, bom: Int, request: ReplaceRequest, from: Long,
        backwards: Boolean = false, regex: RegexRunner = JavaRegexRunner,
        active: () -> Boolean = { true }, progress: (Long, Long) -> Unit = { _, _ -> },
        excludeZeroAt: Long? = null): TextMatch? {
        require(TextWindow.supports(charset))
        require(request.find.length <= BatchReplace.MAX_QUERY_UNITS && request.replacement.length <= BatchReplace.MAX_QUERY_UNITS)
        val lower = maxOf(bom.toLong(), request.start)
        val upper = minOf(source.size, request.end)
        require(lower in bom.toLong()..upper)
        val cursor = from.coerceIn(lower, upper)
        if (request.mode == ReplaceMode.LITERAL && backwards) {
            require(TextWindow.load(source, lower, charset, bom, ::strict, active = active).start == lower)
            require(TextWindow.load(source, cursor, charset, bom, ::strict, active = active).start == cursor)
            return previousLiteral(source, charset, bom, request.copy(start = lower, end = cursor), active, progress)
        }
        var result: TextMatch? = null
        fun scan(start: Long, end: Long, excludeEnd: Boolean = false) {
            BatchReplace.scan(source, charset, bom, request.copy(start = start, end = end), regex, active, progress,
                firstFrom = cursor.takeUnless { backwards }, skipEmptyAtStart = excludeZeroAt == cursor) onHit@{ a, b, _, _, value ->
                if (a == b && a == excludeZeroAt) return@onHit !backwards
                if (backwards) {
                    if (b <= cursor && (!excludeEnd || a < end)) result = TextMatch(a, b, value)
                    a < cursor
                } else if (a >= cursor) { result = TextMatch(a, b, value); false } else true
            }
        }
        when (request.mode) {
            ReplaceMode.LITERAL -> scan(cursor, upper)
            ReplaceMode.REGEX_RANGE -> scan(lower, upper)
            ReplaceMode.REGEX_LINES -> {
                if (!backwards) scan(lineStart(source, cursor, lower, charset, bom), upper)
                else {
                    var end = lineEnd(source, cursor, upper, charset)
                    var interior = false
                    while (true) {
                        ensureActive(active)
                        val proposed = maxOf(lower, end - 64 * 1024)
                        val aligned = TextWindow.load(source, proposed, charset, bom, ::strict, active = active).start.coerceAtMost(end)
                        val start = lineStart(source, aligned, lower, charset, bom)
                        scan(start, end, interior)
                        if (result != null || start == lower) break
                        end = start; interior = true
                    }
                }
            }
        }
        return result
    }
    /** Collect only hits intersecting a loaded window, with bounded context for boundary matches.
     * Regex units retain their original line/range boundaries, so anchors and lookarounds agree
     * with navigation. An oversized regex line is deliberately left to explicit Find.
     */
    fun highlights(source: ByteSnapshot, charset: Charset, bom: Int, request: ReplaceRequest,
        start: Long, end: Long, regex: RegexRunner = JavaRegexRunner,
        active: () -> Boolean = { true }): List<Pair<Long, Long>> {
        require(request.find.length <= BatchReplace.MAX_QUERY_UNITS) { "Query is too large" }
        if (start >= end || (request.mode == ReplaceMode.LITERAL && request.find.isEmpty())) return emptyList()
        val lower = maxOf(bom.toLong(), request.start)
        val upper = minOf(source.size, request.end)
        if (end <= lower || start >= upper) return emptyList()
        val from: Long
        val to: Long
        when (request.mode) {
            ReplaceMode.LITERAL -> {
                // Four bytes per UTF-16 unit bounds every supported encoding.
                val overlap = request.find.length.toLong() * 4
                from = TextWindow.load(source, maxOf(lower, start - overlap), charset, bom, ::strict, active = active).start.coerceAtLeast(lower)
                // Align forwards at the right edge without excluding a complete boundary match.
                val proposed = minOf(upper, end + overlap)
                val aligned = TextWindow.load(source, proposed, charset, bom, ::strict, active = active).start
                to = if (aligned < proposed) TextWindow.load(source, minOf(upper, proposed + 4), charset, bom, ::strict, active = active).start else aligned
            }
            ReplaceMode.REGEX_LINES -> {
                from = try { lineStart(source, maxOf(start, lower), lower, charset, bom) }
                    catch (_: IllegalArgumentException) { return emptyList() }
                to = try { lineEnd(source, minOf(end, upper), upper, charset) }
                    catch (_: IllegalArgumentException) { return emptyList() }
                if (to - from > BatchReplace.MAX_REGEX_RANGE_BYTES) return emptyList()
            }
            ReplaceMode.REGEX_RANGE -> { from = lower; to = upper }
        }
        val result = ArrayList<Pair<Long, Long>>()
        BatchReplace.scan(source, charset, bom, request.copy(start = from, end = to, replacement = ""), regex, active) { a, b, _, _, _ ->
            if (a < end && b > start) result.add(a to b)
            a < end
        }
        return result
    }
    private fun previousLiteral(source: ByteSnapshot, charset: Charset, bom: Int, request: ReplaceRequest,
        active: () -> Boolean, progress: (Long, Long) -> Unit): TextMatch? {
        require(request.find.isNotEmpty() && request.find.length <= BatchReplace.MAX_QUERY_UNITS)
        if (TextEncoding.legacy(charset) || !request.matchCase) {
            var result: TextMatch? = null
            LegacyLiteral.scan(source, charset, bom, request.start, request.end, request.find, true, active,
                { progress(it, 0) }, ignoreCase = !request.matchCase) { from, to ->
                result = TextMatch(from, to, request.replacement); false
            }
            return result
        }
        val encoded = charset.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(request.find))
        val needle = ByteArray(encoded.remaining()).also { encoded.get(it) }.reversedArray()
        val failure = IntArray(needle.size); var k = 0
        for (i in 1 until needle.size) {
            while (k > 0 && needle[i] != needle[k]) k = failure[k - 1]
            if (needle[i] == needle[k]) k++
            failure[i] = k
        }
        val buffer = ByteArray(64 * 1024)
        var end = request.end; k = 0
        while (end > request.start) {
            ensureActive(active)
            val n = minOf(buffer.size.toLong(), end - request.start).toInt()
            val start = end - n
            source.readFully(start, buffer, 0, n)
            for (i in n - 1 downTo 0) {
                while (k > 0 && buffer[i] != needle[k]) k = failure[k - 1]
                if (buffer[i] == needle[k]) k++
                if (k == needle.size) {
                    val at = start + i
                    if (charset == Charsets.UTF_8 || (at - bom) % 2 == 0L)
                        return TextMatch(at, at + needle.size, request.replacement)
                    k = failure[k - 1]
                }
            }
            end = start; progress(end, 0)
        }
        return null
    }
    private fun unit(bytes: ByteArray, at: Int, charset: Charset): Int =
        if (TextEncoding.unitBytes(charset) == 1) bytes[at].toInt() and 255
        else if (charset == Charsets.UTF_16LE) (bytes[at].toInt() and 255) or ((bytes[at + 1].toInt() and 255) shl 8)
        else ((bytes[at].toInt() and 255) shl 8) or (bytes[at + 1].toInt() and 255)

    private fun lineStart(source: ByteSnapshot, at: Long, lower: Long, charset: Charset, bom: Int): Long {
        val width = TextEncoding.unitBytes(charset)
        val begin = maxOf(lower, at - BatchReplace.MAX_REGEX_BYTES - width)
        val bytes = ByteArray((at - begin).toInt()).also { source.readFully(begin, it) }
        var i = bytes.size - width
        while (i >= 0) {
            val c = unit(bytes, i, charset)
            if (c == 10 || c == 13) {
                var start = begin + i + width
                if (c == 13 && start < source.size) {
                    val next = ByteArray(width).also { source.readFully(start, it) }
                    if (unit(next, 0, charset) == 10) start += width
                }
                return start
            }
            i -= width
        }
        require(begin == lower) { "Regex line exceeds 256 KiB" }
        return lower.coerceAtLeast(bom.toLong())
    }
    private fun lineEnd(source: ByteSnapshot, at: Long, upper: Long, charset: Charset): Long {
        val width = TextEncoding.unitBytes(charset)
        val n = minOf(upper - at, BatchReplace.MAX_REGEX_BYTES.toLong() + width).toInt()
        val bytes = ByteArray(n).also { source.readFully(at, it) }
        var i = 0
        while (i < n) {
            val c = unit(bytes, i, charset)
            if (c == 10 || c == 13) return at + i
            i += width
        }
        require(at + n == upper) { "Regex line exceeds 256 KiB" }
        return upper
    }
}
