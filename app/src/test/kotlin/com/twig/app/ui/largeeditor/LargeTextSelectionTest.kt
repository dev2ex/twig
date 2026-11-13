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
    private fun position(view: LargeTextView, offset: Long): Pair<Float, Float> {
        view.showMatch(offset, offset + 1)
        return view.selectionHandles().single { it.start }.let { it.tipX to it.tipY }
    }
    private fun drag(view: LargeTextView, handle: LargeTextView.SelectionHandle, target: Pair<Float, Float>, cancel: Boolean = false) {
        val down = SystemClock.uptimeMillis()
        assertTrue(touch(view, MotionEvent.ACTION_DOWN, handle.x, handle.y, down))
        val x = target.first + handle.x - handle.tipX
        val y = target.second + handle.y - handle.tipY
        assertTrue(touch(view, MotionEvent.ACTION_MOVE, x, y, down))
        assertTrue(touch(view, if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, x, y, down))
    }

    @Test fun `long press selects a word and subsequent raw movement extends the range`() = withView("alpha beta gamma delta") { view ->
        val point = position(view, 2)
        val target = position(view, 18)
        view.showMatch(0, 0)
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
        view.showMatch(6, 10)
        drag(view, view.selectionHandles().single { it.start }, right)
        assertEquals(10L to 16L, view.selectedBytes)
        drag(view, view.selectionHandles().single { !it.start }, left)
        assertEquals(8L to 10L, view.selectedBytes)
        assertEquals("alpha beta gamma delta", view.windowText)
        val at = position(view, 3)
        view.showMatch(8, 10)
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
        view.showMatch(0, 3)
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
        view.showMatch(4, 14)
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
        view.showMatch(6, 8)
        val innerStart = view.selectionHandles().single { it.start }.let { it.tipX to it.tipY }
        view.showMatch(10, 12)
        val innerEnd = view.selectionHandles().single { !it.start }.let { it.tipX to it.tipY }
        view.showMatch(4, 14)
        drag(view, view.selectionHandles().single { it.start }, innerStart)
        assertEquals(6L to 14L, view.selectedBytes)
        drag(view, view.selectionHandles().single { !it.start }, innerEnd)
        assertEquals(6L to 12L, view.selectedBytes)
        view.action(android.R.id.copy)
        assertEquals("رحب", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test fun `read only dragging preserves surrogate boundaries and cut uses one encoded edit`() = withView("A😀BC 中文 tail") { view ->
        val target = position(view, 5)
        view.showMatch(0, 5) // A plus a complete supplementary scalar.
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
