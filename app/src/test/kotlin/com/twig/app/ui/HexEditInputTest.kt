package com.twig.app.ui

import android.view.inputmethod.EditorInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34])
class HexEditInputTest {
    @Test fun `grid maps prefixed comma separated input to actual bytes`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val grid = HexEditGrid(context)
        val value = "0x41, 0x42"
        grid.setBuffer(value)
        grid.update(HexEditorSession.parseBytes(value), Charsets.UTF_8)
        assertEquals(1, grid.rowCount)
        assertTrue(grid.selectColumn(false, 1))
        assertEquals(8, grid.selectionStart)
        assertEquals(8, grid.offsetAt(grid.hexLeft + 3.1f * grid.cellWidth, grid.rowHeight / 2f))
        assertEquals(9, grid.offsetAt(grid.hexLeft + 4.1f * grid.cellWidth, grid.rowHeight / 2f))
    }

    @Test fun `default hex overtype counts nibbles across separators and insert preserves tail`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val input = HexEditInput(context)
        input.setBuffer("00 11 22 33")
        input.text!!.insert(0, "ABCD")
        assertArrayEquals(byteArrayOf(-85, -51, 34, 51), HexEditorSession.parseBytes(input.text.toString()))
        input.insertMode = true
        input.setSelection(0)
        input.text!!.insert(0, "FF ")
        assertArrayEquals(byteArrayOf(-1, -85, -51, 34, 51), HexEditorSession.parseBytes(input.text.toString()))
        input.setSelection(0, 2)
        input.text!!.replace(0, 2, "AA BB")
        assertArrayEquals(byteArrayOf(-86, -69, -85, -51, 34, 51), HexEditorSession.parseBytes(input.text.toString()))
    }
    @Test fun `text overtype consumes complete supplementary characters`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val input = HexEditInput(context).apply { textMode = true }
        input.setBuffer("😀中文")
        input.text!!.insert(0, "A")
        assertEquals("A中文", input.text.toString())
    }
    @Test fun `hardware backspace moves left in overtype and deletes in insert mode`() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        try {
            val input = HexEditInput(controller.get())
            controller.get().setContentView(input); input.requestFocus()
            val key = android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DEL)
            input.setBuffer("00 11 22", 6)
            input.onKeyDown(android.view.KeyEvent.KEYCODE_DEL, key)
            assertEquals("00 11 22", input.text.toString())
            assertEquals(4, input.selectionStart) // Skip the separator to the preceding nibble.
            input.setSelection(0, 4)
            input.onKeyDown(android.view.KeyEvent.KEYCODE_DEL, key)
            assertEquals(0, input.selectionStart)
            assertEquals("00 11 22", input.text.toString())
            input.onKeyDown(android.view.KeyEvent.KEYCODE_DEL, key)
            assertEquals(0, input.selectionStart)
            input.textMode = true
            input.setBuffer("A😀B", 3)
            input.onKeyDown(android.view.KeyEvent.KEYCODE_DEL, key)
            assertEquals(1, input.selectionStart)
            assertEquals("A😀B", input.text.toString())
            input.insertMode = true
            input.setSelection(3)
            input.onKeyDown(android.view.KeyEvent.KEYCODE_DEL, key)
            assertEquals("AB", input.text.toString())
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun `IME backspace navigates by UTF16 or code points without changing overtype bytes`() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        try {
            val input = HexEditInput(controller.get()).apply { textMode = true }
            controller.get().setContentView(input); input.requestFocus()
            val connection = input.onCreateInputConnection(EditorInfo())!!
            input.setBuffer("A😀B", 3)
            connection.deleteSurroundingText(1, 0)
            assertEquals(1, input.selectionStart)
            assertEquals("A😀B", input.text.toString())
            input.setSelection(3)
            connection.deleteSurroundingTextInCodePoints(1, 0)
            assertEquals(1, input.selectionStart)
            input.setSelection(1, 4)
            connection.deleteSurroundingText(1, 0)
            assertEquals(1, input.selectionStart)
            assertEquals(1, input.selectionEnd)
            assertEquals("A😀B", input.text.toString())
            input.insertMode = true
            input.setSelection(3)
            connection.deleteSurroundingTextInCodePoints(1, 0)
            assertEquals("AB", input.text.toString())
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun `IME composition consumes the original tail once when committed or finished`() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        try {
            val input = HexEditInput(controller.get()).apply { textMode = true }
            controller.get().setContentView(input); input.requestFocus()
            input.setBuffer("ABC")
            val connection = input.onCreateInputConnection(EditorInfo())!!
            connection.setComposingText("n", 1)
            assertEquals("nBC", input.text.toString())
            connection.setComposingText("ni", 1)
            assertEquals("niC", input.text.toString())
            connection.commitText("你", 1)
            assertEquals("你BC", input.text.toString())
            input.setBuffer("ABC")
            connection.setComposingText("ni", 1)
            connection.finishComposingText()
            assertEquals("niC", input.text.toString())
            input.insertMode = true
            input.setBuffer("ABC")
            connection.setComposingText("ni", 1)
            connection.commitText("你", 1)
            assertEquals("你ABC", input.text.toString())
        } finally { controller.pause().stop().destroy() }
    }
}
