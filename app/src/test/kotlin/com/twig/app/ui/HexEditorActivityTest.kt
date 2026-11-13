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
