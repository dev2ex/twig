package com.twig.app.ui

import android.app.Activity
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.Spinner
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.menu.MenuBuilder
import androidx.appcompat.widget.Toolbar
import androidx.test.core.app.ApplicationProvider
import com.twig.app.R
import com.twig.app.TextEncodingStore
import com.twig.app.ui.largeeditor.LargeEditorSession
import com.twig.core.FsRegistry
import com.twig.core.XFile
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
import java.nio.charset.Charset
import java.util.UUID
import com.twig.app.ui.share.PickerActivity

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TextViewerSaveAsTest {
    private lateinit var directory: File
    private lateinit var source: File
    private lateinit var controller: ActivityController<TextViewerActivity>
    private val activity get() = controller.get()
    private val editor get() = activity.editor
    private val session get() = ReflectionHelpers.getField<LargeEditorSession>(activity, "session")
    private val menu get() = activity.findViewById<Toolbar>(R.id.toolbar).menu as MenuBuilder
    private val busy get() = ReflectionHelpers.getField<Boolean>(activity, "busy")
    @Before fun setup() {
        FsRegistry.register(LocalFileSystem())
        val context: android.content.Context = ApplicationProvider.getApplicationContext()
        directory = File(context.cacheDir, "unified-ui-${UUID.randomUUID()}").apply { mkdirs() }
        source = File(directory, "original.txt")
    }
    @After fun cleanup() {
        if (::controller.isInitialized) controller.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
        directory.deleteRecursively(); FsRegistry.unregister("text-opaque")
    }
    private fun await(condition: () -> Boolean) {
        repeat(2000) { shadowOf(Looper.getMainLooper()).idle(); if (condition()) return; Thread.sleep(5) }
        fail("Asynchronous editor operation did not finish: " + org.robolectric.shadows.ShadowLog.getLogsForTag("LargeEditor")
            .joinToString { it.msg + ": " + it.throwable?.stackTraceToString() })
    }
    private fun open(bytes: ByteArray, edit: Boolean = true) {
        source.writeBytes(bytes)
        create(Intent(ApplicationProvider.getApplicationContext(), TextViewerActivity::class.java)
            .putExtra("scheme", "file").putExtra("path", source.path).putExtra("name", source.name)
            .putExtra("edit", edit).putExtra("preview", false))
    }
    private fun create(intent: Intent) {
        controller = Robolectric.buildActivity(TextViewerActivity::class.java, intent).setup().visible()
        await { session.sourceReady && !busy }
        editor.layout(0, 0, 720, 320)
    }
    @Test fun `system back protects edits and leaves clean edit mode first`() {
        open("original".toByteArray())
        replace("changed")
        activity.onBackPressedDispatcher.onBackPressed()
        assertFalse(activity.isFinishing)
        assertEquals(activity.getString(R.string.editor_discard),
            latest().findViewById<android.widget.TextView>(android.R.id.message)!!.text.toString())
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { !busy && !editor.editable }
        assertEquals("original", source.readText())
        assertFalse(activity.isFinishing)
        activity.onBackPressedDispatcher.onBackPressed()
        assertTrue(activity.isFinishing)
    }

    private fun replace(value: String) {
        editor.action(android.R.id.selectAll)
        assertTrue(editor.onCreateInputConnection(EditorInfo())!!.commitText(value, 1))
        await { !busy && ReflectionHelpers.getField<Int>(activity, "pending") == 0 && editor.windowText == value }
    }
    private fun latest() = ShadowDialog.getLatestDialog() as AlertDialog
    private fun views(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
    @Test fun `clean source change reloads instead of offering overwrite`() {
        open("before".toByteArray(), edit = false)
        source.writeText("external change")
        ReflectionHelpers.callInstanceMethod<Void>(activity, "checkExternalChange")
        await { activity.isFinishing }
        val reload = shadowOf(activity).nextStartedActivity
        assertEquals(source.path, reload.getStringExtra("path"))
        assertTrue(reload.hasExtra("reload_offset"))
    }
    @Test fun `dirty source conflict retains editor text and offers explicit overwrite`() {
        open("before".toByteArray())
        replace("accepted")
        source.writeText("external change")
        menu.performIdentifierAction(R.id.viewer_save, 0)
        await { session.sourceConflict && (ShadowDialog.getLatestDialog() as? AlertDialog)?.isShowing == true }
        assertFalse(activity.isFinishing); assertEquals("accepted", editor.windowText)
        assertFalse(editor.editable)
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val choices = latest().listView
        val index = (0 until choices.adapter.count).first {
            choices.adapter.getItem(it).toString() == activity.getString(R.string.editor_overwrite_external)
        }
        choices.performItemClick(choices.adapter.getView(index, null, choices), index, index.toLong())
        await { !busy && latest().getButton(AlertDialog.BUTTON_POSITIVE).text == activity.getString(R.string.editor_overwrite_external) }
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { !busy && !session.sourceConflict }
        assertEquals("accepted", source.readText()); assertTrue(editor.editable)
        assertFalse(session.document.dirty)
    }

    @Test fun `rotation retains the visible dirty conflict window`() {
        open("before".toByteArray())
        replace("accepted")
        source.writeText("external change")
        menu.performIdentifierAction(R.id.viewer_save, 0)
        await { session.sourceConflict && (ShadowDialog.getLatestDialog() as? AlertDialog)?.isShowing == true }
        latest().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        controller.recreate().visible()
        await { !busy && editor.windowText == "accepted" }
        assertTrue(session.sourceConflict); assertTrue(session.document.dirty)
        assertFalse(editor.editable)
    }

    private fun encodingPreview(name: String?) : AlertDialog {
        assertTrue(menu.performIdentifierAction(R.id.viewer_encoding, 0))
        val dialog = latest()
        val spinner = views(dialog.window!!.decorView).filterIsInstance<Spinner>().single()
        val index = if (name == null) 0 else (1 until spinner.count).first { spinner.getItemAtPosition(it).toString() == name }
        spinner.setSelection(index)
        shadowOf(Looper.getMainLooper()).idle()
        // Wait for the exact queued preview after the selection listener has run.
        kotlinx.coroutines.runBlocking { session.work { Unit }.await() }
        shadowOf(Looper.getMainLooper()).idle()
        return dialog
    }
    private fun reopen(name: String?) {
        encodingPreview(name).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val next = shadowOf(activity).nextStartedActivity
        assertNotNull(next)
        controller.pause().stop().destroy()
        create(next)
    }
    private fun chooseName(name: String) {
        val dialog = latest()
        views(dialog.window!!.decorView).filterIsInstance<EditText>().single().setText(name)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
    }
    private fun chooseDirectory(destination: File, scheme: String = "file") {
        val started = shadowOf(activity).nextStartedActivityForResult
        assertEquals(PickerActivity::class.java.name, started.intent.component!!.className)
        shadowOf(activity).receiveResult(started.intent, Activity.RESULT_OK, Intent()
            .putExtra(PickerActivity.EXTRA_PICKED_SCHEME, scheme)
            .putExtra(PickerActivity.EXTRA_PICKED_PATH, destination.path))
    }
    private fun offerSaveAs() {
        assertTrue(menu.performIdentifierAction(R.id.viewer_save_as, 0))
        await { !busy && latest().findViewById<View>(android.R.id.button1) != null }
    }
    @Test fun `ordinary open is read only until Edit and has no separate large editor entry`() {
        open("hello".toByteArray(), false)
        assertFalse(editor.editable)
        assertTrue(editor.requestFocus())
        assertNull(editor.onCreateInputConnection(EditorInfo()))
        assertTrue(menu.performIdentifierAction(R.id.viewer_edit, 0)); assertTrue(editor.editable)
        val ime = activity.getSystemService(InputMethodManager::class.java)
        assertTrue(shadowOf(ime).isSoftInputVisible)
        assertNotNull(editor.onCreateInputConnection(EditorInfo()))
        assertFalse((0 until menu.size()).any { menu.getItem(it).title == activity.getString(R.string.editor_title) })
    }
    @Test fun `manual UTF16 without BOM is remembered and Auto clears the override`() {
        val bytes = "第一行\n第二行".toByteArray(Charsets.UTF_16LE)
        open(bytes, false); reopen("UTF-16LE")
        assertEquals("第一行\n第二行", editor.windowText)
        val file = XFile("file", source.path, false)
        assertEquals(Charsets.UTF_16LE, TextEncodingStore.get(activity, file))
        assertArrayEquals(bytes, source.readBytes())
        reopen(null)
        assertNull(TextEncodingStore.get(activity, file))
    }
    @Test fun `invalid explicit decoding cannot replace the currently open small document`() {
        open("hello".toByteArray(), false)
        val dialog = encodingPreview("UTF-16LE")
        assertFalse(dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
        assertEquals("hello", editor.windowText)
        assertEquals(Charsets.UTF_8, session.charset)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
    }
    @Test fun `cancelled encoding switch preserves unsaved edits and original bytes`() {
        open("original".toByteArray()); replace("unsaved")
        encodingPreview("UTF-8").getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        latest().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("unsaved", editor.windowText); assertTrue(session.document.dirty)
        assertEquals("original", source.readText())
    }
    @Test fun `saving manually restored text updates the undo baseline without rewriting`() {
        open("original".toByteArray())
        replace("temporary")
        replace("original")
        assertTrue(session.document.dirty)
        menu.performIdentifierAction(R.id.viewer_save, 0)
        await { !busy && !session.document.dirty }
        assertTrue(session.document.undo())
        assertTrue(session.document.dirty)
        assertTrue(session.document.redo())
        assertFalse(session.document.dirty)
    }

    @Test fun `UTF16 edits save in the remembered encoding`() {
        open("中文".toByteArray(Charsets.UTF_16LE), false); reopen("UTF-16LE")
        menu.performIdentifierAction(R.id.viewer_edit, 0); replace("中文!")
        menu.performIdentifierAction(R.id.viewer_save, 0)
        await { !busy && !session.document.dirty }
        assertArrayEquals("中文!".toByteArray(Charsets.UTF_16LE), source.readBytes())
    }
    @Test fun `save as preserves BOM selection and undo and subsequent saves target the adopted copy`() {
        val bom = byteArrayOf(-17, -69, -65)
        val original = bom + "original".toByteArray()
        open(original); replace("edited\r\n第二行")
        editor.selectRange(4, 8)
        offerSaveAs(); chooseName("copy.md")
        val destination = File(directory, "destination").apply { mkdirs() }
        chooseDirectory(destination)
        val copy = File(destination, "copy.md")
        await { !busy && activity.intent.getStringExtra("path") == copy.path }
        assertArrayEquals(original, source.readBytes())
        assertArrayEquals(bom + "edited\r\n第二行".toByteArray(), copy.readBytes())
        assertEquals(4L to 8L, editor.selectedBytes)
        assertTrue(session.document.canUndo)
        replace("new content")
        menu.performIdentifierAction(R.id.viewer_save, 0)
        await { !busy && !session.document.dirty }
        assertArrayEquals(bom + "new content".toByteArray(), copy.readBytes())
        assertArrayEquals(original, source.readBytes())
    }
    @Test fun `conversion consent changes the encoding only after successful save as`() {
        open("café".toByteArray(Charset.forName("windows-1252")))
        reopen("windows-1252")
        replace("café😀")
        menu.performIdentifierAction(R.id.viewer_save_as, 0)
        await { !busy && latest().getButton(AlertDialog.BUTTON_POSITIVE).text == activity.getString(R.string.viewer_save_as_utf8) }
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { !busy }
        latest().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(Charset.forName("windows-1252"), session.charset)
        assertTrue(session.document.dirty)
        menu.performIdentifierAction(R.id.viewer_save_as, 0)
        await { !busy && latest().getButton(AlertDialog.BUTTON_POSITIVE).text == activity.getString(R.string.viewer_save_as_utf8) }
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick(); await { !busy }
        chooseName("utf8.txt"); chooseDirectory(directory)
        val copy = File(directory, "utf8.txt")
        await { !busy && activity.intent.getStringExtra("path") == copy.path }
        assertArrayEquals("café😀".toByteArray(), copy.readBytes())
        assertEquals(Charsets.UTF_8, session.charset)
    }
    @Test fun `oversized Cut preserves the clipboard and selection while Delete remains one undoable operation`() {
        val value = "x".repeat(300000)
        open(value.toByteArray())
        val clipboard = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText(null, "sentinel"))
        editor.action(android.R.id.selectAll)
        val range = editor.selectedBytes
        editor.action(android.R.id.cut)
        await { !busy }
        assertEquals(range, editor.selectedBytes)
        assertEquals("sentinel", clipboard.primaryClip!!.getItemAt(0).text.toString())
        assertFalse(session.document.canUndo)
        editor.onKeyDown(android.view.KeyEvent.KEYCODE_DEL, android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DEL))
        await { !busy && session.document.size == 0L }
        assertEquals(value, source.readText())
        val undo = (0 until menu.size()).map { menu.getItem(it) }.single { it.title == activity.getString(R.string.editor_undo) }
        menu.performItemAction(undo, 0)
        await { !busy && session.document.size == value.length * 2L }
        assertFalse(session.document.canUndo)
    }
    @Test fun `oversized committed paste leaves the full selection and original text intact`() {
        open("original".toByteArray())
        editor.action(android.R.id.selectAll)
        val range = editor.selectedBytes
        editor.onCreateInputConnection(EditorInfo())!!.commitText("x".repeat(4194305), 1)
        await { !busy }
        assertEquals(range, editor.selectedBytes)
        assertEquals("original", editor.windowText)
        assertFalse(session.document.canUndo)
        assertEquals("original", source.readText()); assertTrue(editor.editable)
    }

    @Test fun `rotation retains a cross-window selection and a queued composed replacement restores a valid caret`() {
        val value = "line\n".repeat(20000)
        open(value.toByteArray())
        editor.action(android.R.id.selectAll)
        val range = editor.selectedBytes
        controller.recreate().visible(); await { !busy && session.initialized }
        assertEquals(range, editor.selectedBytes)
        val input = editor.onCreateInputConnection(EditorInfo())!!
        input.setComposingText("ni", 1); input.commitText("你", 1); editor.finishComposition()
        controller.recreate().visible()
        await { !busy && editor.windowText == "你" }
        assertEquals(2L, editor.caretByte)
        editor.onCreateInputConnection(EditorInfo())!!.commitText("好", 1); editor.finishComposition()
        await { ReflectionHelpers.getField<Int>(activity, "pending") == 0 && editor.windowText == "你好" }
        assertEquals(value, source.readText())
    }
    private fun selectionMenu(): MenuBuilder = MenuBuilder(activity).also { editor.onSelectionMenu!!.invoke(it) {} }
    private fun registerProcessor() {
        val info = android.content.pm.ResolveInfo().apply {
            activityInfo = android.content.pm.ActivityInfo().apply {
                packageName = "processor.test"; name = "processor.test.Process"; exported = true
                nonLocalizedLabel = "Process selection"
            }
        }
        shadowOf(activity.packageManager).addResolveInfoForIntent(Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain"), info)
    }
    @Test fun `selection sharing exports the actual text and processor output requires the captured revision`() {
        open("original".toByteArray()); editor.selectRange(0, 8)
        var actions = selectionMenu()
        actions.performIdentifierAction(R.id.editor_share_text, 0)
        await { !busy }
        val share = shadowOf(activity).nextStartedActivity.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals("orig", share.getStringExtra(Intent.EXTRA_TEXT))
        registerProcessor(); actions = selectionMenu()
        val processor = (0 until actions.size()).map { actions.getItem(it) }.single { it.groupId == R.id.editor_process_text }
        actions.performItemAction(processor, 0); await { !busy }
        val started = shadowOf(activity).nextStartedActivityForResult
        assertEquals("orig", started.intent.getStringExtra(Intent.EXTRA_PROCESS_TEXT))
        assertFalse(started.intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true))
        shadowOf(activity).receiveResult(started.intent, Activity.RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, "NEW"))
        await { !busy && editor.windowText == "NEWinal" }
        editor.selectRange(0, 6); actions = selectionMenu()
        actions.performItemAction((0 until actions.size()).map { actions.getItem(it) }.single { it.groupId == R.id.editor_process_text }, 0)
        await { !busy }
        val stale = shadowOf(activity).nextStartedActivityForResult
        replace("changed")
        shadowOf(activity).receiveResult(stale.intent, Activity.RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, "STALE"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("changed", editor.windowText)
        assertEquals("original", source.readText())
    }

    @Test fun `cancelling directory selection retains the document and original file`() {
        open("original".toByteArray()); replace("unsaved")
        offerSaveAs(); chooseName("cancel.txt")
        val started = shadowOf(activity).nextStartedActivityForResult
        shadowOf(activity).receiveResult(started.intent, Activity.RESULT_CANCELED, null)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(source.path, activity.intent.getStringExtra("path"))
        assertEquals("unsaved", editor.windowText); assertTrue(session.document.dirty)
        assertEquals("original", source.readText()); assertFalse(File(directory, "cancel.txt").exists())
    }
}
