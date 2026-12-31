package com.twig.app.ui

import android.app.ActivityManager
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.twig.app.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class TaskTitleTest {
    private fun taskLabel(activity: MainActivity): String? =
        ReflectionHelpers.getField<ActivityManager.TaskDescription?>(activity, "mTaskDescription")?.label

    @Test fun `main screen restores its task label after returning from a child activity`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            assertEquals("Twig", taskLabel(activity))
            @Suppress("DEPRECATION")
            activity.setTaskDescription(ActivityManager.TaskDescription("document.pdf"))
            assertEquals("document.pdf", taskLabel(activity))
            controller.pause().resume()
            assertEquals("Twig", taskLabel(activity))
        } finally {
            controller.destroy()
        }
    }
}
