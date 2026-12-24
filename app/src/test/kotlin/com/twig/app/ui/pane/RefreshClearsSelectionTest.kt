package com.twig.app.ui.pane

import android.app.Application
import android.os.Looper
import com.twig.app.MainActivity
import com.twig.core.XFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/**
 * The refresh button is the pane's reset: it re-reads the listings **and** drops the
 * selection, so a refresh always leaves a clean state (issue #87).
 *
 * The checks live in the pane-owned [PaneSelection], not in the adapter rows, so the
 * selection survives a rebuild — which is exactly why the refresh has to clear it
 * explicitly instead of relying on the listing change.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RefreshClearsSelectionTest {

    private lateinit var controller: ActivityController<MainActivity>
    private val activity get() = controller.get()
    private fun pane(index: Int = 0) =
        activity.supportFragmentManager.findFragmentByTag("pane$index") as PaneFragment
    private fun adapter(index: Int = 0) = ReflectionHelpers.getField<FileAdapter>(pane(index), "adapter")
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Before fun setup() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        shadowOf(app).grantPermissions(
            android.Manifest.permission.READ_EXTERNAL_STORAGE,
            android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
            "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
        )
        controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        idle()
    }

    @After fun cleanup() {
        if (::controller.isInitialized) controller.pause().stop().destroy()
    }

    @Test fun `the refresh button drops the pane selection`() {
        val file = XFile("file", "/twig-refresh-selection/a.txt", false, 3)
        adapter().setSelection(listOf(file))
        assertEquals("the selection must be in place before the refresh", 1, pane().viewModel.selection.keys.size)

        pane().actionRefresh()
        idle()

        assertTrue("refresh must leave a clean pane", pane().viewModel.selection.keys.isEmpty())
        assertTrue("the stale file must not stay in the selection", pane().viewModel.selection.files.isEmpty())
    }

    @Test fun `the refresh button leaves the other pane alone`() {
        val file = XFile("file", "/twig-refresh-selection/b.txt", false, 3)
        adapter(1).setSelection(listOf(file))
        assertEquals(1, pane(1).viewModel.selection.keys.size)

        pane().actionRefresh()
        idle()

        assertEquals("only the refreshed pane is reset", 1, pane(1).viewModel.selection.keys.size)
    }
}
