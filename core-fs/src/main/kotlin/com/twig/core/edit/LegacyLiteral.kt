package com.twig.core.edit

import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** Character KMP with original byte endpoints. ASCII-looking GB trail bytes are never matches. */
internal object LegacyLiteral {
    private fun strict(bytes: ByteArray, offset: Int, length: Int, charset: Charset): String? = try {
        charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes, offset, length)).toString()
    } catch (_: java.nio.charset.CharacterCodingException) { null }
    fun scan(source: ByteSnapshot, charset: Charset, bom: Int, start: Long, end: Long, needle: String,
        backwards: Boolean, active: () -> Boolean, progress: (Long) -> Unit, hit: (Long, Long) -> Boolean) {
        require(needle.isNotEmpty())
        TextEncoding.encode(needle, charset) // Reject malformed/unrepresentable queries before scanning.
        val pattern = if (backwards) String(needle.toCharArray().reversedArray()) else needle
        val failure = IntArray(pattern.length); var k = 0
        for (i in 1 until pattern.length) {
            while (k > 0 && pattern[i] != pattern[k]) k = failure[k - 1]
            if (pattern[i] == pattern[k]) k++
            failure[i] = k
        }
        val edges = LongArray(pattern.length); var slot = 0
        var at = if (backwards) end else start
        k = 0
        while (if (backwards) at > start else at < end) {
            ensureActive(active)
            val proposed = if (backwards) maxOf(start, at - TextWindow.WINDOW_BYTES) else at
            val window = TextWindow.load(source, proposed, charset, bom, ::strict, if (backwards) at else end, active)
            check(window.end > window.start && (!backwards || window.end == at))
            val indices = if (backwards) window.text.indices.reversed() else window.text.indices
            for (i in indices) {
                val edge = if (backwards) i + 1 else i
                edges[slot] = if (window.isBoundary(edge)) window.byteAt(edge) else -1
                slot++; if (slot == edges.size) slot = 0
                val char = window.text[i]
                while (k > 0 && char != pattern[k]) k = failure[k - 1]
                if (char == pattern[k]) k++
                if (k == pattern.length) {
                    val other = if (backwards) i else i + 1
                    if (edges[slot] >= 0 && window.isBoundary(other)) {
                        val from = if (backwards) window.byteAt(other) else edges[slot]
                        val to = if (backwards) edges[slot] else window.byteAt(other)
                        if (!hit(from, to)) return
                        k = 0 // Forward replacement is non-overlapping.
                    } else k = failure[k - 1]
                }
            }
            at = if (backwards) window.start else window.end
            progress(at)
        }
    }
}
