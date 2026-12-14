package com.twig.app.ui

import java.util.UUID

/**
 * Hand-written Markdown → self-contained HTML string conversion (used by the WebView in
 * [TextViewerActivity] preview mode), no third-party library. Only covers a common GFM subset:
 * headings / bold-italic / inline code / links / images / blockquotes / lists / horizontal rules /
 * fenced code blocks / tables / common HTML tags; not pursuing the full CommonMark spec (nested lists, footnotes,
 * etc. are not supported).
 */
object MarkdownHtml {

    /** Class on the `<div>` wrapping every table; see the rule in [CSS]. */
    private const val TABLE_WRAP_CLASS = "table-scroll"

    private val FENCE = Regex("^(`{3,}|~{3,})")
    private val LINE_ENDING = Regex("\\r\\n|[\\r\\n]")
    private val INLINE_BREAK = Regex("(?:(?<![ \\t])([ \\t]+)|(?<!\\\\)(\\\\+))?\\n")
    private val HEADER = Regex("^(#{1,6})\\s+(.*)$")
    private val HR = Regex("^([-*_])\\1{2,}$")
    private val UL = Regex("^[-*+]\\s+(.*)$")
    private val OL = Regex("^\\d+\\.\\s+(.*)$")
    private val TABLE_SEP = Regex("^\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)*\\|?$")
    private const val HTML_SPACE = """[ \t\n\f\r]"""
    private const val HTML_ATTRIBUTE_NAME = """[a-zA-Z_:][\w:.-]*"""
    private const val HTML_ATTRIBUTE_VALUE = """"[^"]*"|'[^']*'|[^\s"'=<>`]+"""
    private const val HTML_ATTRIBUTE =
        """$HTML_SPACE+($HTML_ATTRIBUTE_NAME)(?:$HTML_SPACE*=$HTML_SPACE*($HTML_ATTRIBUTE_VALUE))?"""
    private val HTML_ATTRIBUTES = Regex(HTML_ATTRIBUTE)
    private val HTML_TAG = Regex("""<(/?)([a-zA-Z][a-zA-Z0-9]*)((?:$HTML_ATTRIBUTE)*+)$HTML_SPACE*/?>""")
    private val HTML_BLOCK_TAGS = setOf(
        "blockquote", "center", "details", "div", "dl", "dt", "dd", "figure", "figcaption",
        "h1", "h2", "h3", "h4", "h5", "h6", "hr", "li", "ol", "p", "summary",
        "table", "thead", "tbody", "tfoot", "tr", "th", "td", "ul",
    )
    private val HTML_INLINE_TAGS = setOf(
        "a", "abbr", "b", "br", "code", "del", "em", "i", "img", "kbd", "mark", "s",
        "samp", "small", "span", "strong", "sub", "sup", "u", "var",
    )
    private val HTML_GLOBAL_ATTRIBUTES = setOf("align", "dir", "lang", "title")

    data class Preview(val html: String, val hasTableLayout: Boolean)

