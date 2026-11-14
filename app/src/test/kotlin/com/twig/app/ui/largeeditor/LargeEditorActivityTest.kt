package com.twig.app.ui.largeeditor

import androidx.appcompat.app.AlertDialog
import android.content.DialogInterface
import android.view.View
import org.robolectric.shadows.ShadowDialog
import android.content.Intent
import android.os.Looper
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import androidx.test.core.app.ApplicationProvider
import com.twig.app.R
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
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class LargeEditorActivityTest {
    private lateinit var file: File
    private lateinit var controller: ActivityController<LargeEditorActivity>
    private val activity get() = controller.get()
    @Before fun setup() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        file = File(context.cacheDir, "large-editor-test-${UUID.randomUUID()}.txt")
        file.writeText("hello\n")
        val intent = Intent(context, LargeEditorActivity::class.java).putExtra("scheme", "file")
            .putExtra("path", file.path).putExtra("name", file.name).putExtra("edit", true)
        controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        await { activity.editor.windowEnd == file.length() * 2 }
    }
    @After fun cleanup() { controller.pause().stop().destroy(); file.delete() }
    private fun await(condition: () -> Boolean) {
        repeat(600) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(5)
        }
        assertTrue("Asynchronous editor work did not finish", condition())
    }
    private fun buttons(group: ViewGroup): List<Button> = (0 until group.childCount).flatMap { n ->
        val view = group.getChildAt(n)
        when (view) { is Button -> listOf(view); is ViewGroup -> buttons(view); else -> emptyList() }
    }
    private fun views(group: ViewGroup): List<View> = (0 until group.childCount).flatMap { n ->
        val view = group.getChildAt(n)
        listOf(view) + if (view is ViewGroup) views(view) else emptyList()
    }
    private fun menu(label: Int) {
        val toolbar = views(activity.window.decorView as ViewGroup).filterIsInstance<androidx.appcompat.widget.Toolbar>().single()
        val item = (0 until toolbar.menu.size()).map { toolbar.menu.getItem(it) }.single { it.title == activity.getString(label) }
        (toolbar.menu as androidx.appcompat.view.menu.MenuBuilder).performItemAction(item, 0)
    }
    private fun replacementPreview(): AlertDialog {
        menu(R.string.large_editor_replace_all)
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val fields = views(dialog.window!!.decorView as ViewGroup).filterIsInstance<android.widget.EditText>()
        fields[0].setText("l"); fields[1].setText("中文😀")
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        await {
            val latest = ShadowDialog.getLatestDialog()
            latest !== dialog && latest?.isShowing == true &&
                (latest as? AlertDialog)?.getButton(DialogInterface.BUTTON_POSITIVE)?.text == activity.getString(R.string.large_editor_replace_all)
        }
        return ShadowDialog.getLatestDialog() as AlertDialog
    }
    @Test fun `replace preview is non destructive and confirmation is one undoable edit`() {
        val preview = replacementPreview()
        assertEquals("hello\n", activity.editor.windowText); assertEquals("hello\n", file.readText())
        preview.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        await { activity.editor.windowText == "he中文😀中文😀o\n" }
        assertEquals("hello\n", file.readText())
        menu(R.string.large_editor_undo)
        await { activity.editor.windowText == "hello\n" }
        menu(R.string.large_editor_redo)
        await { activity.editor.windowText == "he中文😀中文😀o\n" }
    }
    @Test fun `dismissing replacement preview preserves document and selected scope`() {
        val input = activity.editor.onCreateInputConnection(EditorInfo())!!
        input.setSelection(2, 3)
        val preview = replacementPreview()
        preview.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("hello\n", activity.editor.windowText)
        assertEquals("hello\n", file.readText())
        val second = replacementPreview()
        second.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        await { activity.editor.windowText == "he中文😀lo\n" }
    }

    private fun searchButton(label: Int) = buttons(activity.window.decorView as ViewGroup)
        .single { it.contentDescription == activity.getString(label) }.performClick()
    @Test fun `find directions wrap and replacing one match is undoable without saving`() {
        menu(R.string.large_editor_search)
        activity.findField.setText("l")
        searchButton(R.string.large_editor_find_next)
        await { activity.editor.currentSearchMatch == (4L to 6L) }
        assertNull(activity.editor.selectedBytes)
        assertTrue(activity.editor.selectionHandles().isEmpty())
        val searchGeneration = activity.editor.generation
        searchButton(R.string.large_editor_find_next)
        await { activity.editor.currentSearchMatch == (6L to 8L) }
        assertEquals("Visible next hit must reuse the loaded window", searchGeneration, activity.editor.generation)
        assertNull(activity.editor.selectedBytes)
        assertTrue(activity.editor.selectionHandles().isEmpty())
        searchButton(R.string.large_editor_find_previous)
        await { activity.editor.currentSearchMatch == (4L to 6L) }
        assertNull(activity.editor.selectedBytes)
        assertTrue(activity.editor.selectionHandles().isEmpty())
        activity.replaceField.setText("中文😀")
        val generation = activity.editor.generation
        searchButton(R.string.large_editor_replace_one)
        await { activity.editor.windowText == "he中文😀lo\n" }
        assertEquals("hello\n", file.readText())
        await { activity.editor.currentSearchMatch == (12L to 14L) }
        assertEquals("Replacement and next hit must install only one window", generation + 1, activity.editor.generation)
        assertNull(activity.editor.selectedBytes)
        assertTrue(activity.editor.selectionHandles().isEmpty())
        menu(R.string.large_editor_undo)
        await { activity.editor.windowText == "hello\n" }
    }
    @Test fun `replacement growing beyond loaded window still reveals the next hit`() {
        menu(R.string.large_editor_search)
        activity.findField.setText("l")
        searchButton(R.string.large_editor_find_next)
        await { activity.editor.currentSearchMatch == (4L to 6L) }
        activity.replaceField.setText("x".repeat(9000))
        searchButton(R.string.large_editor_replace_one)
        await { activity.editor.currentSearchMatch == (18004L to 18006L) }
        assertTrue(activity.editor.windowStart <= 18004L)
        assertTrue(activity.editor.windowEnd >= 18006L)
        assertEquals("hello\n", file.readText())
    }

    @Test fun `search panel persists query on rotation and old window buttons are removed`() {
        assertTrue(views(activity.window.decorView as ViewGroup).none { it is android.widget.SeekBar })
        assertTrue(buttons(activity.window.decorView as ViewGroup).none { it.text == activity.getString(R.string.large_editor_previous) })
        menu(R.string.large_editor_search); activity.findField.setText("hello"); activity.replaceField.setText("world")
        controller.recreate()
        await { activity.findField.text.toString() == "hello" }
        assertEquals("world", activity.replaceField.text.toString())
        assertEquals(View.VISIBLE, activity.findField.visibility)
        assertEquals("hello\n", file.readText())
    }

    @Test fun `explicit replacement offers confirmation and cancel preserves original`() {
        val connection = activity.editor.onCreateInputConnection(EditorInfo())!!
        connection.setSelection(0, 0); connection.commitText("x", 1)
        fun save() = menu(R.string.large_editor_replace)
        save()
        await { ShadowDialog.getLatestDialog()?.isShowing == true }
        val first = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(first.getButton(DialogInterface.BUTTON_NEUTRAL)?.visibility != View.VISIBLE)
        first.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        assertEquals("hello\n", file.readText())
        save()
        await { ShadowDialog.getLatestDialog()?.isShowing == true }
        val second = ShadowDialog.getLatestDialog() as AlertDialog
        second.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        await { file.readText() == "xhello\n" }
    }

    @Test fun `Activity recreation keeps queued edits without saving the original`() {
        val connection = activity.editor.onCreateInputConnection(EditorInfo())!!
        connection.setSelection(6, 6); connection.commitText("中文😀", 1)
        activity.editor.finishComposition()
        await { activity.editor.windowEnd > file.length() }
        controller.recreate()
        await { activity.editor.windowEnd == "hello\n中文😀".toByteArray(Charsets.UTF_16LE).size.toLong() }
        assertEquals("hello\n", file.readText())
        assertTrue(activity.editor.editable)
    }
    @Test fun `saving immediately after input includes the pending commit`() {
        val connection = activity.editor.onCreateInputConnection(EditorInfo())!!
        connection.setSelection(6, 6); connection.commitText("tail", 1)
        menu(R.string.viewer_save)
        await { file.readText() == "hello\ntail" }
        assertEquals("hello\ntail", file.readText())
    }
}
