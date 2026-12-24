package com.twig.app.ui.index

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.twig.app.Connections
import com.twig.app.R
import com.twig.app.SavedConnection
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
import com.twig.app.ui.showScanExclusions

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
        assertNull(ScanExclusionSettings.load(activity,root).directories[root.path])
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
        val labels = views(dialog, TextView::class.java)
        assertTrue(labels.any { it.text.toString() == root.path })
        val inheritedRules = labels.single { it.text.toString() == "log" }
        val inheritedSection = inheritedRules.parent as View
        assertEquals(View.GONE, inheritedSection.visibility)
        views(dialog, Button::class.java)
            .single { it.text.toString() == activity.getString(R.string.index_rules_inherited) }.performClick()
        assertEquals(View.VISIBLE, inheritedSection.visibility)
        dialog.dismiss()
    }

    @Test fun inheritedRulePreviewShowsOnlyRelevantExactPaths() {
        val child = root.copy(path = "/parent/child")
        val parentRules = "/child/keep/\nchild/relative/\n/child/literal\\*/\n/child-other/skip/\n/child/\n!/other/\ncache\n/child/*/"
        ScanExclusionSettings.saveGlobalRules(activity, true, "/irrelevant/\n/parent/child/global/")
        ScanExclusionSettings.saveDirectory(activity, root, "/", "/parent/child/top/\n/parent/other/")
        ScanExclusionSettings.saveDirectory(activity, root, root.path, parentRules)
        showScanExclusions(activity, activity, listOf(child))
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        views(dialog, Button::class.java)
            .single { it.text.toString() == activity.getString(R.string.index_rules_inherited) }.performClick()
        val displayed = views(dialog, TextView::class.java).map { it.text.toString() }
        assertTrue("/parent/child/global/" in displayed)
        assertTrue("/parent/child/top/" in displayed)
        assertTrue("/child/keep/\nchild/relative/\n/child/literal\\*/\ncache\n/child/*/" in displayed)
        assertEquals(parentRules, ScanExclusionSettings.load(activity, child).directories[root.path])
        dialog.dismiss()
    }

    @Test fun remotePathUsesTheConnectionAlias() {
        val connection = SavedConnection("sftp", "nas.example", user = "alice", name = "Studio")
        val scheme = Connections.ensure(activity, connection)
        try {
            val folder = XFile(scheme, "/Music", true)
            showScanExclusions(activity, activity, listOf(folder))
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(views(dialog, TextView::class.java).any { it.text.toString() == "sftp://Studio/Music" })
            dialog.dismiss()
        } finally {
            Connections.drop(scheme)
        }
    }

    @Test fun systemRootDefaultsAndNewExclusionsShareTheDirectoryEditor() {
        val system = XFile("file", "/", true)
        ScanExclusionSettings.excludeFromParent(activity, XFile("file", "/cache*", true))
        showScanExclusions(activity, activity, listOf(system))
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val editor = views(dialog, EditText::class.java).single()
        assertTrue("/proc/" in editor.text.toString())
        assertTrue("/cache\\*/" in editor.text.toString())
        dialog.dismiss()

        showScanExclusions(activity, activity, listOf(system), commonOnly = true)
        val global = ShadowDialog.getLatestDialog() as AlertDialog
        val globalEditor = views(global, EditText::class.java).single()
        assertFalse("/proc/" in globalEditor.text.toString())
        global.dismiss()
    }
}
