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
    private val toolbar get() = views(activity.window.decorView as ViewGroup)
        .filterIsInstance<androidx.appcompat.widget.Toolbar>().single()
    private fun menuItem(label: Int) = (0 until toolbar.menu.size()).map { toolbar.menu.getItem(it) }
        .single { it.title == activity.getString(label) }
    private fun menu(label: Int) {
        (toolbar.menu as androidx.appcompat.view.menu.MenuBuilder).performItemAction(menuItem(label), 0)
    }
    private fun toolbarButton(label: Int) = views(toolbar)
        .filterIsInstance<androidx.appcompat.view.menu.ActionMenuItemView>()
        .single { it.itemData == menuItem(label) }
    private fun quickButton(label: Int) = views(activity.window.decorView as ViewGroup)
        .filterIsInstance<android.widget.ImageButton>()
        .single { it.contentDescription == activity.getString(label) }

    private fun clickFocusedQuickButton(label: Int) {
        val button = quickButton(label)
        button.isFocusableInTouchMode = true
        assertTrue(button.requestFocus())
        assertTrue(button.performClick())
    }

    @Test fun clipboardCommandsUseTheLogicalLineAtACollapsedCaret() {
        val editor = activity.editor
        val input = editor.onCreateInputConnection(EditorInfo())!!
        val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
        fun copied() = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
        val original = "first\r\n中😀\r\nlast"
        editor.selectRange(0, editor.documentSize)
        input.commitText(original, 1)
        await { editor.isEnabled && editor.windowText == original }

        val caret = "first\r\n中".length * 2L
        editor.selectRange(caret, caret)
        clickFocusedQuickButton(android.R.string.copy)
        await { editor.isEnabled && copied() == "中😀\r\n" }
        assertEquals(caret, editor.caretByte)
        assertTrue(editor.hasFocus())

        assertTrue(input.performContextMenuAction(android.R.id.cut))
        await { editor.isEnabled && editor.windowText == "first\r\nlast" }
        assertEquals("中😀\r\n", copied())

        editor.selectRange(editor.documentSize, editor.documentSize)
        clickFocusedQuickButton(android.R.string.cut)
        await { editor.isEnabled && editor.windowText == "first" }
        assertEquals("last", copied())
        assertTrue(editor.hasFocus())
        menu(R.string.editor_undo)
        await { editor.isEnabled && editor.windowText == "first\r\nlast" }

        editor.selectRange(2, 6)
        quickButton(android.R.string.copy).performClick()
        await { editor.isEnabled && copied() == "ir" }
    }

    @Test fun `whole line paste inserts above the caret and selection paste replaces text`() {
        val editor = activity.editor
        val original = "one\nlast"
        editor.selectRange(0, editor.documentSize)
        assertTrue(editor.onCreateInputConnection(EditorInfo())!!.commitText(original, 1))
        await { editor.isEnabled && editor.windowText == original }
        val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
        fun copyAt(caret: Long, text: String) {
            editor.selectRange(caret, caret)
            quickButton(android.R.string.copy).performClick()
            await { editor.isEnabled && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == text }
        }

        copyAt(2, "one\n")
        val caretInLast = "one\nla".length * 2L
        editor.selectRange(caretInLast, caretInLast)
        clickFocusedQuickButton(android.R.string.paste)
        await { editor.isEnabled && editor.windowText == "one\none\nlast" }
        assertEquals(caretInLast + "one\n".length * 2L, editor.caretByte)
        assertTrue(editor.hasFocus())

        copyAt(editor.documentSize, "last")
        editor.selectRange(2, 2)
        quickButton(android.R.string.paste).performClick()
        await { editor.isEnabled && editor.windowText == "last\none\none\nlast" }
        assertEquals("last\n".length * 2L + 2L, editor.caretByte)

        val startOfOne = "last\n".length * 2L
        editor.selectRange(startOfOne, startOfOne + 6)
        quickButton(android.R.string.paste).performClick()
        await { editor.isEnabled && editor.windowText == "last\nlast\none\nlast" }
    }

    @Test fun quickKeysFollowEditorColorsWithoutResettingModifiers() {
        val pager = views(activity.window.decorView as ViewGroup)
            .filterIsInstance<androidx.viewpager2.widget.ViewPager2>().single()
        val shift = buttons(pager).single { it.text == "SHIFT" }
        shift.performClick()
        val saved = com.twig.app.Prefs.codeTheme(activity)
        try {
            val schemes = com.twig.app.ui.CodeHighlighter.THEMES
            for (name in listOf("Monokai", "GitHub Light")) {
                menu(R.string.viewer_theme)
                val list = (ShadowDialog.getLatestDialog() as AlertDialog).listView
                val index = schemes.indexOfFirst { it.name == name }
                list.performItemClick(null, index + 1, index + 1L)
                val colors = schemes[index]
                assertEquals(androidx.core.graphics.ColorUtils.blendARGB(colors.bg, colors.fg, 0.10f),
                    (pager.background as android.graphics.drawable.ColorDrawable).color)
                assertTrue(shift.isSelected)
                assertEquals(colors.fg, shift.currentTextColor)
                pager.setCurrentItem(1, false)
                await { buttons(pager).any { it.text == "{}" } }
                assertEquals(colors.fg, buttons(pager).single { it.text == "{}" }.currentTextColor)
                pager.setCurrentItem(0, false)
            }
        } finally {
            com.twig.app.Prefs.setCodeTheme(activity, saved)
        }
    }

    @Test fun quickNavigationAndPairedSymbols() {
        val editor = activity.editor
        val input = editor.onCreateInputConnection(EditorInfo())!!
        val pager = views(activity.window.decorView as ViewGroup)
            .filterIsInstance<androidx.viewpager2.widget.ViewPager2>().single()
        fun key(label: String) = buttons(pager).single { it.text.toString() == label }
        key("END").performClick()
        await { editor.isEnabled && editor.caretByte == 10L }
        key("SHIFT").performClick()
        key("HOME").performClick()
        await { editor.isEnabled && editor.selectedBytes == (0L to 10L) }
        key("▶").performClick()
        assertEquals(2L to 10L, editor.selectedBytes)
        assertTrue(key("SHIFT").isSelected)
        key("SHIFT").performClick()
        key("CTRL").performClick()
        key("END").performClick()
        await { editor.isEnabled && editor.caretByte == 12L }
        key("HOME").performClick()
        await { editor.isEnabled && editor.caretByte == 0L }
        assertTrue(key("CTRL").isSelected)
        key("CTRL").performClick()
        key("▶").performClick()
        assertEquals(2L, editor.caretByte)
        assertTrue(editor.selectedBytes == null)
        pager.setCurrentItem(1, false)
        await { buttons(pager).any { it.text == "{}" } }
        editor.quickModifiers = android.view.KeyEvent.META_SHIFT_ON
        assertEquals("@", key("@").text.toString())
        assertTrue(key("{").performLongClick())
        await { editor.isEnabled && editor.windowText == "h{}ello\n" }
        editor.quickModifiers = 0
        assertEquals(4L, editor.caretByte)
        assertTrue(key("[]").performLongClick())

        await { editor.isEnabled && editor.windowText == "h{[}ello\n" }
        assertEquals(6L, editor.caretByte)
        assertEquals(editor.windowText, input.getExtractedText(null, 0)?.text?.toString())
    }

    @Test fun quickActionsToggleAndFollowTheCopiedLine() {
        val copy = quickButton(R.string.editor_copy_down)
        val undo = toolbarButton(R.string.editor_undo)
        val redo = toolbarButton(R.string.editor_redo)
        assertFalse(undo.isEnabled)
        assertFalse(redo.isEnabled)
        assertTrue(menuItem(R.string.editor_undo).icon!!.alpha < 255)
        assertTrue(menuItem(R.string.editor_redo).icon!!.alpha < 255)
        assertTrue(copy.isShown)
        val toggle = quickButton(R.string.editor_actions)
        toggle.performClick()
        assertFalse(copy.isShown)
        assertTrue(undo.isShown)
        assertTrue(redo.isShown)
        assertTrue(toggle.isShown)
        toggle.performClick()
        assertTrue(copy.isShown)
        copy.isFocusableInTouchMode = true
        assertTrue(copy.requestFocus())
        copy.performClick()
        await { activity.editor.windowText == "hello\nhello\n" }
        assertTrue(activity.editor.hasFocus())
        assertEquals(12L, activity.editor.caretByte)
        assertTrue(undo.isEnabled)
        assertFalse(redo.isEnabled)
        quickButton(R.string.editor_tab).performClick()
        await { activity.editor.windowText == "hello\n\thello\n" }
        val move = quickButton(R.string.editor_move_up)
        move.isFocusableInTouchMode = true
        assertTrue(move.requestFocus())
        move.performClick()
        await { activity.editor.windowText == "\thello\nhello\n" }
        assertTrue(activity.editor.hasFocus())
        assertEquals(2L, activity.editor.caretByte)
        undo.performClick()
        await { activity.editor.windowText == "hello\n\thello\n" }
        assertTrue(redo.isEnabled)
        redo.performClick()
        await { activity.editor.windowText == "\thello\nhello\n" }
        assertFalse(redo.isEnabled)
        menu(R.string.editor_search)
        assertFalse(copy.isShown)
        assertFalse(toggle.isShown)
    }

    @Test fun `typing after undo clears redo in the toolbar`() {
        val undo = toolbarButton(R.string.editor_undo)
        val redo = toolbarButton(R.string.editor_redo)
        activity.editor.onCreateInputConnection(EditorInfo())!!.commitText("A", 1)
        await { undo.isEnabled }
        undo.performClick()
        await { redo.isEnabled }
        assertFalse(undo.isEnabled)
        activity.editor.onCreateInputConnection(EditorInfo())!!.commitText("B", 1)
        await { undo.isEnabled && !redo.isEnabled }
        assertEquals("Bhello\n", activity.editor.windowText)
    }

    @Test fun `quick tab and history follow an edit without resetting the viewport`() {
        val editor = activity.editor
        val tab = quickButton(R.string.editor_tab)
        val undo = toolbarButton(R.string.editor_undo)
        val redo = toolbarButton(R.string.editor_redo)
        val rows = "row\n".repeat(80)
        editor.onCreateInputConnection(EditorInfo())!!.commitText(rows, 1)
        assertTrue(editor.finishComposition())
        editor.layout(0, 0, 480, 300)
        val caret = 40 * "row\n".length * 2L
        editor.revealSearchMatch(caret, caret)
        editor.clearSearchHighlights()
        editor.selectRange(caret, caret + 2)
        val bitmap = android.graphics.Bitmap.createBitmap(480, 300, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            val canvas = android.graphics.Canvas(bitmap)
            editor.draw(canvas)
            val top = editor.viewportByte
            assertTrue(top > 0)
            tab.isFocusableInTouchMode = true
            assertTrue(tab.requestFocus())
            tab.performClick()
            await { editor.caretByte == caret + 2 && !editor.hasSelection }
            editor.draw(canvas)
            assertEquals(top, editor.viewportByte)
            assertTrue(editor.hasFocus())
            assertEquals("\tow\n", editor.windowText.substring((caret / 2).toInt(), (caret / 2).toInt() + 4))

            undo.isFocusableInTouchMode = true
            assertTrue(undo.requestFocus())
            undo.performClick()
            await { redo.isEnabled && editor.windowText == rows + "hello\n" }
            editor.draw(canvas)
            assertEquals(top, editor.viewportByte)
            assertEquals(caret, editor.caretByte)
            assertTrue(editor.hasFocus())

            editor.scrollViewport(0f, -100_000f)
            editor.draw(canvas)
            assertEquals(0L, editor.viewportByte)
            redo.performClick()
            await { !redo.isEnabled && editor.windowText[(caret / 2).toInt()] == '\t' }
            editor.draw(canvas)
            assertTrue(editor.viewportByte > 0)
            assertEquals(caret, editor.caretByte)
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun `clipboard and line actions keep the scrolled viewport`() {
        val editor = activity.editor
        val rows = "row\n".repeat(80)
        val input = editor.onCreateInputConnection(EditorInfo())!!
        input.commitText(rows, 1)
        assertTrue(editor.finishComposition())
        editor.layout(0, 0, 480, 300)
        val lineStart = 40 * "row\n".length * 2L
        val caret = lineStart + 2
        editor.revealSearchMatch(caret, caret)
        editor.scrollViewport(0f, 90f)
        editor.clearSearchHighlights()
        editor.selectRange(caret, caret)
        val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText(null, "!\n"))
        val bitmap = android.graphics.Bitmap.createBitmap(480, 300, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            val canvas = android.graphics.Canvas(bitmap)
            editor.draw(canvas)
            val top = editor.viewportByte
            assertTrue(top > 0)

            quickButton(android.R.string.paste).performClick()
            val index = (caret / 2).toInt()
            await { editor.windowText == rows.substring(0, index) + "!\n" + rows.substring(index) + "hello\n" }
            editor.draw(canvas)
            assertEquals(top, editor.viewportByte)
            assertEquals(caret, editor.caretByte)

            quickButton(android.R.string.cut).performClick()
            await { editor.windowText == "row\n".repeat(40) + "ow\n" + "row\n".repeat(39) + "hello\n" }
            editor.draw(canvas)
            assertEquals(top, editor.viewportByte)
            assertEquals(lineStart, editor.caretByte)

            quickButton(R.string.editor_copy_down).performClick()
            await { editor.windowText == "row\n".repeat(40) + "ow\now\n" + "row\n".repeat(39) + "hello\n" }
            editor.draw(canvas)
            assertEquals(top, editor.viewportByte)
            assertEquals(lineStart + 6, editor.caretByte)

            quickButton(R.string.editor_move_down).performClick()
            await { editor.windowText == "row\n".repeat(40) + "ow\nrow\now\n" + "row\n".repeat(38) + "hello\n" }
            editor.draw(canvas)
            assertEquals(top, editor.viewportByte)
            assertEquals(lineStart + 14, editor.caretByte)
            assertEquals(editor.windowText, input.getExtractedText(null, 0)?.text?.toString())
        } finally {
            bitmap.recycle()
        }
    }

    private fun replacementPreview(): AlertDialog {
        if (!activity.findField.isShown) menu(R.string.editor_search)
        activity.findField.setText("l"); activity.replaceField.setText("中文😀")
        searchButton(R.string.editor_replace_all)
        await {
            val latest = ShadowDialog.getLatestDialog()
            latest?.isShowing == true &&
                (latest as? AlertDialog)?.getButton(DialogInterface.BUTTON_POSITIVE)?.text == activity.getString(R.string.editor_replace_all)
        }
        return ShadowDialog.getLatestDialog() as AlertDialog
    }
    @Test fun `replace preview is non destructive and confirmation is one undoable edit`() {
        val preview = replacementPreview()
        assertEquals("hello\n", activity.editor.windowText); assertEquals("hello\n", file.readText())
        preview.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        await { activity.editor.windowText == "he中文😀中文😀o\n" }
        assertEquals("hello\n", file.readText())
        menu(R.string.editor_undo)
        await { activity.editor.windowText == "hello\n" }
        menu(R.string.editor_redo)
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
    private fun selectionToggle() = buttons(activity.window.decorView as ViewGroup)
        .single { it.contentDescription == activity.getString(R.string.editor_find_in_selection) } as android.widget.CheckBox
    private fun selectionScope(enabled: Boolean) {
        val toggle = selectionToggle()
        if (enabled && toggle.isChecked && activity.editor.selectedBytes != null) toggle.performClick()
        if (toggle.isChecked != enabled) {
            assertTrue(toggle.isEnabled)
            toggle.performClick()
        }
        assertEquals(enabled, toggle.isChecked)
    }

    private fun caseToggle() = buttons(activity.window.decorView as ViewGroup)
        .single { it.contentDescription == activity.getString(R.string.editor_match_case) } as android.widget.CheckBox

    @Test fun `case toggle controls find single replacement and replace all`() {
        menu(R.string.editor_search)
        assertTrue(caseToggle().isChecked)
        activity.findField.setText("L")
        searchButton(R.string.editor_find_next)
        await { activity.editor.isEnabled }
        assertNull(activity.editor.currentSearchMatch)
        caseToggle().performClick()
        assertFalse(caseToggle().isChecked)
        searchButton(R.string.editor_find_next)
        await { activity.editor.currentSearchMatch == (4L to 6L) }
        caseToggle().performClick()
        assertNull(activity.editor.currentSearchMatch)
        searchButton(R.string.editor_find_next)
        await { activity.editor.isEnabled }
        assertNull(activity.editor.currentSearchMatch)
        caseToggle().performClick()
        searchButton(R.string.editor_find_next)
        await { activity.editor.currentSearchMatch == (4L to 6L) }
        activity.replaceField.setText("L")
        searchButton(R.string.editor_replace_one)
        await { activity.editor.windowText == "heLlo\n" && activity.editor.currentSearchMatch == (6L to 8L) }
        activity.replaceField.setText("X")
        confirmReplaceAll()
        await { activity.editor.windowText == "heXXo\n" }
        assertEquals("hello\n", file.readText())
    }

    @Test fun `case toggle persists on rotation and back closes search without a close button`() {
        menu(R.string.editor_search)
        caseToggle().performClick()
        activity.findField.setText("HELLO")
        controller.recreate()
        await { activity.findField.text.toString() == "HELLO" && activity.editor.isEnabled }
        assertFalse(caseToggle().isChecked)
        assertTrue(buttons(activity.window.decorView as ViewGroup).none { it.text == "×" })
        searchButton(R.string.editor_find_next)
        await { activity.editor.currentSearchMatch == (0L to 10L) }
        activity.onBackPressed()
        assertFalse(activity.findField.isShown)
        assertFalse(activity.isFinishing)
    }

    @Test fun `toolbar has no duplicate replace all and scope can override selected text`() {
        val toolbar = views(activity.window.decorView as ViewGroup).filterIsInstance<androidx.appcompat.widget.Toolbar>().single()
        assertTrue((0 until toolbar.menu.size()).none { toolbar.menu.getItem(it).title == activity.getString(R.string.editor_replace_all) })
        activity.editor.selectRange(4, 6)
        menu(R.string.editor_search)
        selectionScope(false)
        val preview = replacementPreview()
        preview.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        await { activity.editor.windowText == "he中文😀中文😀o\n" }
    }

    @Test fun `selection search stays bounded after find clears selection and rotation`() {
        activity.editor.selectRange(4, 6)
        menu(R.string.editor_search)
        activity.findField.setText("l")
        searchButton(R.string.editor_find_next)
        await { activity.editor.currentSearchMatch == (4L to 6L) }
        assertNull(activity.editor.selectedBytes)
        assertTrue(selectionToggle().isChecked)
        controller.recreate()
        await { activity.findField.text.toString() == "l" && activity.editor.isEnabled }
        assertTrue(selectionToggle().isChecked)
        searchButton(R.string.editor_find_next)
        await { activity.editor.currentSearchMatch == (4L to 6L) }
        activity.replaceField.setText("x")
        searchButton(R.string.editor_replace_all)
        await { (ShadowDialog.getLatestDialog() as? AlertDialog)?.getButton(DialogInterface.BUTTON_POSITIVE)?.text == activity.getString(R.string.editor_replace_all) }
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        await { activity.editor.windowText == "hexlo\n" }
    }

    private fun confirmReplaceAll() {
        searchButton(R.string.editor_replace_all)
        await {
            (ShadowDialog.getLatestDialog() as? AlertDialog)?.getButton(DialogInterface.BUTTON_POSITIVE)?.text ==
                activity.getString(R.string.editor_replace_all)
        }
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
    }

    @Test fun `document cut before captured search range shifts bounds and clears old match`() {
        activity.editor.selectRange(4, 8)
        menu(R.string.editor_search)
        activity.findField.setText("l")
        searchButton(R.string.editor_find_next)
        await { activity.editor.currentSearchMatch == (4L to 6L) }
        activity.editor.onDocumentAction!!.invoke(android.R.id.cut, 0L to 4L, null)
        await { activity.editor.windowText == "llo\n" && activity.editor.isEnabled }
        assertNull(activity.editor.currentSearchMatch)
        assertTrue(selectionToggle().isChecked)
        searchButton(R.string.editor_find_next)
        await { activity.editor.currentSearchMatch == (0L to 2L) }
        activity.replaceField.setText("x")
        confirmReplaceAll()
        await { activity.editor.windowText == "xxo\n" }
        assertEquals("hello\n", file.readText())
    }

    @Test fun `document paste inside captured search range includes inserted text and original tail`() {
        activity.editor.selectRange(4, 8)
        menu(R.string.editor_search)
        activity.findField.setText("l")
        searchButton(R.string.editor_find_next)
        await { activity.editor.currentSearchMatch == (4L to 6L) }
        activity.editor.onDocumentAction!!.invoke(android.R.id.paste, 6L to 6L, "l")
        await { activity.editor.windowText == "helllo\n" && activity.editor.isEnabled }
        assertNull(activity.editor.currentSearchMatch)
        searchButton(R.string.editor_find_next)
        await { activity.editor.currentSearchMatch == (8L to 10L) }
        activity.replaceField.setText("x")
        confirmReplaceAll()
        await { activity.editor.windowText == "hexxxo\n" }
    }

    @Test fun `cross window document replacement retains captured search bounds`() {
        val intent = Intent(activity.intent)
        controller.pause().stop().destroy()
        file.writeText("a".repeat(10000) + "llo\n")
        controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        await { activity.editor.windowEnd > 0 && activity.editor.isEnabled }
        activity.editor.selectRange(0, 20004)
        menu(R.string.editor_search)
        activity.findField.setText("l")
        searchButton(R.string.editor_find_next)
        await { activity.editor.currentSearchMatch == (20000L to 20002L) }
        assertTrue(activity.editor.windowStart > 0)
        // Delete a selection that starts outside the loaded window and ends inside
        // the captured search range, leaving both original matches in that range.
        activity.editor.onDocumentAction!!.invoke(LargeTextView.REPLACE_SELECTION, 0L to 20000L, "")
        await { activity.editor.windowText == "llo\n" && activity.editor.isEnabled }
        assertNull(activity.editor.currentSearchMatch)
        activity.replaceField.setText("x")
        confirmReplaceAll()
        await { activity.editor.windowText == "xxo\n" }
    }

    @Test fun `selection range grows with single replacement before replacing all`() {
        activity.editor.selectRange(4, 6)
        menu(R.string.editor_search)
        activity.findField.setText("l")
        searchButton(R.string.editor_find_next)
        await { activity.editor.currentSearchMatch == (4L to 6L) }
        activity.replaceField.setText("lll")
        searchButton(R.string.editor_replace_one)
        await { activity.editor.windowText == "hellllo\n" && activity.editor.currentSearchMatch == (4L to 6L) }
        activity.replaceField.setText("x")
        searchButton(R.string.editor_replace_all)
        await { (ShadowDialog.getLatestDialog() as? AlertDialog)?.getButton(DialogInterface.BUTTON_POSITIVE)?.text == activity.getString(R.string.editor_replace_all) }
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        await { activity.editor.windowText == "hexxxlo\n" }
    }

    @Test fun `unchecked selection toggle searches the entire file beyond loaded text`() {
        val intent = Intent(activity.intent)
        controller.pause().stop().destroy()
        file.writeText("a".repeat(10000) + "TAIL")
        controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        await { activity.editor.windowEnd > 0 && activity.editor.isEnabled }
        assertTrue(activity.editor.windowEnd < file.length() * 2)
        menu(R.string.editor_search)
        assertFalse(selectionToggle().isChecked)
        assertFalse(selectionToggle().isEnabled)
        activity.findField.setText("TAIL")
        searchButton(R.string.editor_find_next)
        await { activity.editor.currentSearchMatch == (20000L to 20008L) }
    }

    @Test fun `cross line regex is disabled only for ranges over the limit`() {
        val intent = Intent(activity.intent)
        controller.pause().stop().destroy()
        // Small source files use a UTF-16 editing document: 131073 ASCII characters
        // exceed the regex byte limit even though the original UTF-8 file does not.
        file.writeText("a".repeat(131073))
        controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        await { activity.editor.windowEnd > 0 && activity.editor.isEnabled }
        menu(R.string.editor_search)
        fun regexItem(): android.view.MenuItem {
            searchButton(R.string.editor_search_mode)
            return org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu().menu.getItem(2)
        }
        val unavailable = regexItem()
        assertFalse(unavailable.isEnabled)
        assertEquals(activity.getString(R.string.editor_regex_range_unavailable), unavailable.title)
        org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu().dismiss()

        // The exact limit is allowed; the next UTF-16 character is not.
        activity.editor.selectRange(0, 262144)
        selectionScope(true)
        assertTrue(regexItem().isEnabled)
        org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu().dismiss()
        activity.editor.selectRange(0, 262146)
        selectionScope(true)
        assertFalse(regexItem().isEnabled)
        org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu().dismiss()

        activity.editor.selectRange(0, 10)
        selectionScope(true)
        assertTrue(regexItem().isEnabled)
        val modes = org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu()
        modes.menu.performIdentifierAction(2, 0)
        selectionScope(false)
        assertNotNull(activity.findField.error)
        assertFalse(regexItem().isEnabled)
        org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu().dismiss()
        selectionScope(true)
        assertNull(activity.findField.error)

        // Other matching modes still allow the entire document.
        searchButton(R.string.editor_search_mode)
        org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu().menu.performIdentifierAction(0, 0)
        selectionScope(false)
    }

    @Test fun `cross line regex on a small file keeps the entire file scope`() {
        menu(R.string.editor_search)
        searchButton(R.string.editor_search_mode)
        val popup = org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu()
        assertTrue(popup.menu.getItem(2).isEnabled)
        popup.menu.performIdentifierAction(2, 0)
        assertFalse(selectionToggle().isChecked)
    }

    @Test fun `find directions wrap and replacing one match is undoable without saving`() {
        menu(R.string.editor_search)
        activity.findField.setText("l")
        searchButton(R.string.editor_find_next)
        await { activity.editor.currentSearchMatch == (4L to 6L) }
        assertNull(activity.editor.selectedBytes)
        assertTrue(activity.editor.selectionHandles().isEmpty())
        val searchGeneration = activity.editor.generation
        val searchWindow = activity.editor.searchWindows.first()
        shadowOf(Looper.getMainLooper()).idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)
        await { activity.editor.hasSearchHighlights(searchWindow) }
        searchButton(R.string.editor_find_next)
        await { activity.editor.currentSearchMatch == (6L to 8L) }
        assertEquals("Visible next hit must reuse the loaded window", searchGeneration, activity.editor.generation)
        assertTrue("Next must preserve the cached match backgrounds", activity.editor.hasSearchHighlights(searchWindow))
        assertNull(activity.editor.selectedBytes)
        assertTrue(activity.editor.selectionHandles().isEmpty())
        searchButton(R.string.editor_find_previous)
        await { activity.editor.currentSearchMatch == (4L to 6L) }
        assertTrue("Previous must preserve the cached match backgrounds", activity.editor.hasSearchHighlights(searchWindow))
        assertNull(activity.editor.selectedBytes)
        assertTrue(activity.editor.selectionHandles().isEmpty())
        activity.replaceField.setText("中文😀")
        val generation = activity.editor.generation
        searchButton(R.string.editor_replace_one)
        await { activity.editor.windowText == "he中文😀lo\n" }
        assertEquals("hello\n", file.readText())
        await { activity.editor.currentSearchMatch == (12L to 14L) }
        assertEquals("Replacement and next hit must install only one window", generation + 1, activity.editor.generation)
        assertNull(activity.editor.selectedBytes)
        assertTrue(activity.editor.selectionHandles().isEmpty())
        menu(R.string.editor_undo)
        await { activity.editor.windowText == "hello\n" }
    }
    @Test fun `replacement growing beyond loaded window still reveals the next hit`() {
        menu(R.string.editor_search)
        activity.findField.setText("l")
        searchButton(R.string.editor_find_next)
        await { activity.editor.currentSearchMatch == (4L to 6L) }
        activity.replaceField.setText("x".repeat(9000))
        searchButton(R.string.editor_replace_one)
        await { activity.editor.currentSearchMatch == (18004L to 18006L) }
        assertTrue(activity.editor.windowStart <= 18004L)
        assertTrue(activity.editor.windowEnd >= 18006L)
        assertEquals("hello\n", file.readText())
    }

    @Test fun `search panel persists query on rotation`() {
        assertTrue(views(activity.window.decorView as ViewGroup).none { it is android.widget.SeekBar })
        menu(R.string.editor_search); activity.findField.setText("hello"); activity.replaceField.setText("world")
        controller.recreate()
        await { activity.findField.text.toString() == "hello" }
        assertEquals("world", activity.replaceField.text.toString())
        assertEquals(View.VISIBLE, activity.findField.visibility)
        assertEquals("hello\n", file.readText())
    }

    @Test fun `explicit replacement offers confirmation and cancel preserves original`() {
        val connection = activity.editor.onCreateInputConnection(EditorInfo())!!
        connection.setSelection(0, 0); connection.commitText("x", 1)
        fun save() = menu(R.string.editor_replace)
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
        val save = menuItem(R.string.viewer_save)
        assertTrue(save.isVisible)
        assertFalse(save.isEnabled)
        val connection = activity.editor.onCreateInputConnection(EditorInfo())!!
        connection.setSelection(6, 6)
        assertTrue(connection.setComposingText("tail", 1))
        assertTrue(save.isEnabled)
        assertTrue(connection.commitText("tail", 1))
        assertTrue(toolbarButton(R.string.viewer_save).performClick())
        await { file.readText() == "hello\ntail" && activity.editor.isEnabled && !save.isEnabled }
        assertTrue(save.isVisible)
        assertEquals("hello\ntail", file.readText())
    }
}