    fun render(text: String, preserveSoftBreaks: Boolean = false): Preview {
        val lines = text.split(LINE_ENDING)
        val body = StringBuilder()
        var i = 0
        var inUl = false
        var inOl = false
        var hasTable = false
        fun closeLists() {
            if (inUl) { body.append("</ul>\n"); inUl = false }
            if (inOl) { body.append("</ol>\n"); inOl = false }
        }
        fun startsTable(line: String): Boolean =
            line.contains('|') && i + 1 < lines.size && TABLE_SEP.matches(lines[i + 1].trim())

        fun readParagraph(firstLine: String, listItem: Boolean = false): StringBuilder {
            val paragraph = StringBuilder(firstLine)
            i++
            while (i < lines.size) {
                val continuation = lines[i].trimStart()
                if (isBlockStart(continuation)) break
                if (listItem && (startsTable(continuation) || startsHtmlBlock(continuation))) break
                paragraph.append('\n').append(continuation)
                i++
            }
            return paragraph
        }
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trimStart()

            val fence = FENCE.find(trimmed)
            if (fence != null) {
                closeLists()
                val marker = if (fence.value[0] == '`') "```" else "~~~"
                val lang = trimmed.substring(fence.value.length).trim()
                val langClass = if (lang.isNotEmpty()) " class=\"language-${escape(lang)}\"" else ""
                i++
                var end = i
                var rtl: Boolean? = null
                while (end < lines.size && !lines[end].trimStart().startsWith(marker)) {
                    if (rtl == null) rtl = firstStrongIsRtl(lines[end])
                    end++
                }
                val direction = if (rtl == true) "rtl" else "ltr"
                body.append("<pre dir=\"$direction\"><code$langClass>")
                while (i < end) {
                    body.append("<span dir=\"auto\">").append(escape(lines[i++])).append("</span>\n")
                }
                if (i < lines.size) i++ // skip the closing fence line
                body.append("</code></pre>\n")
                continue
            }

            if (startsTable(trimmed)) {
                closeLists()
                hasTable = true
                // Wrapped in a scroller: a wide table has to scroll on its own rather than either
                // squeeze its columns to shreds or push the whole page sideways. See TABLE_WRAP_CLASS.
                val headers = splitRow(trimmed)
                val direction = if (firstStrongIsRtl(headers.joinToString(" ")) == true) "rtl" else "ltr"
                body.append("<div class=\"$TABLE_WRAP_CLASS\" dir=\"$direction\"><table><thead><tr>")
                for (h in headers) body.append("<th dir=\"auto\">").append(inline(h)).append("</th>")
                body.append("</tr></thead><tbody>\n")
                i += 2
                while (i < lines.size && lines[i].isNotBlank() && lines[i].contains('|')) {
                    body.append("<tr>")
                    for (c in splitRow(lines[i].trim())) body.append("<td dir=\"auto\">").append(inline(c)).append("</td>")
                    body.append("</tr>\n")
                    i++
                }
                body.append("</tbody></table></div>\n")
                continue
            }

            val header = HEADER.find(trimmed)
            if (header != null) {
                closeLists()
                val level = header.groupValues[1].length
                body.append("<h$level dir=\"auto\">").append(inline(header.groupValues[2])).append("</h$level>\n")
                i++; continue
            }

            if (trimmed.startsWith(">")) {
                closeLists()
                body.append("<blockquote dir=\"auto\">")
                val paragraph = StringBuilder()
                var firstParagraph = true
                while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                    val content = lines[i++].trimStart().removePrefix(">").trimStart()
                    if (content.isBlank()) {
                        if (paragraph.isNotEmpty()) {
                            appendParagraph(body, paragraph, preserveSoftBreaks, autoDirection = !firstParagraph)
                            firstParagraph = false
                            paragraph.clear()
                        }
                    } else {
                        if (paragraph.isNotEmpty()) paragraph.append('\n')
                        paragraph.append(content)
                    }
                }
                appendParagraph(body, paragraph, preserveSoftBreaks, autoDirection = !firstParagraph)
                body.append("</blockquote>\n")
                continue
            }

            if (HR.matches(trimmed)) {
                closeLists()
                body.append("<hr>\n")
                i++; continue
            }

            val ul = UL.find(trimmed)
            if (ul != null) {
                if (inOl) { body.append("</ol>\n"); inOl = false }
                if (!inUl) { body.append("<ul>\n"); inUl = true }
                val item = readParagraph(ul.groupValues[1], listItem = true)
                body.append("<li dir=\"auto\">")
                    .append(inline(item.toString(), preserveSoftBreaks = preserveSoftBreaks)).append("</li>\n")
                continue
            }
            val ol = OL.find(trimmed)
            if (ol != null) {
                if (inUl) { body.append("</ul>\n"); inUl = false }
                if (!inOl) { body.append("<ol>\n"); inOl = true }
                val item = readParagraph(ol.groupValues[1], listItem = true)
                body.append("<li dir=\"auto\">")
                    .append(inline(item.toString(), preserveSoftBreaks = preserveSoftBreaks)).append("</li>\n")
                continue
            }

