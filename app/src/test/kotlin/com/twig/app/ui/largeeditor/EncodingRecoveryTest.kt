package com.twig.app.ui.largeeditor

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.Toolbar
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.TextCodec
import com.twig.app.TextEncodingStore
import com.twig.app.ui.PickerActivity
import com.twig.app.ui.SaveAsDialog
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.core.edit.readFully
import com.twig.fs.local.LocalFileSystem
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.util.UUID
import java.util.concurrent.CancellationException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class EncodingRecoveryTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var directory: File
    private lateinit var oldPriority: List<String>
    private val controllers = ArrayList<ActivityController<LargeEditorActivity>>()
    private val stores = ArrayList<ViewModelStore>()
    @Before fun setup() {
        FsRegistry.register(LocalFileSystem())
        directory = File(app.cacheDir, "encoding-recovery-${UUID.randomUUID()}").apply { mkdirs() }
        oldPriority = Prefs.textCharsets(app)
        Prefs.setTextCharsets(app, listOf("GB18030")); TextCodec.load(app)
    }
    @After fun cleanup() {
        controllers.asReversed().forEach { it.pause().stop().destroy() }
        stores.forEach { it.clear() }
        Prefs.setTextCharsets(app, oldPriority); TextCodec.load(app)
        directory.deleteRecursively()
    }
    private fun await(condition: () -> Boolean) {
        repeat(800) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
            if (condition()) return
            Thread.sleep(5)
        }
        assertTrue("Asynchronous encoding work did not finish", condition())
    }
    private fun views(v: View): List<View> = listOf(v) + if (v is ViewGroup)
        (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()
    private fun menu(activity: LargeEditorActivity, label: Int): android.view.MenuItem {
        val toolbar = views(activity.window.decorView).filterIsInstance<Toolbar>().single()
        return (0 until toolbar.menu.size()).map { toolbar.menu.getItem(it) }.single { it.title == activity.getString(label) }
    }
    private fun click(activity: LargeEditorActivity, label: Int) {
        val item = menu(activity, label)
        assertTrue("Disabled menu: ${item.title}", item.isEnabled)
        (views(activity.window.decorView).filterIsInstance<Toolbar>().single().menu as androidx.appcompat.view.menu.MenuBuilder)
            .performItemAction(item, 0)
    }
    private fun open(file: File, charset: String? = null, manual: Boolean = false): LargeEditorActivity {
        val intent = Intent(app, LargeEditorActivity::class.java).putExtra("scheme", "file")
            .putExtra("path", file.path).putExtra("name", file.name).putExtra("charset", charset)
            .putExtra("encoding_manual", manual).putExtra("edit", true)
        return open(intent)
    }
    private fun open(intent: Intent): LargeEditorActivity {
        val c = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        controllers.add(c)
        val a = c.get()
        await { a.editor.windowEnd > 0 || a.readOnlyInfo.text.isNotEmpty() }
        return a
    }
    private fun session(): LargeEditorSession = LargeEditorSession(app).also {
        val store = ViewModelStore(); store.put("session", it); stores.add(store)
    }
    private fun <T> LargeEditorSession.workNow(block: LargeEditorSession.() -> T): T = runBlocking { work(block).await() }
    private fun pick(activity: LargeEditorActivity, name: String): AlertDialog {
        click(activity, R.string.settings_text_charsets)
        val d = ShadowDialog.getLatestDialog() as AlertDialog
        val spinner = views(d.window!!.decorView).filterIsInstance<Spinner>().single()
        val index = (0 until spinner.count).first { spinner.getItemAtPosition(it).toString() == name }
        spinner.setSelection(index)
        await {
            d.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled &&
                views(d.window!!.decorView).filterIsInstance<TextView>().any { it.text.toString().contains(name) }
        }
        return d
    }
    private fun saveDestination(activity: LargeEditorActivity, filename: String) {
        await { (ShadowDialog.getLatestDialog() as? AlertDialog)?.let { d ->
            d.isShowing && views(d.window!!.decorView).any { it is EditText }
        } == true }
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        views(dialog.window!!.decorView).filterIsInstance<EditText>().single().setText(filename)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val started = shadowOf(activity).nextStartedActivityForResult
        assertEquals(PickerActivity::class.java.name, started.intent.component!!.className)
        shadowOf(activity).receiveResult(started.intent, Activity.RESULT_OK, Intent()
            .putExtra(PickerActivity.EXTRA_PICKED_SCHEME, "file").putExtra(PickerActivity.EXTRA_PICKED_PATH, directory.path))
    }

    @Test fun `unknown encoding stays read only and Automatic clears a previous manual override`() {
        Prefs.setTextCharsets(app, emptyList()); TextCodec.load(app)
        val file = File(directory, "unknown.txt").apply { writeBytes(byteArrayOf(65, 0xff.toByte(), 66)) }
        val source = XFile("file", file.path, false)
        TextEncodingStore.put(app, source, Charset.forName("GBK"))
        val activity = open(file, manual = true)
        assertTrue(activity.readOnlyInfo.text.contains(activity.getString(R.string.large_editor_encoding_unknown)))
        assertFalse(activity.editor.editable)
        assertFalse(menu(activity, R.string.viewer_save).isEnabled)
        assertFalse(menu(activity, R.string.large_editor_convert_utf8).isEnabled)
        assertTrue(menu(activity, R.string.save_as).isEnabled)
        assertNull(TextEncodingStore.get(app, source))
        val picker = pick(activity, "ISO-8859-1")
        assertTrue(views(picker.window!!.decorView).filterIsInstance<TextView>().any { it.text.toString() == "AÿB" })
        picker.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val next = shadowOf(activity).nextStartedActivity
        assertEquals("ISO-8859-1", next.getStringExtra("charset"))
        val reopened = open(next)
        assertEquals("AÿB", reopened.editor.windowText)
        assertTrue(reopened.editor.editable)
        assertEquals(Charset.forName("ISO-8859-1"), TextEncodingStore.get(app, source))
        assertArrayEquals(byteArrayOf(65, 0xff.toByte(), 66), file.readBytes())
    }

    @Test fun `unsupported stateful encoding has sequential bounded read only preview and UTF8 copy`() {
        val cs = Charset.forName("ISO-2022-JP")
        val text = "start日本語\r\n".repeat(100000)
        val file = File(directory, "japanese.txt").apply { writeBytes(text.toByteArray(cs)) }
        val before = file.readBytes()
        val activity = open(file, cs.name(), manual = true)
        assertTrue(activity.readOnlyInfo.text.contains(activity.getString(R.string.large_editor_encoding_unsupported, cs.name())))
        val first = activity.readOnlyText.text.toString()
        assertEquals(text.take(4096), first)
        activity.readOnlyNext.performClick()
        await { activity.readOnlyText.text.toString() != first }
        assertEquals(text.substring(4096, 8192), activity.readOnlyText.text.toString())
        assertEquals(cs, TextEncodingStore.get(app, XFile("file", file.path, false)))
        click(activity, R.string.large_editor_convert_utf8)
        saveDestination(activity, "japanese.utf8.txt")
        var opened: Intent? = null
        await {
            val next = shadowOf(activity).nextStartedActivity
            if (next?.component?.className == LargeEditorActivity::class.java.name) opened = next
            opened != null
        }
        assertEquals("UTF-8", opened!!.getStringExtra("charset"))
        assertArrayEquals(text.toByteArray(), File(directory, "japanese.utf8.txt").readBytes())
        assertArrayEquals(before, file.readBytes())
        assertFalse(activity.isFinishing)
    }

    @Test fun `read only recovery survives Activity recreation without reopening its source`() {
        val file = File(directory, "recreate.txt").apply { writeBytes("日本語\n".repeat(200000).toByteArray(Charset.forName("Shift_JIS"))) }
        val activity = open(file, "Shift_JIS", manual = true)
        val session = ViewModelProvider(activity)[LargeEditorSession::class.java]
        val target = session.target
        val expected = activity.readOnlyText.text.toString()
        val controller = controllers.last()
        controller.recreate().visible()
        val recreated = controller.get()
        await { recreated.readOnlyInfo.text.isNotEmpty() }
        assertEquals(expected, recreated.readOnlyText.text.toString())
        assertSame(session, ViewModelProvider(recreated)[LargeEditorSession::class.java])
        assertSame(target, session.target)
        assertFalse(recreated.editor.editable)
        assertFalse(menu(recreated, R.string.viewer_save).isEnabled)
    }

    @Test fun `changing encoding previews original bytes and requires consent before discarding edits`() {
        val file = File(directory, "dirty.txt").apply { writeText("hello\n") }
        val activity = open(file)
        activity.editor.onCreateInputConnection(EditorInfo())!!.commitText("X", 1)
        assertTrue(activity.editor.finishComposition())
        await { activity.editor.windowText.contains("X") }
        val picker = pick(activity, "GB18030")
        assertTrue(views(picker.window!!.decorView).filterIsInstance<TextView>().any { it.text.toString() == "hello\n" })
        picker.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val discard = ShadowDialog.getLatestDialog() as AlertDialog
        assertNotSame(picker, discard)
        discard.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(shadowOf(activity).nextStartedActivity)
        assertTrue(activity.editor.windowText.contains("X"))
        assertEquals("hello\n", file.readText())
        click(activity, R.string.large_editor_convert_utf8)
        saveDestination(activity, "edited.utf8.txt")
        await { File(directory, "edited.utf8.txt").exists() && File(directory, "edited.utf8.txt").length() == 7L }
        assertEquals(activity.editor.windowText, File(directory, "edited.utf8.txt").readText())
        assertEquals("hello\n", file.readText())
    }

    @Test fun `late malformed bytes disable editing while retaining exact edits and original bad bytes`() {
        val original = "line\n".repeat(220000).toByteArray() + byteArrayOf(0xff.toByte())
        val file = File(directory, "late-invalid.txt").apply { writeBytes(original) }
        val activity = open(file, "UTF-8")
        activity.editor.onCreateInputConnection(EditorInfo())!!.commitText("X", 1)
        assertTrue(activity.editor.finishComposition())
        click(activity, R.string.large_editor_end)
        await { activity.readOnlyInfo.text.isNotEmpty() }
        assertTrue(activity.readOnlyInfo.text.contains(activity.getString(R.string.large_editor_encoding_invalid, "UTF-8")))
        assertFalse(activity.editor.editable)
        assertFalse(menu(activity, R.string.viewer_save).isEnabled)
        val session = ViewModelProvider(activity)[LargeEditorSession::class.java]
        val retained = session.workNow { ByteArray(document.size.toInt()).also { document.snapshot().readFully(0, it) } }
        assertArrayEquals(byteArrayOf(88) + original, retained)
        assertTrue(session.workNow { document.dirty })
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun `entering recovery commits current composition before blocking queued edits`() {
        val file = File(directory, "composition.txt").apply { writeText("hello\n") }
        val activity = open(file, "UTF-8")
        val session = ViewModelProvider(activity)[LargeEditorSession::class.java]
        activity.editor.onCreateInputConnection(EditorInfo())!!.setComposingText("中", 1)
        assertTrue(activity.editor.composing)
        activity.editor.onProblem!!.invoke(LargeEditorSession.EncodingProblem(LargeEditorSession.EncodingIssue.INVALID))
        await { activity.readOnlyInfo.text.isNotEmpty() }
        val retained = session.workNow { ByteArray(document.size.toInt()).also { document.snapshot().readFully(0, it) } }
        assertArrayEquals("中hello\n".toByteArray(session.documentCharset), retained)
        assertTrue(session.workNow { document.dirty })
        assertFalse(session.writable)
        assertEquals("hello\n", file.readText())
    }

    @Test fun `malformed bytes found by search enter read only recovery after search releases busy`() {
        val file = File(directory, "search-invalid.txt").apply {
            writeBytes("line\n".repeat(220000).toByteArray() + byteArrayOf(0xff.toByte()) + "needle".toByteArray())
        }
        val original = file.readBytes()
        val activity = open(file, "UTF-8")
        click(activity, R.string.large_editor_search)
        activity.findField.setText("needle")
        views(activity.window.decorView).filterIsInstance<android.widget.Button>()
            .single { it.contentDescription == activity.getString(R.string.large_editor_find_next) }.performClick()
        await { activity.readOnlyInfo.text.isNotEmpty() }
        assertTrue(activity.readOnlyInfo.text.contains(activity.getString(R.string.large_editor_encoding_invalid, "UTF-8")))
        assertFalse(activity.editor.editable)
        assertTrue(activity.readOnlyNext.isEnabled)
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun `malformed and cancelled conversions remove incomplete copies without changing originals`() {
        for (cancel in listOf(false, true)) {
            val file = File(directory, "bad-$cancel.txt").apply {
                writeBytes("hello\n".repeat(15000).toByteArray() + if (cancel) byteArrayOf() else byteArrayOf(0xff.toByte()))
            }
            val before = file.readBytes()
            val session = session()
            session.workNow { open(file.path, Charsets.UTF_8) }
            var active = true
            val error = runCatching {
                runBlocking {
                    SaveAsDialog.writeStream(app, XFile("file", directory.path, true), "partial-$cancel.txt") { output ->
                        session.work { convertUtf8(output, { active }) { if (cancel) active = false } }.await()
                    }
                }
            }.exceptionOrNull()
            assertNotNull(error)
            if (cancel) assertTrue(error is CancellationException)
            else assertTrue(error!!.message!!.contains("90000"))
            assertFalse(File(directory, "partial-$cancel.txt").exists())
            assertArrayEquals(before, file.readBytes())
        }
    }

    @Test fun `malformed initial samples have a distinct diagnosis and keep raw export lossless`() {
        val before = "valid".toByteArray() + byteArrayOf(0xff.toByte()) + "tail".toByteArray()
        val file = File(directory, "invalid.txt").apply { writeBytes(before) }
        val activity = open(file, "UTF-8")
        assertTrue(activity.readOnlyInfo.text.contains(activity.getString(R.string.large_editor_encoding_invalid, "UTF-8")))
        assertTrue(activity.readOnlyInfo.text.contains(activity.getString(R.string.large_editor_invalid_at, 5L)))
        assertEquals("valid", activity.readOnlyText.text.toString())
        assertFalse(activity.readOnlyNext.isEnabled)
        click(activity, R.string.save_as)
        saveDestination(activity, "raw.txt")
        await { File(directory, "raw.txt").exists() && File(directory, "raw.txt").length() == before.size.toLong() }
        assertArrayEquals(before, File(directory, "raw.txt").readBytes())
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun `cancellation waits for an in flight writer even when the ViewModel is cleared`() = runBlocking {
        for (clearViewModel in listOf(false, true)) {
            val file = File(directory, "blocking-$clearViewModel.txt").apply { writeText("hello\n".repeat(50000)) }
            val session = session()
            session.workNow { open(file.path, Charsets.UTF_8) }
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val closed = java.util.concurrent.atomic.AtomicBoolean(false)
            val output = object : java.io.OutputStream() {
                override fun write(value: Int) = error("Unexpected unbuffered write")
                override fun write(bytes: ByteArray, start: Int, length: Int) {
                    entered.countDown()
                    check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    assertFalse("Output was closed while a queued writer still used it", closed.get())
                }
            }
            val task = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                try { session.writeUtf8(output) {} }
                finally { closed.set(true) }
            }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            task.cancel()
            if (clearViewModel) stores.last().clear()
            assertFalse(closed.get())
            release.countDown()
            task.join()
            assertTrue(closed.get())
        }
    }

    @Test fun `cancelling a queued conversion prevents later output writes`() = runBlocking {
        val file = File(directory, "queued.txt").apply { writeText("hello\n".repeat(1000)) }
        val session = session()
        session.workNow { open(file.path, Charsets.UTF_8) }
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val blocker = session.work { entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val output = ByteArrayOutputStream()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        val task = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { session.writeUtf8(output) {} }
        task.cancel()
        task.join()
        release.countDown(); blocker.await()
        session.workNow { Unit }
        assertEquals(0, output.size())
    }

    @Test fun `UTF16 BOM conversion includes unsaved edits and removes only the leading BOM`() {
        val cs = Charsets.UTF_16LE
        val bom = byteArrayOf(0xff.toByte(), 0xfe.toByte())
        val file = File(directory, "utf16.txt").apply { writeBytes(bom + "中文\uFEFF😀\n".toByteArray(cs)) }
        val before = file.readBytes()
        val session = session()
        session.workNow { open(file.path, null); edit(2, 2, "X") }
        val out = ByteArrayOutputStream()
        session.workNow { convertUtf8(out, { true }, {}) }
        assertArrayEquals("X中文\uFEFF😀\n".toByteArray(), out.toByteArray())
        assertArrayEquals(before, file.readBytes())
        assertTrue(session.workNow { document.dirty })
    }
}
