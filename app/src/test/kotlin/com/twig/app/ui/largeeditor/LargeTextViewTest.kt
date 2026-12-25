package com.twig.app.ui.largeeditor

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import com.twig.core.edit.TextWindow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.twig.app.ui.CodeHighlighter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 28, 34])
class LargeTextViewTest {
    private fun withView(body: (LargeTextView) -> Unit) {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            val view = LargeTextView(controller.get())
            controller.get().setContentView(view)
            view.editable = true
            body(view)
        } finally { controller.pause().stop().destroy() }
    }

    @Config(sdk = [28, 34])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun `focused caret blinks and moving it restarts the visible phase`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val view = LargeTextView(controller.get())
            controller.get().setContentView(view)
            controller.visible().windowFocusChanged(true)
            view.lineNumbers = false
            view.setPadding(12, 12, 12, 12)
            view.layout(0, 0, 200, 100)
            view.editable = true
            assertTrue(view.requestFocus())
            assertTrue(view.hasWindowFocus())
            val window = TextWindow.fromText(0, "   ", Charsets.UTF_8)
            view.documentSize = window.end
            view.show(window, Charsets.UTF_8)
            view.selectRange(0, 0)
            fun snapshot() = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
            val looper = shadowOf(Looper.getMainLooper())
            val shown = snapshot()
            looper.idleFor(java.time.Duration.ofMillis(500))
            val hidden = snapshot()
            assertFalse(shown.sameAs(hidden))
            looper.idleFor(java.time.Duration.ofMillis(500))
            assertTrue(shown.sameAs(snapshot()))
            looper.idleFor(java.time.Duration.ofMillis(500))
            assertTrue(hidden.sameAs(snapshot()))
            view.selectRange(1, 1)
            val moved = snapshot()
            assertFalse(hidden.sameAs(moved))
            assertFalse(shown.sameAs(moved))
            view.editable = false
            assertTrue(hidden.sameAs(snapshot()))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `IME can read the bounded text and selection before pasting`() = withView { view ->
        view.documentSize = 900
        view.show(TextWindow.fromText(400, "abc", Charsets.UTF_8), Charsets.UTF_8, 401)
        val info = EditorInfo()
        val input = view.onCreateInputConnection(info)!!
        assertTrue(input.setSelection(1, 2))

        val extracted = input.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)!!
        assertEquals("abc", extracted.text.toString())
        assertEquals(0, extracted.startOffset)
        assertEquals(1, extracted.selectionStart)
        assertEquals(2, extracted.selectionEnd)
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            assertEquals("a", info.getInitialTextBeforeCursor(5, 0).toString())
        }
    }

    @Config(sdk = [28, 34])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun `edge keys load adjacent text and replay at the retained caret`() = withView { view ->
        view.wrap = false
        view.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(180, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 400, 180)
        val content = "abc\ndef\nghi\njkl"
        view.documentSize = content.length.toLong()
        for (key in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL,
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) {
            val backward = key in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_DPAD_UP)
            val caret = if (backward) 4L else 7L
            val start = if (backward) 4L else 0L
            val value = if (backward) content.substring(4, 8) else content.substring(0, 7)
            view.show(TextWindow.fromText(start, value, Charsets.UTF_8), Charsets.UTF_8, caret)
            var requested: Long? = null
            view.onRevealCaret = { requested = it }
            assertTrue(view.onKeyDown(key, KeyEvent(KeyEvent.ACTION_DOWN, key)))
            assertEquals(caret, requested)
            assertEquals(value, view.windowText)
            view.show(TextWindow.fromText(0, content, Charsets.UTF_8), Charsets.UTF_8, caret)
            when (key) {
                KeyEvent.KEYCODE_DEL -> assertEquals("abcdef\nghi\njkl", view.windowText)
                KeyEvent.KEYCODE_FORWARD_DEL -> assertEquals("abc\ndefghi\njkl", view.windowText)
                KeyEvent.KEYCODE_DPAD_UP -> assertTrue(view.caretByte < caret)
                KeyEvent.KEYCODE_DPAD_DOWN -> assertTrue(view.caretByte > caret)
                else -> assertEquals(caret + if (backward) -1 else 1, view.caretByte)
            }
        }
    }

    @Test fun `IME edge deletions reload context and preserve queued typing`() = withView { view ->
        val content = "abc😀def"
        view.documentSize = content.toByteArray().size.toLong()
        for (codePoints in listOf(false, true)) for (backward in listOf(false, true)) {
            val caret = if (backward) 7L else 3L
            val value = if (backward) "def" else "abc"
            view.show(TextWindow.fromText(if (backward) 7 else 0, value, Charsets.UTF_8), Charsets.UTF_8, caret)
            var requested: Long? = null
            view.onRevealCaret = { requested = it; view.isEnabled = false }
            view.isEnabled = true
            val connection = view.onCreateInputConnection(EditorInfo())!!
            if (codePoints) connection.deleteSurroundingTextInCodePoints(if (backward) 1 else 0, if (backward) 0 else 1)
            else connection.deleteSurroundingText(if (backward) 1 else 0, if (backward) 0 else 1)
            assertEquals(caret, requested)
            assertTrue(connection.commitText("X", 1))
            assertEquals(value, view.windowText)
            view.isEnabled = true
            view.show(TextWindow.fromText(0, content, Charsets.UTF_8), Charsets.UTF_8, caret)
            assertEquals("abcXdef", view.windowText)
            assertTrue(view.flush())
        }
    }

    @Config(sdk = [28, 34])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun `search and replacement retain viewport until next hit leaves visible area`() = withView { view ->
        view.lineNumbers = false; view.wrap = false
        view.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(180, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 400, 180)
        val content = ("a".repeat(100) + "\n").repeat(80)
        val window = TextWindow.fromText(0, content, Charsets.UTF_8)
        view.documentSize = window.end
        view.show(window, Charsets.UTF_8)
        fun draw() {
            val bitmap = Bitmap.createBitmap(400, 180, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap)); bitmap.recycle()
        }
        draw()
        view.scrollViewport(200f, 400f)
        val anchor = view.viewportByte
        val horizontal = view.horizontalScrollFraction
        view.revealSearchMatch(anchor + 2, anchor + 3)
        draw()
        assertEquals(anchor, view.viewportByte)
        assertEquals(horizontal, view.horizontalScrollFraction, 0.0001f)

        val updated = TextWindow.fromText(0, content.replaceRange((anchor + 2).toInt(), (anchor + 3).toInt(), "b"), Charsets.UTF_8)
        view.show(updated, Charsets.UTF_8, anchor + 3, preserveViewport = true)
        view.revealSearchMatch(anchor + 4, anchor + 5)
        draw()
        assertEquals(anchor, view.viewportByte)
        assertEquals(horizontal, view.horizontalScrollFraction, 0.0001f)
        assertNull(view.selectedBytes)

        view.revealSearchMatch(70L * 101 + 90, 70L * 101 + 91)
        draw()
        assertTrue(view.viewportByte > anchor)
        assertTrue(view.horizontalScrollFraction > horizontal)
    }

    @Test fun `Chinese composition is provisional and commits one encoded edit`() = withView { view ->
        view.show(TextWindow.fromText(100, "hello 😀", Charsets.UTF_8), Charsets.UTF_8, 106)
        val changes = ArrayList<Triple<Long, Long, String>>()
        view.onDelta = { a, b, s -> changes.add(Triple(a, b, s)) }
        val connection = view.onCreateInputConnection(EditorInfo())!!
        assertTrue(connection.setComposingText("zhong", 1))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(view.flush()); assertTrue(changes.isEmpty())
        assertTrue(connection.setComposingText("中", 1))
        assertFalse(view.flush()); assertTrue(changes.isEmpty())
        assertTrue(connection.commitText("中文", 1))
        assertTrue(view.flush())
        assertEquals(listOf(Triple(106L, 106L, "中文")), changes)
        assertEquals(116, view.windowEnd)
    }

    @Test fun `composition completion waits for input already queued at an offscreen caret`() = withView { view ->
        view.show(TextWindow.fromText(100, "tail", Charsets.UTF_8), Charsets.UTF_8, 0)
        var requests = 0
        view.onRevealCaret = { requests++ }
        val connection = view.onCreateInputConnection(EditorInfo())!!
        connection.setComposingText("中", 1)
        connection.finishComposingText()
        assertEquals(1, requests)
        view.show(TextWindow.fromText(0, "head", Charsets.UTF_8), Charsets.UTF_8, 0)
        assertFalse(view.composing)
        assertTrue(view.flush())
        assertEquals("中head", view.windowText)
    }

    @Test fun `closing a replaced IME connection cannot finish the new composition`() = withView { view ->
        val window = TextWindow.fromText(0, "hello", Charsets.UTF_8)
        view.show(window, Charsets.UTF_8)
        val old = view.onCreateInputConnection(EditorInfo())!!
        view.show(window, Charsets.UTF_8)
        val current = view.onCreateInputConnection(EditorInfo())!!
        current.setComposingText("zhong", 1)
        old.closeConnection()
        assertTrue(view.composing)
        assertFalse(old.setSelection(0, 0))
        assertEquals(5L, view.caretByte)
        current.finishComposingText()
        assertFalse(view.composing)
        assertTrue(view.flush())
    }

    @Test fun `deleteSurroundingText never splits an emoji surrogate pair`() = withView { view ->
        view.show(TextWindow.fromText(0, "a😀b", Charsets.UTF_8), Charsets.UTF_8, 5)
        val changes = ArrayList<Triple<Long, Long, String>>()
        view.onDelta = { a, b, s -> changes.add(Triple(a, b, s)) }
        val connection = view.onCreateInputConnection(EditorInfo())!!
        assertTrue(connection.deleteSurroundingText(1, 0)); assertTrue(view.flush())
        assertEquals(listOf(Triple(1L, 5L, "")), changes)
        assertEquals(2, view.windowEnd)
    }

    @Test fun `keyboard edits at UTF16 byte positions preserve the surrounding text`() = withView { view ->
        view.show(TextWindow.fromText(2, "甲😀乙", Charsets.UTF_16LE), Charsets.UTF_16LE, 8)
        var change: Triple<Long, Long, String>? = null
        view.onDelta = { a, b, s -> change = Triple(a, b, s) }
        view.onKeyDown(KeyEvent.KEYCODE_DEL, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
        assertTrue(view.flush())
        assertEquals(Triple(4L, 8L, ""), change)
    }

    @Config(sdk = [28, 34])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun `rolling scroll traverses Unicode windows both ways and preserves offscreen caret input`() = withView { view ->
        val original = "line 中文😀 characters 0123456789\n".repeat(4000)
        val bytes = original.toByteArray()
        val source = object : com.twig.core.edit.ByteReader {
            override val size = bytes.size.toLong()
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                val n = minOf(length, bytes.size - position.toInt())
                bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + n); return n
            }
        }
        fun page(at: Long) = TextWindow.load(source, at, Charsets.UTF_8, 0, com.twig.app.TextCodec::strict)
        view.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 360, 640)
        view.documentSize = source.size
        view.show(page(0), Charsets.UTF_8)
        var rolls = 0
        view.onWindowRequest = { at, generation ->
            val before = view.viewportByte
            assertTrue(view.roll(page(at), Charsets.UTF_8, generation))
            assertTrue("Anchor $before -> ${view.viewportByte}", kotlin.math.abs(view.viewportByte - before) < 1500)
            assertEquals(page(view.windowStart).text, view.windowText)
            assertTrue(view.windowEnd - view.windowStart <= TextWindow.WINDOW_BYTES)
            rolls++
        }
        repeat(500) { view.scrollViewport(0f, 300f) }
        assertEquals(source.size, view.windowEnd)
        assertTrue(rolls > 10)
        assertEquals(0L, view.caretByte)
        var change: Triple<Long, Long, String>? = null
        view.onDelta = { a, b, text -> change = Triple(a, b, text) }
        view.onRevealCaret = { caret -> view.show(page(caret), Charsets.UTF_8, caret) }
        val connection = view.onCreateInputConnection(EditorInfo())!!
        // Mimic an asynchronous caret-window load while the IME sends more composition updates.
        var requestedCaret = -1L
        view.onRevealCaret = { requestedCaret = it; view.isEnabled = false }
        connection.setComposingText("zhong", 1)
        connection.commitText("中", 1)
        assertEquals(0L, requestedCaret)
        view.isEnabled = true
        view.show(page(requestedCaret), Charsets.UTF_8, requestedCaret)
        view.flush()
        assertEquals(Triple(0L, 0L, "中"), change)
        // Restore source text and check the reverse direction independently.
        view.show(page(source.size - 16000), Charsets.UTF_8, source.size)
        repeat(500) { view.scrollViewport(0f, -300f) }
        assertEquals(0L, view.windowStart)
    }

    @Config(sdk = [28, 34])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun `backward window rolls retain the visible rows in a tall unwrapped viewport`() = withView { view ->
        val original = (0 until 2000).joinToString("") { "%04d ".format(it) + "x".repeat(95) + "\n" }
        val encoding = Charsets.UTF_16LE
        fun page(at: Long): TextWindow {
            val start = at.toInt() / 2
            return TextWindow.fromText(start * 2L,
                original.substring(start, minOf(original.length, start + TextWindow.WINDOW_BYTES / 2)), encoding)
        }
        view.wrap = false
        view.layout(0, 0, 360, 960)
        view.documentSize = original.length * 2L
        view.show(page(150086), encoding)
        view.scrollViewport(0f, 200f)
        val offset = LargeTextView::class.java.getDeclaredField("offsetY").apply { isAccessible = true }
        var rolls = 0
        view.onWindowRequest = { at, generation ->
            val before = view.viewportByte
            val previousOffset = offset.getFloat(view)
            assertTrue(view.roll(page(at), encoding, generation))
            assertEquals("Backward roll must preserve the first visible byte", before, view.viewportByte)
            assertTrue("Prepending rows must not move the viewport toward the window start",
                offset.getFloat(view) >= previousOffset)
            rolls++
        }
        repeat(300) { view.scrollViewport(0f, -13f) }
        assertTrue("Exercise repeated backward rolls", rolls > 2)
        assertTrue(view.windowStart < 150086)
        // A viewport taller than the entire window must still reach earlier text.
        view.onWindowRequest = null
        view.layout(0, 0, 360, 10000)
        view.show(page(150086), encoding)
        view.onWindowRequest = { at, generation -> assertTrue(view.roll(page(at), encoding, generation)) }
        view.scrollViewport(0f, -13f)
        assertTrue(view.windowStart < 150086)
    }

    @Test fun `stale rolling and highlighting never replace edits or composing spans`() = withView { view ->
        val initial = TextWindow.fromText(0, "val a = 1\n".repeat(2000), Charsets.UTF_8)
        view.show(initial, Charsets.UTF_8)
        val generation = view.generation
        val connection = view.onCreateInputConnection(EditorInfo())!!
        connection.commitText("x", 1)
        assertFalse(view.roll(initial, Charsets.UTF_8, generation))
        assertTrue(view.windowText.startsWith("xval"))
        connection.setComposingText("zhong", 1)
        view.applyHighlight(view.generation, listOf(com.twig.app.ui.CodeHighlighter.Token(0, 3, 0)))
        assertTrue(view.composing)
        assertTrue(view.windowText.contains("zhong"))
    }

    @Config(sdk = [28, 34])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun `unwrapped huge line rolls horizontally without losing its byte anchor`() = withView { view ->
        val original = "abcdefghij".repeat(8000)
        fun page(at: Long): TextWindow {
            val start = at.toInt(); return TextWindow.fromText(at, original.substring(start, minOf(original.length, start + 16384)), Charsets.UTF_8)
        }
        view.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 360, 640); view.wrap = false; view.documentSize = original.length.toLong()
        view.show(page(0), Charsets.UTF_8)
        var rolls = 0
        view.onWindowRequest = { at, generation ->
            val before = view.viewportByte
            assertTrue(view.roll(page(at), Charsets.UTF_8, generation))
            assertTrue("Horizontal anchor $before -> ${view.viewportByte}", kotlin.math.abs(view.viewportByte - before) <= 2)
            rolls++
        }
        repeat(300) { view.scrollViewport(3000f, 0f) }
        assertTrue(rolls > 1)
        assertTrue(view.windowStart > 16384)
        repeat(300) { view.scrollViewport(-3000f, 0f) }
        assertEquals(0L, view.windowStart)
    }

    @Test fun `read only view has no input connection`() = withView { view ->
        view.show(TextWindow.fromText(0, "text", Charsets.UTF_8), Charsets.UTF_8)
        view.editable = false
        assertNull(view.onCreateInputConnection(EditorInfo()))
        assertFalse(view.onCheckIsTextEditor())
    }

    @Test fun `oversized paste is rejected completely without deleting the selection`() = withView { view ->
        view.show(TextWindow.fromText(0, "original", Charsets.UTF_8), Charsets.UTF_8)
        val changes = ArrayList<String>(); val errors = ArrayList<Throwable>()
        view.onDelta = { _, _, value -> changes.add(value) }; view.onProblem = { errors.add(it) }
        val connection = view.onCreateInputConnection(EditorInfo())!!
        connection.setSelection(0, 8)
        connection.commitText("x".repeat(TextWindow.WINDOW_BYTES * 4 + 1), 1)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(view.flush()); assertTrue(changes.isEmpty()); assertEquals(8, view.windowEnd)
        assertEquals(1, errors.size)
    }

    @Test fun `IME Enter uses the document line ending and backspace removes CRLF together`() = withView { view ->
        view.show(TextWindow.fromText(0, "text", Charsets.UTF_8), Charsets.UTF_8, 4)
        view.lineEnding = "\r\n"
        val changes = ArrayList<Triple<Long, Long, String>>()
        view.onDelta = { a, b, s -> changes.add(Triple(a, b, s)) }
        val connection = view.onCreateInputConnection(EditorInfo())!!
        connection.commitText("\n", 1); view.flush()
        assertEquals(Triple(4L, 4L, "\r\n"), changes.last())
        connection.deleteSurroundingText(1, 0); view.flush()
        assertEquals(Triple(4L, 6L, ""), changes.last())
    }

    @Config(sdk = [28, 34])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun `search paints every hit and independent rows without selecting text`() = withView { view ->
        view.editable = false; view.lineNumbers = false; view.wrap = false
        view.setBackgroundColor(android.graphics.Color.BLACK)
        view.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(180, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 400, 180)
        val window = TextWindow.fromText(0, "aa    aa", Charsets.UTF_8)
        val neighbor = TextWindow.fromText(100001, "aa", Charsets.UTF_8)
        view.documentSize = neighbor.end
        view.show(window, Charsets.UTF_8, 0)
        assertTrue(view.applyFollowingRows(view.generation, FollowingRows(
            com.twig.core.edit.TextLineRange(0, 100000), 1,
            listOf(FollowingRow(com.twig.core.edit.TextLineRange(100001, neighbor.end), neighbor)), true, 0)))
        fun snapshot() = Bitmap.createBitmap(400, 180, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        val plain = snapshot()
        view.applySearchHighlights(window, listOf(0L to 2L, 6L to 8L))
        view.applySearchHighlights(neighbor, listOf(100001L to neighbor.end))
        view.revealSearchMatch(0, 2)
        val marked = snapshot()
        assertNull(view.selectedBytes); assertTrue(view.selectionHandles().isEmpty())
        val metrics = android.text.TextPaint().apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                com.twig.app.Prefs.viewerTextSize(view.context), view.resources.displayMetrics)
        }
        val character = metrics.measureText("a")
        val rowHeight = android.text.StaticLayout.Builder.obtain("aa", 0, 2, metrics, 400)
            .setIncludePad(false).build().height
        for ((column, row) in listOf(0 to 0, 6 to 0, 0 to 1)) {
            var changed = 0
            for (y in view.paddingTop + row * rowHeight until view.paddingTop + (row + 1) * rowHeight)
                for (x in (view.paddingLeft + column * character).toInt() until (view.paddingLeft + (column + 2) * character).toInt())
                    if (plain.getPixel(x, y) != marked.getPixel(x, y)) changed++
            assertTrue("Missing search background at column $column row $row", changed > 10)
        }
        view.clearSearchHighlights()
        val cleared = snapshot()
        assertTrue(plain.sameAs(cleared))
        plain.recycle(); marked.recycle(); cleared.recycle()
    }

    @Test fun `bounded long line draws with and without wrapping across resize`() = withView { view ->
        val page = TextWindow.fromText(1L shl 33, "中😀a".repeat(4000), Charsets.UTF_8)
        view.show(page, Charsets.UTF_8, page.end)
        for (wrap in listOf(true, false)) for (width in listOf(320, 720)) {
            view.wrap = wrap
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, width, 480)
            val bitmap = Bitmap.createBitmap(width, 480, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap)); bitmap.recycle()
            assertEquals(page.end, view.caretByte)
        }
    }
}
