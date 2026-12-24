package com.twig.app.ui.hex

import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.menu.MenuBuilder
import androidx.appcompat.widget.Toolbar
import androidx.test.core.app.ApplicationProvider
import com.twig.app.R
import com.twig.core.FsRegistry
import com.twig.fs.local.LocalFileSystem
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.UUID
import com.twig.app.ui.CodeColorTheme
import com.twig.app.ui.CodeHighlighter
import com.twig.app.ui.FastScrollBar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HexEditorActivityTest {
    private lateinit var source: File
    private lateinit var controller: ActivityController<HexViewerActivity>
    private val activity get() = controller.get()
    private fun model() = (ReflectionHelpers.getField<Lazy<HexEditorSession>>(activity, "session\$delegate")).value
    private val menu get() = activity.findViewById<Toolbar>(R.id.toolbar).menu as MenuBuilder
    private val busy get() = ReflectionHelpers.getField<Boolean>(activity, "busy")
    @Before fun setup() {
        FsRegistry.register(LocalFileSystem())
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        source = File(context.cacheDir, "hex-ui-${UUID.randomUUID()}.bin").apply { writeBytes(ByteArray(4096) { it.toByte() }) }
        controller = Robolectric.buildActivity(HexViewerActivity::class.java, Intent(context, HexViewerActivity::class.java)
            .putExtra("scheme", "file").putExtra("path", source.path).putExtra("name", source.name)).setup().visible()
        await { ReflectionHelpers.getField<Boolean>(activity, "ready") && !busy }
        val root = activity.window.decorView
        root.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 720, 800)
        shadowOf(Looper.getMainLooper()).idle()
    }
    @Test fun `opens ready to edit without an edit mode button`() {
        assertNull(menu.findItem(R.id.viewer_edit))
        assertFalse((0 until menu.size()).map(menu::getItem).any { it.title == activity.getString(R.string.hex_edit_range) })
        assertTrue(menu.findItem(R.id.viewer_save).isVisible)
        assertFalse(menu.findItem(R.id.viewer_save).isEnabled)
        val pane = ReflectionHelpers.getField<HexPane>(activity, "pane")
        assertNotNull(pane.onByteClick)
        pane.onByteClick!!.invoke(0L, true)
        await { !busy && latest()?.isShowing == true }
        assertRangeStatus(latest()!!, 0, 24)
    }
    @Test fun `byte taps load bounded context and focus the tapped hex byte`() {
        for ((at, start) in listOf(0L to 0L, 5L to 0L, 32L to 20L, 4095L to 4072L)) {
            pane.onByteClick!!.invoke(at, true)
            await { !busy && latest()?.findViewById<HexEditInput>(R.id.hex_edit_input)?.isEnabled == true }
            val dialog = latest()!!
            val input = dialog.findViewById<HexEditInput>(R.id.hex_edit_input)!!
            assertRangeStatus(dialog, start, 24)
            assertEquals(HexEditData.hex(source.readBytes().copyOfRange(start.toInt(), start.toInt() + 24)), input.text.toString())
            assertEquals("caret for tapped byte $at", ((at - start) * 3).toInt(), input.selectionStart)
            assertEquals(input.selectionStart, input.selectionEnd)
            assertTrue(input.hasFocus())
            assertFalse(input.textMode)
            dialog.dismiss()
        }
    }
    @Test fun `typing at a tapped byte preserves surrounding context`() {
        pane.onByteClick!!.invoke(32L, true)
        await { !busy && latest()?.findViewById<HexEditInput>(R.id.hex_edit_input)?.isEnabled == true }
        val dialog = latest()!!
        val input = dialog.findViewById<HexEditInput>(R.id.hex_edit_input)!!
        input.onCreateInputConnection(android.view.inputmethod.EditorInfo())!!.commitText("FE", 1)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { !busy && model().document.dirty }
        val expected = source.readBytes().also { it[32] = 0xFE.toByte() }
        assertArrayEquals(expected, kotlinx.coroutines.runBlocking {
            model().work { readBytes(document.snapshot(), 0, expected.size) }.await()
        })
    }
    @Test fun `custom caret blinks and moving it restarts the visible phase`() {
        val dialog = openData(0, 24)
        val input = dialog.findViewById<HexEditGrid>(R.id.hex_edit_input)!!
        val root = dialog.window!!.decorView
        root.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1100, View.MeasureSpec.AT_MOST))
        root.layout(0, 0, 720, root.measuredHeight)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
        val windowRoot = org.robolectric.shadow.api.Shadow.extract<org.robolectric.shadows.ShadowViewRootImpl>(
            ReflectionHelpers.callInstanceMethod<Any>(root, "getViewRootImpl"))
        windowRoot.callWindowFocusChanged(true)
        shadowOf(Looper.getMainLooper()).idle()
        input.requestFocus()
        assertTrue("Dialog input needs window focus", input.hasWindowFocus())
        assertTrue("Dialog input needs focus", input.hasFocus())
        input.setSelection(3)
        input.setSelection(0)
        fun frame(): android.graphics.Bitmap {
            val bitmap = android.graphics.Bitmap.createBitmap(input.width, input.height, android.graphics.Bitmap.Config.ARGB_8888)
            input.draw(android.graphics.Canvas(bitmap))
            val caret = android.graphics.Bitmap.createBitmap(bitmap, input.hexLeft.toInt(), 2,
                kotlin.math.ceil(input.resources.displayMetrics.density * 1.5f).toInt(), input.rowHeight - 4)
            bitmap.recycle()
            return caret
        }
        val visible = frame()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
        val hidden = frame()
        assertFalse("Caret must disappear after 500 ms", visible.sameAs(hidden))
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
        val visibleAgain = frame()
        assertTrue("Caret must reappear after another 500 ms", visible.sameAs(visibleAgain))
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
        input.setSelection(3)
        input.setSelection(0)
        val moved = frame()
        assertTrue("Moving the caret must restart its visible phase", visible.sameAs(moved))
        windowRoot.callWindowFocusChanged(false)
        shadowOf(Looper.getMainLooper()).idle()
        val unfocused = frame()
        assertTrue("Window focus loss must hide the caret", hidden.sameAs(unfocused))
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1000))
        val stillUnfocused = frame()
        assertTrue(unfocused.sameAs(stillUnfocused))
        listOf(visible, hidden, visibleAgain, moved, unfocused, stillUnfocused).forEach { it.recycle() }
        dialog.dismiss()
    }
    private fun openSearch(hex: Boolean = true) {
        assertFalse((0 until menu.size()).map(menu::getItem).any { it.title == activity.getString(R.string.editor_search) })
        click(R.string.action_search)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.search_bar).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.hex_replace_row).visibility)
        activity.findViewById<View>(R.id.hex_replace_toggle).performClick()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.hex_replace_row).visibility)
        if (hex) activity.findViewById<View>(R.id.search_mode).performClick()
    }
    @Test fun `inline hex replace all deletes every match and undo restores it`() {
        openSearch()
        activity.findViewById<EditText>(R.id.search_input).setText("00 01")
        activity.findViewById<EditText>(R.id.hex_replace_value).setText("")
        activity.findViewById<View>(R.id.hex_replace_all).performClick()
        await { !busy && model().document.dirty }
        assertEquals(4064L, model().document.size)
        assertEquals(4096L, source.length())
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.search_bar).visibility)
        click(R.string.editor_undo)
        await { !busy && model().document.size == 4096L }
        assertFalse(model().document.dirty)
    }
    @Test fun `inline hex replacement validates input and advances after replacing the current hit`() {
        openSearch()
        val find = activity.findViewById<EditText>(R.id.search_input)
        val findWarning = activity.findViewById<View>(R.id.hex_search_error)
        find.setText("F")
        activity.findViewById<View>(R.id.hex_replace_one).performClick()
        assertEquals(View.VISIBLE, findWarning.visibility)
        assertEquals(activity.getString(R.string.hex_input_invalid), findWarning.contentDescription)
        assertFalse(busy)
        find.setText("FF 00")
        val replacement = activity.findViewById<EditText>(R.id.hex_replace_value)
        val replacementWarning = activity.findViewById<View>(R.id.hex_replace_error)
        replacement.setText("0x")
        activity.findViewById<View>(R.id.hex_replace_all).performClick()
        assertEquals(View.VISIBLE, replacementWarning.visibility)
        assertEquals(activity.getString(R.string.hex_input_invalid), replacementWarning.contentDescription)
        assertFalse(model().document.dirty)
        replacement.setText("AA")
        await { ReflectionHelpers.getField<Int>(activity, "cur") >= 0 }
        activity.findViewById<View>(R.id.hex_replace_one).performClick()
        await { !busy && model().document.dirty }
        assertEquals(4095L, model().document.size)
        val bytes = kotlinx.coroutines.runBlocking { model().work { readBytes(document.snapshot(), 254, 4) }.await() }
        assertArrayEquals(byteArrayOf(-2, -86, 1, 2), bytes)
        await { ReflectionHelpers.getField<Int>(activity, "cur") >= 0 }
        val hits = ReflectionHelpers.getField<List<Long>>(activity, "matches")
        assertEquals(510L, hits[ReflectionHelpers.getField<Int>(activity, "cur")])
    }
    @Test fun `inline text replacement uses the same ASCII folding as text search`() {
        openSearch(hex = false)
        activity.findViewById<EditText>(R.id.search_input).setText("ab")
        activity.findViewById<EditText>(R.id.hex_replace_value).setText("Q")
        activity.findViewById<View>(R.id.hex_replace_all).performClick()
        await { !busy && model().document.dirty }
        val original = source.readBytes()
        val expected = java.io.ByteArrayOutputStream()
        var at = 0
        while (at < original.size) {
            if (at < original.lastIndex && original[at] in listOf(65.toByte(), 97.toByte()) &&
                original[at + 1] in listOf(66.toByte(), 98.toByte())) {
                expected.write(81); at += 2
            } else expected.write(original[at++].toInt())
        }
        val bytes = kotlinx.coroutines.runBlocking { model().work { readBytes(document.snapshot(), 0, document.size.toInt()) }.await() }
        assertArrayEquals(expected.toByteArray(), bytes)
    }
    @Test fun `read only sources keep search and hide the inline replacement row`() {
        controller.pause().stop().destroy()
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val fs = com.twig.app.ShareSourceFileSystem(context)
        FsRegistry.register(fs)
        val file = fs.wrapText("read only text", "shared.txt")
        try {
            controller = Robolectric.buildActivity(HexViewerActivity::class.java, Intent(context, HexViewerActivity::class.java)
                .putExtra("scheme", file.scheme).putExtra("path", file.path).putExtra("name", file.name)).setup().visible()
            await { ReflectionHelpers.getField<Boolean>(activity, "ready") && !busy }
            click(R.string.action_search)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.search_bar).visibility)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.hex_replace_row).visibility)
            assertTrue(activity.findViewById<View>(R.id.search_input).isEnabled)
        } finally { FsRegistry.unregister(fs.scheme) }
    }
    @Test fun `cancelling a queued inline hex batch publishes no edit`() {
        openSearch()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val blocked = model().work { entered.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        try {
            activity.findViewById<EditText>(R.id.search_input).setText("00")
            activity.findViewById<EditText>(R.id.hex_replace_value).setText("FF")
            activity.findViewById<View>(R.id.hex_replace_all).performClick()
            assertTrue(busy)
            latest()!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        } finally { release.countDown() }
        kotlinx.coroutines.runBlocking { blocked.await() }
        await { !busy }
        assertFalse(model().document.dirty); assertEquals(4096L, model().document.size)
    }
    @After fun cleanup() { controller.pause().stop().destroy(); shadowOf(Looper.getMainLooper()).idle(); source.delete() }
    private fun await(condition: () -> Boolean) {
        repeat(2000) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10)); if (condition()) return; Thread.sleep(5) }
        fail("Hex operation timed out")
    }
    private fun click(title: Int) {
        val item = (0 until menu.size()).map(menu::getItem).first { it.title == activity.getString(title) }
        assertTrue(menu.performItemAction(item, 0))
    }
    private fun latest() = ShadowDialog.getLatestDialog() as? AlertDialog
    private fun views(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
    private fun openData(start: Long, count: Long, hex: Boolean = true): AlertDialog {
        val selection = ReflectionHelpers.getField<HexSelection>(activity, "selection")
        selection.restore(start, start + count, hex)
        val mode = ReflectionHelpers.getField<android.view.ActionMode>(selection, "mode")
        assertTrue(mode.menu.performIdentifierAction(3, 0))
        await { !busy && latest()?.findViewById<HexEditInput>(R.id.hex_edit_input)?.isEnabled == true }
        return latest()!!
    }
    private fun assertRangeStatus(dialog: AlertDialog, start: Long, count: Long) {
        val status = dialog.findViewById<android.widget.TextView>(R.id.hex_edit_location)!!
        assertFalse(status is EditText)
        assertEquals(activity.getString(R.string.hex_edit_location, activity.getString(R.string.hex_edit_range), start.toString(16).uppercase(), count), status.text.toString())
        assertEquals(1, views(dialog.window!!.decorView).filterIsInstance<EditText>().size)
    }
    private fun edit(hex: String, offset: String = "0", length: String = "1") {
        val dialog = openData(offset.toLong(16), length.toLong())
        val input = dialog.findViewById<HexEditInput>(R.id.hex_edit_input)!!
        assertRangeStatus(dialog, offset.toLong(16), length.toLong())
        input.setText(hex)
        await { dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { !busy && model().document.dirty }
    }
    private val pane get() = ReflectionHelpers.getField<HexPane>(activity, "pane")
    private val list get() = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.list)
    private fun bytePoint(row: Int, byte: Int, hex: Boolean): Pair<Float, Float> {
        val view = list.findViewHolderForAdapterPosition(row)!!.itemView
        val text = view.findViewById<android.widget.TextView>(if (hex) R.id.hex else R.id.chars)
        val index = byte * if (hex) 3 else 1
        return (view.left + text.left + text.totalPaddingLeft + text.layout.getPrimaryHorizontal(index) + 1f) to
            (view.top + text.top + text.height / 2f)
    }
    private fun touch(action: Int, point: Pair<Float, Float>, down: Long) {
        val event = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action, point.first, point.second, 0)
        list.dispatchTouchEvent(event); event.recycle()
    }
    private fun longPress(point: Pair<Float, Float>): Long {
        val down = android.os.SystemClock.uptimeMillis()
        touch(android.view.MotionEvent.ACTION_DOWN, point, down)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(android.view.ViewConfiguration.getLongPressTimeout().toLong() + 100))
        return down
    }
    @Test fun `long press and drag across rows highlights the same bytes in both columns`() {
        for (hex in listOf(true, false)) {
            val start = bytePoint(0, 2, hex)
            val down = longPress(start)
            assertEquals(2L to 3L, pane.selection)
            touch(android.view.MotionEvent.ACTION_MOVE, start, down)
            assertEquals(2L to 3L, pane.selection)
            val end = bytePoint(2, 3, hex)
            touch(android.view.MotionEvent.ACTION_MOVE, end, down)
            touch(android.view.MotionEvent.ACTION_UP, end, down)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2L to (2L * pane.bpr + 4), pane.selection)
            val row = list.findViewHolderForAdapterPosition(1)!!.itemView
            for (id in listOf(R.id.hex, R.id.chars)) {
                val text = row.findViewById<android.widget.TextView>(id).text as android.text.Spanned
                val spans = text.getSpans(0, text.length, android.text.style.BackgroundColorSpan::class.java)
                assertTrue(spans.isNotEmpty())
                assertEquals(0, text.getSpanStart(spans.last()))
                assertEquals(text.length, text.getSpanEnd(spans.last()))
            }
            assertFalse(activity.findViewById<FastScrollBar>(R.id.fastscroll).isEnabled)
            activity.onBackPressed()
            assertNull(pane.selection)
        }
    }
    @Test fun `selection copies bytes across rows and survives rotation`() {
        val start = bytePoint(0, 2, true)
        val end = bytePoint(1, 1, true)
        val down = longPress(start)
        touch(android.view.MotionEvent.ACTION_MOVE, end, down)
        touch(android.view.MotionEvent.ACTION_UP, end, down)
        val range = pane.selection!!
        controller.recreate().visible()
        await { !busy && pane.selection == range }
        val selection = ReflectionHelpers.getField<HexSelection>(activity, "selection")
        val actionMode = ReflectionHelpers.getField<android.view.ActionMode>(selection, "mode")
        assertTrue(actionMode.menu.performIdentifierAction(1, 0))
        await { !busy }
        val clipboard = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val expected = source.readBytes().copyOfRange(range.first.toInt(), range.second.toInt())
            .joinToString(" ") { "%02X".format(it.toInt() and 255) }
        assertEquals(expected, clipboard.primaryClip!!.getItemAt(0).text.toString())
        assertNull(pane.selection)
    }
    @Test fun `persistent handles cross and edge dragging stops on cancellation`() {
        val down = longPress(bytePoint(1, 3, true))
        touch(android.view.MotionEvent.ACTION_MOVE, bytePoint(2, 5, true), down)
        touch(android.view.MotionEvent.ACTION_UP, bytePoint(2, 5, true), down)
        shadowOf(Looper.getMainLooper()).idle()
        val range = pane.selection!!
        val selection = ReflectionHelpers.getField<HexSelection>(activity, "selection")
        val point = ReflectionHelpers.callInstanceMethod<android.graphics.PointF>(selection, "point",
            ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, range.first),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false))
        val density = activity.resources.displayMetrics.density
        val handle = point.x to point.y + 7 * density
        val handleDown = android.os.SystemClock.uptimeMillis()
        touch(android.view.MotionEvent.ACTION_DOWN, handle, handleDown)
        val target = bytePoint(3, 1, true).let { it.first to it.second + 13 * density }
        touch(android.view.MotionEvent.ACTION_MOVE, target, handleDown)
        assertEquals(range.second - 1 to (3L * pane.bpr + 2), pane.selection)
        touch(android.view.MotionEvent.ACTION_MOVE, target.first to list.height - 1f, handleDown)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))
        assertTrue(pane.firstVisibleRow() > 0)
        touch(android.view.MotionEvent.ACTION_CANCEL, target, handleDown)
        shadowOf(Looper.getMainLooper()).idle()
        val stopped = pane.firstVisibleRow()
        val selected = pane.selection
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))
        assertEquals(stopped, pane.firstVisibleRow())
        assertEquals(selected, pane.selection)
        pane.applyLayout(4, pane.offDigits, true)
        assertEquals(selected, pane.selection)
    }
    @Test fun `character selection copies displayed dots and edits the selected byte range`() {
        val down = longPress(bytePoint(0, 2, false))
        val end = bytePoint(1, 1, false)
        touch(android.view.MotionEvent.ACTION_MOVE, end, down)
        touch(android.view.MotionEvent.ACTION_UP, end, down)
        val range = pane.selection!!
        val selection = ReflectionHelpers.getField<HexSelection>(activity, "selection")
        var actionMode = ReflectionHelpers.getField<android.view.ActionMode>(selection, "mode")
        assertTrue(actionMode.menu.findItem(3).isVisible)
        actionMode.menu.performIdentifierAction(2, 0)
        await { !busy }
        val clipboard = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val expected = source.readBytes().copyOfRange(range.first.toInt(), range.second.toInt()).map {
            val value = it.toInt() and 255
            if (value in 0x20..0x7E) value.toChar() else '.'
        }.joinToString("")
        assertEquals(expected, clipboard.primaryClip!!.getItemAt(0).text.toString())
        selection.restore(range.first, range.second, false)
        actionMode = ReflectionHelpers.getField(selection, "mode")
        assertTrue(actionMode.menu.findItem(3).isVisible)
        actionMode.menu.performIdentifierAction(3, 0)
        await { !busy && latest()?.isShowing == true && latest()?.findViewById<HexEditInput>(R.id.hex_edit_input)?.isEnabled == true }
        assertRangeStatus(latest()!!, range.first, range.second - range.first)
    }
    @Test fun `short final row selects its last byte and an outside tap clears selection`() {
        pane.applyLayout(6, pane.offDigits, true)
        pane.scrollToOffset(source.length() - 1)
        shadowOf(Looper.getMainLooper()).idle()
        val row = ((source.length() - 1) / pane.bpr).toInt()
        await {
            list.findViewHolderForAdapterPosition(row)?.itemView?.findViewById<android.widget.TextView>(R.id.chars)?.text?.length == 4
        }
        val point = bytePoint(row, 3, false)
        val down = longPress(point)
        touch(android.view.MotionEvent.ACTION_UP, point, down)
        assertEquals((source.length() - 1) to source.length(), pane.selection)
        val selection = ReflectionHelpers.getField<HexSelection>(activity, "selection")
        assertFalse("Long-press release must stop dragging", ReflectionHelpers.getField<Boolean>(selection, "dragging"))
        val tap = android.os.SystemClock.uptimeMillis()
        val outside = 1f to list.height / 2f
        touch(android.view.MotionEvent.ACTION_DOWN, outside, tap)
        touch(android.view.MotionEvent.ACTION_UP, outside, tap)
        assertNull(pane.selection)
    }
    @Test fun `a second finger cancels the pending long press during pinch zoom`() {
        val point = bytePoint(1, 2, true)
        val down = android.os.SystemClock.uptimeMillis()
        touch(android.view.MotionEvent.ACTION_DOWN, point, down)
        val properties = Array(2) { index -> android.view.MotionEvent.PointerProperties().apply {
            id = index; toolType = android.view.MotionEvent.TOOL_TYPE_FINGER
        } }
        val coordinates = Array(2) { index -> android.view.MotionEvent.PointerCoords().apply {
            x = point.first + index * 30; y = point.second + index * 30; pressure = 1f; size = 1f
        } }
        val event = android.view.MotionEvent.obtain(down, down,
            android.view.MotionEvent.ACTION_POINTER_DOWN or (1 shl android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            2, properties, coordinates, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
        list.dispatchTouchEvent(event)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(700))
        assertNull(pane.selection)
        event.action = android.view.MotionEvent.ACTION_CANCEL
        list.dispatchTouchEvent(event); event.recycle()
    }
    @Test fun `edit save undo and redo use the document and retain binary bytes`() {
        val save = menu.findItem(R.id.viewer_save)
        assertTrue(save.isVisible)
        assertFalse(save.isEnabled)
        assertTrue(save.icon!!.alpha < 255)
        edit("FF 00", "0", "2")
        assertTrue(save.isEnabled)
        assertEquals(255, save.icon!!.alpha)
        click(R.string.viewer_save)
        await { !busy && !model().document.dirty && !save.isEnabled }
        assertTrue(save.isVisible)
        assertEquals(-1, source.readBytes()[0].toInt()); assertEquals(0, source.readBytes()[1].toInt())
        click(R.string.editor_undo)
        await { !busy && model().document.dirty }
        assertTrue(save.isEnabled)
        click(R.string.viewer_save)
        await { !busy && !model().document.dirty }
        assertEquals(0, source.readBytes()[0].toInt()); assertEquals(1, source.readBytes()[1].toInt())
        click(R.string.editor_redo)
        await { !busy && model().document.dirty }
        assertTrue(save.isEnabled)
    }
    @Test fun `byte taps open the originating column at that byte in context`() {
        for (hex in listOf(true, false)) {
            val column = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.list)
                .findViewById<android.widget.TextView>(if (hex) R.id.hex else R.id.chars)
            await { column.text.isNotEmpty() }
            val x = column.layout.getPrimaryHorizontal(if (hex) 12 else 4) + 1f
            val now = android.os.SystemClock.uptimeMillis()
            for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                val event = android.view.MotionEvent.obtain(now, now + 30, action, x, 4f, 0)
                column.dispatchTouchEvent(event)
                event.recycle()
            }
            await { !busy && latest()?.isShowing == true && latest()?.findViewById<HexEditInput>(R.id.hex_edit_input)?.isEnabled == true }
            val dialog = latest()!!
            val input = dialog.findViewById<HexEditInput>(R.id.hex_edit_input)!!
            assertRangeStatus(dialog, 0, 24)
            assertEquals(!hex, input.textMode)
            assertEquals(if (hex) 12 else 4, input.selectionStart)
            assertTrue(input.hasFocus())
            dialog.dismiss()
        }
    }

    @Test fun `text selections open text editing and preserve unchanged malformed bytes`() {
        for (start in listOf(64L, 128L)) {
            val dialog = openData(start, 8, hex = false)
            val input = dialog.findViewById<HexEditInput>(R.id.hex_edit_input)!!
            assertTrue(input.textMode)
            assertEquals(0, input.selectionStart)
            assertEquals(HexEditData.decode(source.readBytes().copyOfRange(start.toInt(), start.toInt() + 8), Charsets.UTF_8), input.text.toString())
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(model().document.dirty)
        }
    }

    @Test fun `text taps map continuation bytes to the start of the decoded character`() {
        edit("61 C3 A9 62", length = "4")
        pane.onByteClick!!.invoke(2L, false)
        await { !busy && latest()?.findViewById<HexEditInput>(R.id.hex_edit_input)?.isEnabled == true }
        val dialog = latest()!!
        val input = dialog.findViewById<HexEditInput>(R.id.hex_edit_input)!!
        assertTrue(input.textMode)
        assertTrue(input.text.toString().startsWith("aéb"))
        assertEquals(1, input.selectionStart)
        input.onCreateInputConnection(android.view.inputmethod.EditorInfo())!!.commitText("Z", 1)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { !busy && model().document.size == source.length() - 1 }
        assertArrayEquals("aZb".toByteArray(), kotlinx.coroutines.runBlocking {
            model().work { readBytes(document.snapshot(), 0, 3) }.await()
        })
    }

    @Test fun `confirming unchanged bytes does not dirty the document`() {
        val dialog = openData(0, 1)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(model().document.dirty)
        assertTrue(menu.findItem(R.id.viewer_save).isVisible)
        assertFalse(menu.findItem(R.id.viewer_save).isEnabled)
    }

    @Test fun `data editor has inline byte grid with fixed rulers and synchronized scrolling`() {
        val start = 0x120L
        val dialog = openData(start, 512)
        assertRangeStatus(dialog, start, 512)
        val input = dialog.findViewById<HexEditGrid>(R.id.hex_edit_input)!!
        val original = source.readBytes().copyOfRange(start.toInt(), start.toInt() + 512)
        input.setBuffer(HexEditData.hex(original.copyOf().also { it[511] = (it[511].toInt() xor 1).toByte() }))
        val old = dialog.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.hex_edit_old)!!
        val modified = dialog.findViewById<android.widget.LinearLayout>(R.id.hex_edit_new)!!
        await { input.isEnabled && (old.adapter?.itemCount ?: 0) > 8 }
        assertFalse(dialog.findViewById<android.widget.CheckBox>(R.id.hex_edit_insert)!!.isChecked)
        val data = input.text.toString()
        assertTrue(input.selectColumn(true, 0))
        assertTrue(input.textMode)
        assertTrue(input.selectColumn(false, 0))
        assertEquals(data, input.text.toString())
        await { ReflectionHelpers.getField<ByteArray>(input, "changes").size == 512 }
        val root = dialog.window!!.decorView
        shadowOf(Looper.getMainLooper()).idle()
        root.measure(View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1100, View.MeasureSpec.AT_MOST))
        root.layout(0, 0, 300, root.measuredHeight)
        val oldContainer = old.parent.parent.parent as View
        val title = dialog.findViewById<android.widget.TextView>(R.id.hex_edit_location)!!
        val titlePosition = IntArray(2).also { title.getLocationOnScreen(it) }
        for (container in listOf(oldContainer, modified)) {
            val position = IntArray(2).also { container.getLocationOnScreen(it) }
            assertEquals(titlePosition[0] + title.paddingLeft, position[0])
        }
        val vertical = input.parent as android.widget.ScrollView
        assertTrue(vertical.isVerticalScrollBarEnabled)
        assertEquals(input.rowHeight * 8, vertical.height)
        assertTrue(input.textSize <= 14f * activity.resources.displayMetrics.scaledDensity)
        assertEquals(8, input.offsetAt(input.hexLeft, input.rowHeight * 1.5f).let {
            HexEditorSession.parseBytes(input.text.toString().substring(0, it)).size
        })
        for (preview in listOf(old.parent.parent as View, vertical.parent.parent as View)) {
            val horizontal = preview as android.widget.HorizontalScrollView
            assertFalse(horizontal.isHorizontalScrollBarEnabled)
            assertTrue("portrait table fits its viewport", horizontal.getChildAt(0).width <= horizontal.width)
            val bitmap = android.graphics.Bitmap.createBitmap(horizontal.width, horizontal.height, android.graphics.Bitmap.Config.ARGB_8888)
            try { horizontal.draw(android.graphics.Canvas(bitmap)) } finally { bitmap.recycle() }
            val ruler = horizontal.findViewById<android.widget.TextView>(R.id.hex_edit_ruler)
            assertEquals("00 01 02 03 04 05 06 07", ruler.text.toString().trim())
            assertEquals(input.addressColor, ruler.currentTextColor)
            horizontal.scrollTo(0, 0)
            horizontal.scrollTo(30, 0)
            assertEquals(0, horizontal.scrollX)
            val other = (if (horizontal === old.parent.parent) vertical.parent.parent else old.parent.parent) as android.widget.HorizontalScrollView
            assertEquals(0, other.scrollX)
            horizontal.scrollTo(0, 0)
            val downTime = android.os.SystemClock.uptimeMillis()
            for ((action, x) in listOf(android.view.MotionEvent.ACTION_DOWN to 180f,
                android.view.MotionEvent.ACTION_MOVE to 130f, android.view.MotionEvent.ACTION_MOVE to 80f,
                android.view.MotionEvent.ACTION_MOVE to 30f,
                android.view.MotionEvent.ACTION_UP to 30f)) {
                val event = android.view.MotionEvent.obtain(downTime, android.os.SystemClock.uptimeMillis(), action, x, input.rowHeight * 1.5f, 0)
                horizontal.dispatchTouchEvent(event); event.recycle()
            }
            assertEquals("portrait swipes do not move columns horizontally", 0, horizontal.scrollX)
        }
        val first = (old.findViewHolderForAdapterPosition(0)!!.itemView as android.widget.TextView).text as android.text.Spanned
        assertEquals(start, first.toString().substringBefore(' ').toLong(16))
        val color = first.getSpans(0, first.toString().substringBefore(' ').length, android.text.style.ForegroundColorSpan::class.java).single()
        assertEquals(input.addressColor, color.foregroundColor)
        val oldLayout = old.layoutManager as androidx.recyclerview.widget.LinearLayoutManager
        old.scrollBy(0, input.rowHeight * 10 + input.rowHeight / 2)
        assertEquals(10, oldLayout.findFirstVisibleItemPosition())
        assertEquals(input.rowHeight * 10 + input.rowHeight / 2, vertical.scrollY)
        vertical.scrollTo(0, input.rowHeight * 20)
        assertEquals(input.rowHeight * 20, vertical.scrollY)
        assertEquals(20, oldLayout.findFirstVisibleItemPosition())
        vertical.scrollTo(0, 0)
        assertEquals(0, oldLayout.findFirstVisibleItemPosition())
        input.insertMode = true
        input.setBuffer(HexEditData.hex(original + ByteArray(512) { it.toByte() }))
        await { ReflectionHelpers.getField<ByteArray>(input, "changes").size == 1024 }
        assertTrue(input.rowCount >= 128)
        root.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1100, View.MeasureSpec.AT_MOST))
        root.layout(0, 0, 360, root.measuredHeight)
        shadowOf(Looper.getMainLooper()).idle()
        vertical.scrollTo(0, input.rowHeight * 100)
        assertEquals(input.rowHeight * 100, vertical.scrollY)
        assertEquals(56, oldLayout.findFirstVisibleItemPosition())
        vertical.scrollTo(0, input.rowHeight * 4)
        assertEquals(4, oldLayout.findFirstVisibleItemPosition())
    }

    @Test fun `portrait tables shrink to fit without clipping and restore their normal size`() {
        val dialog = openData(0, 512)
        val input = dialog.findViewById<HexEditGrid>(R.id.hex_edit_input)!!
        val old = dialog.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.hex_edit_old)!!
        await { ReflectionHelpers.getField<ByteArray>(input, "changes").size == 512 }
        val root = dialog.window!!.decorView
        fun layout(width: Int) {
            dialog.window!!.setLayout(width, android.view.WindowManager.LayoutParams.WRAP_CONTENT)
            repeat(3) {
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1100, View.MeasureSpec.AT_MOST))
                root.layout(0, 0, width, root.measuredHeight)
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
        fun assertFits() {
            val horizontal = input.parent.parent.parent as android.widget.HorizontalScrollView
            assertFalse(horizontal.isHorizontalScrollBarEnabled)
            assertTrue(input.contentWidth <= horizontal.width)
            assertTrue(input.width <= horizontal.width)
            assertTrue(old.childCount > 0)
            for (index in 0 until old.childCount) {
                val row = old.getChildAt(index) as android.widget.TextView
                assertEquals(input.textSize, row.textSize, 0.01f)
                assertEquals(input.rowHeight, row.height)
                assertTrue("scaled original text remains complete", android.text.Layout.getDesiredWidth(row.text, row.paint) +
                    row.paddingLeft + row.paddingRight + old.verticalScrollbarWidth <= row.width)
            }
            assertTrue(input.selectColumn(false, 9))
            assertEquals(input.selectionStart, input.offsetAt(input.hexLeft + input.cellWidth * 3.1f, input.rowHeight * 1.5f))
        }
        layout(300)
        assertTrue(input.textSize < 14 * activity.resources.displayMetrics.scaledDensity)
        assertFits()
        val encoding = dialog.findViewById<android.widget.Spinner>(R.id.hex_edit_encoding)!!
        encoding.setSelection(2) // UTF-16BE exercises wide decoded glyphs.
        await { ReflectionHelpers.getField<ByteArray>(input, "changes").size == 512 }
        layout(300)
        assertFits()
        layout(600)
        assertEquals(14 * activity.resources.displayMetrics.scaledDensity, input.textSize, 0.01f)
        assertFits()
    }

    @Test fun `data editor scroll follows shifted content after insertions and deletions`() {
        val dialog = openData(0, 512)
        val input = dialog.findViewById<HexEditGrid>(R.id.hex_edit_input)!!
        val original = source.readBytes().copyOf(512)
        val old = dialog.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.hex_edit_old)!!
        val manager = old.layoutManager as androidx.recyclerview.widget.LinearLayoutManager
        val vertical = input.parent as android.widget.ScrollView
        val root = dialog.window!!.decorView
        fun layout() {
            root.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1100, View.MeasureSpec.AT_MOST))
            root.layout(0, 0, 360, root.measuredHeight)
            shadowOf(Looper.getMainLooper()).idle()
        }
        fun edit(bytes: ByteArray) {
            input.setBuffer(HexEditData.hex(bytes))
            await { ReflectionHelpers.getField<ByteArray>(input, "changes").size == bytes.size }
            layout()
        }
        fun originalY(): Int {
            val first = manager.findFirstVisibleItemPosition()
            return first * input.rowHeight - manager.findViewByPosition(first)!!.top
        }
        input.insertMode = true
        edit(original.copyOfRange(0, 64) + ByteArray(80) { -1 } + original.copyOfRange(64, 512))
        vertical.scrollTo(0, input.rowHeight * 30)
        assertEquals(input.rowHeight * 20, originalY())
        old.scrollBy(0, input.rowHeight * 12 + input.rowHeight / 2 - originalY())
        assertEquals(input.rowHeight * 22 + input.rowHeight / 2, vertical.scrollY)
        // Every byte in the inserted block anchors to the original change boundary.
        vertical.scrollTo(0, input.rowHeight * 12)
        assertEquals(input.rowHeight * 8, originalY())
        edit(original.copyOfRange(0, 64) + original.copyOfRange(144, 512))
        vertical.scrollTo(0, input.rowHeight * 20)
        assertEquals(input.rowHeight * 30, originalY())
        old.scrollBy(0, input.rowHeight * 20 - originalY())
        assertEquals(input.rowHeight * 10, vertical.scrollY)
        old.scrollBy(0, input.rowHeight * 12 - originalY())
        assertEquals(input.rowHeight * 8, vertical.scrollY)
    }

    @Test
    @Config(qualifiers = "w960dp-h500dp-land")
    fun `short landscape previews fit eight byte rows and leave bottom padding`() {
        val dialog = openData(64, 24)
        val input = dialog.findViewById<HexEditGrid>(R.id.hex_edit_input)!!
        val old = dialog.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.hex_edit_old)!!
        val vertical = input.parent as android.widget.ScrollView
        val horizontal = vertical.parent.parent as android.widget.HorizontalScrollView
        val originalHorizontal = old.parent.parent as android.widget.HorizontalScrollView
        val group = dialog.findViewById<View>(R.id.hex_edit_new)!!.parent as View
        val root = dialog.window!!.decorView
        fun layout() {
            root.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 960, 500)
        }
        await { ReflectionHelpers.getField<ByteArray>(input, "changes").size == 24 }
        layout()
        val density = activity.resources.displayMetrics.density
        val width = horizontal.getChildAt(0).width
        assertEquals(width, originalHorizontal.getChildAt(0).width)
        assertTrue("text column fits eight ASCII bytes and caret space", width <= input.textLeft + 10 * input.cellWidth + 6 * density)
        assertTrue("wide window does not stretch the table", horizontal.width <= width + 8 * density)
        assertEquals("previews align to the left", group.paddingLeft, (originalHorizontal.parent as View).left)
        assertTrue("right side remains available for a floating keyboard",
            (horizontal.parent as View).right < group.width)
        fun right(view: View): Int {
            val position = IntArray(2)
            view.getLocationOnScreen(position)
            return position[0] + view.width
        }
        val dataRight = right(horizontal.parent as View)
        assertEquals("confirmation aligns with the data area", dataRight, right(dialog.getButton(AlertDialog.BUTTON_POSITIVE)))
        val encoding = dialog.findViewById<android.widget.Spinner>(R.id.hex_edit_encoding)!!
        val insert = dialog.findViewById<android.widget.CheckBox>(R.id.hex_edit_insert)!!
        assertEquals("options align with the data area", dataRight, right(encoding.parent as View))
        assertEquals((48 * density).toInt(), encoding.height)
        assertEquals(encoding.height, insert.height)
        assertEquals(insert.textSize, (encoding.selectedView as android.widget.TextView).textSize, 0.01f)
        for (index in 0 until old.childCount) {
            val row = old.getChildAt(index) as android.widget.TextView
            val textWidth = android.text.Layout.getDesiredWidth(row.text, row.paint)
            assertTrue("original text fits including its divider and scrollbar",
                textWidth + row.paddingLeft + row.paddingRight + old.verticalScrollbarWidth <= row.width)
        }
        assertTrue("short buffer does not fill available height", vertical.height <= input.rowHeight * 5)
        assertEquals((12 * density).toInt(), (group.parent as View).paddingBottom)
        input.setBuffer(HexEditData.hex(source.readBytes().copyOfRange(64, 576)))
        await { ReflectionHelpers.getField<ByteArray>(input, "changes").size == 512 }
        layout()
        assertTrue("long buffer can use remaining height", vertical.height > input.rowHeight * 8)
        input.setBuffer(HexEditData.hex(source.readBytes().copyOfRange(64, 88)))
        await { ReflectionHelpers.getField<ByteArray>(input, "changes").size == 24 }
        layout()
        assertEquals(width, horizontal.getChildAt(0).width)
        assertTrue(vertical.height <= input.rowHeight * 5)
    }

    @Test
    @Config(qualifiers = "w960dp-h500dp-land")
    fun `landscape data editor uses available height and keeps actions above side by side previews`() {
        val dialog = openData(0, 512)
        val input = dialog.findViewById<HexEditGrid>(R.id.hex_edit_input)!!
        val old = dialog.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.hex_edit_old)!!
        await { ReflectionHelpers.getField<ByteArray>(input, "changes").size == 512 }
        val root = dialog.window!!.decorView
        var resizeWindow = false
        fun layout(width: Int, height: Int) {
            if (resizeWindow) dialog.window!!.setLayout(width, height)
            repeat(3) {
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, width, height)
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
        layout(960, 500)
        val modified = dialog.findViewById<View>(R.id.hex_edit_new)!!
        val original = old.parent.parent.parent as View
        val group = modified.parent as android.widget.LinearLayout
        fun assertOriginalTextFits() {
            assertTrue(old.childCount > 0)
            for (index in 0 until old.childCount) {
                val row = old.getChildAt(index) as android.widget.TextView
                assertTrue("original row fits including decoded glyphs and scrollbar",
                    android.text.Layout.getDesiredWidth(row.text, row.paint) + row.paddingLeft + row.paddingRight +
                        old.verticalScrollbarWidth <= row.width)
            }
        }
        assertOriginalTextFits()
        assertSame(original.parent, modified.parent)
        assertEquals(android.widget.LinearLayout.HORIZONTAL, group.orientation)
        assertTrue(modified.left > original.left)
        assertEquals(original.top, modified.top)
        val vertical = input.parent as android.widget.ScrollView
        assertTrue("landscape fills more than eight rows", vertical.height > input.rowHeight * 8)
        val title = dialog.findViewById<View>(R.id.hex_edit_location)!!
        for (which in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE)) {
            assertSame(title.parent, dialog.getButton(which).parent)
            assertTrue(dialog.getButton(which).isShown)
        }
        assertEquals(android.view.WindowManager.LayoutParams.MATCH_PARENT, dialog.window!!.attributes.width)
        assertEquals(android.view.WindowManager.LayoutParams.MATCH_PARENT, dialog.window!!.attributes.height)
        assertEquals(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
            dialog.window!!.attributes.softInputMode and android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST)
        val height = vertical.height
        resizeWindow = true
        vertical.isSmoothScrollingEnabled = false
        input.setSelection(8 * 10 * 3)
        layout(960, 260)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))
        layout(960, 260)
        assertTrue(vertical.height < height)
        assertTrue("keyboard leaves editable rows visible", vertical.height >= input.rowHeight * 2)
        assertEquals(old.height, vertical.height)
        assertTrue("visible caret follows viewport shrink", input.rowHeight * 11 <= vertical.scrollY + vertical.height)
        val bitmap = android.graphics.Bitmap.createBitmap(root.width, root.height, android.graphics.Bitmap.Config.ARGB_8888)
        try { root.draw(android.graphics.Canvas(bitmap)) } finally { bitmap.recycle() }
        layout(960, 500)
        vertical.scrollTo(0, input.rowHeight * 20)
        layout(960, 260)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))
        layout(960, 260)
        assertEquals("manually hidden caret does not pull scrolling back", input.rowHeight * 20, vertical.scrollY)
        assertEquals(20, (old.layoutManager as androidx.recyclerview.widget.LinearLayoutManager).findFirstVisibleItemPosition())
        assertOriginalTextFits()
        layout(480, 500)
        assertEquals(android.widget.LinearLayout.VERTICAL, group.orientation)
        assertTrue(modified.top > original.top)
        assertTrue(vertical.height >= input.rowHeight * 2)
        layout(960, 500)
        assertEquals(android.widget.LinearLayout.HORIZONTAL, group.orientation)
        input.setBuffer("FE " + input.text.toString().substring(3))
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { !busy && model().document.dirty }
        assertEquals(0xFE.toByte(), kotlinx.coroutines.runBlocking {
            model().work { readBytes(document.snapshot(), 0, 1)[0] }.await()
        })
    }

    @Test fun `main Hex marks current modifications and additions across undo rotation and save`() {
        edit("FE", "2", "1")
        fun checkMarks(expected: Map<Int, Byte>) {
            val root = activity.window.decorView
            root.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 720, 800)
            shadowOf(Looper.getMainLooper()).idle()
            val pane = ReflectionHelpers.getField<HexPane>(activity, "pane")
            val list = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.list)
            await { pane.src?.peek(0, pane.bpr) != null }
            pane.refreshVisible()
            shadowOf(Looper.getMainLooper()).idle()
            val kinds = pane.src!!.changeKinds(0, pane.bpr)
            for (i in 0 until pane.bpr) assertEquals("byte $i", expected[i] ?: HexEditDiff.SAME, kinds.getOrElse(i) { HexEditDiff.SAME })
            val row = list.findViewHolderForAdapterPosition(0)!!.itemView
            for ((id, unit, width) in listOf(Triple(R.id.hex, 3, 2), Triple(R.id.chars, 1, 1))) {
                val text = row.findViewById<android.widget.TextView>(id).text as android.text.Spanned
                for (i in 0 until pane.bpr) {
                    val spans = text.getSpans(i * unit, i * unit + width, android.text.style.BackgroundColorSpan::class.java)
                    val color = HexEditDiff.background(expected[i] ?: HexEditDiff.SAME)
                    assertEquals("column $id byte $i", if (color == 0) emptyList<Int>() else listOf(color), spans.map { it.backgroundColor })
                }
            }
        }
        checkMarks(mapOf(2 to HexEditDiff.MODIFIED))
        edit("AA BB 04", "4", "1")
        checkMarks(mapOf(2 to HexEditDiff.MODIFIED, 4 to HexEditDiff.ADDED, 5 to HexEditDiff.ADDED))
        controller.recreate().visible()
        await { !busy && ReflectionHelpers.getField<Boolean>(activity, "ready") }
        checkMarks(mapOf(2 to HexEditDiff.MODIFIED, 4 to HexEditDiff.ADDED, 5 to HexEditDiff.ADDED))
        click(R.string.editor_undo)
        await { !busy && model().document.size == 4096L }
        checkMarks(mapOf(2 to HexEditDiff.MODIFIED))
        click(R.string.editor_redo)
        await { !busy && model().document.size == 4098L }
        checkMarks(mapOf(2 to HexEditDiff.MODIFIED, 4 to HexEditDiff.ADDED, 5 to HexEditDiff.ADDED))
        click(R.string.editor_undo)
        await { !busy && model().document.size == 4096L }
        click(R.string.viewer_save)
        await { !busy && !model().document.dirty }
        checkMarks(emptyMap())
        assertEquals(-2, source.readBytes()[2].toInt())
        click(R.string.editor_undo)
        await { !busy && model().document.dirty }
        checkMarks(mapOf(2 to HexEditDiff.MODIFIED))
        click(R.string.editor_redo)
        await { !busy && !model().document.dirty }
        edit("", "8", "1")
        checkMarks(emptyMap()) // Deletion does not insert historical rows or paint shifted bytes.
    }

    @Test fun `byte comparison distinguishes added deleted and modified data in both columns`() {
        val dialog = openData(0, 8)
        val input = dialog.findViewById<HexEditGrid>(R.id.hex_edit_input)!!
        val original = ByteArray(8) { it.toByte() }
        val legend = dialog.findViewById<android.widget.TextView>(R.id.hex_edit_changes)!!
        val old = dialog.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.hex_edit_old)!!
        val palette = CodeColorTheme.resolve(activity)
        val cases = listOf(
            byteArrayOf(0, 1, 2, -1, 3, 4, 5, 6, 7),
            byteArrayOf(0, 1, 3, 4, 5, 6, 7),
            byteArrayOf(0, 1, -1, 3, 4, 5, 6, 7),
            byteArrayOf(0, -2, 1, 2, 4, -1, 6, 7))
        for (bytes in cases) {
            input.setBuffer(HexEditData.hex(bytes))
            val expected = HexEditDiff.compare(original, bytes)
            val expectedLegend = listOf(activity.getString(R.string.hex_edit_added, expected.added),
                activity.getString(R.string.hex_edit_deleted, expected.deleted),
                activity.getString(R.string.hex_edit_modified, expected.modified)).joinToString("  ")
            await { legend.text.toString() == expectedLegend }
            val root = dialog.window!!.decorView
            root.measure(View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1100, View.MeasureSpec.AT_MOST))
            root.layout(0, 0, 640, root.measuredHeight)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, legend.visibility)
            val row = (old.findViewHolderForAdapterPosition(0)!!.itemView as android.widget.TextView).text as android.text.Spanned
            val hexStart = row.toString().indexOf("  ") + 2
            val textStart = row.toString().indexOf(" │ ") + 3
            for (i in original.indices) {
                val color = HexEditDiff.background(expected.original[i])
                for ((start, end) in listOf(hexStart + i * 3 to hexStart + i * 3 + 2, textStart + i to textStart + i + 1)) {
                    val spans = row.getSpans(start, end, android.text.style.BackgroundColorSpan::class.java)
                    assertEquals(if (color == 0) emptyList<Int>() else listOf(color), spans.map { it.backgroundColor })
                }
            }
            val bitmap = android.graphics.Bitmap.createBitmap(input.width, input.height, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                input.draw(android.graphics.Canvas(bitmap))
                for (i in bytes.indices) {
                    val x = (input.hexLeft + (i % 8 * 3 + 0.75f) * input.cellWidth).toInt()
                    val y = i / 8 * input.rowHeight + 1
                    val color = androidx.core.graphics.ColorUtils.compositeColors(HexEditDiff.background(expected.edited[i]), palette.bg)
                    val actual = bitmap.getPixel(x, y)
                    // Skia and ColorUtils can round an alpha-composited channel one unit apart.
                    for (channel in listOf<(Int) -> Int>(android.graphics.Color::red, android.graphics.Color::green, android.graphics.Color::blue))
                        assertTrue("byte $i: expected $color, painted $actual", kotlin.math.abs(channel(color) - channel(actual)) <= 1)
                }
            } finally { bitmap.recycle() }
        }
        input.setBuffer(HexEditData.hex(original))
        await { legend.visibility == View.GONE }
        dialog.dismiss()
    }

    @Test fun `edit dialog uses the main Hex palette for both fixed light and dark schemes`() {
        val saved = com.twig.app.Prefs.codeTheme(activity)
        try {
            for ((index, palette) in CodeHighlighter.THEMES.withIndex()) {
                com.twig.app.Prefs.setCodeTheme(activity, index)
                ReflectionHelpers.callInstanceMethod<Void>(activity, "applyTheme")
                val dialog = openData(0, 16)
                val input = dialog.findViewById<HexEditGrid>(R.id.hex_edit_input)!!
                input.setBuffer(HexEditData.hex("ABCDEFGH01234567".toByteArray()))
                val old = dialog.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.hex_edit_old)!!
                await { (old.adapter?.itemCount ?: 0) > 0 }
                val root = dialog.window!!.decorView
                dialog.window!!.setLayout(640, android.view.WindowManager.LayoutParams.WRAP_CONTENT)
                root.measure(View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1100, View.MeasureSpec.AT_MOST))
                root.layout(0, 0, 640, root.measuredHeight)
                shadowOf(Looper.getMainLooper()).idle()
                assertSame(palette, ReflectionHelpers.getField<HexPane>(activity, "pane").theme)
                assertEquals(palette.bg, (dialog.findViewById<View>(androidx.appcompat.R.id.parentPanel)!!.background as android.graphics.drawable.ColorDrawable).color)
                assertEquals(palette.fg, input.currentTextColor)
                assertEquals(palette.colors[HexPane.COLOR_ASCII], input.characterColor)
                assertEquals(palette.colors[HexPane.COLOR_DIM], input.addressColor)
                assertEquals(palette.fg, dialog.findViewById<android.widget.TextView>(R.id.hex_edit_location)!!.currentTextColor)
                for (ruler in views(root).filterIsInstance<android.widget.TextView>().filter { it.id == R.id.hex_edit_ruler })
                    assertEquals(input.addressColor, ruler.currentTextColor)
                val oldRow = old.findViewHolderForAdapterPosition(0)!!.itemView as android.widget.TextView
                assertEquals(palette.fg, oldRow.currentTextColor)
                val span = oldRow.text as android.text.Spanned
                val textStart = span.toString().indexOf(" │ ") + 3
                assertEquals(palette.colors[HexPane.COLOR_ASCII], span.getSpans(textStart, span.length,
                    android.text.style.ForegroundColorSpan::class.java).single().foregroundColor)
                val encoding = dialog.findViewById<android.widget.Spinner>(R.id.hex_edit_encoding)!!
                val dropdown = encoding.adapter.getDropDownView(0, null, encoding) as android.widget.TextView
                assertEquals(palette.fg, dropdown.currentTextColor)
                assertEquals(palette.bg, (encoding.popupBackground as android.graphics.drawable.ColorDrawable).color)
                val bitmap = android.graphics.Bitmap.createBitmap(input.width, input.height, android.graphics.Bitmap.Config.ARGB_8888)
                try {
                    input.draw(android.graphics.Canvas(bitmap))
                    val pixels = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    for (color in listOf(palette.bg, palette.fg, input.characterColor, input.addressColor))
                        assertTrue("${palette.name}: missing painted color ${color.toUInt().toString(16)}", pixels.contains(color))
                } finally { bitmap.recycle() }
                assertTrue(input.selectColumn(true, 0))
                assertEquals(palette.fg, input.currentTextColor)
                assertEquals(palette.colors[HexPane.COLOR_ASCII], input.characterColor)
                dialog.dismiss()
            }
        } finally { com.twig.app.Prefs.setCodeTheme(activity, saved) }
    }

    @Test fun `text editing uses the chosen encoding for preview input and applied bytes`() {
        val dialog = openData(0, 4)
        assertRangeStatus(dialog, 0, 4)
        val input = dialog.findViewById<HexEditGrid>(R.id.hex_edit_input)!!
        val cs = java.nio.charset.Charset.forName("GB18030")
        input.setBuffer(HexEditData.hex("你好".toByteArray(cs)))
        val encoding = dialog.findViewById<android.widget.Spinner>(R.id.hex_edit_encoding)!!
        val index = (0 until encoding.count).first { encoding.getItemAtPosition(it) == "GB18030" }
        encoding.setSelection(index)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(input.selectColumn(true, 0))
        assertTrue(input.textMode)
        assertEquals("你好", input.text.toString())
        input.setBuffer("再见")
        await { input.isEnabled && dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled }
        assertTrue(input.selectColumn(false, 0))
        assertEquals(HexEditData.hex("再见".toByteArray(cs)), input.text.toString())
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { !busy && model().document.dirty }
        assertArrayEquals("再见".toByteArray(cs), kotlinx.coroutines.runBlocking {
            model().work { readBytes(document.snapshot(), 0, 4) }.await()
        })
    }

    @Test fun `text edits keep untouched malformed bytes when switching back to hex`() {
        val dialog = openData(0, 4)
        val input = dialog.findViewById<HexEditGrid>(R.id.hex_edit_input)!!
        input.setBuffer("FF 41 FE 42")
        assertTrue(input.selectColumn(true, 2))
        assertEquals("�A�B", input.text.toString())
        assertEquals(2, input.selectionStart)
        assertTrue(input.selectColumn(false, 0))
        assertEquals("FF 41 FE 42", input.text.toString())
        assertTrue(input.selectColumn(true, 1))
        input.text!!.replace(1, 2, "C")
        assertTrue(input.selectColumn(false, 0))
        assertEquals("FF 43 FE 42", input.text.toString())
        assertTrue(input.selectColumn(true, 0))
        val encoding = dialog.findViewById<android.widget.Spinner>(R.id.hex_edit_encoding)!!
        encoding.setSelection((0 until encoding.count).first { encoding.getItemAtPosition(it) == "ISO-8859-1" })
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("ÿCþB", input.text.toString())
        assertTrue(input.selectColumn(false, 0))
        assertEquals("FF 43 FE 42", input.text.toString())
        assertTrue(input.selectColumn(true, 0))
        input.setBuffer("中文")
        assertTrue(input.selectColumn(false, 0))
        assertEquals("3F 3F", input.text.toString())
        dialog.dismiss()
    }

    @Test fun `applying a text edit keeps an incomplete prefix and trailing Chinese bytes`() {
        val dialog = openData(0, 4)
        val input = dialog.findViewById<HexEditGrid>(R.id.hex_edit_input)!!
        input.setBuffer("E4 B8 41 E4 B8 AD E6 96 87")
        assertTrue(input.selectColumn(true, 2))
        assertEquals(1, input.selectionStart)
        assertEquals("\uFFFDA中文", input.text.toString())
        input.text!!.insert(input.selectionStart, "B")
        assertTrue(input.selectColumn(false, 0))
        assertEquals("E4 B8 42 E4 B8 AD E6 96 87", input.text.toString())
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { !busy && model().document.dirty }
        assertArrayEquals(HexEditorSession.parseBytes("E4 B8 42 E4 B8 AD E6 96 87"),
            kotlinx.coroutines.runBlocking {
                model().work { readBytes(document.snapshot(), 0, 9) }.await()
            })
    }

    @Config(sdk = [24, 28, 34])
    @Test fun `inline columns accept IME edits at byte positions across rows`() {
        val dialog = openData(0, 4)
        val input = dialog.findViewById<HexEditGrid>(R.id.hex_edit_input)!!
        input.setBuffer(HexEditData.hex("abcdefghijk".toByteArray()))
        val root = dialog.window!!.decorView
        root.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1100, View.MeasureSpec.AT_MOST))
        root.layout(0, 0, 360, root.measuredHeight)
        fun tap(x: Float, y: Float) {
            val time = android.os.SystemClock.uptimeMillis()
            for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                val event = android.view.MotionEvent.obtain(time, time + 10, action, x, y, 0)
                input.dispatchTouchEvent(event); event.recycle()
            }
        }
        tap(input.textLeft + input.cellWidth / 4, input.rowHeight * 1.5f)
        assertTrue(input.textMode)
        assertEquals(8, input.selectionStart)
        val connection = input.onCreateInputConnection(android.view.inputmethod.EditorInfo())!!
        connection.setComposingText("n", 1)
        connection.setComposingText("ni", 1)
        connection.commitText("中", 1)
        assertEquals("abcdefgh中jk", input.text.toString())
        tap(input.hexLeft, input.rowHeight * 1.5f)
        assertFalse(input.textMode)
        assertEquals(24, input.selectionStart)
        connection.commitText("41", 1)
        val expected = "abcdefgh中jk".toByteArray().also { it[8] = 0x41 }
        assertArrayEquals(expected, HexEditorSession.parseBytes(input.text.toString()))
        val insert = dialog.findViewById<android.widget.CheckBox>(R.id.hex_edit_insert)!!
        insert.isChecked = true
        input.setSelection(0)
        connection.commitText("42 ", 1)
        assertArrayEquals(byteArrayOf(0x42) + expected, HexEditorSession.parseBytes(input.text.toString()))
        input.setBuffer(HexEditData.hex("1234567😀Z".toByteArray()))
        assertTrue(input.selectColumn(true, 8)) // A continuation byte belongs to the character starting in row zero.
        assertEquals(7, input.selectionStart)
        dialog.dismiss()
    }

    @Test fun `rotation preserves edited bytes and shared display without closing its source`() {
        edit("FE")
        val identity = model().identity
        controller.recreate().visible()
        await { !busy && ReflectionHelpers.getField<Boolean>(activity, "ready") }
        assertEquals(identity, model().identity); assertTrue(model().document.dirty); assertTrue(model().writable)
        click(R.string.viewer_save)
        await { !busy && !model().document.dirty }
        assertEquals(-2, source.readBytes()[0].toInt())
    }
    @Test
    @Config(sdk = [34], qualifiers = "w960dp-h500dp-land")
    fun `nonlinear system fonts use identical pixel sizes for original and editable data`() {
        val context = androidx.appcompat.view.ContextThemeWrapper(activity, androidx.appcompat.R.style.Theme_AppCompat).apply {
            applyOverrideConfiguration(android.content.res.Configuration().apply { fontScale = 2f })
        }
        val metrics = context.resources.displayMetrics
        val converter = ReflectionHelpers.callStaticMethod<Any>(Class.forName("android.content.res.FontScaleConverterFactory"),
            "forScale", ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, 2f))
        ReflectionHelpers.setField(metrics, "fontScaleConverter", converter)
        metrics.scaledDensity = metrics.density * 2f
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)
        val edit = HexEditDialog(context, scope, 512, 0, 512, { _, count -> ByteArray(count) { it.toByte() } },
            { throw it }, { _, _, _ -> })
        try {
            edit.show()
            val input = edit.dialog.findViewById<HexEditGrid>(R.id.hex_edit_input)!!
            await { ReflectionHelpers.getField<ByteArray>(input, "changes").size == 512 }
            val root = edit.dialog.window!!.decorView
            repeat(3) {
                root.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, 960, 500)
                shadowOf(Looper.getMainLooper()).idle()
            }
            val old = edit.dialog.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.hex_edit_old)!!
            val row = old.getChildAt(0) as android.widget.TextView
            assertEquals(input.textSize, row.textSize, 0.01f)
            assertEquals(input.rowHeight, row.height)
            for (ruler in views(root).filter { it.id == R.id.hex_edit_ruler })
                assertEquals(input.textSize, (ruler as android.widget.TextView).textSize, 0.01f)
        } finally { edit.dialog.dismiss(); scope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
    }

    @Test fun `dirty external conflict keeps edits and offers recovery instead of a fatal close`() {
        edit("FF")
        source.writeBytes(byteArrayOf(7))
        click(R.string.viewer_save)
        await { model().sourceConflict && latest()?.listView?.adapter?.count?.let { it > 0 } == true }
        assertFalse(activity.isFinishing); assertTrue(model().document.dirty)
        val labels = latest()!!.listView.adapter.let { a -> (0 until a.count).map { a.getItem(it).toString() } }
        assertTrue(labels.contains(activity.getString(R.string.editor_export_recovery)))
        assertArrayEquals(byteArrayOf(7), source.readBytes())
    }
}
