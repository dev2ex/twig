package com.twig.app.ui.largeeditor

import com.twig.app.TextCodec
import com.twig.app.ui.CodeHighlighter
import com.twig.core.edit.ByteReader
import com.twig.core.edit.TextWindow
import java.nio.charset.Charset
import java.util.TreeMap

/** Resumable lexical state; checkpoints never own document strings or Android spans. */
internal object WindowLexer {
    data class State(val mode: Int = 0, val close: String = "", val kind: Int = 2,
        val escape: Boolean = false, val lineStart: Boolean = true, val skip: Int = 0, val skipKind: Int = 0)
    data class Result(val state: State, val tokens: List<CodeHighlighter.Token>)

    /** text includes lookahead beyond limit. State describes exactly the first limit UTF-16 units. */
    fun scan(text: String, lang: CodeHighlighter.Lang, initial: State = State(),
        limit: Int = text.length, colors: Boolean = true, policy: WindowHighlightPolicy? = null): Result {
        require(limit in 0..text.length)
        var mode = initial.mode; var close = initial.close; var kind = initial.kind
        var escape = initial.escape; var lineStart = initial.lineStart
        var i = minOf(initial.skip, limit)
        val out = ArrayList<CodeHighlighter.Token>()
        val collector = if (colors) policy?.Collector() else null
        fun tokens(): List<CodeHighlighter.Token> = collector?.tokens() ?: out
        fun token(start: Int, end: Int, type: Int) {
            if (!colors || type < 0 || start >= minOf(end, limit)) return
            if (collector != null) { collector.add(start, minOf(end, limit), type); return }
            val previous = out.lastOrNull()
            if (previous != null && previous.kind == type && previous.end == start)
                out[out.lastIndex] = CodeHighlighter.Token(previous.start, minOf(end, limit), type)
            else if (out.size < 4096) out.add(CodeHighlighter.Token(start, minOf(end, limit), type))
        }
        token(0, i, initial.skipKind)
        if (initial.skip > limit) return Result(initial.copy(skip = initial.skip - limit), tokens())
        var skipKind = 0
        while (i < limit) {
            val start = i
            val c = text[i]
            when (mode) {
                1 -> { // Block comment, raw/triple string, XML comment or Markdown fenced code.
                    if (!lang.markdown) {
                        val closing = text.indexOf(close, i)
                        if (closing in i until limit) {
                            i = closing + close.length; mode = 0; skipKind = kind
                            lineStart = false
                        } else {
                            i = limit
                            lineStart = text[i - 1] == '\n'
                        }
                    } else if (lineStart && text.startsWith(close, i)) {
                        i += close.length; mode = 0; skipKind = kind
                        lineStart = false
                    } else { i++; lineStart = c == '\n' }
                    token(start, i, kind)
                }
                2 -> { // Ordinary quoted string, including SQL doubled quotes.
                    if (escape) { escape = false; i++ }
                    else if (c == '\\' && !lang.sql) { escape = true; i++ }
                    else if (text.startsWith(close, i)) {
                        if (lang.sql && text.startsWith(close + close, i)) i += 2
                        else { i++; mode = if (lang.xml) 4 else 0 }
                    } else if (c == '\n' && !lang.sql) { i++; mode = 0 }
                    else i++
                    lineStart = c == '\n'; skipKind = 1; token(start, i, 1)
                }
                3 -> { // Line comment or heading; newline resets lexical state.
                    i++; token(start, i, kind)
                    if (c == '\n' || c == '\r') { mode = 0; lineStart = true }
                }
                5 -> { // Identifier/number continued across the checkpoint boundary.
                    if (c.isLetterOrDigit() || c == '_' || (kind == 3 && c == '.')) {
                        i++; token(start, i, kind); lineStart = false
                    } else mode = 0
                }
                else -> {
                    val block = if (lang.xml) "<!--" else lang.blockStart
                    val lc = lang.lineComments.firstOrNull { text.startsWith(it, i) }
                    when {
                        block != null && text.startsWith(block, i) -> {
                            close = if (lang.xml) "-->" else lang.blockEnd; kind = 2; mode = 1
                            i += block.length; token(start, i, kind); skipKind = kind; lineStart = false
                        }
                        lang.markdown && lineStart && (text.startsWith("```", i) || text.startsWith("~~~", i)) -> {
                            close = text.substring(i, i + 3); mode = 1; kind = 11
                            i += 3; token(start, i, kind); skipKind = kind; lineStart = false
                        }
                        lang.markdown && lineStart && c == '#' -> { mode = 3; kind = 7 }
                        !lang.xml && !lang.markdown && lc != null -> { mode = 3; kind = 2 }
                        lang.xml && c == '<' -> { mode = 4; i++; token(start, i, 0); lineStart = false }
                        lang.xml && mode == 4 && c == '>' -> { mode = 0; i++; token(start, i, 0); lineStart = false }
                        (c in lang.quotes && (!lang.xml || mode == 4)) || (lang.backtick && c == '`') -> {
                            val triple = lang.triple && text.startsWith("$c$c$c", i)
                            close = if (triple) "$c$c$c" else "$c"
                            mode = if (triple || c == '`') 1 else 2; kind = 1
                            i += close.length; token(start, i, kind); skipKind = kind; lineStart = false
                        }
                        c.isDigit() || c.isLetter() || c == '_' -> {
                            val numeric = c.isDigit()
                            var end = i + 1
                            while (end < text.length && (text[end].isLetterOrDigit() || text[end] == '_' || (numeric && text[end] == '.'))) end++
                            val word = text.substring(i, end)
                            val type = when {
                                lang.xml -> if (mode == 4) 6 else -1
                                numeric -> 3
                                (if (lang.caseInsensitive) word.lowercase() else word) in lang.keywords -> 0
                                end < text.length && text[end] == '(' -> 5
                                lang.typeHl && c.isUpperCase() -> 6
                                else -> -1
                            }
                            i = minOf(end, limit)
                            if (type >= 0) token(start, i, type)
                            if (end > limit && !lang.xml) { mode = 5; kind = type }
                            lineStart = false
                        }
                        else -> { i++; lineStart = c == '\n' || (lineStart && (c == ' ' || c == '\t')) }
                    }
                }
            }
        }
        return Result(State(mode, close, kind, escape, lineStart, (i - limit).coerceAtLeast(0), skipKind), tokens())
    }
}