            closeLists()
            if (trimmed.isBlank()) { i++; continue }
            appendParagraph(body, readParagraph(trimmed), preserveSoftBreaks)
        }
        closeLists()
        val nonce = if (hasTable) UUID.randomUUID().toString() else null
        val scriptPolicy = if (nonce != null) "script-src 'nonce-$nonce'; " else ""
        val script = if (nonce != null) "<script nonce=\"$nonce\">$TABLE_LAYOUT</script>" else ""
        val html = "<!doctype html><html><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; " +
            scriptPolicy +
            "style-src 'unsafe-inline'; img-src 'self' data: http: https:; base-uri 'none'; form-action 'none'\">" +
            "<style>$CSS</style></head><body>$body$script</body></html>"
        return Preview(html, hasTable)
    }

    private fun appendParagraph(body: StringBuilder, text: StringBuilder, preserveSoftBreaks: Boolean, autoDirection: Boolean = true) {
        if (text.isNotEmpty()) {
            if (startsHtmlBlock(text)) {
                body.append(inline(text.toString(), htmlBlock = true)).append('\n')
                return
            }
            // The first paragraph in a quote inherits direction so the quote can inspect its text.
            body.append(if (autoDirection) "<p dir=\"auto\">" else "<p>")
                .append(inline(text.toString(), preserveSoftBreaks = preserveSoftBreaks)).append("</p>\n")
        }
    }

    private fun firstStrongIsRtl(text: String): Boolean? {
        var offset = 0
        while (offset < text.length) {
            val codePoint = text.codePointAt(offset)
            when (Character.getDirectionality(codePoint)) {
                Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return false
                Character.DIRECTIONALITY_RIGHT_TO_LEFT,
                Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return true
            }
            offset += Character.charCount(codePoint)
        }
        return null
    }

    private fun startsHtmlBlock(text: CharSequence): Boolean =
        HTML_TAG.matchAt(text, 0)?.groupValues?.get(2)?.lowercase() in HTML_BLOCK_TAGS

    private fun isBlockStart(t: String): Boolean =
        t.isEmpty() || HEADER.containsMatchIn(t) || UL.containsMatchIn(t) || OL.containsMatchIn(t) ||
            HR.matches(t) || t.startsWith(">") || FENCE.containsMatchIn(t) || t.startsWith("|")

    private fun splitRow(row: String): List<String> =
        row.trim().removePrefix("|").removeSuffix("|").split('|').map { it.trim() }

    private fun renderBreaks(text: String, preserveSoftBreaks: Boolean, htmlBlock: Boolean): String =
        INLINE_BREAK.replace(text) { match ->
            val spaces = match.groupValues[1]
            val slashes = match.groupValues[2].length
            val hardBreak = spaces.endsWith("  ") || slashes % 2 != 0
            "\\".repeat(slashes / 2) + lineBreak(hardBreak, preserveSoftBreaks, htmlBlock)
        }

    private fun lineBreak(hardBreak: Boolean, preserveSoftBreaks: Boolean, htmlBlock: Boolean): String = when {
        htmlBlock -> "\n"
        hardBreak || preserveSoftBreaks -> "<br>\n"
        else -> " "
    }

    /** Inline grammar: code, emphasis, images, links and allowed HTML tags. */
    private fun inline(text: String, htmlBlock: Boolean = false, preserveSoftBreaks: Boolean = false): String {
        val n = text.length
        val out = StringBuilder()
        var i = 0
        while (i < n) {
            val c = text[i]
            when {
                c == '\n' -> {
                    val hardBreak = i >= 2 && text[i - 1] == ' ' && text[i - 2] == ' '
                    while (out.isNotEmpty() && (out.last() == ' ' || out.last() == '\t')) {
                        out.setLength(out.length - 1)
                    }
                    out.append(lineBreak(hardBreak, preserveSoftBreaks, htmlBlock))
                    i++
                }
                c == '\\' && i + 1 < n && text[i + 1] == '<' -> {
                    out.append("&lt;")
                    i += 2
                }
                c == '\\' -> {
                    val start = i
                    while (i < n && text[i] == '\\') i++
                    val count = i - start
                    // A backslash immediately before a newline marks a hard break.
                    // Each escaped pair represents one literal backslash.
                    if (i < n && text[i] == '\n') {
                        repeat(count / 2) { out.append('\\') }
                        out.append(lineBreak(count % 2 != 0, preserveSoftBreaks, htmlBlock))
                        i++
                    } else {
                        out.append(text, start, i)
                    }
                }
                c == '`' -> {
                    val close = text.indexOf('`', i + 1)
                    if (close > i) {
                        out.append("<code dir=\"ltr\">").append(escape(text.substring(i + 1, close).replace('\n', ' '))).append("</code>"); i = close + 1
                    } else { out.append(c); i++ }
                }
                (c == '*' || c == '_') && i + 1 < n && text[i + 1] == c -> {
                    val close = text.indexOf("$c$c", i + 2)
                    if (close > i) {
                        val content = escape(text.substring(i + 2, close))
                        out.append("<strong>").append(renderBreaks(content, preserveSoftBreaks, htmlBlock)).append("</strong>")
                        i = close + 2
                    } else { out.append(c); i++ }
                }
                c == '*' || c == '_' -> {
                    val close = text.indexOf(c, i + 1)
                    if (close > i) {
                        val content = escape(text.substring(i + 1, close))
                        out.append("<em>").append(renderBreaks(content, preserveSoftBreaks, htmlBlock)).append("</em>")
                        i = close + 1
                    } else { out.append(c); i++ }
                }
                c == '!' && i + 1 < n && text[i + 1] == '[' -> {
                    val link = parseLink(text, i + 1, n)
                    if (link != null) {
                        out.append("<img alt=\"").append(escape(link.first.replace('\n', ' ')))
                            .append("\" src=\"").append(escape(link.second.replace('\n', ' '))).append("\">")
                        i = link.third
                    } else { out.append(c); i++ }
                }
                c == '[' -> {
                    val link = parseLink(text, i, n)
                    if (link != null) {
                        out.append("<a href=\"").append(escape(link.second.replace('\n', ' '))).append("\">")
                            .append(renderBreaks(escape(link.first), preserveSoftBreaks, htmlBlock)).append("</a>")
                        i = link.third
                    } else { out.append(c); i++ }
                }
                c == '<' -> {
                    val tag = HTML_TAG.matchAt(text, i)
                    if (tag == null || !appendHtmlTag(out, tag)) {
                        out.append("&lt;")
                        i++
                    } else {
                        i = tag.range.last + 1
                    }
                }
                else -> { out.appendEscaped(c); i++ }
            }
        }
        return out.toString()
    }

    private fun appendHtmlTag(out: StringBuilder, tag: MatchResult): Boolean {
        val closing = tag.groupValues[1]
        val element = tag.groupValues[2].lowercase()
        if (element !in HTML_INLINE_TAGS && element !in HTML_BLOCK_TAGS) return false
        out.append('<').append(closing).append(element)
        if (closing.isEmpty()) {
            for (attribute in HTML_ATTRIBUTES.findAll(tag.groupValues[3])) {
                val key = attribute.groupValues[1].lowercase()
                val allowed = key in HTML_GLOBAL_ATTRIBUTES || when (element) {
                    "a" -> key == "href"
                    "img" -> key == "src" || key == "alt" || key == "width" || key == "height"
                    "details" -> key == "open"
                    "th", "td" -> key == "colspan" || key == "rowspan"
                    else -> false
                }
                if (allowed) {
                    out.append(' ').append(key)
                    val value = attribute.groups[2]?.value ?: continue
                    val raw = if (value.first() == '"' || value.first() == '\'') {
                        value.substring(1, value.lastIndex)
                    } else {
                        value
                    }
                    out.append("=\"").append(raw.replace("\"", "&quot;")).append('"')
                }
            }
        }
        out.append('>')
        return true
    }

    /** Parses `[text](url)` starting from `[`; returns (text, url, endIndex) or null (incomplete format). */
    private fun parseLink(text: String, bracketStart: Int, end: Int): Triple<String, String, Int>? {
        val labelEnd = text.indexOf(']', bracketStart + 1)
        if (labelEnd < 0 || labelEnd + 1 >= end || text[labelEnd + 1] != '(') return null
        val urlEnd = text.indexOf(')', labelEnd + 2)
        if (urlEnd < 0) return null
        return Triple(text.substring(bracketStart + 1, labelEnd), text.substring(labelEnd + 2, urlEnd), urlEnd + 1)
    }

    private fun escape(s: String): String = buildString(s.length) {
        for (c in s) appendEscaped(c)
    }

    private fun StringBuilder.appendEscaped(c: Char) {
        when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(c)
        }
    }

    /**
     * The actual background color of the preview page, one-to-one with `body`'s `background` in
     * [CSS] below — putting them in the same file is so that any change is visible in both places
     * at once (callers use this to tint the navigation bar). [dark] is provided by the caller
     * based on whether the current mode is dark: this is exactly what the WebView's
     * `prefers-color-scheme` tracks.
     */
    fun pageBg(dark: Boolean): Int = if (dark) 0xFF0D1117.toInt() else 0xFFFFFFFF.toInt()

    private const val TABLE_LAYOUT = """
        (() => {
            const tables = document.querySelectorAll(".$TABLE_WRAP_CLASS > table");
            if (!tables.length) return;

            function compact(rows, columns, budget) {
                for (const cells of columns) {
                    for (const cell of cells) cell.style.removeProperty("max-width");
                }
                const heights = rows.map(row => row.offsetHeight);
                for (const cells of columns) {
                    if (!budget.remaining) break;
                    if (cells.some(cell => cell.querySelector("img"))) continue;
                    const first = cells[0];
                    const style = getComputedStyle(first);
                    const padding = parseFloat(style.paddingLeft) + parseFloat(style.paddingRight);
                    let high = Math.floor(first.clientWidth - padding);
                    let low = 0;
                    const original = high;
                    // A bounded binary search keeps the number of synchronous layouts predictable.
                    for (let attempt = 0; attempt < 5 && high - low > 1 && budget.remaining; attempt++) {
                        budget.remaining--;
                        const width = Math.floor((low + high) / 2);
                        for (const cell of cells) cell.style.maxWidth = width + "px";
                        if (rows.some((row, index) => row.offsetHeight > heights[index])) {
                            low = width;
                        } else {
                            high = width;
                        }
                    }
                    for (const cell of cells) {
                        cell.style.maxWidth = high < original ? high + "px" : "";
                    }
                }
            }

            const layouts = [];
            let remainingCells = 512;
            for (const table of tables) {
                const rows = Array.from(table.rows);
                if (!rows.length || rows.length > remainingCells) continue;
                const columns = [];
                let cellCount = 0;
                for (const row of rows) {
                    cellCount += row.cells.length;
                    if (cellCount > remainingCells) break;
                    for (const [index, cell] of Array.from(row.cells).entries()) {
                        if (!columns[index]) columns[index] = [];
                        columns[index].push(cell);
                    }
                }
                if (cellCount > remainingCells) continue;
                if (columns.some(cells => cells.some(cell => cell.colSpan !== 1 || cell.rowSpan !== 1))) continue;
                remainingCells -= cellCount;
                layouts.push({rows, columns});
            }

            let viewportWidth = -1;
            function layout() {
                const width = document.documentElement.clientWidth;
                if (width === viewportWidth) return;
                viewportWidth = width;
                const budget = {remaining: 80};
                for (const {rows, columns} of layouts) compact(rows, columns, budget);
            }
            window.addEventListener("load", () => {
                layout();
                window.addEventListener("resize", () => requestAnimationFrame(layout));
            }, {once: true});
        })();
    """

    private const val CSS = """
        :root { color-scheme: light dark;
            /* Viewport minus body padding, cell padding and the collapsed cell border. */
            --table-cell-content-width: calc(100vw - 32px - 24px - 1px); }
        body { font-family: -apple-system, Roboto, sans-serif; line-height: 1.6; padding: 16px;
            margin: 0; color: #24292e; background: #ffffff; word-wrap: break-word; }
        h1, h2, h3, h4, h5, h6 { font-weight: 600; margin: 1.2em 0 .5em; }
        h1, h2 { border-bottom: 1px solid rgba(128,128,128,.3); padding-bottom: .3em; }
        h1 { font-size: 1.8em; } h2 { font-size: 1.5em; } h3 { font-size: 1.25em; }
        p { margin: .6em 0; }
        a { color: #0969da; }
        code { font-family: monospace; background: rgba(128,128,128,.15); padding: .15em .35em;
            border-radius: 4px; font-size: .9em; }
        pre { background: rgba(128,128,128,.12); border-radius: 6px; overflow-x: auto; }
        /* All lines align within the width of the longest line or the viewport, whichever is wider. */
        pre code { display: block; background: none; padding: 12px; white-space: normal;
            box-sizing: border-box; width: max-content; min-width: 100%; }
        pre code > span { display: block; white-space: pre; text-align: start; min-height: 1.6em; }
        /* Cap individual cells and let the wrapper scroll at the table's combined column width. */
        .$TABLE_WRAP_CLASS { overflow-x: auto; max-width: 100%; margin: .6em 0; }
        .$TABLE_WRAP_CLASS > table { width: max-content; }
        blockquote { margin: .6em 0; padding: 0 1em; color: #656d76; border-inline-start: 4px solid #d0d7de; }
        table { border-collapse: collapse; margin: 0; }
        th, td { border: 1px solid #d0d7de; padding: 6px 12px;
            max-width: var(--table-cell-content-width); overflow-wrap: anywhere; }
        th { font-weight: 600; }
        ul, ol { padding: 0; margin: .6em 0; }
        li { margin-inline-start: 1.6em; }
        li[dir="auto"]:dir(rtl) { list-style-position: inside; margin-inline-start: 0; }
        img { max-width: 100%; max-width: min(100%, calc(100vw - 32px)); height: auto; }
        /* Avoid cell-relative percentages so the cap applies during intrinsic column sizing. */
        table img { max-width: var(--table-cell-content-width);
            max-width: min(240px, var(--table-cell-content-width)); }
        hr { border: none; height: 1px; background: rgba(128,128,128,.3); margin: 1.2em 0; }
        @media (prefers-color-scheme: dark) {
            body { color: #e6edf3; background: #0d1117; }
            a { color: #58a6ff; }
            blockquote { color: #8b949e; border-inline-start-color: #3b434b; }
            th, td { border-color: #30363d; }
            hr { background: #30363d; }
        }
    """
}
