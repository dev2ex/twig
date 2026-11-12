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
