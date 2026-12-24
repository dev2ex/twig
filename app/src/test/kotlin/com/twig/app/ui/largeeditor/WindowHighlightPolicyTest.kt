package com.twig.app.ui.largeeditor

import android.app.Activity
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import com.twig.app.ui.CodeHighlighter.Token
import com.twig.core.edit.TextWindow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.twig.app.ui.CodeHighlighter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WindowHighlightPolicyTest {
    private fun withView(source: String, body: (LargeTextView, BaseInputConnection) -> Unit) {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            val view = LargeTextView(controller.get())
            controller.get().setContentView(view)
            view.wrap = false
            view.documentSize = source.toByteArray().size.toLong()
            view.show(TextWindow.fromText(0, source, Charsets.UTF_8), Charsets.UTF_8)
            view.layout(0, 0, 360, 240)
            view.editable = true
            val input = view.onCreateInputConnection(EditorInfo()) as BaseInputConnection
            view.editable = false
            body(view, input)
        } finally { controller.pause().stop().destroy() }
    }

    private fun colors(text: Spanned) = text.getSpans(0, text.length, ForegroundColorSpan::class.java)

    @Test fun `prefix clipping never splits an emoji at the character budget`() {
        val source = "x".repeat(2047) + "😀tail\nval a=1"
        val tokens = WindowHighlightPolicy(source, false).filter(listOf(Token(0, source.length, 1)))
        assertEquals(2047, tokens.first().end)
        assertEquals(source.indexOf('\n') + 1, tokens.last().start)
        val collector = WindowHighlightPolicy(source, false).Collector()
        collector.add(0, source.length, 1)
        assertEquals(tokens.map { it.start to it.end }, collector.tokens().map { it.start to it.end })
    }

    @Test fun `following highlight results cannot color a replacement row or a new generation`() {
        withView("val first = true") { view, _ ->
            view.documentSize = 10000
            val original = TextWindow.fromText(1000, "val tail = true", Charsets.UTF_8)
            fun rows(window: TextWindow) = FollowingRows(com.twig.core.edit.TextLineRange(0, 999), 1,
                listOf(FollowingRow(com.twig.core.edit.TextLineRange(1000, window.end), window)), true, 0)
            view.applyFollowingRows(view.generation, rows(original))
            assertTrue(view.highlightWindows.any { it === original })
            val replacement = TextWindow.fromText(1000, "val next = true", Charsets.UTF_8)
            view.applyFollowingRows(view.generation, rows(replacement))
            val field = LargeTextView::class.java.getDeclaredField("followingLayouts").apply { isAccessible = true }
            fun target() = ((field.get(view) as List<*>).single() as android.text.Layout).text as Spanned
            view.applyHighlight(view.generation, listOf(Token(0, 3, 0)), original)
            assertTrue(colors(target()).isEmpty())
            view.applyHighlight(view.generation - 1, listOf(Token(0, 3, 0)), replacement)
            assertTrue(colors(target()).isEmpty())
            view.applyHighlight(view.generation, listOf(Token(0, 3, 0)), replacement)
            assertEquals(1, colors(target()).size)
        }
    }

    @Test fun `scrolling preserves overlapping comment and code colors before the lexer returns`() {
        val preceding = "before\n"
        val overlap = "/* comment */\nval value = true\n"
        withView(preceding + overlap) { view, _ ->
            val tokens = listOf(Token(0, 13, 2), Token(14, 17, 0))
            view.applyHighlight(view.generation, tokens.map { it.copy(
                start = it.start + preceding.length, end = it.end + preceding.length) })

            val next = TextWindow.fromText(preceding.length.toLong(), overlap + "val next = false", Charsets.UTF_8)
            view.documentSize = next.end
            view.navigate(next, Charsets.UTF_8, next.start, next.start)
            view.editable = true
            val text = (view.onCreateInputConnection(EditorInfo()) as BaseInputConnection).editable!!
            val retained = colors(text)
            assertEquals(tokens.map { it.start to it.end },
                retained.map { text.getSpanStart(it) to text.getSpanEnd(it) })

            view.applyHighlight(view.generation, tokens + Token(overlap.length, overlap.length + 3, 0), next)
            assertEquals(3, colors(text).size)
            assertTrue(retained.all { it in colors(text) })
        }
    }

    @Test fun `viewing and editing both retain the bounded long row prefix and short row colors`() {
        val source = "x".repeat(4096) + "\nval a=1"
        withView(source) { view, input ->
            val text = input.editable!!
            val tokens = listOf(Token(0, 4096, 0), Token(4097, source.length, 1))
            for (editing in listOf(false, true, false)) {
                view.editable = editing
                view.applyHighlight(view.generation, tokens)
                assertEquals(2, colors(text).size)
                assertEquals(listOf(0 to 2048, 4097 to source.length),
                    colors(text).map { text.getSpanStart(it) to text.getSpanEnd(it) }.sortedBy { it.first })
                assertEquals(source, view.windowText)
            }
        }
    }

    @Test fun `a dense row retains its first color runs without disabling its neighbor`() {
        val source = "val ".repeat(400) + "\nval a=1"
        withView(source) { view, input ->
            val tokens = (0 until 1600 step 4).map { Token(it, it + 3, 0) } + Token(1601, source.length, 0)
            for (editing in listOf(false, true, false)) {
                view.editable = editing
                view.applyHighlight(view.generation, tokens)
                assertEquals(WindowHighlightPolicy.MAX_LINE_RUNS + 1, colors(input.editable!!).size)
                assertTrue(colors(input.editable!!).any { input.editable!!.getSpanStart(it) == 1601 })
            }
        }
    }

    @Test fun `known line boundaries restore eligible fragments in viewing mode`() {
        withView("placeholder") { view, _ ->
            view.documentSize = 1000
            view.show(TextWindow.fromText(100, "val a=1\nval b=2\ntail", Charsets.UTF_8), Charsets.UTF_8)
            // show replaces the Editable, so obtain its current connection for inspecting spans.
            view.editable = true
            val text = (view.onCreateInputConnection(EditorInfo()) as BaseInputConnection).editable!!
            view.editable = false
            val tokens = listOf(Token(0, 3, 0), Token(8, 11, 0), Token(16, 20, 0))
            view.applyHighlight(view.generation, tokens)
            assertEquals(2, colors(text).size)
            assertTrue(colors(text).none { text.getSpanStart(it) == 0 })
            view.applyLineNumbers(view.generation, 2, startsLine = true)
            view.applyHighlight(view.generation, tokens)
            assertEquals(3, colors(text).size)
        }
    }

    @Test fun `Chinese composition crossing the prefix limit preserves earlier colors and the encoded edit`() {
        val source = "x".repeat(WindowHighlightPolicy.MAX_LINE_UNITS - 1)
        withView(source) { view, input ->
            view.editable = true
            input.setSelection(source.length, source.length)
            val changes = ArrayList<Triple<Long, Long, String>>()
            view.onDelta = { a, b, s -> changes.add(Triple(a, b, s)) }
            view.applyHighlight(view.generation, listOf(Token(0, source.length, 0)))
            assertEquals(1, colors(input.editable!!).size)
            assertTrue(input.setComposingText("zhong", 1))
            assertTrue(view.composing)
            assertEquals(1, colors(input.editable!!).size)
            assertTrue(input.editable!!.getSpanEnd(colors(input.editable!!).single()) <= 2048)
            view.applyHighlight(view.generation, listOf(Token(0, 3, 0)))
            assertTrue(view.composing)
            assertEquals(1, colors(input.editable!!).size)
            assertTrue(input.editable!!.getSpanEnd(colors(input.editable!!).single()) <= 2048)
            assertTrue(changes.isEmpty())
            assertTrue(input.commitText("中文", 1))
            assertTrue(view.finishComposition())
            assertEquals(listOf(Triple(source.length.toLong(), source.length.toLong(), "中文")), changes)
            assertEquals(source + "中文", view.windowText)
            assertEquals(source.length + 6L, view.caretByte)
            view.applyHighlight(view.generation, listOf(Token(0, 3, 0)))
            assertEquals(1, colors(input.editable!!).size)
            assertTrue(input.editable!!.getSpanEnd(colors(input.editable!!).single()) <= 2048)
        }
    }

    @Test fun `pending unflushed input rejects an otherwise current highlight result`() {
        withView("val a=1") { view, input ->
            view.editable = true
            val generation = view.generation
            input.commitText("x", 1)
            view.applyHighlight(generation, listOf(Token(0, 3, 0)))
            assertTrue(colors(input.editable!!).isEmpty())
            assertTrue(view.flush())
            view.applyHighlight(view.generation, listOf(Token(0, 3, 0)))
            assertEquals(1, colors(input.editable!!).size)
        }
    }

    @Test fun `density limit is per logical row and crossing tokens keep their safe pieces`() {
        val source = "a,".repeat(400) + "\nval x=1"
        val tokens = (0 until 800 step 2).map { Token(it, it + 1, 0) } + Token(801, source.length, 1)
        val result = WindowHighlightPolicy(source, false).filter(tokens)
        assertEquals(WindowHighlightPolicy.MAX_LINE_RUNS + 1, result.size)
        assertSame(tokens.last(), result.last())
        val mixed = "short\n" + "x".repeat(4096) + "\nend"
        val pieces = WindowHighlightPolicy(mixed, false).filter(listOf(Token(0, mixed.length, 2)))
        assertEquals(listOf(0 to 5, 6 to 2054, 4103 to 4106), pieces.map { it.start to it.end })
        assertTrue(pieces.all { it.kind == 2 })
    }

    @Test fun `mid-row fragments stay plain while known row prefixes remain eligible`() {
        val source = "head\nval a=1\ntail"
        val tokens = listOf(Token(0, 4, 0), Token(5, 12, 1), Token(13, 17, 2))
        val result = WindowHighlightPolicy(source, true).filter(tokens)
        assertEquals(2, result.size)
        assertSame(tokens[1], result.first())
        assertFalse(WindowHighlightPolicy("fragment", true).hasAllowedRows)
        assertTrue(WindowHighlightPolicy("x".repeat(2048), false).hasAllowedRows)
        assertTrue(WindowHighlightPolicy("x".repeat(2049), false).hasAllowedRows)
    }
}
