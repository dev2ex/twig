package com.twig.app.ui.largeeditor

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import com.twig.app.TextCodec
import com.twig.core.edit.TextWindow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LargeTextSelectionTest {
    private fun withView(value: String, body: (LargeTextView) -> Unit) {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            val view = LargeTextView(controller.get())
            controller.get().setContentView(view, android.view.ViewGroup.LayoutParams(720, 320))
            view.layout(0, 0, 720, 320); view.editable = true
            view.documentSize = value.toByteArray().size.toLong()
            view.show(TextWindow.fromText(0, value, Charsets.UTF_8), Charsets.UTF_8)
            draw(view).recycle()
            body(view)
        } finally { controller.pause().stop().destroy() }
    }
    private fun draw(view: LargeTextView): Bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also {
        view.draw(Canvas(it))
    }
    private fun touch(view: LargeTextView, action: Int, x: Float, y: Float, down: Long): Boolean {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        return try { view.onTouchEvent(event) } finally { event.recycle() }
    }
    private fun LargeTextView.selectVisibleRange(start: Long, end: Long) {
        revealSearchMatch(start, start)
        selectRange(start, end)
    }
    private fun position(view: LargeTextView, offset: Long): Pair<Float, Float> {
        view.selectVisibleRange(offset, offset + 1)
        return view.selectionHandles().single { it.start }.let { it.tipX to it.tipY }
    }

    @Test fun `selected spaces and tabs have distinct marks`() = withView(" \t \t ") { view ->
        val boundaries = (0L..4L).map { position(view, it).first }
        view.selectVisibleRange(0, 2)
        val rowBottom = view.selectionHandles().first().tipY.toInt()
        val image = draw(view)
        try {
            fun markedColumns(index: Int) =
                (kotlin.math.ceil(boundaries[index]).toInt() until boundaries[index + 1].toInt()).count { x ->
                    val background = image.getPixel(x, view.paddingTop)
                    (view.paddingTop + 1 until rowBottom - 1).any { y -> image.getPixel(x, y) != background }
                }
            val space = markedColumns(0)
            assertEquals((boundaries[1] - boundaries[0]) * 2, boundaries[2] - boundaries[1], 1f)
            assertEquals((boundaries[3] - boundaries[2]) * 2, boundaries[4] - boundaries[3], 1f)
            assertTrue(space > 0)
            assertTrue(markedColumns(1) > space)
            assertEquals(0, markedColumns(2))
            assertEquals(0, markedColumns(3))
            view.action(android.R.id.copy)
            val clipboard = view.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            assertEquals(" \t", clipboard.primaryClip!!.getItemAt(0).text.toString())
        } finally {
            image.recycle()
        }
    }
    private fun drag(view: LargeTextView, handle: LargeTextView.SelectionHandle, target: Pair<Float, Float>, cancel: Boolean = false) {
        val down = SystemClock.uptimeMillis()
        assertTrue(touch(view, MotionEvent.ACTION_DOWN, handle.x, handle.y, down))
        val x = target.first + handle.x - handle.tipX
        val y = target.second + handle.y - handle.tipY
        assertTrue(touch(view, MotionEvent.ACTION_MOVE, x, y, down))
        assertTrue(touch(view, if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, x, y, down))
    }

    private fun doubleTap(view: LargeTextView, point: Pair<Float, Float>, holdSecond: Boolean = false,
        secondPoint: Pair<Float, Float> = point): Long {
        var down = SystemClock.uptimeMillis()
        touch(view, MotionEvent.ACTION_DOWN, point.first, point.second - 1, down)
        touch(view, MotionEvent.ACTION_UP, point.first, point.second - 1, down)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(70))
        down = SystemClock.uptimeMillis()
        touch(view, MotionEvent.ACTION_DOWN, secondPoint.first, secondPoint.second - 1, down)
        if (!holdSecond) touch(view, MotionEvent.ACTION_UP, secondPoint.first, secondPoint.second - 1, down)
        return down
    }

    @Test fun `double tap selects a word and permits handle adjustment then single tap`() = withView("alpha beta gamma delta") { view ->
        val point = position(view, 2); val target = position(view, 18); val middle = position(view, 9)
        view.selectVisibleRange(0, 0)
        doubleTap(view, point)
        assertEquals(0L to 5L, view.selectedBytes)
        assertEquals(2, view.selectionHandles().size)
        drag(view, view.selectionHandles().single { !it.start }, target)
        assertEquals(0L to 18L, view.selectedBytes)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getDoubleTapTimeout().toLong() + 100))
        val down = SystemClock.uptimeMillis()
        touch(view, MotionEvent.ACTION_DOWN, middle.first, middle.second - 1, down)
        touch(view, MotionEvent.ACTION_UP, middle.first, middle.second - 1, down)
        assertNull(view.selectedBytes)
        assertEquals(9L, view.caretByte)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getDoubleTapTimeout().toLong() + 100))
        val first = position(view, 4); val second = position(view, 7)
        view.selectVisibleRange(0, 0)
        doubleTap(view, first, secondPoint = second)
        assertEquals("Select the word under the second tap, not the first tap", 6L to 10L, view.selectedBytes)
        for ((start, expected) in listOf(4L to (0L to 5L), 5L to (5L to 6L))) {
            view.selectVisibleRange(start, start + 1)
            val handles = view.selectionHandles()
            val a = handles.single { it.start }; val b = handles.single { !it.start }
            val pointInsideRightHalf = (a.tipX + (b.tipX - a.tipX) * 0.8f) to a.tipY
            view.selectVisibleRange(0, 0)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getDoubleTapTimeout().toLong() + 100))
            doubleTap(view, pointInsideRightHalf)
            assertEquals("Use the actual glyph under the finger rather than its rounded caret", expected, view.selectedBytes)
        }
    }

    @Test fun `long press groups ASCII word characters and selects other graphemes individually`() {
        for (token in listOf("中文整段，标点不额外处理。", "file_name123", "camelCase",
            "😀🚀中文", "😀👩🏽‍💻🚀", "😀🇨🇳🚀", "😀1️⃣🚀", "a𠀀\uDB40\uDD00文", "aé9", "ae\u03019", "a_9", "aβ9", "a９9")) {
            for (double in listOf(false, true)) withView("a "+token+"\tend") { view ->
                val (prefix, expected) = when {
                    double -> "" to token
                    token.startsWith("中文") -> "中" to "文"
                    token.startsWith("😀🚀") -> "😀" to "🚀"
                    token.startsWith("😀") -> "😀" to token.removePrefix("😀").removeSuffix("🚀")
                    token.startsWith("a𠀀") -> "a" to "𠀀\uDB40\uDD00"
                    token == "a_9" -> "" to token
                    token.startsWith("a") -> "a" to token.substring(1, token.lastIndex)
                    else -> "" to token
                }
                val start = 2L + prefix.toByteArray().size
                val end = start + expected.toByteArray().size
                view.selectVisibleRange(start, end)
                val point = if (prefix.isEmpty()) {
                    view.selectionHandles().single { it.start }.let { it.tipX + 1f to it.tipY }
                } else {
                    val left = view.selectionHandles().single { it.start }
                    val right = view.selectionHandles().single { !it.start }
                    (left.tipX + (right.tipX - left.tipX) * 0.8f) to left.tipY
                }
                view.selectVisibleRange(0, 0); view.editable = false
                if (double) doubleTap(view, point) else {
                    val down = SystemClock.uptimeMillis()
                    touch(view, MotionEvent.ACTION_DOWN, point.first, point.second - 1, down)
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout().toLong() + 100))
                    touch(view, MotionEvent.ACTION_UP, point.first, point.second - 1, down)
                }
                assertEquals(token, start to end, view.selectedBytes)
                view.action(android.R.id.copy)
                val clipboard = view.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                assertEquals(expected, clipboard.primaryClip!!.getItemAt(0).text.toString())
            }
        }
        for (token in listOf("e\u0301", "😀")) withView("a "+token+" b") { view ->
            val end = 2L + token.toByteArray().size
            view.selectVisibleRange(2, end)
            val a = view.selectionHandles().single { it.start }; val b = view.selectionHandles().single { !it.start }
            val point = (a.tipX + (b.tipX - a.tipX) * 0.8f) to a.tipY
            view.selectVisibleRange(0, 0)
            doubleTap(view, point)
            assertEquals("Right-half hit on a complete grapheme", 2L to end, view.selectedBytes)
        }
        for (separator in listOf(" ", "\t", "\n", "\r\n", "\u00a0", "\u3000")) withView("left"+separator+"right") { view ->
            val point = position(view, 2)
            view.selectVisibleRange(0, 0)
            doubleTap(view, point)
            assertEquals(0L to 4L, view.selectedBytes)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getDoubleTapTimeout().toLong() + 100))
            val start = 4L + separator.toByteArray().size
            val right = position(view, start + 1)
            view.selectVisibleRange(0, 0)
            doubleTap(view, right)
            assertEquals(start to start + 5, view.selectedBytes)
        }
    }

    @Test fun `operators and punctuation separate words and select their own runs`() {
        val separators = "`~!@#\$%^&*()-=+[{]}\\|;:'\",.<>/?"
        for (separator in separators) for (double in listOf(false, true)) {
            for ((offset, expectedText) in listOf(2L to "left", 4L to separator.toString(),
                (4L + separator.toString().toByteArray().size + 2L) to "right")) {
                val value = "left${separator}right"
                withView(value) { view ->
                    val point = if (offset == 4L) {
                        view.selectVisibleRange(4, 4L + separator.toString().toByteArray().size)
                        view.selectionHandles().single { it.start }.let { it.tipX + 1f to it.tipY }
                    } else position(view, offset)
                    view.selectVisibleRange(0, 0)
                    if (double) doubleTap(view, point) else {
                        val down = SystemClock.uptimeMillis()
                        touch(view, MotionEvent.ACTION_DOWN, point.first + 1f, point.second - 1, down)
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout().toLong() + 100))
                        touch(view, MotionEvent.ACTION_UP, point.first + 1f, point.second - 1, down)
                    }
                    view.action(android.R.id.copy)
                    val clipboard = view.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    assertEquals("Separator $separator, double=$double, byte=$offset", expectedText,
                        clipboard.primaryClip!!.getItemAt(0).text.toString())
                }
            }
        }
        withView("left+=right") { view ->
            val point = position(view, 5)
            view.selectVisibleRange(0, 0)
            doubleTap(view, point)
            assertEquals(4L to 6L, view.selectedBytes)
        }
    }

    @Test fun `holding the second tap allows dragging without a later long press resetting the range`() = withView("alpha beta gamma delta") { view ->
        val point = position(view, 2); val target = position(view, 18)
        view.selectVisibleRange(0, 0)
        val down = doubleTap(view, point, holdSecond = true)
        touch(view, MotionEvent.ACTION_MOVE, target.first, target.second - 1, down)
        assertEquals(0L to 18L, view.selectedBytes)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout().toLong() + 100))
        assertEquals(0L to 18L, view.selectedBytes)
        touch(view, MotionEvent.ACTION_UP, target.first, target.second - 1, down)
        assertEquals(0L to 18L, view.selectedBytes)
    }

    @Test fun `word selection survives stationary and jittering moves until release`() {
        val token = "value=ORIGINAL/value-ORIGINAL"
        for (double in listOf(false, true)) for (offset in listOf(3L, 11L, 18L, 25L)) {
            withView(token) { view ->
                val point = position(view, offset)
                view.selectVisibleRange(0, 0)
                val down = if (double) doubleTap(view, point, holdSecond = true) else {
                    val down = SystemClock.uptimeMillis()
                    touch(view, MotionEvent.ACTION_DOWN, point.first, point.second - 1, down)
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout().toLong() + 100))
                    down
                }
                val expected = when (offset) {
                    3L -> 0L to 5L; 11L -> 6L to 14L; 18L -> 15L to 20L; else -> 21L to 29L
                }
                assertEquals(expected, view.selectedBytes)
                for (dx in listOf(0f, 1f, -1f, 0f)) {
                    touch(view, MotionEvent.ACTION_MOVE, point.first + dx, point.second - 1, down)
                    assertEquals("A stationary finger must not shorten the selected token", expected, view.selectedBytes)
                }
                touch(view, MotionEvent.ACTION_UP, point.first, point.second - 1, down)
                assertEquals(expected, view.selectedBytes)
                view.action(android.R.id.copy)
                val clipboard = view.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                assertEquals(token.substring(expected.first.toInt(), expected.second.toInt()), clipboard.primaryClip!!.getItemAt(0).text.toString())
            }
        }
    }

    @Test fun `word drag keeps the original token and extends from either edge while handles can shorten it`() {
        val token = "identifier_" + "x".repeat(18)
        for (double in listOf(false, true)) withView("left $token right") { view ->
            val point = position(view, 8); val inside = position(view, 25)
            val left = position(view, 2); val right = position(view, 38)
            view.selectVisibleRange(0, 0)
            val down = if (double) doubleTap(view, point, holdSecond = true) else {
                val down = SystemClock.uptimeMillis()
                touch(view, MotionEvent.ACTION_DOWN, point.first, point.second - 1, down)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout().toLong() + 100))
                down
            }
            for ((target, expected) in listOf(inside to (5L to 34L), left to (2L to 34L),
                right to (5L to 38L), inside to (5L to 34L))) {
                touch(view, MotionEvent.ACTION_MOVE, target.first, target.second - 1, down)
                assertEquals(expected, view.selectedBytes)
            }
            touch(view, MotionEvent.ACTION_UP, inside.first, inside.second - 1, down)
            drag(view, view.selectionHandles().single { it.start }, inside)
            assertEquals("A separate handle drag may intentionally shorten the original token", 25L to 34L, view.selectedBytes)
        }
    }

    @Test fun `wrapped word selection retains the complete token across visual lines`() {
        val token = "identifier_value123".repeat(8)
        val prefix = "前文\n"
        val start = prefix.toByteArray().size.toLong()
        for (double in listOf(false, true)) withView(prefix + token + "\n尾部") { view ->
            val point = position(view, start + 90)
            view.selectVisibleRange(0, 0)
            val down = if (double) doubleTap(view, point, holdSecond = true) else {
                val down = SystemClock.uptimeMillis()
                touch(view, MotionEvent.ACTION_DOWN, point.first, point.second - 1, down)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout().toLong() + 100))
                down
            }
            for (dx in listOf(0f, -2f, 2f)) {
                touch(view, MotionEvent.ACTION_MOVE, point.first + dx, point.second - 1, down)
                assertEquals(start to start + token.length, view.selectedBytes)
            }
            touch(view, MotionEvent.ACTION_UP, point.first, point.second - 1, down)
            view.action(android.R.id.copy)
            val clipboard = view.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            assertEquals(token, clipboard.primaryClip!!.getItemAt(0).text.toString())
        }
    }

    @Test fun `Ctrl Shift Home keeps a remote anchor beyond the visible window`() = withView("local text") { view ->
        view.globalSelectionEnabled = true
        val anchor = 5L shl 30
        view.documentSize = anchor + 10
        view.selectRange(anchor, 4)
        val flags = android.view.KeyEvent.META_CTRL_ON or android.view.KeyEvent.META_SHIFT_ON
        assertTrue(view.moveToLocalEdge(false, flags))
        assertEquals(0L to anchor, view.selectedBytes)
        assertEquals(anchor, view.selectionAnchor)
        assertEquals(0L, view.caretByte)
    }

    @Test fun `select all spans a multi gigabyte document without selecting the BOM`() = withView("local text") { view ->
        view.globalSelectionEnabled = true
        view.documentSize = 10L shl 30
        view.bom = 3
        view.onDocumentAction = { _, _, _ -> fail("Unexpected edit") }
        assertTrue(view.action(android.R.id.selectAll))
        assertEquals(3L to view.documentSize, view.selectedBytes)
        assertEquals(3L, view.selectionAnchor)
        draw(view).recycle()
    }

    @Test fun `document selection survives window navigation and IME replacement uses the complete range`() = withView("local text") { view ->
        view.globalSelectionEnabled = true; view.documentSize = 50000
        val operations = ArrayList<Triple<Int, Pair<Long, Long>, String?>>()
        view.onDocumentAction = { id, range, text -> operations.add(Triple(id, range, text)) }
        view.show(TextWindow.fromText(1000, "middle text", Charsets.UTF_8), Charsets.UTF_8)
        view.selectRange(0, 50000)
        assertEquals(0L to 50000L, view.selectedBytes)
        assertTrue(view.selectionHandles().isEmpty())
        view.navigate(TextWindow.fromText(20000, "another page", Charsets.UTF_8), Charsets.UTF_8, 20000, 50000)
        assertEquals(0L to 50000L, view.selectedBytes)
        val input = view.onCreateInputConnection(android.view.inputmethod.EditorInfo())!!
        assertTrue(input.commitText("replacement", 1))
        assertEquals(listOf(Triple(LargeTextView.REPLACE_SELECTION, 0L to 50000L, "replacement")), operations)
        assertEquals("another page", view.windowText)
    }

    @Test fun `global composition replaces the original range once after commit rather than just the visible part`() = withView("local text") { view ->
        view.globalSelectionEnabled = true; view.documentSize = 50000
        val operations = ArrayList<Triple<Int, Pair<Long, Long>, String?>>()
        view.onDocumentAction = { id, range, text -> operations.add(Triple(id, range, text)) }
        view.show(TextWindow.fromText(1000, "visible text", Charsets.UTF_8), Charsets.UTF_8)
        view.selectRange(0, 50000)
        val input = view.onCreateInputConnection(android.view.inputmethod.EditorInfo())!!
        assertTrue(input.setComposingText("ni", 1)); assertTrue(operations.isEmpty())
        assertTrue(input.setComposingText("你", 1)); assertTrue(operations.isEmpty())
        assertTrue(input.commitText("你", 1)); assertTrue(view.flush())
        assertEquals(listOf(Triple(LargeTextView.REPLACE_SELECTION, 0L to 50000L, "你")), operations)
        assertTrue(view.flush()); assertEquals(1, operations.size)
    }

    @Test fun `held selection scrolls across byte windows without losing its original anchor`() {
        val value = "row_text\n".repeat(6000)
        withView(value) { view ->
            val source = com.twig.core.edit.MemoryBytes(value.toByteArray())
            view.globalSelectionEnabled = true
            view.show(TextWindow.load(source, 0, Charsets.UTF_8, 0, com.twig.app.TextCodec::strict), Charsets.UTF_8)
            var rolls = 0
            view.onWindowRequest = { at, generation ->
                val next = TextWindow.load(source, at, Charsets.UTF_8, 0, com.twig.app.TextCodec::strict)
                if (view.roll(next, Charsets.UTF_8, generation)) rolls++
            }
            val offset = 13995L
            val point = position(view, offset)
            view.selectRange(offset, offset)
            val down = SystemClock.uptimeMillis()
            touch(view, MotionEvent.ACTION_DOWN, point.first + 1, point.second - 1, down)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout().toLong() + 100))
            assertEquals(offset, view.selectedBytes!!.first)
            touch(view, MotionEvent.ACTION_MOVE, 250f, view.height - 1f, down)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(800))
            touch(view, MotionEvent.ACTION_UP, 250f, view.height - 1f, down)
            assertTrue("Selection must roll into an adjacent window", rolls > 0)
            assertEquals(offset, view.selectedBytes!!.first)
            assertTrue(view.selectedBytes!!.second > offset + 8)
        }
    }

    @Test fun `long press selects a word and subsequent raw movement extends the range`() = withView("alpha beta gamma delta") { view ->
        val point = position(view, 2)
        val target = position(view, 18)
        view.selectVisibleRange(0, 0)
        val down = SystemClock.uptimeMillis()
        touch(view, MotionEvent.ACTION_DOWN, point.first, point.second - 1, down)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout().toLong() + 100))
        assertEquals(0L to 5L, view.selectedBytes)
        assertEquals(2, view.selectionHandles().size)
        touch(view, MotionEvent.ACTION_MOVE, target.first, target.second - 1, down)
        assertEquals(0L to 18L, view.selectedBytes)
        touch(view, MotionEvent.ACTION_UP, target.first, target.second - 1, down)
        view.action(android.R.id.copy)
        val clipboard = view.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("alpha beta gamma d", clipboard.primaryClip!!.getItemAt(0).text.toString())
        assertEquals("alpha beta gamma delta", view.windowText)
        val image = draw(view)
        for (handle in view.selectionHandles()) {
            assertEquals(0xFF5A9EFF.toInt(), image.getPixel(handle.x.toInt(), handle.y.toInt()))
        }
        System.getenv("TWIG_EDITOR_SELECTION_SCREENSHOT_DIR")?.let {
            val directory = File(it).apply { mkdirs() }
            File(directory, "selection-api${android.os.Build.VERSION.SDK_INT}.png").outputStream().use { out ->
                image.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        }
        image.recycle()
    }

    @Test fun `both handles can cross the fixed endpoint without changing source text`() = withView("alpha beta gamma delta") { view ->
        val right = position(view, 16)
        val left = position(view, 8)
        view.selectVisibleRange(6, 10)
        drag(view, view.selectionHandles().single { it.start }, right)
        assertEquals(10L to 16L, view.selectedBytes)
        drag(view, view.selectionHandles().single { !it.start }, left)
        assertEquals(8L to 10L, view.selectedBytes)
        assertEquals("alpha beta gamma delta", view.windowText)
        val at = position(view, 3)
        view.selectVisibleRange(8, 10)
        val down = SystemClock.uptimeMillis()
        // A tap well above the handle hit boxes collapses the selection.
        touch(view, MotionEvent.ACTION_DOWN, at.first, 1f, down)
        touch(view, MotionEvent.ACTION_UP, at.first, 1f, down)
        assertNull(view.selectedBytes)
        assertTrue(view.selectionHandles().isEmpty())
    }

    @Test fun `edge drag scrolls while held stays inside the window and cancel stops it`() = withView("row text\n".repeat(1800)) { view ->
        view.documentSize += 100000 // Another document window exists, but selection must not fetch it.
        var requests = 0; view.onWindowRequest = { _, _ -> requests++ }
        view.selectVisibleRange(0, 3)
        val handle = view.selectionHandles().single { !it.start }
        val down = SystemClock.uptimeMillis()
        touch(view, MotionEvent.ACTION_DOWN, handle.x, handle.y, down)
        touch(view, MotionEvent.ACTION_MOVE, 250f, view.height - 1f, down)
        val before = view.selectedBytes!!.second
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertTrue(view.viewportByte > 0)
        assertTrue(view.selectedBytes!!.second > before)
        assertEquals(0, requests)
        touch(view, MotionEvent.ACTION_CANCEL, 250f, view.height - 1f, down)
        val stopped = view.viewportByte
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertEquals(stopped, view.viewportByte)
        assertEquals(0, requests)
        assertFalse(view.roll(TextWindow.fromText(0, view.windowText, Charsets.UTF_8), Charsets.UTF_8, view.generation))
    }

    @Test fun `RTL run handles follow the selected glyphs rather than the paragraph caret affinity`() = withView("abc مرحبا xyz") { view ->
        view.selectVisibleRange(4, 14)
        val handles = view.selectionHandles()
        val start = handles.single { it.start }; val end = handles.single { !it.start }
        assertTrue("Arabic logical start belongs at its visual right edge", start.tipX > end.tipX)
        assertTrue(start.x > start.tipX); assertTrue(end.x < end.tipX)
        view.action(android.R.id.copy)
        val clipboard = view.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("مرحبا", clipboard.primaryClip!!.getItemAt(0).text.toString())
        drag(view, start, start.tipX to start.tipY)
        assertEquals("A stationary RTL start handle must not jump to its other caret affinity", 4L to 14L, view.selectedBytes)
        val currentEnd = view.selectionHandles().single { !it.start }
        drag(view, currentEnd, currentEnd.tipX to currentEnd.tipY)
        assertEquals(4L to 14L, view.selectedBytes)
        view.selectVisibleRange(6, 8)
        val innerStart = view.selectionHandles().single { it.start }.let { it.tipX to it.tipY }
        view.selectVisibleRange(10, 12)
        val innerEnd = view.selectionHandles().single { !it.start }.let { it.tipX to it.tipY }
        view.selectVisibleRange(4, 14)
        drag(view, view.selectionHandles().single { it.start }, innerStart)
        assertEquals(6L to 14L, view.selectedBytes)
        drag(view, view.selectionHandles().single { !it.start }, innerEnd)
        assertEquals(6L to 12L, view.selectedBytes)
        view.action(android.R.id.copy)
        assertEquals("رحب", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test fun `unwrapped Arabic stays within the viewport beside a right gutter`() = withView("مرحبا بالعالم\nEnglish") { view ->
        view.wrap = false
        view.lineNumberPosition = com.twig.app.Prefs.ViewerLineNumbers.RIGHT
        view.selectVisibleRange(0, 10)
        draw(view).recycle()
        val handles = view.selectionHandles()
        val rightEdge = view.width - view.horizontalScrollRightInset
        val start = handles.single { it.start }.tipX
        val end = handles.single { !it.start }.tipX
        assertTrue(start > end)
        assertTrue("The caret inset stays next to the right gutter", rightEdge - start in 0f..5f)
        assertFalse(view.canScrollHorizontally)
    }

    @Test fun `read only dragging preserves surrogate boundaries and cut uses one encoded edit`() = withView("A😀BC 中文 tail") { view ->
        val target = position(view, 5)
        view.selectVisibleRange(0, 5) // A plus a complete supplementary scalar.
        view.editable = false
        drag(view, view.selectionHandles().single { !it.start }, target)
        assertEquals(0L to 5L, view.selectedBytes)
        assertFalse(view.action(android.R.id.cut))
        view.action(android.R.id.copy)
        val clipboard = view.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("A😀", clipboard.primaryClip!!.getItemAt(0).text.toString())
        assertNotNull(TextCodec.encode(clipboard.primaryClip!!.getItemAt(0).text.toString(), Charsets.UTF_8))
        view.editable = true
        val edits = ArrayList<Triple<Long, Long, String>>()
        view.onDelta = { a, b, value -> edits.add(Triple(a, b, value)) }
        view.action(android.R.id.cut)
        assertEquals(listOf(Triple(0L, 5L, "")), edits)
        assertEquals("BC 中文 tail", view.windowText)
        assertNull(view.selectedBytes)
    }
}
