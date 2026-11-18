package com.twig.app.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.twig.app.index.ScanExclusionSettings
import com.twig.core.XFile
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
    private val controller = Robolectric.buildActivity(AppCompatActivity::class.java)
    private lateinit var activity: AppCompatActivity
    private val root = XFile("file", "/parent", true)
    @Before fun setup() {
        activity = controller.get(); activity.setTheme(androidx.appcompat.R.style.Theme_AppCompat); controller.setup()
        activity.getSharedPreferences("twig_prefs",0).edit().clear().commit()
    }
    @After fun cleanup() { controller.pause().stop().destroy(); shadowOf(Looper.getMainLooper()).idle() }
    private fun <T : View> views(dialog: AlertDialog, type: Class<T>): List<T> = buildList {
        fun visit(view: View) {
            if (type.isInstance(view)) add(type.cast(view)!!)
            if (view is ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it)) }
        }
        visit(dialog.window!!.decorView)
    }
    @Test fun generationOffersNoSubdirectoryReuseOption() {
        showGenerateIndex(activity, activity, root)
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(views(dialog, CheckBox::class.java).isEmpty())
        dialog.dismiss()
    }
    @Test fun directoryDraftsPersistOnlyOnConfirmation() {
        showScanExclusions(activity, activity, listOf(root))
        var dialog = ShadowDialog.getLatestDialog() as AlertDialog
        views(dialog, EditText::class.java).single().setText("cache")
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); shadowOf(Looper.getMainLooper()).idle()
        assertTrue(ScanExclusionSettings.load(activity,root).directories.isEmpty())
        showScanExclusions(activity, activity, listOf(root))
        dialog = ShadowDialog.getLatestDialog() as AlertDialog
        views(dialog, EditText::class.java).single().setText("cache")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); shadowOf(Looper.getMainLooper()).idle()
        assertEquals("cache", ScanExclusionSettings.load(activity,root).directories[root.path])
    }
    @Test fun inheritedRulesAreNotEditableInTheChildEditor() {
        ScanExclusionSettings.saveDirectory(activity,root,"/", "log")
        showScanExclusions(activity, activity, listOf(root))
        val dialog=ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(1,views(dialog, EditText::class.java).size)
        assertTrue(views(dialog, EditText::class.java).single().text.isEmpty())
        dialog.dismiss()
    }
}
