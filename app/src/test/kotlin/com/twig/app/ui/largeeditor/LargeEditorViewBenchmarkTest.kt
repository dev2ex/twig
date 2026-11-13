package com.twig.app.ui.largeeditor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Typeface
import android.text.Layout
import android.widget.TextView.BufferType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.FrameLayout
import com.twig.app.Prefs
import com.twig.app.TextCodec
import com.twig.app.TwigActivity
import com.twig.app.ui.CodeEditText
import com.twig.app.ui.readTextFile
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.core.edit.ByteReader
import com.twig.core.edit.TextWindow
import com.twig.fs.local.LocalFileSystem
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.RandomAccessFile

/** Native Skia on the host, software Canvas. Never interpret these samples as phone frame times. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LargeEditorViewBenchmarkTest {
    private class Reader(file: File) : ByteReader, java.io.Closeable {
        private val handle = RandomAccessFile(file, "r")
        var bytes = 0L
        override val size get() = handle.length()
        override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            handle.seek(position); val n = handle.read(buffer, offset, length)
            if (n > 0) bytes += n
            return n
        }
        override fun close() = handle.close()
    }
    private fun create(file: File, size: Int, singleLine: Boolean) {
        val prefix = "row=123456 中文😀 value=0123456789".toByteArray()
        val record = prefix + ByteArray(63 - prefix.size) { 120 } + byteArrayOf(if (singleLine) 32 else 10)
        val block = ByteArray(1024 * 1024) { record[it % record.size] }
        file.outputStream().use { out ->
            var left = size
            while (left > 0) { val n = minOf(left, block.size); out.write(block, 0, n); left -= n }
        }
    }
    @Test fun `record actual capped EditText and bounded native viewport first frame paths`() {
        val directory = System.getenv("TWIG_EDITOR_BENCHMARK_DIR")
        assumeTrue("Set TWIG_EDITOR_BENCHMARK_DIR to run measurements", directory != null)
        val output = File(directory!!).apply { mkdirs() }
        val work = File("build/editor-view-benchmark-data").apply { mkdirs() }
        FsRegistry.register(LocalFileSystem())
        val controller = Robolectric.buildActivity(TwigActivity::class.java).setup()
        val activity = controller.get()
        // Android's compile bootclasspath has no management API; use the host JDK interface reflectively.
        val allocation = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val extension = Class.forName("com.sun.management.ThreadMXBean")
        extension.getMethod("setThreadAllocatedMemoryEnabled", java.lang.Boolean.TYPE).invoke(allocation, true)
        val allocationMethod = extension.getMethod("getThreadAllocatedBytes", java.lang.Long.TYPE)
        fun allocated() = allocationMethod.invoke(allocation, Thread.currentThread().id) as Long
        val bitmap = Bitmap.createBitmap(360, 640, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        fun editTextRoot(value: String, wrap: Boolean): View {
            val body = CodeEditText(activity).apply {
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                typeface = Typeface.MONOSPACE
                gravity = Gravity.TOP or Gravity.START
                setPadding(12, 12, 12, 12)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, Prefs.viewerTextSize(activity))
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                keyListener = null; setTextIsSelectable(true); isCursorVisible = false
                breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
                hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
                maxWidth = if (wrap) 360 - cursorPad else Int.MAX_VALUE
                setText(value, BufferType.EDITABLE)
            }
            val horizontal = HorizontalScrollView(activity).apply { addView(body, FrameLayout.LayoutParams(-2, -2)) }
            return ScrollView(activity).apply { addView(horizontal, FrameLayout.LayoutParams(-1, -2)) }
        }
        try {
            File(output, "view-samples.csv").bufferedWriter().use { csv ->
                csv.appendLine("size_bytes,content,wrap,method,sample,source_read_bytes,decoded_utf16,load_ns,first_layout_draw_ns,jvm_allocated_bytes,truncated")
                for (size in listOf(64 * 1024, 1024 * 1024, 64 * 1024 * 1024)) for (single in listOf(false, true)) {
                    val file = File(work, "input.txt"); create(file, size, single)
                    for (wrap in listOf(false, true)) for (sample in -1..2) {
                        val order = listOf("unified-native", "native-window", "old-capped-EditText", "windowed-EditText-control")
                        val rotation = (sample + 4) % 4
                        val methods = order.drop(rotation) + order.take(rotation)
                        for (method in methods) {
                            canvas.drawColor(android.graphics.Color.BLACK)
                            System.gc()
                            val before = allocated()
                            val loadStart = System.nanoTime()
                            var chars: Int; var bytes: Long; var truncated = false
                            var lower: String? = null
                            val root: View
                            if (method != "old-capped-EditText") {
                                Reader(file).use { source ->
                                    val unified = method == "unified-native"
                                    val full = unified && source.size <= com.twig.core.edit.EditorLimits.SMALL_FILE_BYTES
                                    val sampleBytes = ByteArray(minOf(source.size, if (unified) com.twig.core.edit.EditorLimits.SMALL_FILE_BYTES else 64 * 1024L).toInt())
                                    var read = 0
                                    while (read < sampleBytes.size) read += source.read(read.toLong(), sampleBytes, read, sampleBytes.size - read)
                                    val decoded = TextCodec.decode(if (!full && sampleBytes.size > 64 * 1024) sampleBytes.copyOf(64 * 1024) else sampleBytes)
                                    check(decoded.charset == Charsets.UTF_8)
                                    val content = if (full) com.twig.core.edit.UnicodeDocument.source(decoded.text) else source
                                    val encoding = if (full) Charsets.UTF_16LE else Charsets.UTF_8
                                    if (unified) {
                                        val index = com.twig.core.edit.LineIndex(encoding, content)
                                        if (full) index.scanStep(com.twig.core.edit.EditorLimits.FULL_TEXT_BYTES.toInt())
                                        else index.observe(content, 0, sampleBytes)
                                    }
                                    val page = TextWindow.load(content, 0, encoding, 0, TextCodec::strict)
                                    chars = page.text.length; bytes = source.bytes
                                    root = if (method == "native-window" || method == "unified-native")
                                        LargeTextView(activity).apply {
                                            this.wrap = wrap; documentSize = content.size
                                            globalSelectionEnabled = method == "unified-native"; allowSelectAll = full
                                            if (unified) reserveLineNumberWidth(1L + sampleBytes.count { it == 10.toByte() })
                                            show(page, encoding)
                                        }
                                    else editTextRoot(page.text, wrap)
                                }
                            } else {
                                val loaded = readTextFile(XFile("file", file.path, false), 1024 * 1024)
                                truncated = loaded.truncated; chars = loaded.text.length
                                bytes = minOf(size.toLong(), 1024 * 1024L + 1)
                                lower = loaded.text.lowercase() // TextViewerActivity retains rawLower for search.
                                root = editTextRoot(loaded.text, wrap)
                            }
                            val loadTime = System.nanoTime() - loadStart
                            val drawStart = System.nanoTime()
                            root.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
                            root.layout(0, 0, 360, 640); root.draw(canvas)
                            val drawTime = System.nanoTime() - drawStart
                            val allocatedBytes = allocated() - before
                            // Keep the lowercased source alive until after measurement, as the Activity does.
                            if (lower != null) assertEquals(chars, lower.length)
                            if (method == "native-window") assertTrue(chars <= TextWindow.WINDOW_BYTES)
                            if (sample >= 0) {
                                csv.appendLine("$size,${if (single) "single-line" else "multiline"},$wrap,$method,$sample,$bytes,$chars,$loadTime,$drawTime,$allocatedBytes,$truncated")
                                csv.flush()
                            }
                        }
                    }
                    assertTrue(file.delete())
                }
            }
        } finally { bitmap.recycle(); controller.pause().stop().destroy(); work.delete() }
    }
}
