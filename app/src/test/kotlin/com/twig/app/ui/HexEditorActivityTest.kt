package com.twig.app.ui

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
    @After fun cleanup() { controller.pause().stop().destroy(); shadowOf(Looper.getMainLooper()).idle(); source.delete() }
    private fun await(condition: () -> Boolean) {
        repeat(2000) { shadowOf(Looper.getMainLooper()).idle(); if (condition()) return; Thread.sleep(5) }
        fail("Hex operation timed out")
    }
    private fun click(title: Int) {
        val item = (0 until menu.size()).map(menu::getItem).first { it.title == activity.getString(title) }
        assertTrue(menu.performItemAction(item, 0))
    }
    private fun latest() = ShadowDialog.getLatestDialog() as? AlertDialog
    private fun views(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
    private fun edit(hex: String, offset: String = "0", length: String = "1") {
        click(R.string.hex_edit_range)
        await { !busy && latest()?.isShowing == true }
        val dialog = latest()!!
        val fields = views(dialog.window!!.decorView).filterIsInstance<EditText>()
        assertEquals(3, fields.size)
        fields[0].setText(offset); fields[1].setText(length); fields[2].setText(hex)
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
        assertFalse(actionMode.menu.findItem(3).isVisible)
        actionMode.menu.performIdentifierAction(2, 0)
        await { !busy }
        val clipboard = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val expected = source.readBytes().copyOfRange(range.first.toInt(), range.second.toInt()).map {
            val value = it.toInt() and 255
            if (value in 0x20..0x7E) value.toChar() else '.'
        }.joinToString("")
        assertEquals(expected, clipboard.primaryClip!!.getItemAt(0).text.toString())
        click(R.string.viewer_edit)
        selection.restore(range.first, range.second, false)
        actionMode = ReflectionHelpers.getField(selection, "mode")
        assertTrue(actionMode.menu.findItem(3).isVisible)
        actionMode.menu.performIdentifierAction(3, 0)
        await { !busy && latest()?.isShowing == true }
        val fields = views(latest()!!.window!!.decorView).filterIsInstance<EditText>()
        assertEquals(range.first.toString(16).uppercase(), fields[0].text.toString())
        assertEquals((range.second - range.first).toString(), fields[1].text.toString())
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
        click(R.string.viewer_edit)
        edit("FF 00", "0", "2")
        click(R.string.viewer_save)
        await { !busy && !model().document.dirty }
        assertEquals(-1, source.readBytes()[0].toInt()); assertEquals(0, source.readBytes()[1].toInt())
        click(R.string.large_editor_undo)
        await { !busy && model().document.dirty }
        click(R.string.viewer_save)
        await { !busy && !model().document.dirty }
        assertEquals(0, source.readBytes()[0].toInt()); assertEquals(1, source.readBytes()[1].toInt())
        click(R.string.large_editor_redo)
        await { !busy && model().document.dirty }
    }
    @Test fun `a tapped hex byte opens its own offset rather than the row start`() {
        click(R.string.viewer_edit)
        val hex = activity.findViewById<android.widget.TextView>(R.id.hex)
        await { hex.text.toString().startsWith("00 01") }
        val x = hex.layout.getPrimaryHorizontal(12) + 1f
        val now = android.os.SystemClock.uptimeMillis()
        hex.dispatchTouchEvent(android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_DOWN, x, 4f, 0))
        hex.dispatchTouchEvent(android.view.MotionEvent.obtain(now, now + 30, android.view.MotionEvent.ACTION_UP, x, 4f, 0))
        await { !busy && latest()?.isShowing == true }
        val fields = views(latest()!!.window!!.decorView).filterIsInstance<EditText>()
        assertEquals("4", fields[0].text.toString())
    }

    @Test fun `confirming unchanged bytes does not dirty the document`() {
        click(R.string.viewer_edit); click(R.string.hex_edit_range)
        await { !busy && latest()?.isShowing == true }
        latest()!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(model().document.dirty)
    }

    @Test fun `rotation preserves edited bytes and shared display without closing its source`() {
        click(R.string.viewer_edit); edit("FE")
        val identity = model().identity
        controller.recreate().visible()
        await { !busy && ReflectionHelpers.getField<Boolean>(activity, "ready") }
        assertEquals(identity, model().identity); assertTrue(model().document.dirty); assertTrue(model().editing)
        click(R.string.viewer_save)
        await { !busy && !model().document.dirty }
        assertEquals(-2, source.readBytes()[0].toInt())
    }
    @Test fun `dirty external conflict keeps edits and offers recovery instead of a fatal close`() {
        click(R.string.viewer_edit); edit("FF")
        source.writeBytes(byteArrayOf(7))
        click(R.string.viewer_save)
        await { model().sourceConflict && latest()?.listView?.adapter?.count?.let { it > 0 } == true }
        assertFalse(activity.isFinishing); assertTrue(model().document.dirty)
        val labels = latest()!!.listView.adapter.let { a -> (0 until a.count).map { a.getItem(it).toString() } }
        assertTrue(labels.contains(activity.getString(R.string.editor_export_recovery)))
        assertArrayEquals(byteArrayOf(7), source.readBytes())
    }
}
