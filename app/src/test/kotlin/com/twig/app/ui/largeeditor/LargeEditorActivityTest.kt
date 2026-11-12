package com.twig.app.ui.largeeditor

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
            .putExtra("path", file.path).putExtra("name", file.name)
        controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        await { activity.editor.windowEnd == file.length() }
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
    @Test fun `Activity recreation keeps queued edits without saving the original`() {
        val connection = activity.editor.onCreateInputConnection(EditorInfo())!!
        connection.setSelection(6, 6); connection.commitText("中文😀", 1)
        activity.editor.finishComposition()
        await { activity.editor.windowEnd > file.length() }
        controller.recreate()
        await { activity.editor.windowEnd == "hello\n中文😀".toByteArray().size.toLong() }
        assertEquals("hello\n", file.readText())
        assertTrue(activity.editor.editable)
    }
    @Test fun `saving immediately after input includes the pending commit`() {
        val connection = activity.editor.onCreateInputConnection(EditorInfo())!!
        connection.setSelection(6, 6); connection.commitText("tail", 1)
        fun buttons(group: ViewGroup): List<Button> = (0 until group.childCount).flatMap { n ->
            val view = group.getChildAt(n)
            when (view) { is Button -> listOf(view); is ViewGroup -> buttons(view); else -> emptyList() }
        }
        buttons(activity.window.decorView as ViewGroup).single { it.text == activity.getString(R.string.viewer_save) }.performClick()
        await { file.readText() == "hello\ntail" }
        assertEquals("hello\ntail", file.readText())
    }
}
