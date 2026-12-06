package com.twig.app.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.twig.app.MainActivity
import com.twig.app.OpenFiles
import com.twig.app.sqlite.SqliteSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExternalMountIntentTest {
    @Test
    fun `SQLite MIME resolves to Twig and opens the tree in the granting task`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val uri = Uri.parse("content://sqlite.test/opaque-id")
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/x-sqlite3")
            .setPackage(context.packageName)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val relay = ViewIntentActivity::class.java
        assertTrue(context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            .any { it.activityInfo.name == relay.name && it.activityInfo.exported })
        assertEquals(SqliteSession.MIME_TYPE, OpenFiles.openMimeOf("backup.SQLITE3"))

        assertMountPreservesGrant(intent)
    }

    @Test
    fun `external archives open in the granting task`() {
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(Uri.parse("content://archive.test/backup.zip"), "application/zip")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertMountPreservesGrant(intent)
    }

    private fun assertMountPreservesGrant(intent: Intent) {
        val activity = Robolectric.buildActivity(ViewIntentActivity::class.java, intent).create().get()
        val launched = shadowOf(activity).nextStartedActivity
        assertEquals(MainActivity::class.java.name, launched.component?.className)
        assertEquals(0, launched.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
        assertEquals(intent.data, launched.data)
        assertTrue(launched.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }
}
