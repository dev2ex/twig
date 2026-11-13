package com.twig.app.ui.largeeditor

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.inputmethod.EditorInfo
import com.twig.core.edit.TextWindow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LargeLineNumbersTest {
    @Test fun `remote confirmation gates a complete scan and late numbers preserve scrollbar EOF`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = java.io.File(context.cacheDir, "line-ui-${java.util.UUID.randomUUID()}.txt")
        file.writeText("row\n".repeat(400000))
        val local = com.twig.fs.local.LocalFileSystem()
        val downloaded = java.util.concurrent.atomic.AtomicLong()
        val remote = object : com.twig.core.FileSystem by local {
            override val scheme = "line-ui-remote"
            override fun openRandom(file: com.twig.core.XFile): com.twig.core.RandomSource {
                val reader = local.openRandom(file)
                return object : com.twig.core.RandomSource by reader {
                    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int) =
                        reader.readAt(position, buffer, offset, length).also { if (it > 0) downloaded.addAndGet(it.toLong()) }
                }
            }
        }
        com.twig.core.FsRegistry.register(remote)
        val intent = android.content.Intent(context, LargeEditorActivity::class.java)
            .putExtra("scheme", remote.scheme).putExtra("path", file.path).putExtra("name", "remote.txt")
        val controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        fun await(condition: () -> Boolean) {
            repeat(1000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (condition()) return
                Thread.sleep(3)
            }
            assertTrue("Remote line UI did not converge", condition())
        }
        try {
            val activity = controller.get(); val view = activity.editor
            await { view.windowEnd > 0 }
            view.layout(0, 0, 360, 240)
            activity.fastScroll.onDrag!!.invoke(1f, true)
            await { view.windowEnd == file.length() && view.scrollFraction == 1f }
            assertNull(view.firstLineNumber)
            fun descendants(group: android.view.ViewGroup): List<View> = (0 until group.childCount).flatMap {
                val child = group.getChildAt(it)
                listOf(child) + if (child is android.view.ViewGroup) descendants(child) else emptyList()
            }
            val toolbar = descendants(activity.window.decorView as android.view.ViewGroup)
                .filterIsInstance<androidx.appcompat.widget.Toolbar>().single()
            fun requestScan(): androidx.appcompat.app.AlertDialog {
                val item = (0 until toolbar.menu.size()).map { toolbar.menu.getItem(it) }
                    .single { it.title == activity.getString(com.twig.app.R.string.large_editor_index_lines) }
                (toolbar.menu as androidx.appcompat.view.menu.MenuBuilder).performItemAction(item, 0)
                return org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            }
            val before = downloaded.get()
            requestScan().getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(250, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertEquals(before, downloaded.get()); assertNull(view.firstLineNumber)
            requestScan().getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            await { view.firstLineNumber != null }
            assertEquals(view.windowStart / 4 + 1, view.firstLineNumber)
            assertEquals(file.length(), downloaded.get())
            assertEquals(1f, view.scrollFraction, 0f)
            assertEquals(0L, view.caretByte)
        } finally {
            controller.pause().stop().destroy()
            com.twig.core.FsRegistry.unregister(remote.scheme); file.delete()
        }
    }

    private fun withView(body: (LargeTextView) -> Unit) {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            val view = LargeTextView(controller.get()); controller.get().setContentView(view)
            view.editable = true; view.layout(0, 0, 240, 1500)
            body(view)
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            try { view.draw(Canvas(bitmap)) } finally { bitmap.recycle() }
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun `gutter follows actual digits and never shrinks after navigation or toggling`() = withView { view ->
        val oneDigit = view.lineNumberGutterWidth
        view.reserveLineNumberWidth(9)
        assertEquals(oneDigit, view.lineNumberGutterWidth)
        view.reserveLineNumberWidth(10)
        val twoDigits = view.lineNumberGutterWidth
        assertTrue(twoDigits > oneDigit)
        view.reserveLineNumberWidth(99999)
        val fiveDigits = view.lineNumberGutterWidth
        assertTrue(fiveDigits > twoDigits)
        view.show(TextWindow.fromText(0, "short\nfile", Charsets.UTF_8), Charsets.UTF_8)
        view.applyLineNumbers(view.generation, 1, true)
        view.reserveLineNumberWidth(2)
        assertEquals(fiveDigits, view.lineNumberGutterWidth)
        view.lineNumbers = false; assertEquals(0, view.lineNumberGutterWidth)
        view.lineNumbers = true; assertEquals(fiveDigits, view.lineNumberGutterWidth)
        view.changeTextSize(20f, persist = false)
        val resized = view.lineNumberGutterWidth
        view.reserveLineNumberWidth(1)
        assertEquals(resized, view.lineNumberGutterWidth)
    }

    @Test fun `wrapped continuation rows have no repeated numbers and gutter stays during horizontal scrolling`() = withView { view ->
        val text = "long 中文😀 ".repeat(12) + "\r\nnext\n"
        view.documentSize = 100000
        view.show(TextWindow.fromText(500, text, Charsets.UTF_8), Charsets.UTF_8)
        view.applyLineNumbers(view.generation, 123, true)
        val wrapped = view.visibleLineLabels()
        assertEquals(listOf("123", "124", "125"), wrapped.map { it.second })
        assertTrue(wrapped[1].first > 1)
        view.wrap = false
        val unwrapped = view.visibleLineLabels()
        assertEquals(listOf(0, 1, 2), unwrapped.map { it.first })
        assertEquals(listOf("123", "124", "125"), unwrapped.map { it.second })
        view.scrollViewport(1000f, 0f)
        assertEquals(unwrapped, view.visibleLineLabels())
    }
    @Test fun `partial first line unknown prefix stale results and added newlines render honestly`() = withView { view ->
        val window = TextWindow.fromText(500, "tail\nnext\n", Charsets.UTF_8)
        view.documentSize = 100000; view.show(window, Charsets.UTF_8)
        assertEquals(listOf("…", "…", "…"), view.visibleLineLabels().map { it.second })
        view.applyLineNumbers(view.generation, 42, false)
        assertEquals(listOf("43", "44"), view.visibleLineLabels().map { it.second })
        val old = view.generation
        view.show(TextWindow.fromText(0, "head\nnext", Charsets.UTF_8), Charsets.UTF_8)
        view.applyLineNumbers(old, 999, true)
        assertEquals(listOf("1", "2"), view.visibleLineLabels().map { it.second })
        view.onCreateInputConnection(EditorInfo())!!.commitText("中\n", 1)
        assertTrue(view.finishComposition())
        assertEquals(listOf("1", "2", "3"), view.visibleLineLabels().map { it.second })
    }

    @Test fun `late index completion widens gutter without moving away from EOF`() = withView { view ->
        view.layout(0, 0, 240, 240)
        val window = TextWindow.fromText(99000, "long wrapped line 中文😀 ".repeat(32), Charsets.UTF_8)
        view.documentSize = window.end
        view.navigate(window, Charsets.UTF_8, window.end, 0)
        assertEquals(1f, view.scrollFraction, 0f)
        view.applyLineNumbers(view.generation, 123456789, false)
        assertEquals(1f, view.scrollFraction, 0f)
        assertEquals(0L, view.caretByte)
    }
}
