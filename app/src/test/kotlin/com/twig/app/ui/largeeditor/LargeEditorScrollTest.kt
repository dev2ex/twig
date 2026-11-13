package com.twig.app.ui.largeeditor

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LargeEditorScrollTest {
    private fun draw(view: View) {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        try { view.draw(Canvas(bitmap)) } finally { bitmap.recycle() }
    }

    @Test fun `IME completion and selection echoes do not undo scrollbar navigation after editing`() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup().visible()
        try {
            val view = LargeTextView(controller.get()); controller.get().setContentView(view)
            view.editable = true
            view.layout(0, 0, 360, 240)
            val original = "line\n".repeat(200)
            view.documentSize = original.length.toLong()
            view.show(com.twig.core.edit.TextWindow.fromText(0, original, Charsets.UTF_8), Charsets.UTF_8)
            val connection = view.onCreateInputConnection(EditorInfo())!!
            connection.commitText("!", 1); view.finishComposition()
            view.documentSize++
            draw(view)
            for (wrap in listOf(true, false)) {
                view.wrap = wrap
                assertTrue(view.scrollWithinDocument(1f))
                connection.finishComposingText()
                connection.setSelection(1, 1) // IME echoes the unchanged editing caret.
                draw(view)
                assertEquals("Passive IME callbacks must retain the scrolled viewport", 1f, view.scrollFraction, 0f)
            }
            var reveals = 0
            view.onRevealCaret = { reveals++ }
            view.documentSize = 100000
            val tail = com.twig.core.edit.TextWindow.fromText(99000, original, Charsets.UTF_8)
            view.navigate(tail, Charsets.UTF_8, 100000, 1)
            // restartInput closes the previous connection after installing the new window.
            connection.finishComposingText(); connection.setSelection(1, 1)
            val current = view.onCreateInputConnection(EditorInfo())!!
            current.finishComposingText(); current.setSelection(0, 0)
            draw(view)
            assertEquals("Ending input must not reload the offscreen caret", 0, reveals)
            assertEquals(1L, view.caretByte)
            assertEquals(1f, view.scrollFraction, 0f)
            // A real new edit still returns to the retained global caret.
            current.commitText("中", 1)
            assertEquals(1, reveals)
        } finally { controller.pause().stop().destroy() }
    }

    private fun await(condition: () -> Boolean) {
        repeat(1000) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(3)
        }
        assertTrue("Scroll operation did not complete", condition())
    }
    @Test fun `right scrollbar yields to selection handles and returns when the range collapses`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = File(context.cacheDir, "selection-scroll-${UUID.randomUUID()}.txt")
        val original = "line text 中文\n".repeat(5000)
        file.writeText(original)
        val intent = Intent(context, LargeEditorActivity::class.java).putExtra("scheme", "file")
            .putExtra("path", file.path).putExtra("name", file.name)
        val controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        try {
            val activity = controller.get(); val view = activity.editor; val bar = activity.fastScroll
            await { view.windowEnd > 0 }
            view.layout(0, 0, 360, 240)
            view.onViewportChanged!!.invoke()
            assertTrue(bar.isEnabled)
            view.showMatch(0, 4)
            assertFalse(bar.isEnabled)
            assertEquals(View.INVISIBLE, bar.visibility)
            val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 5f, 5f, 0)
            try { assertFalse(bar.onTouchEvent(down)) } finally { down.recycle() }
            assertEquals(0L to 4L, view.selectedBytes)
            view.showMatch(4, 4)
            assertTrue(bar.isEnabled)
            assertEquals(View.VISIBLE, bar.visibility)
            assertEquals(original, file.readText())
        } finally { controller.pause().stop().destroy(); file.delete() }
    }

    @Test fun `right scrollbar conflates drag requests reaches EOF and preserves editing caret`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = File(context.cacheDir, "scroll-${UUID.randomUUID()}.txt")
        file.writeText("row 中文😀 0123456789\n".repeat(60000))
        val intent = Intent(context, LargeEditorActivity::class.java).putExtra("scheme", "file").putExtra("path", file.path).putExtra("name", "sample-log.txt").putExtra("edit", true)
        val controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        try {
            val activity = controller.get(); val view = activity.editor; val bar = activity.fastScroll
            await { view.windowEnd > 0 }
            System.getenv("TWIG_EDITOR_SCREENSHOT_DIR")?.let { path ->
                val decor = activity.window.decorView
                decor.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
                decor.layout(0, 0, 360, 800)
                val output = File(path).apply { mkdirs() }
                val image = Bitmap.createBitmap(360, 800, Bitmap.Config.ARGB_8888)
                decor.draw(Canvas(image))
                File(output, "editor-api${android.os.Build.VERSION.SDK_INT}.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
            }
            view.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 360, 640)
            val bitmap = Bitmap.createBitmap(360, 640, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap)); bitmap.recycle()
            val frame = bar.parent as android.widget.FrameLayout
            frame.layoutDirection = View.LAYOUT_DIRECTION_RTL
            frame.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
            frame.layout(0, 0, 360, 640)
            assertEquals(360, bar.right)
            assertTrue(bar.isEnabled); assertEquals(view.parent, bar.parent)
            assertEquals(0L, view.caretByte)
            val input = view.onCreateInputConnection(EditorInfo())!!
            input.setSelection(0, 1); input.commitText("R", 1)
            assertTrue(view.finishComposition())
            draw(view)
            var windows = 0
            val previous = view.onTextReady
            view.onTextReady = { windows++; previous?.invoke() }
            bar.onDrag!!.invoke(0.2f, false); bar.onDrag!!.invoke(0.8f, false)
            bar.onDrag!!.invoke(0.35f, false); bar.onDrag!!.invoke(1f, true)
            await { view.windowEnd == file.length() && view.scrollFraction == 1f }
            assertTrue("Superseded drag positions must not all read windows", windows <= 2)
            input.finishComposingText(); input.setSelection(1, 1)
            view.onCreateInputConnection(EditorInfo())!!.finishComposingText()
            draw(view)
            assertEquals(1f, view.scrollFraction, 0f)
            assertEquals(1L, view.caretByte)
            bar.onDrag!!.invoke(0f, true)
            await { view.windowStart == 0L && view.scrollFraction == 0f }
            fun descendants(group: android.view.ViewGroup): List<View> = (0 until group.childCount).flatMap {
                val child = group.getChildAt(it)
                listOf(child) + if (child is android.view.ViewGroup) descendants(child) else emptyList()
            }
            val toolbar = descendants(activity.window.decorView as android.view.ViewGroup)
                .filterIsInstance<androidx.appcompat.widget.Toolbar>().single()
            val save = (0 until toolbar.menu.size()).map { toolbar.menu.getItem(it) }
                .single { it.title == activity.getString(com.twig.app.R.string.viewer_save) }
            (toolbar.menu as androidx.appcompat.view.menu.MenuBuilder).performItemAction(save, 0)
            await { file.readText().first() == 'R' && view.isEnabled }
            // Exercise real thumb hit testing and drag release as well as the conflated host callback.
            bar.poke()
            fun touch(action: Int, y: Float) {
                val event = MotionEvent.obtain(0, 0, action, 12f, y, 0)
                try { assertTrue(bar.onTouchEvent(event)) } finally { event.recycle() }
            }
            touch(MotionEvent.ACTION_DOWN, 22f)
            touch(MotionEvent.ACTION_MOVE, 639f)
            touch(MotionEvent.ACTION_UP, 639f)
            await { view.windowEnd == file.length() && view.scrollFraction == 1f }
            view.onCreateInputConnection(EditorInfo())!!.let {
                it.finishComposingText(); it.setSelection(0, 0)
            }
            draw(view)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1f, view.scrollFraction, 0f)
            assertEquals(1L, view.caretByte)
            view.onCreateInputConnection(EditorInfo())!!.commitText("!", 1)
            await { view.windowStart == 0L && view.windowText.startsWith("R!") }
            assertEquals('R', file.readText().first())
            // Flush and seek before the UI has received the queued document-size update.
            view.onCreateInputConnection(EditorInfo())!!.commitText("x".repeat(20000), 1)
            bar.onDrag!!.invoke(1f, true)
            await { view.windowEnd == file.length() + 20001 && view.scrollFraction == 1f }
            assertEquals('R', file.readText().first())
        } finally { controller.pause().stop().destroy(); file.delete() }
    }
    @Test fun `bottom scrollbar drags long lines without moving caret and hides for wrapping or selection`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = File(context.cacheDir, "horizontal-${UUID.randomUUID()}.txt")
        val original = "long_line_".repeat(300)
        file.writeText(original)
        val intent = Intent(context, LargeEditorActivity::class.java).putExtra("scheme", "file")
            .putExtra("path", file.path).putExtra("name", file.name).putExtra("edit", true)
        val controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        try {
            val activity = controller.get(); val view = activity.editor; val bar = activity.horizontalScroll
            await { view.windowEnd > 0 }
            view.wrap = false
            val frame = bar.parent as android.widget.FrameLayout
            frame.layoutDirection = View.LAYOUT_DIRECTION_RTL
            frame.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY))
            frame.layout(0, 0, 360, 240)
            draw(view)
            assertTrue(bar.isEnabled)
            // Syncing the gutter margin requests another layout.
            frame.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY))
            frame.layout(0, 0, 360, 240)
            val caret = view.caretByte
            val density = context.resources.displayMetrics.density
            fun touch(action: Int, x: Float) {
                val event = MotionEvent.obtain(0, 0, action, x, bar.height / 2f, 0)
                try { assertTrue(bar.onTouchEvent(event)) } finally { event.recycle() }
            }
            bar.poke()
            touch(MotionEvent.ACTION_DOWN, 22f * density)
            touch(MotionEvent.ACTION_MOVE, bar.width.toFloat())
            touch(MotionEvent.ACTION_UP, bar.width.toFloat())
            draw(view)
            assertEquals(1f, view.horizontalScrollFraction, 0f)
            assertEquals(caret, view.caretByte)
            view.onCreateInputConnection(EditorInfo())!!.finishComposingText()
            draw(view)
            assertEquals(1f, view.horizontalScrollFraction, 0f)
            bar.onDrag!!.invoke(0f, true)
            assertEquals(0f, view.horizontalScrollFraction, 0f)
            view.showMatch(0, 4)
            assertFalse(bar.isEnabled)
            assertEquals(View.INVISIBLE, bar.visibility)
            view.showMatch(0, 0); draw(view)
            assertTrue(bar.isEnabled)
            view.wrap = true; draw(view)
            assertFalse(bar.isEnabled)
            view.wrap = false; draw(view)
            assertTrue(bar.isEnabled)
            view.documentSize = 3
            view.show(com.twig.core.edit.TextWindow.fromText(0, "abc", Charsets.UTF_8), Charsets.UTF_8)
            draw(view)
            assertFalse(bar.isEnabled)
            assertEquals(original, file.readText())
        } finally { controller.pause().stop().destroy(); file.delete() }
    }

    @Test fun `partial single line has no vertical scrollbar across horizontal window rolls`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = File(context.cacheDir, "single-line-${UUID.randomUUID()}.txt")
        file.writeText("abcdefghij".repeat(20000))
        val intent = Intent(context, LargeEditorActivity::class.java).putExtra("scheme", "file")
            .putExtra("path", file.path).putExtra("name", file.name)
        val controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        try {
            val activity = controller.get(); val view = activity.editor
            await { view.windowEnd > 0 }
            view.wrap = false
            view.layout(0, 0, 360, 240); draw(view)
            assertTrue("The single line must span multiple byte windows", view.windowEnd < view.documentSize)
            assertFalse(view.canScrollDocument)
            assertFalse(activity.fastScroll.isEnabled)
            assertEquals(View.INVISIBLE, activity.fastScroll.visibility)
            assertTrue(activity.horizontalScroll.isEnabled)
            val start = view.windowStart
            activity.horizontalScroll.onDrag!!.invoke(1f, true)
            await { view.windowStart > start }
            draw(view)
            assertFalse(view.canScrollDocument)
            assertFalse(activity.fastScroll.isEnabled)
            assertEquals(0f, activity.fastScroll.fraction, 0f)
            assertEquals(0L, view.caretByte)
            view.wrap = true; draw(view)
            assertTrue(activity.fastScroll.isEnabled)
            assertFalse(activity.horizontalScroll.isEnabled)
        } finally { controller.pause().stop().destroy(); file.delete() }
    }

    @Test fun `horizontal movement does not change partial multiline vertical progress`() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup().visible()
        try {
            val view = LargeTextView(controller.get()); controller.get().setContentView(view)
            view.wrap = false; view.layout(0, 0, 360, 240)
            val text = ("abcdefghij".repeat(200) + "\n").repeat(30)
            view.documentSize = 200000
            view.show(com.twig.core.edit.TextWindow.fromText(10000, text, Charsets.UTF_8), Charsets.UTF_8)
            draw(view)
            assertTrue(view.canScrollDocument)
            val vertical = view.scrollFraction
            view.scrollHorizontally(0.5f); draw(view)
            assertTrue(view.horizontalScrollFraction > 0f)
            assertEquals(vertical, view.scrollFraction, 0f)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `vertical thumb grows for short content and retains the fast-scroll minimum for large content`() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup().visible()
        try {
            val view = LargeTextView(controller.get()); controller.get().setContentView(view)
            view.layout(0, 0, 360, 240)
            fun show(lines: Int) {
                val text = "line\n".repeat(lines)
                view.documentSize = text.length.toLong()
                view.show(com.twig.core.edit.TextWindow.fromText(0, text, Charsets.UTF_8), Charsets.UTF_8)
                draw(view)
            }
            val bar = com.twig.app.ui.FastScrollBar(controller.get())
            bar.layout(0, 0, 24, 240)
            val minimum = 44f * view.resources.displayMetrics.density
            show(20)
            bar.viewportFraction = view.verticalViewportFraction
            val shortLength = bar.thumbLength
            assertTrue(shortLength > minimum)
            show(40)
            bar.viewportFraction = view.verticalViewportFraction
            assertTrue(bar.thumbLength < shortLength)
            show(2000)
            bar.viewportFraction = view.verticalViewportFraction
            assertEquals(minimum, bar.thumbLength, 0.01f)
            // Partial windows use known total logical lines; unknown totals retain the minimum.
            view.documentSize = 100000
            view.applyLineNumbers(view.generation, 1, true, 4000)
            assertTrue(view.verticalViewportFraction > 0f)
            view.applyLineNumbers(view.generation, 1, true)
            assertEquals(0f, view.verticalViewportFraction, 0f)
            // Index completion can arrive mid-drag. Keep hit testing and mapping stable.
            bar.viewportFraction = 0.6f; bar.poke()
            val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 12f, 30f, 0)
            try { assertTrue(bar.onTouchEvent(down)) } finally { down.recycle() }
            val held = bar.thumbLength
            bar.viewportFraction = 0.1f
            assertEquals(held, bar.thumbLength, 0f)
            var result = -1f
            bar.onDrag = { fraction, _ -> result = fraction }
            val up = MotionEvent.obtain(0, 0, MotionEvent.ACTION_UP, 12f, 240f, 0)
            try { assertTrue(bar.onTouchEvent(up)) } finally { up.recycle() }
            assertEquals(1f, result, 0f)
            assertEquals(minimum, bar.thumbLength, 0.01f)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `single loaded document scrolls by pixels and tiny document disables scrollbar`() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup().visible()
        try {
            val view = LargeTextView(controller.get()); controller.get().setContentView(view)
            view.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 360, 240)
            val text = "line\n".repeat(200)
            view.documentSize = text.length.toLong()
            view.show(com.twig.core.edit.TextWindow.fromText(0, text, Charsets.UTF_8), Charsets.UTF_8)
            assertTrue(view.canScrollDocument)
            assertTrue(view.scrollWithinDocument(0.5f)); assertEquals(0.5f, view.scrollFraction, 0.0001f)
            assertTrue(view.scrollWithinDocument(1f)); assertEquals(1f, view.scrollFraction, 0f)
            view.documentSize = 3
            view.show(com.twig.core.edit.TextWindow.fromText(0, "abc", Charsets.UTF_8), Charsets.UTF_8)
            assertFalse(view.canScrollDocument); assertEquals(0f, view.scrollFraction, 0f)
        } finally { controller.pause().stop().destroy() }
    }
}