/** Advance at most 256 KiB per worker turn, so a distant seek cannot monopolize the edit queue.
 * At most 512 sparse checkpoints survive; unknown distant state is shown as plain text until ready.
 */
internal class WindowHighlighter(private val charset: Charset, private val bom: Int) {
    private val checkpoints = TreeMap<Long, WindowLexer.State>().apply { put(bom.toLong(), WindowLexer.State()) }
    private data class Highlighted(val start: Long, val text: String, val tokens: List<CodeHighlighter.Token>)
    private var lastHighlight: Highlighted? = null
    private var language: CodeHighlighter.Lang? = null
    private var revision = -1L
    fun invalidate(from: Long, newRevision: Long) {
        checkpoints.tailMap((from - 512).coerceAtLeast(bom.toLong()), true).clear()
        checkpoints[bom.toLong()] = WindowLexer.State()
        lastHighlight = null
        revision = newRevision
    }
    fun step(source: ByteReader, currentRevision: Long, start: Long, text: String, name: String,
        canRead: (Long, Long) -> Boolean = { _, _ -> true }): List<CodeHighlighter.Token>? {
        val lang = CodeHighlighter.langFor(name) ?: return emptyList()
        if (revision != currentRevision || language !== lang) {
            invalidate(bom.toLong(), currentRevision)
            language = lang
        }
        lastHighlight?.let { if (it.start == start && it.text == text) return it.tokens }
        if (text.length > CodeHighlighter.MAX_HIGHLIGHT) return emptyList()
        val policy = WindowHighlightPolicy(text, partialStart = false)
        if (!policy.hasAllowedRows) return emptyList()
        val checkpoint = checkpoints.floorEntry(start) ?: error("Missing initial lexer checkpoint")
        var at = checkpoint.key; var state = checkpoint.value
        val begin = at
        while (at < start && at - begin < 256 * 1024) {
            // Unknown lexical state is safer than guessing inside a multiline comment.
            // A remote seek must not fetch the skipped prefix just to color this page.
            val count = minOf(source.size - at, TextWindow.WINDOW_BYTES + 4L)
            if (!canRead(at, count)) return emptyList()
            val page = TextWindow.load(source, at, charset, bom, TextCodec::strict)
            var limit = if (start <= page.end) page.indexAt(start) else page.text.length
            if (page.end < source.size) limit = minOf(limit, (page.text.length - 64).coerceAtLeast(1))
            while (!page.isBoundary(limit)) limit--
            check(limit > 0) { "Lexer failed to advance" }
            state = WindowLexer.scan(page.text, lang, state, limit, false).state
            at = page.byteAt(limit)
        }
        checkpoints[at] = state
        while (checkpoints.size > 512) checkpoints.remove(checkNotNull(checkpoints.higherKey(bom.toLong())))
        if (at < start) return null
        return WindowLexer.scan(text, lang, state, policy = policy).tokens.also {
            lastHighlight = Highlighted(start, text, it)
        }
    }
}
