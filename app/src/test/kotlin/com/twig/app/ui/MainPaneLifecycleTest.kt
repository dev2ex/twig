package com.twig.app.ui

import android.Manifest
import android.app.Application
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.twig.app.MainActivity
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class MainPaneLifecycleTest {
    @Test fun `pane initialization waits for resume after fragment state is saved`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val permission = Manifest.permission.READ_EXTERNAL_STORAGE
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        shadowOf(app).denyPermissions(permission)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val fragments = activity.supportFragmentManager
        try {
            assertNull(fragments.findFragmentByTag("pane0"))
            controller.pause().saveInstanceState(Bundle()).stop()
            assertTrue(fragments.isStateSaved)

            shadowOf(app).grantPermissions(permission)
            ReflectionHelpers.callInstanceMethod<Unit>(activity, "ensurePermissionThenInit")
            assertNull(fragments.findFragmentByTag("pane0"))

            controller.restart().resume().postResume()
            fragments.executePendingTransactions()
            assertNotNull(fragments.findFragmentByTag("pane0"))
            assertNotNull(fragments.findFragmentByTag("pane1"))
        } finally {
            controller.destroy()
        }
    }
}
