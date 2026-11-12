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
    private fun await(condition: () -> Boolean) {
        repeat(1000) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(3)
        }
        assertTrue("Scroll operation did not complete", condition())
    }
    @Test fun `right scrollbar conflates drag requests reaches EOF and preserves editing caret`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = File(context.cacheDir, "scroll-${UUID.randomUUID()}.txt")
        file.writeText("row 中文😀 0123456789\n".repeat(20000))
        val intent = Intent(context, LargeEditorActivity::class.java).putExtra("scheme", "file").putExtra("path", file.path).putExtra("name", "sample-log.txt")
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
            var windows = 0
            val previous = view.onTextReady
            view.onTextReady = { windows++; previous?.invoke() }
            bar.onDrag!!.invoke(0.2f, false); bar.onDrag!!.invoke(0.8f, false)
            bar.onDrag!!.invoke(0.35f, false); bar.onDrag!!.invoke(1f, true)
            await { view.windowEnd == file.length() && view.scrollFraction == 1f }
            assertTrue("Superseded drag positions must not all read windows", windows <= 2)
            assertEquals(0L, view.caretByte)
            bar.onDrag!!.invoke(0f, true)
            await { view.windowStart == 0L && view.scrollFraction == 0f }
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
            view.onCreateInputConnection(EditorInfo())!!.commitText("!", 1)
            await { view.windowStart == 0L && view.windowText.startsWith("!") }
            assertEquals('r', file.readText().first())
            // Flush and seek before the UI has received the queued document-size update.
            view.onCreateInputConnection(EditorInfo())!!.commitText("x".repeat(20000), 1)
            bar.onDrag!!.invoke(1f, true)
            await { view.windowEnd == file.length() + 20001 && view.scrollFraction == 1f }
            assertEquals('r', file.readText().first())
        } finally { controller.pause().stop().destroy(); file.delete() }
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
