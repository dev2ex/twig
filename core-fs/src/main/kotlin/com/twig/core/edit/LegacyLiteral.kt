package com.twig.core.edit

import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** Code-point KMP with original byte endpoints, also used for Unicode case-insensitive literals. */
internal object LegacyLiteral {
    private fun strict(bytes: ByteArray, offset: Int, length: Int, charset: Charset): String? = try {
        charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes, offset, length)).toString()
    } catch (_: java.nio.charset.CharacterCodingException) { null }
    fun scan(source: ByteSnapshot, charset: Charset, bom: Int, start: Long, end: Long, needle: String,
        backwards: Boolean, active: () -> Boolean, progress: (Long) -> Unit, ignoreCase: Boolean = false,
        hit: (Long, Long) -> Boolean) {
        require(needle.isNotEmpty())
        if (!ignoreCase) TextEncoding.encode(needle, charset)
        fun fold(code: Int) = if (ignoreCase) Character.toLowerCase(Character.toUpperCase(code)) else code
        val pattern = needle.codePoints().toArray().also { codes ->
            require(codes.none { it in 0xD800..0xDFFF }) { "Query contains an unpaired surrogate" }
            for (i in codes.indices) codes[i] = fold(codes[i])
            if (backwards) codes.reverse()
        }
        val failure = IntArray(pattern.size); var k = 0
        for (i in 1 until pattern.size) {
            while (k > 0 && pattern[i] != pattern[k]) k = failure[k - 1]
            if (pattern[i] == pattern[k]) k++
            failure[i] = k
        }
        val edges = LongArray(pattern.size); var slot = 0
        var at = if (backwards) end else start
        k = 0
        while (if (backwards) at > start else at < end) {
            ensureActive(active)
            val proposed = if (backwards) maxOf(start, at - TextWindow.WINDOW_BYTES) else at
            val window = TextWindow.load(source, proposed, charset, bom, ::strict, if (backwards) at else end, active)
            check(window.end > window.start && (!backwards || window.end == at))
            var index = if (backwards) window.text.length else 0
            while (if (backwards) index > 0 else index < window.text.length) {
                val code = if (backwards) Character.codePointBefore(window.text, index)
                    else Character.codePointAt(window.text, index)
                val width = Character.charCount(code)
                val fromIndex = if (backwards) index - width else index
                val toIndex = if (backwards) index else index + width
                edges[slot] = window.byteAt(if (backwards) toIndex else fromIndex)
                slot++; if (slot == edges.size) slot = 0
                val char = fold(code)
                while (k > 0 && char != pattern[k]) k = failure[k - 1]
                if (char == pattern[k]) k++
                if (k == pattern.size) {
                    val other = window.byteAt(if (backwards) fromIndex else toIndex)
                    val from = if (backwards) other else edges[slot]
                    val to = if (backwards) edges[slot] else other
                    if (!hit(from, to)) return
                    k = 0 // Forward replacement is non-overlapping.
                }
                index = if (backwards) fromIndex else toIndex
            }
            at = if (backwards) window.start else window.end
            progress(at)
        }
    }
}
