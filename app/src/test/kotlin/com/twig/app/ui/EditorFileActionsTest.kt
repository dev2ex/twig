package com.twig.app.ui

import android.content.DialogInterface
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import com.twig.app.R
import com.twig.app.TwigActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34])
class EditorFileActionsTest {
    @Test fun `incomplete conflicts offer recovery while complete conflicts allow saving and writable overwrite`() {
        val controller = Robolectric.buildActivity(TwigActivity::class.java).setup()
        val activity = controller.get()
        try {
            for (complete in listOf(false, true)) for (writable in listOf(false, true)) {
                val expected = mutableListOf(R.string.editor_reload_discard)
                if (complete) {
                    expected.add(R.string.save_as)
                    if (writable) expected.add(R.string.editor_overwrite_external)
                }
                expected.add(R.string.editor_export_recovery)
                for (index in expected.indices) {
                    var selected = 0
                    var dismissed = false
                    val dialog = EditorFileActions.conflict(activity, complete,
                        { selected = R.string.editor_reload_discard }, { selected = R.string.save_as },
                        if (writable) ({ selected = R.string.editor_overwrite_external }) else null,
                        { selected = R.string.editor_export_recovery }, { dismissed = true })
                    assertEquals(expected.map(activity::getString),
                        (0 until dialog.listView.adapter.count).map { dialog.listView.adapter.getItem(it) })
                    assertEquals(0, selected)
                    dialog.listView.performItemClick(null, index, index.toLong())
                    shadowOf(Looper.getMainLooper()).idle()
                    assertEquals(expected[index], selected)
                    assertTrue(dismissed)
                }
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `overwriting requires explicit confirmation and cancellation leaves the source untouched`() {
        val controller = Robolectric.buildActivity(TwigActivity::class.java).setup()
        try {
            var writes = 0
            for (button in listOf(DialogInterface.BUTTON_NEGATIVE, DialogInterface.BUTTON_POSITIVE)) {
                EditorFileActions.confirmOverwrite(controller.get()) { writes++ }
                val dialog = ShadowDialog.getLatestDialog() as AlertDialog
                assertEquals(0, writes)
                dialog.getButton(button).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(if (button == DialogInterface.BUTTON_POSITIVE) 1 else 0, writes)
            }
        } finally { controller.pause().stop().destroy() }
    }
}
