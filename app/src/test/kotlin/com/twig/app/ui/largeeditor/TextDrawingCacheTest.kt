package com.twig.app.ui.largeeditor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import com.twig.app.ui.CodeHighlighter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34], qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TextDrawingCacheTest {
    private class CountingColor : ForegroundColorSpan(Color.GREEN) {
        var visits = 0
        override fun updateDrawState(paint: TextPaint) { visits++; super.updateDrawState(paint) }
    }
    private fun layout(text: CharSequence): StaticLayout {
        val paint = TextPaint().apply { typeface = Typeface.MONOSPACE; textSize = 16f; color = Color.WHITE; isAntiAlias = true }
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, 1_000_000)
            .setIncludePad(false).setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE).build()
    }
    private fun image(x: Float, y: Int, draw: (Canvas) -> Unit): Bitmap {
        val bitmap = Bitmap.createBitmap(360, 240, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.BLACK)
        canvas.translate(-x, -y.toFloat())
        draw(canvas)
        return bitmap
    }

    @Test fun `recorded text matches direct drawing across horizontal and vertical viewports and style changes`() {
        val text = SpannableString(("<tag a=\"中文😀 e\u0301\">office مرحبا אבג\t123</tag> ".repeat(30) + "\n").repeat(50))
        for (start in 0 until text.length step 23) {
            text.setSpan(ForegroundColorSpan(if (start % 2 == 0) Color.GREEN else Color.CYAN),
                start, minOf(start + 13, text.length), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        var layout = layout(text)
        val cache = TextDrawingCache()
        fun compare(x: Float, y: Int) {
            val direct = image(x, y) { layout.draw(it) }
            val cached = image(x, y) { cache.draw(it, layout, y, y + 240) }
            try { assertTrue("Different text at x=$x y=$y", direct.sameAs(cached)) }
            finally { direct.recycle(); cached.recycle() }
        }
        for (y in listOf(0, 100, 700, 0)) for (x in listOf(0f, 137.25f, 2000f, 8000f)) compare(x, y)
        text.setSpan(ForegroundColorSpan(Color.RED), 0, 100, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        cache.clear(); compare(0f, 0)
        layout = layout("replacement 中文😀 ".repeat(300))
        compare(137.25f, 0) // A replacement Layout invalidates the recording without an explicit clear.
    }

    @Test fun `horizontal frames reuse shaping and span colors instead of traversing long highlighted lines`() {
        val text = SpannableString("key=123 中文😀; ".repeat(500))
        val spans = (0 until text.length step 7).map { start ->
            CountingColor().also { text.setSpan(it, start, minOf(start + 3, text.length), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        }
        val layout = layout(text); val cache = TextDrawingCache()
        image(0f, 0) { cache.draw(it, layout, 0, 240) }.recycle()
        val visits = spans.sumOf { it.visits }
        assertTrue(visits > 0)
        repeat(20) { frame -> image(frame * 150f, 0) { cache.draw(it, layout, 0, 240) }.recycle() }
        assertEquals("Scrolling must not walk the color spans again", visits, spans.sumOf { it.visits })
        cache.clear()
        image(0f, 0) { cache.draw(it, layout, 0, 240) }.recycle()
        assertTrue(spans.sumOf { it.visits } > visits)
    }

    @Test fun `editor refreshes cached long-line drawing after highlights edits spans and zoom`() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup().visible()
        try {
            val view = LargeTextView(controller.get())
            controller.get().setContentView(view)
            val original = "val key = 123; 中文😀 ".repeat(60)
            view.wrap = false; view.lineNumbers = false; view.editable = true
            view.documentSize = original.toByteArray().size.toLong()
            view.show(com.twig.core.edit.TextWindow.fromText(0, original, Charsets.UTF_8), Charsets.UTF_8)
            view.layout(0, 0, 360, 240)
            fun snapshot() = image(0f, 0) { view.draw(it) }
            val plain = snapshot()
            view.applyHighlight(view.generation, listOf(com.twig.app.ui.CodeHighlighter.Token(0, 60, 0)))
            val highlighted = snapshot()
            assertFalse(plain.sameAs(highlighted))
            view.applyHighlight(view.generation, emptyList())
            val cleared = snapshot()
            assertTrue("Removing highlighting must invalidate the cached colors", plain.sameAs(cleared))
            val input = view.onCreateInputConnection(android.view.inputmethod.EditorInfo())!!
            val editable = (input as android.view.inputmethod.BaseInputConnection).editable!!
            val style = ForegroundColorSpan(Color.RED)
            editable.setSpan(style, 0, 30, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val styled = snapshot()
            assertFalse(plain.sameAs(styled))
            editable.removeSpan(style)
            val removed = snapshot()
            assertTrue(plain.sameAs(removed))
            input.commitText("改", 1)
            val edited = snapshot()
            assertFalse(plain.sameAs(edited))
            assertTrue(view.finishComposition())
            assertTrue(view.windowText.startsWith("改val"))
            view.changeTextSize(30f, persist = false)
            val zoomed = snapshot()
            assertFalse(edited.sameAs(zoomed))
            listOf(plain, highlighted, cleared, styled, removed, edited, zoomed).forEach { it.recycle() }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `editor scrolling also reuses the unchanged editing caret geometry`() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup().visible()
        try {
            val view = LargeTextView(controller.get())
            controller.get().setContentView(view)
            val original = "key=123 中文😀; ".repeat(500)
            view.wrap = false; view.editable = true
            view.documentSize = original.toByteArray().size.toLong()
            view.show(com.twig.core.edit.TextWindow.fromText(0, original, Charsets.UTF_8), Charsets.UTF_8)
            view.layout(0, 0, 360, 240); view.requestFocus()
            val input = view.onCreateInputConnection(android.view.inputmethod.EditorInfo())!!
            val editable = (input as android.view.inputmethod.BaseInputConnection).editable!!
            val spans = (0 until editable.length step 7).map { start ->
                CountingColor().also { editable.setSpan(it, start, minOf(start + 3, editable.length), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            }
            input.setSelection(2000, 2000)
            image(0f, 0) { view.draw(it) }.recycle()
            val visits = spans.sumOf { it.visits }
            repeat(20) {
                view.scrollViewport(20f, 0f)
                image(0f, 0) { view.draw(it) }.recycle()
            }
            assertEquals("The caret and recorded text must not remeasure color spans during scrolling", visits, spans.sumOf { it.visits })
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `measure repeated long-line drawing with and without command caching`() {
        val directory = System.getenv("TWIG_EDITOR_BENCHMARK_DIR")
        org.junit.Assume.assumeTrue("Set TWIG_EDITOR_BENCHMARK_DIR for host drawing samples", directory != null)
        val output = File(directory!!).apply { mkdirs() }
        val rows = ArrayList<String>()
        rows.add("highlighted,method,sample,frames,elapsed_ns")
        val bitmap = Bitmap.createBitmap(360, 240, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        try {
            for (highlighted in listOf(false, true)) {
                val text = SpannableString("key=123 中文😀; ".repeat(500))
                if (highlighted) for (start in 0 until text.length step 7)
                    text.setSpan(ForegroundColorSpan(Color.GREEN), start, minOf(start + 3, text.length), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                val layout = layout(text); val cache = TextDrawingCache()
                for (sample in -1..4) for (cached in if (sample % 2 == 0) listOf(true, false) else listOf(false, true)) {
                    cache.clear()
                    val start = System.nanoTime()
                    repeat(100) { frame ->
                        canvas.drawColor(Color.BLACK)
                        canvas.save(); canvas.translate(-frame * 40f, 0f)
                        if (cached) cache.draw(canvas, layout, 0, 240) else layout.draw(canvas)
                        canvas.restore()
                    }
                    val elapsed = System.nanoTime() - start
                    if (sample >= 0) rows.add("$highlighted,${if (cached) "cached" else "direct"},$sample,100,$elapsed")
                }
            }
            File(output, "long-line-drawing-api${android.os.Build.VERSION.SDK_INT}.csv").writeText(rows.joinToString("\n", postfix = "\n"))
        } finally { bitmap.recycle() }
    }
}
