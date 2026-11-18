package com.twig.app.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.twig.app.R
import com.twig.app.index.IndexScanOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class IndexScanDialogTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val controller = Robolectric.buildActivity(AppCompatActivity::class.java)
    private lateinit var activity: AppCompatActivity
    @Before fun setup() {
        activity = controller.get()
        activity.setTheme(androidx.appcompat.R.style.Theme_AppCompat)
        controller.setup()
    }
    @After fun cleanup() { scope.cancel(); controller.pause().stop().destroy(); shadowOf(Looper.getMainLooper()).idle() }
    private fun open(): Pair<kotlinx.coroutines.Deferred<IndexScanOptions>, AlertDialog> {
        val result = scope.async { showIndexScanOptions(activity, activity) }
        shadowOf(Looper.getMainLooper()).idle()
        return result to (ShadowDialog.getLatestDialog() as AlertDialog)
    }
    private fun boxes(dialog: AlertDialog): List<CheckBox> = buildList {
        fun visit(view: View) {
            if (view is CheckBox) add(view)
            if (view is ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it)) }
        }
        visit(dialog.window!!.decorView)
    }
    @Test fun completedChildTaskSkippingIsTheOnlyOptionAndIsCheckedByDefault() = runBlocking {
        val (result, dialog) = open()
        assertEquals(listOf(activity.getString(R.string.index_skip_scanned)), boxes(dialog).map { it.text.toString() })
        assertTrue(boxes(dialog).all { it.isChecked && it.isEnabled })
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(IndexScanOptions(), result.await())
    }
    @Test fun clearingTheOptionRequestsAFullScan() = runBlocking {
        val (result, dialog) = open()
        boxes(dialog).forEach { it.isChecked = false }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(IndexScanOptions.FULL, result.await())
    }
    @Test fun cancellingTheDialogCancelsItsScanRequest() {
        val (result, dialog) = open()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(result.isCancelled)
    }
    @Test fun cancellingTheRequestClosesItsDialog() {
        val (result, dialog) = open()
        result.cancel()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.isShowing)
    }
}
