package com.twig.app.ui.largeeditor

import com.twig.app.ui.CodeHighlighter

/** Color a bounded prefix of each logical row; exceeding a budget leaves its remaining text plain. */
internal class WindowHighlightPolicy(text: CharSequence, partialStart: Boolean) {
    companion object {
        const val MAX_LINE_UNITS = 2048
        const val MAX_LINE_RUNS = 256
    }
    private val starts = ArrayList<Int>().apply {
        add(0)
        for (i in text.indices) if (text[i] == '\n') add(i + 1)
    }
    private val ends = IntArray(starts.size) { row ->
        val lineEnd = if (row + 1 < starts.size) starts[row + 1] - 1 else text.length
        var end = minOf(lineEnd, starts[row] + MAX_LINE_UNITS)
        if (end > starts[row] && end < text.length && Character.isHighSurrogate(text[end - 1]) &&
            Character.isLowSurrogate(text[end])) end--
        end
    }
    private val allowed = BooleanArray(starts.size) { row ->
        ends[row] > starts[row] && !(row == 0 && partialStart)
    }
    val hasAllowedRows: Boolean get() = allowed.any { it }
    private fun rowAt(index: Int): Int = starts.binarySearch(index).let { if (it >= 0) it else -it - 2 }.coerceAtLeast(0)

    /** Suppress unsafe colors during lexing without interrupting lexical state tracking.
     * A dense row cannot consume the token budget intended for later ordinary rows.
     */
    inner class Collector {
        private val rows = arrayOfNulls<ArrayList<CodeHighlighter.Token>>(starts.size)
        private val dense = BooleanArray(starts.size)

        fun add(start: Int, end: Int, kind: Int) {
            if (start >= end) return
            for (row in rowAt(start)..rowAt(end - 1)) {
                if (!allowed[row] || dense[row]) continue
                val a = maxOf(start, starts[row]); val b = minOf(end, ends[row])
                if (a >= b) continue
                val tokens = rows[row] ?: ArrayList<CodeHighlighter.Token>().also { rows[row] = it }
                val previous = tokens.lastOrNull()
                if (previous != null && previous.kind == kind && previous.end == a)
                    tokens[tokens.lastIndex] = CodeHighlighter.Token(previous.start, b, kind)
                else if (tokens.size < MAX_LINE_RUNS) tokens.add(CodeHighlighter.Token(a, b, kind))
                else dense[row] = true
            }
        }

        fun tokens(): List<CodeHighlighter.Token> = rows.asSequence().filterNotNull().flatten().take(4096).toList()
    }

    /** Preserve each row's first bounded runs, including a token clipped at the character budget. */
    fun filter(tokens: List<CodeHighlighter.Token>): List<CodeHighlighter.Token> {
        if (!hasAllowedRows || tokens.isEmpty()) return emptyList()
        val counts = IntArray(starts.size)
        val result = ArrayList<CodeHighlighter.Token>()
        for (token in tokens) {
            if (token.start < 0 || token.end <= token.start || token.end > textLength) continue
            val first = rowAt(token.start); val last = rowAt(token.end - 1)
            for (row in first..last) {
                if (!allowed[row] || counts[row] >= MAX_LINE_RUNS) continue
                val start = maxOf(token.start, starts[row]); val end = minOf(token.end, ends[row])
                if (start >= end) continue
                counts[row]++
                result.add(if (start == token.start && end == token.end) token
                    else CodeHighlighter.Token(start, end, token.kind, token.level))
            }
        }
        return result
    }
    private val textLength = text.length
}
