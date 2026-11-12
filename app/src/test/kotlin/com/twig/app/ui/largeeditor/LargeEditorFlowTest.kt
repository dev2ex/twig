package com.twig.app.ui.largeeditor

import android.content.DialogInterface
import android.content.Intent
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import com.twig.app.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.time.Duration
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LargeEditorFlowTest {
    private fun await(condition: () -> Boolean) {
        repeat(1000) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            if (condition()) return
            Thread.sleep(2)
        }
        assertTrue("Editor IO did not settle", condition())
    }
    private fun buttons(group: ViewGroup): List<Button> = (0 until group.childCount).flatMap {
        when (val view = group.getChildAt(it)) { is Button -> listOf(view); is ViewGroup -> buttons(view); else -> emptyList() }
    }
    @Test fun `background highlighting rolling offscreen IME and save work together through Activity`() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        val initial = "val 中文 = true // comment 😀\n".repeat(6000)
        val file = File(app.cacheDir, "flow-${UUID.randomUUID()}.kt").apply { writeText(initial) }
        val intent = Intent(app, LargeEditorActivity::class.java).putExtra("scheme", "file")
            .putExtra("path", file.path).putExtra("name", file.name)
        val controller = Robolectric.buildActivity(LargeEditorActivity::class.java, intent).setup().visible()
        try {
            var activity = controller.get(); var view = activity.editor
            await { view.windowEnd == 16384L || view.windowEnd in 16380L..16384L }
            view.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 360, 640)
            await {
                val text = ReflectionHelpers.getField<SpannableStringBuilder>(view, "text")
                text.getSpans(0, text.length, ForegroundColorSpan::class.java).isNotEmpty()
            }
            repeat(70) {
                view.scrollViewport(0f, 500f)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                Thread.sleep(2)
            }
            await { view.windowStart > 0 }
            assertEquals(0L, view.caretByte)
            val visible = view.viewportByte
            controller.recreate(); activity = controller.get(); view = activity.editor
            await { view.windowStart >= visible && view.windowStart <= visible + 4 }
            assertEquals(0L, view.caretByte)
            val input = view.onCreateInputConnection(EditorInfo())!!
            assertTrue(input.setComposingText("zhong", 1))
            assertTrue(input.commitText("中", 1))
            await { view.windowStart == 0L && view.windowText.startsWith("中val") }
            buttons(activity.window.decorView as ViewGroup).single { it.text == activity.getString(R.string.viewer_save) }.performClick()
            await { ShadowDialog.getLatestDialog()?.isShowing == true }
            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            await { file.length() == initial.toByteArray().size + 3L }
            assertEquals("中$initial", file.readText())
        } finally { controller.pause().stop().destroy(); file.delete() }
    }
}
