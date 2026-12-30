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
import com.twig.app.ui.CodeHighlighter
import com.twig.app.ui.FastScrollBar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LargeEditorScrollTest {
    @Test fun `shift taps extend from a fixed byte anchor across windows`() {
        val view = LargeTextView(ApplicationProvider.getApplicationContext<android.content.Context>())
        view.editable = true
        view.layout(0, 0, 360, 240)
        val window = com.twig.core.edit.TextWindow.fromText(100, "中文abcdef", Charsets.UTF_8)
        view.documentSize = 200
        view.show(window, Charsets.UTF_8, 106)
        draw(view)

        fun tap(x: Float, metaState: Int = 0) {
            val now = android.os.SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(now, now, action, x, 5f, metaState)
                try { view.onTouchEvent(event) } finally { event.recycle() }
            }
        }

        view.quickModifiers = android.view.KeyEvent.META_SHIFT_ON
        tap(320f)
        assertEquals(106L to window.end, view.selectedBytes)
        view.quickModifiers = 0
        tap(0f, android.view.KeyEvent.META_SHIFT_LEFT_ON)
        assertEquals(100L to 106L, view.selectedBytes)
        view.selectRange(50, 106)
        tap(320f, android.view.KeyEvent.META_SHIFT_ON)
        assertEquals(50L to window.end, view.selectedBytes)
        tap(0f)
        assertNull(view.selectedBytes)
        assertEquals(100L, view.caretByte)
    }

    @Test fun `diagonal drags and flings keep the initial axis until the next gesture`() {
        val view = LargeTextView(ApplicationProvider.getApplicationContext<android.content.Context>())
        view.wrap = false
        view.layout(0, 0, 360, 240)
        val content = ("abcdefghij".repeat(40) + "\n").repeat(100)
        view.documentSize = content.length.toLong()
        view.show(com.twig.core.edit.TextWindow.fromText(0, content, Charsets.UTF_8), Charsets.UTF_8)
        draw(view)

        fun drag(horizontal: Boolean, afterMove: () -> Unit) {
            val down = android.os.SystemClock.uptimeMillis()
            fun touch(action: Int, x: Float, y: Float) {
                val event = MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action, x, y, 0)
                try { view.onTouchEvent(event) } finally { event.recycle() }
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
            }
            touch(MotionEvent.ACTION_DOWN, 260f, 220f)
            touch(MotionEvent.ACTION_MOVE, if (horizontal) 200f else 240f, if (horizontal) 200f else 160f)
            // The second move favors the other axis.
            touch(MotionEvent.ACTION_MOVE, if (horizontal) 180f else 140f, if (horizontal) 100f else 140f)
            afterMove()
            touch(MotionEvent.ACTION_UP, if (horizontal) 180f else 140f, if (horizontal) 100f else 140f)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(64))
            view.computeScroll()
        }
        drag(horizontal = false) {
            assertTrue(view.scrollFraction > 0f)
            assertEquals(0f, view.horizontalScrollFraction, 0f)
        }
        assertEquals(0f, view.horizontalScrollFraction, 0f)
        val vertical = view.scrollFraction
        drag(horizontal = true) {
            assertTrue(view.horizontalScrollFraction > 0f)
            assertEquals(vertical, view.scrollFraction, 0f)
        }
        assertEquals(vertical, view.scrollFraction, 0f)
    }

    @Test fun `keyboard height changes keep the EOF caret visible and preserve scrolled away views`() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup().visible()
        try {
            val view = LargeTextView(controller.get()); controller.get().setContentView(view)
            view.editable = true; view.requestFocus()
            val original = "line of text\n".repeat(100)
            val window = com.twig.core.edit.TextWindow.fromText(0, original, Charsets.UTF_8)
            val offset = LargeTextView::class.java.getDeclaredField("offsetY").apply { isAccessible = true }
            val layout = LargeTextView::class.java.getDeclaredField("layout").apply { isAccessible = true }
            for (wrap in listOf(true, false)) {
                view.wrap = wrap
                view.layout(0, 0, 360, 600)
                view.documentSize = window.end
                view.show(window, Charsets.UTF_8, window.end); draw(view)
                for (height in listOf(400, 240, 600, 240)) {
                    view.layout(0, 0, 360, height); draw(view)
                    val textLayout = layout.get(view) as android.text.Layout
                    val bottom = view.paddingTop + textLayout.height - offset.getFloat(view)
                    assertTrue("EOF caret must fit above keyboard at height $height", bottom <= height - view.paddingBottom + 1)
                    assertEquals(window.end, view.caretByte)
                }
                val connection = view.onCreateInputConnection(EditorInfo())!!
                connection.commitText("tail", 1); draw(view)
                assertTrue(view.windowText.endsWith("tail"))
                assertEquals(1f, view.scrollFraction, 0.001f)

                view.layout(0, 0, 360, 600)
                view.show(window, Charsets.UTF_8, 0); draw(view)
                assertTrue(view.scrollWithinDocument(1f)); draw(view)
                val previousOffset = offset.getFloat(view)
                view.layout(0, 0, 360, 240); draw(view)
                assertEquals("Resize must preserve a manually scrolled viewport", previousOffset, offset.getFloat(view), 0f)
                assertEquals(0L, view.caretByte)
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `vertical scrollbar seeks retain the horizontal position and editing caret`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = File(context.cacheDir, "vertical-columns-${UUID.randomUUID()}.txt")
        file.writeText(("LINE_HEAD " + "abcdefghij".repeat(20) + " LINE_TAIL\n").repeat(7000))
        val intent = Intent(context, LargeEditorActivity::class.java).putExtra("scheme", "file")
            .putExtra("path", file.path).putExtra("name", file.name)
        val controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        try {
            val activity = controller.get(); val view = activity.editor
            await { view.windowEnd > 0 }
            view.wrap = false; view.layout(0, 0, 360, 240); draw(view)
            assertTrue(view.windowEnd < view.documentSize)
            val caret = view.caretByte
            for (fraction in listOf(0.437f, 0.713f, 1f, 0.213f)) {
                val generation = view.generation
                activity.fastScroll.onDrag!!.invoke(fraction, true)
                await { view.generation > generation }
                draw(view)
                assertEquals("Vertical seek at $fraction must keep line heads visible", 0f, view.horizontalScrollFraction, 0f)
                assertEquals(caret, view.caretByte)
            }
            view.scrollHorizontally(0.2f); draw(view)
            val horizontal = view.horizontalScrollFraction
            assertTrue(horizontal > 0f)
            val generation = view.generation
            activity.fastScroll.onDrag!!.invoke(0.613f, true)
            await { view.generation > generation }
            draw(view)
            assertEquals(horizontal, view.horizontalScrollFraction, 0.001f)
            assertEquals(caret, view.caretByte)
        } finally { controller.pause().stop().destroy(); file.delete() }
    }

    @Test fun `long code row retains prefix colors and its independently displayed short neighbor is highlighted`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = File(context.cacheDir, "highlight-rows-${UUID.randomUUID()}.kt")
        file.writeText("val first = true; " + "x".repeat(200000) + "\nval tail = true")
        val intent = Intent(context, LargeEditorActivity::class.java).putExtra("scheme", "file")
            .putExtra("path", file.path).putExtra("name", file.name)
        val controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        try {
            val activity = controller.get(); val view = activity.editor
            await { view.windowEnd > 0 }
            view.wrap = false; view.lineNumbers = true; view.layout(0, 0, 360, 240); draw(view)
            await { view.visibleLineLabels().map { it.second } == listOf("1", "2") }
            fun hasColors(text: CharSequence): Boolean = text is android.text.Spanned &&
                text.getSpans(0, text.length, android.text.style.ForegroundColorSpan::class.java).isNotEmpty()
            val primary = LargeTextView::class.java.getDeclaredField("text").apply { isAccessible = true }
            val following = LargeTextView::class.java.getDeclaredField("followingLayouts").apply { isAccessible = true }
            val reference = LargeTextView(activity).apply {
                wrap = false; lineNumbers = true; documentSize = 17
                show(com.twig.core.edit.TextWindow.fromText(0, "x\nval tail = true", Charsets.UTF_8), Charsets.UTF_8)
                applyHighlight(generation, listOf(com.twig.app.ui.CodeHighlighter.Token(2, 5, 0),
                    com.twig.app.ui.CodeHighlighter.Token(13, 17, 0)))
                layout(0, 0, 360, 240)
            }
            fun snapshot(target: View): Bitmap = Bitmap.createBitmap(360, 240, Bitmap.Config.ARGB_8888)
                .also { target.draw(Canvas(it)) }
            val expected = snapshot(reference)
            val layoutField = LargeTextView::class.java.getDeclaredField("layout").apply { isAccessible = true }
            val rowHeight = (layoutField.get(reference) as android.text.Layout).getLineBottom(0)
            for (editing in listOf(false, true, false)) {
                view.editable = editing
                await {
                    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10))
                    hasColors(primary.get(view) as CharSequence) &&
                        (following.get(view) as List<*>).any { hasColors((it as android.text.Layout).text) }
                }
                val spans = primary.get(view) as android.text.Spanned
                assertTrue(spans.getSpans(0, spans.length, android.text.style.ForegroundColorSpan::class.java)
                    .all { spans.getSpanEnd(it) <= WindowHighlightPolicy.MAX_LINE_UNITS })
                assertEquals("val tail = true", ((following.get(view) as List<*>).last() as android.text.Layout).text.toString())
                val actual = snapshot(view)
                try {
                    for (y in reference.paddingTop + rowHeight until reference.paddingTop + 2 * rowHeight)
                        for (x in reference.paddingLeft + reference.lineNumberGutterWidth + 1 until 360 - reference.paddingRight)
                            assertEquals("Highlighted short row pixel at $x,$y", expected.getPixel(x, y), actual.getPixel(x, y))
                } finally { actual.recycle() }
            }
            expected.recycle()
        } finally { controller.pause().stop().destroy(); file.delete() }
    }

    @Test fun `enter at the right end of a long line reveals the new line start`() = assertEnterLineStart(false)

    @Test fun `hardware enter on a large CRLF document reveals the line head`() = assertEnterLineStart(true)

    @Test fun `enter after a partial first row reveals its head with many subsequent rows`() = assertEnterLineStart(false, true)

    private fun assertEnterLineStart(hardware: Boolean, followingLines: Boolean = false) {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = File(context.cacheDir, "enter-long-row-${UUID.randomUUID()}.txt")
        file.writeText("HEAD " + "x".repeat(if (hardware) 2 * 1024 * 1024 else 200000) + "TAIL" +
            if (followingLines) "\n" + (0 until 30).joinToString("\n") { "row_$it" } else "")
        val intent = Intent(context, LargeEditorActivity::class.java).putExtra("scheme", "file")
            .putExtra("path", file.path).putExtra("name", file.name).putExtra("edit", true)
        val controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        try {
            val activity = controller.get(); val view = activity.editor
            await { view.windowEnd > 0 }
            view.wrap = false; view.layout(0, 0, 360, 240); draw(view)
            activity.horizontalScroll.onDrag!!.invoke(1f, true)
            await { view.windowText.contains("TAIL") }
            val at = view.currentWindow!!.byteAt(view.windowText.indexOf("TAIL") + 4)
            view.selectRange(at, at)
            val reference = LargeTextView(activity).apply {
                wrap = false; documentSize = 200008
                reserveLineNumberWidth(if (followingLines) 33 else 2)
                show(com.twig.core.edit.TextWindow.fromText(0, "HEAD " + "x".repeat(100) + "\nNEW", Charsets.UTF_8), Charsets.UTF_8)
                layout(0, 0, 360, 240)
            }
            val expected = Bitmap.createBitmap(360, 240, Bitmap.Config.ARGB_8888).also { reference.draw(Canvas(it)) }
            val layoutField = LargeTextView::class.java.getDeclaredField("layout").apply { isAccessible = true }
            val rowHeight = (layoutField.get(reference) as android.text.Layout).getLineBottom(0)
            fun assertLineHead() {
                await { view.highlightWindows.any { it.start == 0L && it.text.startsWith("HEAD") } }
                val actual = Bitmap.createBitmap(360, 240, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
                try {
                    for (y in view.paddingTop until view.paddingTop + rowHeight)
                        for (x in view.horizontalScrollLeft + 1 until 360 - view.paddingRight)
                            assertEquals("Original line head pixel at $x,$y", expected.getPixel(x, y), actual.getPixel(x, y))
                } finally { actual.recycle() }
            }
            val input = view.onCreateInputConnection(EditorInfo())!!
            val newline = if (hardware) "\r\n" else "\n"
            view.lineEnding = newline
            if (hardware) assertTrue(view.onKeyDown(android.view.KeyEvent.KEYCODE_ENTER,
                android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER)))
            else input.commitText("\n", 1)
            assertTrue(view.finishComposition())
            draw(view); shadowOf(Looper.getMainLooper()).idle(); draw(view)
            assertTrue(view.windowText.contains("TAIL$newline"))
            assertEquals(0f, view.horizontalScrollFraction, 0f)
            assertLineHead()
            input.commitText("NEW", 1)
            assertTrue(view.finishComposition())
            draw(view)
            assertTrue(view.windowText.contains("TAIL${newline}NEW"))
            assertEquals(0f, view.horizontalScrollFraction, 0f)
            assertLineHead()
            expected.recycle()
            assertEquals(view.currentWindow!!.byteAt(view.windowText.indexOf("NEW") + 3), view.caretByte)
            assertEquals(listOf("1", "2"), view.visibleLineLabels().take(2).map { it.second })
            // The displayed prefix has its own original byte map, not the editable tail's.
            val down = android.os.SystemClock.uptimeMillis()
            val x = view.horizontalScrollLeft + 5f
            val y = view.paddingTop + rowHeight / 2f
            fun touch(action: Int) {
                val event = MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action, x, y, 0)
                try { assertTrue(view.onTouchEvent(event)) } finally { event.recycle() }
            }
            touch(MotionEvent.ACTION_DOWN)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(android.view.ViewConfiguration.getLongPressTimeout() + 50L))
            touch(MotionEvent.ACTION_MOVE); touch(MotionEvent.ACTION_UP)
            assertEquals(0L to if (hardware) 4L else 8L, view.selectedBytes)
            assertEquals(2, view.selectionHandles().size)
            assertTrue(view.action(android.R.id.copy))
            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            await { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "HEAD" && view.isEnabled }
            if (followingLines) {
                view.scrollViewport(0f, rowHeight * 3f)
                assertTrue(view.horizontalAnchorByte >= view.currentWindow!!.byteAt(view.windowText.indexOf("row_0")))
                view.scrollViewport(0f, -rowHeight * 3f)
            }
            activity.horizontalScroll.onDrag!!.invoke(1f, true)
            await { view.windowText.contains("TAIL") && view.horizontalScrollFraction == 1f }
            activity.horizontalScroll.onDrag!!.invoke(0f, true)
            await { view.windowStart == 0L && view.horizontalScrollFraction == 0f }
        } finally { controller.pause().stop().destroy(); file.delete() }
    }

    private fun draw(view: View) {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        try { view.draw(Canvas(bitmap)) } finally { bitmap.recycle() }
    }

    @Test fun `two logical rows retain short text and both numbers across horizontal seeks without vertical overflow`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = File(context.cacheDir, "two-rows-${UUID.randomUUID()}.txt")
        file.outputStream().use { output ->
            val block = ByteArray(64 * 1024) { 120 }
            repeat(256) { output.write(block) }
            output.write("\nSHORT_ROW".toByteArray())
        }
        val intent = Intent(context, LargeEditorActivity::class.java).putExtra("scheme", "file")
            .putExtra("path", file.path).putExtra("name", file.name)
        val controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        try {
            val activity = controller.get(); val view = activity.editor; val bar = activity.horizontalScroll
            await { view.windowEnd > 0 }
            view.wrap = false; view.lineNumbers = true; view.layout(0, 0, 360, 240)
            draw(view)
            await { view.visibleLineLabels().map { it.second } == listOf("1", "2") }
            val reference = LargeTextView(activity).apply {
                wrap = false; lineNumbers = true; documentSize = 11
                show(com.twig.core.edit.TextWindow.fromText(0, "x\nSHORT_ROW", Charsets.UTF_8), Charsets.UTF_8)
                layout(0, 0, 360, 240)
            }
            val layoutField = LargeTextView::class.java.getDeclaredField("layout").apply { isAccessible = true }
            fun snapshot(view: View): Bitmap = Bitmap.createBitmap(360, 240, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
            val expected = snapshot(reference)
            val rowHeight = (layoutField.get(reference) as android.text.Layout).getLineBottom(0)
            val left = reference.paddingLeft + reference.lineNumberGutterWidth + 1
            fun assertShortText() {
                val actual = snapshot(view)
                try {
                    for (y in reference.paddingTop + rowHeight until reference.paddingTop + 2 * rowHeight)
                        for (x in left until 360 - reference.paddingRight)
                            assertEquals("Short row pixel at $x,$y", expected.getPixel(x, y), actual.getPixel(x, y))
                    assertEquals(listOf("1", "2"), view.visibleLineLabels().map { it.second })
                    assertFalse(view.canScrollDocument)
                    assertFalse(activity.fastScroll.isEnabled)
                } finally { actual.recycle() }
            }
            assertShortText()
            for (fraction in listOf(1f, 0.5f, 0f, 1f, 0f)) {
                bar.onDrag!!.invoke(fraction, true)
                await { kotlin.math.abs(view.horizontalScrollFraction - fraction) < 0.001f }
                draw(view)
                await { view.visibleLineLabels().map { it.second } == listOf("1", "2") }
                assertFalse("Two rows fit vertically at horizontal fraction $fraction", view.canScrollDocument)
                assertFalse(activity.fastScroll.isEnabled)
                if (fraction == 0f) assertShortText()
            }
            expected.recycle()
        } finally { controller.pause().stop().destroy(); file.delete() }
    }

    @Test fun `retained short Unicode-mode row supports word selection copying and queued editing`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = File(context.cacheDir, "two-unicode-rows-${UUID.randomUUID()}.txt")
        val original = "x".repeat(200000) + "\nSHORT_ROW"
        file.writeText(original)
        val intent = Intent(context, LargeEditorActivity::class.java).putExtra("scheme", "file")
            .putExtra("path", file.path).putExtra("name", file.name).putExtra("edit", true)
        val controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        try {
            val activity = controller.get(); val view = activity.editor
            await { view.windowEnd > 0 }
            view.wrap = false; view.lineNumbers = true; view.layout(0, 0, 360, 240); draw(view)
            await { view.visibleLineLabels().map { it.second } == listOf("1", "2") }
            val layoutField = LargeTextView::class.java.getDeclaredField("layout").apply { isAccessible = true }
            val rowHeight = (layoutField.get(view) as android.text.Layout).getLineBottom(0)
            val paintField = LargeTextView::class.java.getDeclaredField("paint").apply { isAccessible = true }
            val paint = paintField.get(view) as android.text.TextPaint
            val x = view.paddingLeft + view.lineNumberGutterWidth + paint.measureText("SH")
            val y = view.paddingTop + rowHeight * 1.5f
            val downTime = android.os.SystemClock.uptimeMillis()
            fun touch(action: Int) {
                val event = MotionEvent.obtain(downTime, android.os.SystemClock.uptimeMillis(), action, x, y, 0)
                try { assertTrue(view.onTouchEvent(event)) } finally { event.recycle() }
            }
            touch(MotionEvent.ACTION_DOWN)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(android.view.ViewConfiguration.getLongPressTimeout() + 50L))
            touch(MotionEvent.ACTION_MOVE); touch(MotionEvent.ACTION_UP)
            val start = 200001L * 2 // The small-file document stores UTF-16LE internally.
            val end = start + "SHORT_ROW".length * 2
            assertEquals(start to end, view.selectedBytes)
            assertEquals(2, view.selectionHandles().size)
            assertTrue(view.action(android.R.id.copy))
            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            await { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "SHORT_ROW" && view.isEnabled }
            view.selectRange(end, end)
            view.onCreateInputConnection(EditorInfo())!!.commitText("!", 1)
            await { view.windowText.endsWith("SHORT_ROW!") }
            assertTrue(view.finishComposition())
            assertEquals(original, file.readText())
        } finally { controller.pause().stop().destroy(); file.delete() }
    }

    @Test fun `vertical scrolling can enter independently retained rows after a long first row`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = File(context.cacheDir, "following-rows-${UUID.randomUUID()}.txt")
        file.writeText("x".repeat(200000) + "\n" + (0 until 40).joinToString("\n") { "row_$it" })
        val intent = Intent(context, LargeEditorActivity::class.java).putExtra("scheme", "file")
            .putExtra("path", file.path).putExtra("name", file.name)
        val controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        try {
            val activity = controller.get(); val view = activity.editor
            await { view.windowEnd > 0 }
            view.wrap = false; view.lineNumbers = true; view.layout(0, 0, 360, 240); draw(view)
            await { view.visibleLineLabels().any { it.second == "2" } && view.canScrollDocument }
            assertTrue(activity.fastScroll.isEnabled)
            view.scrollViewport(0f, 100f)
            await { view.windowStart >= 200001L * 2 && (view.firstLineNumber ?: 0L) >= 2 }
            draw(view)
            assertTrue(view.windowText.contains("row_39"))
            assertEquals(0L, view.caretByte)
        } finally { controller.pause().stop().destroy(); file.delete() }
    }

    @Test fun `horizontal thumb reaches both ends of a sixteen MiB line and stays there after release`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = File(context.cacheDir, "sixteen-mib-line-${UUID.randomUUID()}.txt")
        file.outputStream().use { output ->
            val block = ByteArray(64 * 1024) { 120 }
            repeat(256) { output.write(block) }
            output.write("THE_END".toByteArray())
        }
        val intent = Intent(context, LargeEditorActivity::class.java).putExtra("scheme", "file")
            .putExtra("path", file.path).putExtra("name", file.name).putExtra("edit", true)
        val controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        try {
            val activity = controller.get(); val view = activity.editor; val bar = activity.horizontalScroll
            await { view.windowEnd > 0 }
            view.wrap = false
            val frame = bar.parent as android.widget.FrameLayout
            fun layout() {
                frame.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY))
                frame.layout(0, 0, 360, 240); draw(view)
            }
            layout(); layout()
            assertTrue(bar.isEnabled)
            bar.poke()
            fun touch(action: Int, x: Float) {
                val event = MotionEvent.obtain(0, 0, action, x, bar.height / 2f, 0)
                try { assertTrue(bar.onTouchEvent(event)) } finally { event.recycle() }
            }
            val thumb = 44f * context.resources.displayMetrics.density
            touch(MotionEvent.ACTION_DOWN, thumb / 2)
            touch(MotionEvent.ACTION_MOVE, bar.width * 0.6f)
            touch(MotionEvent.ACTION_MOVE, bar.width.toFloat())
            touch(MotionEvent.ACTION_UP, bar.width.toFloat())
            await { view.windowEnd == file.length() && view.horizontalScrollFraction == 1f }
            draw(view); shadowOf(Looper.getMainLooper()).idle(); draw(view)
            assertTrue(view.windowText.endsWith("THE_END"))
            assertEquals(1f, bar.fraction, 0f)
            assertEquals(0L, view.caretByte)
            assertFalse(activity.fastScroll.isEnabled)
            val input = view.onCreateInputConnection(EditorInfo())!!
            input.finishComposingText(); input.setSelection(0, 0)
            draw(view)
            assertEquals(1f, bar.fraction, 0f)
            bar.poke()
            touch(MotionEvent.ACTION_DOWN, bar.width - thumb / 2)
            touch(MotionEvent.ACTION_MOVE, 0f)
            touch(MotionEvent.ACTION_UP, 0f)
            await { view.windowStart == 0L && view.horizontalScrollFraction == 0f }
            draw(view)
            assertEquals(0f, bar.fraction, 0f)
            assertEquals(0L, view.caretByte)
        } finally { controller.pause().stop().destroy(); file.delete() }
    }

    @Test fun `horizontal seek uses the long visible line rather than the whole multiline document`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = File(context.cacheDir, "long-middle-line-${UUID.randomUUID()}.txt")
        val prefix = "HEADER\r\n"
        val line = "中文 value=123; ".repeat(100000) + "LINE_END"
        val suffix = "\r\nFOOTER"
        file.writeText(prefix + line + suffix)
        val start = prefix.toByteArray().size.toLong()
        val end = start + line.toByteArray().size
        val intent = Intent(context, LargeEditorActivity::class.java).putExtra("scheme", "file")
            .putExtra("path", file.path).putExtra("name", file.name)
        val controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        try {
            val activity = controller.get(); val view = activity.editor; val bar = activity.horizontalScroll
            await { view.windowEnd > 0 }
            view.wrap = false; view.layout(0, 0, 360, 240); draw(view)
            assertEquals(start, view.horizontalAnchorByte)
            bar.onDrag!!.invoke(1f, true)
            await { view.windowStart > 0 && view.windowText.contains("LINE_END") && view.horizontalScrollFraction == 1f }
            draw(view)
            assertEquals(1f, bar.fraction, 0f)
            // Mid-line seeking remains relative to the same logical line across windows.
            bar.onDrag!!.invoke(0.5f, true)
            await { view.viewportByte in (start + (end - start) / 2 - 10)..(start + (end - start) / 2 + 10) }
            draw(view)
            assertEquals(0.5f, bar.fraction, 0.001f)
            bar.onDrag!!.invoke(0f, true)
            await { view.windowStart == start && view.horizontalScrollFraction == 0f }
            draw(view)
            assertFalse(view.windowText.startsWith("HEADER"))
            assertEquals(0L, view.caretByte)
        } finally { controller.pause().stop().destroy(); file.delete() }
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
            view.selectRange(0, 4)
            assertFalse(bar.isEnabled)
            assertEquals(View.INVISIBLE, bar.visibility)
            val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 5f, 5f, 0)
            try { assertFalse(bar.onTouchEvent(down)) } finally { down.recycle() }
            assertEquals(0L to 4L, view.selectedBytes)
            view.selectRange(4, 4)
            assertTrue(bar.isEnabled)
            assertEquals(View.VISIBLE, bar.visibility)
            assertEquals(original, file.readText())
        } finally { controller.pause().stop().destroy(); file.delete() }
    }

    @Test fun `large remote scrollbar loads only the released destination`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = File(context.cacheDir, "remote-scroll-${UUID.randomUUID()}.kt")
        file.writeText("val x = 12345\n".repeat(180000))
        val local = com.twig.fs.local.LocalFileSystem()
        val pages = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val remote = object : com.twig.core.FileSystem by local {
            override val scheme = "remote-editor-seek"
            override fun openRandom(file: com.twig.core.XFile): com.twig.core.RandomSource {
                val reader = local.openRandom(file)
                return object : com.twig.core.RandomSource by reader {
                    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                        pages.add(position)
                        return reader.readAt(position, buffer, offset, length)
                    }
                }
            }
        }
        com.twig.core.FsRegistry.register(remote)
        try {
            val intent = Intent(context, LargeEditorActivity::class.java).putExtra("scheme", remote.scheme)
                .putExtra("path", file.path).putExtra("name", file.name)
            val controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
            try {
                val activity = controller.get()
                val view = activity.editor
                await { view.windowEnd > 0 }
                view.layout(0, 0, 360, 640)
                val drag = activity.fastScroll.onDrag!!
                for (step in 1..9) drag(step / 10f, false)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(listOf(0L), pages.toList())
                drag(1f, true)
                await { view.windowEnd == file.length() }
                assertEquals(listOf(0L, file.length() / 65536 * 65536), pages.toList())
            } finally {
                controller.pause().stop().destroy()
            }
        } finally {
            com.twig.core.FsRegistry.unregister(remote.scheme)
            file.delete()
        }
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
            view.onTextReady = { highlighted -> windows++; previous?.invoke(highlighted) }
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
            view.selectRange(0, 4)
            assertFalse(bar.isEnabled)
            assertEquals(View.INVISIBLE, bar.visibility)
            view.selectRange(0, 0); draw(view)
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
