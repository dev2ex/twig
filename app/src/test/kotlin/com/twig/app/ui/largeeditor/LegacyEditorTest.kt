package com.twig.app.ui.largeeditor

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.inputmethod.EditorInfo
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.twig.app.TextCodec
import com.twig.core.edit.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.charset.Charset
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class LegacyEditorTest {
    @Test fun `sample truncation preserves encoding priority and never trims an invalid byte`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val old = com.twig.app.Prefs.textCharsets(app)
        try {
            com.twig.app.Prefs.setTextCharsets(app, listOf("GB18030", "windows-1252")); TextCodec.load(app)
            val utf8 = "a".repeat(65535).toByteArray() + "中tail".toByteArray()
            assertEquals(Charsets.UTF_8, TextCodec.decodeSample(utf8.copyOf(65536), true)!!.charset)
            val gb = "a".repeat(65535).toByteArray() + TextCodec.encode("😀tail", Charset.forName("GB18030"))!!
            assertEquals(Charset.forName("GB18030"), TextCodec.decodeSample(gb.copyOf(65536), true)!!.charset)
            assertNull(TextCodec.decodeSample(byteArrayOf(65, 0xff.toByte()), true, Charsets.UTF_8))
            assertNull(TextCodec.decodeSample(byteArrayOf(65, 0xe4.toByte()), false, Charsets.UTF_8))
            val utf16 = byteArrayOf(0xff.toByte(), 0xfe.toByte()) + "中文😀".toByteArray(Charsets.UTF_16LE)
            assertEquals(Charsets.UTF_16LE, TextCodec.decodeSample(utf16.copyOf(9), true)!!.charset)
            assertEquals(Charsets.UTF_16LE, TextCodec.decodeSample(utf16, false)!!.charset)
        } finally { com.twig.app.Prefs.setTextCharsets(app, old); TextCodec.load(app) }
    }
    @Test fun `legacy IME offsets preserve Chinese edits and reject unmappable paste atomically`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            for ((name, original, insertion) in listOf(Triple("GBK", "甲乙", "中"), Triple("GB18030", "甲😀乙", "中😀"),
                Triple("windows-1252", "café", "€"))) {
                val charset = Charset.forName(name)
                val view = LargeTextView(controller.get()); controller.get().setContentView(view); view.editable = true
                val bytes = TextCodec.encode(original, charset)!!
                view.documentSize = bytes.size.toLong()
                view.show(TextWindow.fromBytes(0, bytes, charset, TextCodec::strict), charset)
                val changes = ArrayList<Triple<Long, Long, String>>(); var problems = 0
                view.onDelta = { a, b, text -> changes.add(Triple(a, b, text)) }
                view.onProblem = { problems++ }
                val connection = view.onCreateInputConnection(EditorInfo())!!
                connection.setSelection(1, 1)
                assertTrue(connection.setComposingText("zhong", 1)); assertTrue(view.composing)
                assertFalse(view.flush())
                assertTrue(connection.commitText(insertion, 1)); assertTrue(view.finishComposition())
                val offset = TextCodec.encode(original.substring(0, 1), charset)!!.size.toLong()
                assertEquals(listOf(Triple(offset, offset, insertion)), changes)
                assertEquals(original.take(1) + insertion + original.drop(1), view.windowText)
                if (name != "GB18030") {
                    val before = view.windowText; val count = changes.size
                    connection.setSelection(0, 1)
                    connection.commitText("valid😀", 1)
                    shadowOf(Looper.getMainLooper()).idle()
                    assertTrue(view.finishComposition())
                    assertEquals(before, view.windowText); assertEquals(count, changes.size)
                    assertEquals(1, problems)
                }
            }
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun `legacy local save undo batch regex and line queries retain the original encoding`() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        for ((name, value) in listOf("GBK" to "中文", "GB18030" to "中文😀", "windows-1252" to "café €", "windows-1251" to "Привет")) {
            val charset = Charset.forName(name)
            val file = File(application.cacheDir, "legacy-${UUID.randomUUID()}.txt")
            val original = "key=$value\r\n".repeat(10000)
            val originalBytes = TextCodec.encode(original, charset)!!; file.writeBytes(originalBytes)
            val store = ViewModelStore(); val session = LargeEditorSession(application); store.put("session", session)
            fun <T> work(block: LargeEditorSession.() -> T): T = runBlocking { session.work(block).await() }
            try {
                work { open(file.path, charset) }
                assertEquals(charset, session.charset)
                val replacement = if (name.startsWith("GB")) "文" else "x"
                work { edit(4, 4L + TextCodec.encode(value, charset)!!.size, replacement); saveOptimized() }
                val changed = "key=$replacement\r\n" + "key=$value\r\n".repeat(9999)
                assertArrayEquals(TextCodec.encode(changed, charset), file.readBytes())
                work { document.undo(); saveReplacement() }
                assertArrayEquals(originalBytes, file.readBytes())
                val prepared = work { prepareReplacement(ReplaceRequest("key=(.*)", "name:${'$'}1", ReplaceMode.REGEX_LINES),
                    JavaRegexRunner, { true }) }
                assertEquals(10000L, prepared.result.count)
                work { applyReplacement(prepared); saveReplacement() }
                assertArrayEquals(TextCodec.encode("name:$value\r\n".repeat(10000), charset), file.readBytes())
                work { document.undo(); saveReplacement() }
                assertArrayEquals(originalBytes, file.readBytes())
                val page = work { window(document.size - 8191) }
                assertArrayEquals(originalBytes.copyOfRange(page.start.toInt(), page.end.toInt()), TextCodec.encode(page.text, charset))
                // Unsupported input must fail before publishing any document revision.
                if (name != "GB18030") {
                    val revision = work { document.revision }
                    assertThrows(Exception::class.java) { work { edit(0, 0, "😀") } }
                    assertEquals(revision, work { document.revision })
                    assertArrayEquals(originalBytes, file.readBytes())
                    work { edit(0, 0, "A"); saveOptimized() }
                    assertArrayEquals(TextCodec.encode("A" + original, charset), file.readBytes())
                }
            } finally { store.clear(); file.delete() }
        }
    }
}
