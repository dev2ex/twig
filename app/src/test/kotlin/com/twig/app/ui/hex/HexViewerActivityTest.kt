package com.twig.app.ui.hex

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.twig.app.R
import com.twig.core.FileSystem
import com.twig.core.FsException
import com.twig.core.FsRegistry
import com.twig.core.RandomSource
import com.twig.core.XFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.After
import org.robolectric.util.ReflectionHelpers
import org.robolectric.android.controller.ActivityController
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import com.twig.app.ui.CodeColorTheme
import com.twig.app.ui.CodeHighlighter

/**
 * Whether the hex viewer actually opens, and whether it has rows once open.
 *
 * Why this is worth a unit test: this screen is a three-stage asynchronous relay
 * ("read file -> compute layout -> lay out rows"); if any stage fails to connect, the
 * symptom is always the same — **a blank screen** — and on a real device you cannot tell
 * which stage broke. In particular the ordering "the file finishes reading before the
 * view has even been measured for width" may not reproduce on whatever device is in hand.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HexViewerActivityTest {

    private lateinit var controller: ActivityController<HexViewerActivity>
    @After fun cleanup() {
        if (::controller.isInitialized) controller.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
        FsRegistry.unregister("bytes")
    }
    private val ctx: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun `rows are listed after opening, and each row's byte count falls in a sane range`() {
        val data = ByteArray(4096) { it.toByte() }
        val rv = launch(data)
        assertTrue("the list should not be empty", rv.adapter!!.itemCount > 0)
        // row count = total bytes / bytes per row, at least 4 and at most 64 per row
        val bpr = data.size / rv.adapter!!.itemCount
        assertTrue("$bpr bytes per row, not within 4..64", bpr in 4..64)
    }

    @Test
    fun `remote fast scroll reads only the settled viewport`() {
        val rv = launch(ByteArray(4096))
        val pane = ReflectionHelpers.getField<HexPane>(controller.get(), "pane")
        val reads = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val source = ChunkedHexSource(16L * HexByteSource.CHUNK) { start, length ->
            reads.add(start)
            ByteArray(length)
        }
        pane.setFastScrolling(true)
        pane.open(source)
        pane.applyLayout(16, 8, true)
        for (page in 1..5) {
            pane.scrollToOffset(page.toLong() * HexByteSource.CHUNK)
            layout(rv)
            shadowOf(Looper.getMainLooper()).idleFor(200, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        assertTrue(reads.isEmpty())
        pane.setFastScrolling(false)
        shadowOf(Looper.getMainLooper()).idleFor(200, java.util.concurrent.TimeUnit.MILLISECONDS)
        idle()
        assertEquals(listOf(5L * HexByteSource.CHUNK), reads.toList())
    }

    @Test
    fun `visible rows are refreshed after RecyclerView leaves layout`() {
        val rv = launch(ByteArray(4096))
        layout(rv)
        idle()
        val pane = ReflectionHelpers.getField<HexPane>(controller.get(), "pane")
        assertTrue(pane.firstVisibleRow() >= 0)
        val refreshed = mutableListOf<IntRange>()
        val observer = object : RecyclerView.AdapterDataObserver() {
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) {
                check(!rv.isComputingLayout)
                refreshed += positionStart until positionStart + itemCount
            }
        }
        val adapter = rv.adapter!!
        adapter.registerAdapterDataObserver(observer)
        try {
            ReflectionHelpers.callInstanceMethod<Unit>(rv, "onEnterLayoutOrScroll")
            try {
                pane.refreshVisible()
                pane.refreshVisible()
                assertTrue(refreshed.isEmpty())
            } finally {
                ReflectionHelpers.callInstanceMethod<Unit>(rv, "onExitLayoutOrScroll")
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(pane.firstVisibleRow()..pane.lastVisibleRow()), refreshed)
        } finally {
            adapter.unregisterAdapterDataObserver(observer)
        }
    }

    @Test
    fun `rows are still laid out even if the width has not been measured by the time the file finishes reading`() {
        // prepare the source before laying out, reproducing the ordering "reading finishes faster than the first layout pass": the layout callback must catch it
        val data = ByteArray(1024) { it.toByte() }
        val rv = launch(data, layoutFirst = false)
        assertTrue("when layout arrives late, the row count must not stay stuck at 0", rv.adapter!!.itemCount > 0)
    }

    @Test
    fun `an empty file does not crash, it just has no rows`() {
        val rv = launch(ByteArray(0))
        assertEquals(0, rv.adapter!!.itemCount)
    }

    @Test
    fun `theme picker defaults to following and preserves fixed theme indices`() {
        ctx.getSharedPreferences("twig_prefs", 0).edit().remove("code_theme").commit()
        val rv = launch(ByteArray(32))
        val activity = controller.get()
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "pickTheme")
        var dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertEquals(CodeHighlighter.THEMES.size + 1, dialog.listView.count)
        assertEquals(activity.getString(R.string.viewer_theme_follow_app), dialog.listView.adapter.getItem(0))
        assertEquals(0, dialog.listView.checkedItemPosition)
        // Dracula remains stored at its original index despite the new first option.
        dialog.listView.performItemClick(null, 2, 2L)
        assertEquals(1, com.twig.app.Prefs.codeTheme(activity))
        assertEquals(CodeHighlighter.THEMES[1].bg, (rv.background as android.graphics.drawable.ColorDrawable).color)
        val ruler = activity.findViewById<View>(R.id.hex_ruler)
        val rulerText = ruler.findViewById<android.widget.TextView>(R.id.hex)
        assertEquals(CodeHighlighter.THEMES[1].bg, (ruler.background as android.graphics.drawable.ColorDrawable).color)
        assertEquals(CodeHighlighter.THEMES[1].colors[HexPane.COLOR_DIM], rulerText.currentTextColor)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "pickTheme")
        dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertEquals(2, dialog.listView.checkedItemPosition)
        dialog.listView.performItemClick(null, 0, 0L)
        assertEquals(CodeColorTheme.FOLLOW_APP, com.twig.app.Prefs.codeTheme(activity))
        assertEquals(CodeColorTheme.resolve(activity).bg, (rv.background as android.graphics.drawable.ColorDrawable).color)
        assertEquals(CodeColorTheme.resolve(activity).bg, (ruler.background as android.graphics.drawable.ColorDrawable).color)
        assertEquals(CodeColorTheme.resolve(activity).colors[HexPane.COLOR_DIM], rulerText.currentTextColor)
    }

    @Test
    fun `column ruler stays above the list and follows byte geometry when resized`() {
        val rv = launch(ByteArray(8192))
        val activity = controller.get()
        val root = activity.window.decorView
        fun resize(width: Int) {
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, 1000)
            idle()
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, 1000)
            idle()
        }
        val ruler = activity.findViewById<View>(R.id.hex_ruler)
        val label = ruler.findViewById<android.widget.TextView>(R.id.hex)
        val pane = ReflectionHelpers.getField<HexPane>(activity, "pane")
        fun checkAlignment() {
            assertEquals((0 until pane.bpr).joinToString(" ") { "%02X".format(it) }, label.text.toString())
            val row = rv.getChildAt(0)
            val bytes = row.findViewById<android.widget.TextView>(R.id.hex)
            assertEquals(bytes.left, label.left)
            assertEquals(bytes.width, label.width)
            assertEquals(bytes.textSize, label.textSize)
            for (i in 0 until pane.bpr) {
                assertEquals(bytes.layout.getPrimaryHorizontal(i * 3), label.layout.getPrimaryHorizontal(i * 3), 0.1f)
            }
            assertEquals(pane.theme.colors[HexPane.COLOR_DIM], label.currentTextColor)
        }
        resize(1080)
        checkAlignment()
        val position = IntArray(2).also { ruler.getLocationOnScreen(it) }
        rv.scrollBy(0, 500)
        idle()
        assertTrue(pane.firstVisibleRow() > 0)
        assertEquals(position.toList(), IntArray(2).also { ruler.getLocationOnScreen(it) }.toList())
        assertTrue(ruler.parent !== rv)
        resize(520)
        checkAlignment()
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "applyTextSize",
            ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, 18f),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false))
        resize(520)
        checkAlignment()
    }

    @Test
    fun `go to address works on read only files and converts hex to decimal`() {
        val rv = launch(ByteArray(8192))
        val activity = controller.get()
        val menu = activity.findViewById<androidx.appcompat.widget.Toolbar>(R.id.toolbar).menu
            as androidx.appcompat.view.menu.MenuBuilder
        val item = (0 until menu.size()).map { menu.getItem(it) }
            .first { it.title == activity.getString(R.string.hex_goto_address) }
        assertTrue(item.isEnabled)
        menu.performItemAction(item, 0)
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val input = dialog.findViewById<android.widget.EditText>(R.id.hex_goto_address)!!
        val radix = dialog.findViewById<android.widget.RadioGroup>(R.id.hex_goto_radix)!!
        assertEquals(R.id.hex_goto_hex, radix.checkedRadioButtonId)
        input.setText("0x1234")
        radix.check(R.id.hex_goto_dec)
        assertEquals("4660", input.text.toString())
        radix.check(R.id.hex_goto_oct)
        assertEquals("11064", input.text.toString())
        radix.check(R.id.hex_goto_hex)
        assertEquals("1234", input.text.toString())
        radix.check(R.id.hex_goto_dec)
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(!dialog.isShowing)
        val pane = ReflectionHelpers.getField<HexPane>(activity, "pane")
        assertEquals(4660L to 4661L, pane.selection)
        layout(rv)
        assertTrue(pane.firstVisibleRow() <= 4660 / pane.bpr)
        assertTrue(pane.lastVisibleRow() >= 4660 / pane.bpr)
    }

    @Test
    fun `go to address rejects invalid and out of range input without moving selection`() {
        launch(ByteArray(4096))
        val activity = controller.get()
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "goToAddress")
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val input = dialog.findViewById<android.widget.EditText>(R.id.hex_goto_address)!!
        val pane = ReflectionHelpers.getField<HexPane>(activity, "pane")
        for (invalid in listOf("", "-1", "+1", "xyz", "0x", "1000", "8000000000000000", "FFFFFFFFFFFFFFFF")) {
            input.setText(invalid)
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
            assertTrue("Rejected: $invalid", dialog.isShowing && input.error != null)
            assertEquals(null, pane.selection)
        }
        dialog.findViewById<android.widget.RadioGroup>(R.id.hex_goto_radix)!!.check(R.id.hex_goto_oct)
        input.setText("8")
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
        assertTrue(dialog.isShowing && input.error != null)
        dialog.findViewById<android.widget.RadioGroup>(R.id.hex_goto_radix)!!.check(R.id.hex_goto_hex)
        input.setText("FFF")
        input.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_GO)
        assertEquals(4095L to 4096L, pane.selection)
        assertTrue(!dialog.isShowing)
    }

    @Test
    fun `go to address is disabled for empty files`() {
        launch(ByteArray(0))
        val activity = controller.get()
        val menu = activity.findViewById<androidx.appcompat.widget.Toolbar>(R.id.toolbar).menu
        val item = (0 until menu.size()).map { menu.getItem(it) }
            .first { it.title == activity.getString(R.string.hex_goto_address) }
        assertTrue(!item.isEnabled)
    }

    /** Starts the Activity and drains the main thread's message queue; [layoutFirst] controls whether layout happens before or after the file finishes reading. */
    private fun launch(data: ByteArray, layoutFirst: Boolean = true): RecyclerView {
        FsRegistry.register(ByteFs(data))
        val intent = Intent(ctx, HexViewerActivity::class.java)
            .putExtra("scheme", "bytes")
            .putExtra("path", "/f.bin")
            .putExtra("name", "f.bin")
            .putExtra("size", data.size.toLong())
        controller = Robolectric.buildActivity(HexViewerActivity::class.java, intent).setup()
        val activity = controller.get()
        val rv = activity.findViewById<RecyclerView>(R.id.list)
        if (layoutFirst) layout(rv)
        var attempts = 0
        while (!ReflectionHelpers.getField<Boolean>(activity, "ready") && attempts++ < 2000) {
            shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5)
        }
        assertTrue("source should finish opening", ReflectionHelpers.getField<Boolean>(activity, "ready"))
        idle()
        if (!layoutFirst) {
            layout(rv)
            idle()
        }
        return rv
    }

    private fun layout(v: View) {
        v.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
        )
        v.layout(0, 0, 1080, 1920)
    }

    /** The file-reading stage runs on Dispatchers.IO, so a single idle round on the main thread might not catch up to it yet — give it several chances. */
    private fun idle() {
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idleFor(10, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private class ByteFs(val data: ByteArray) : FileSystem {
        override val scheme = "bytes"
        override val displayName = "bytes"
        override fun root() = XFile(scheme, "/", isDir = true)
        override fun resolve(path: String) = XFile(scheme, path, isDir = false, size = data.size.toLong())
        override fun list(dir: XFile): List<XFile> = listOf(resolve("/f.bin"))
        override fun stat(path: String): XFile? = if (path == "/f.bin") resolve(path) else null
        override fun openInput(file: XFile): InputStream = ByteArrayInputStream(data)
        override fun openOutput(file: XFile, append: Boolean): OutputStream = throw FsException("ro")
        override fun mkdir(parent: XFile, name: String): XFile = throw FsException("ro")
        override fun delete(file: XFile) = throw FsException("ro")
        override fun rename(file: XFile, newName: String): XFile = throw FsException("ro")
        override fun exists(file: XFile) = true
        override fun randomAccessEfficient() = true
        override fun openRandom(file: XFile) = object : RandomSource {
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                if (position >= data.size) return -1
                val n = minOf(length.toLong(), data.size - position).toInt()
                System.arraycopy(data, position.toInt(), buffer, offset, n)
                return n
            }

            override fun length() = data.size.toLong()
            override fun close() = Unit
        }
    }
}
