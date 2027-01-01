package com.twig.app

import android.view.View
import android.widget.CheckBox
import androidx.appcompat.app.AlertDialog
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CloudConnectionDialogTest {
    @Test fun reauthorizationIsOptionalAndOnlyShownForSavedCredentials() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start()
        try {
            val show = MainActivity::class.java.getDeclaredMethod("showCloudDialog",
                SavedConnection::class.java, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            for (domain in listOf("", "dropbox", "onedrive")) {
                val saved = SavedConnection(type = "cloud", domain = domain, host = "drive", user = "id", apiKey = "token")
                for (edit in listOf(null, saved)) {
                    show.invoke(controller.get(), edit, domain == "dropbox", domain == "onedrive")
                    val dialog = ShadowDialog.getLatestDialog() as AlertDialog
                    val option = dialog.findViewById<CheckBox>(R.id.reauthorize)!!
                    assertEquals(if (edit == null) View.GONE else View.VISIBLE, option.visibility)
                    assertFalse(option.isChecked)
                    dialog.dismiss()
                }
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
