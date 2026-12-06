package com.twig.app.ui

import com.twig.app.AndroidDataAccess
import com.twig.core.XFile
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Render-time classification must work from path spelling, without probing storage. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34])
class AndroidDataRootHintTest {
    @Test fun storageRootHintsRecognizeAliasesProfilesAndRemovableVolumes() {
        for (path in listOf("/sdcard", "/storage/self/primary", "/storage/emulated/0",
            "/storage/emulated/10", "/storage/1234-ABCD", "/mnt/media_rw/1234-ABCD")) {
            val root = XFile("file", "$path/Android/data", true)
            assertTrue(path, AndroidDataAccess.isRootHint(root))
            assertTrue(path, AndroidDataAccess.isRootHint(root.copy(path = root.path + "/")))
            assertFalse(path, AndroidDataAccess.isRootHint(root.copy(isDir = false)))
            assertFalse(path, AndroidDataAccess.isRootHint(root.copy(scheme = "saf")))
            assertFalse(path, AndroidDataAccess.isRootHint(root.copy(isSymbolicLink = true)))
        }
    }

    @Test fun thousandsOfPhotoResultsBelowAndroidDataNeverBecomeGrantRoots() {
        repeat(5000) { index ->
            val file = XFile("file", "/storage/emulated/0/Android/data/com.example/files/cache/photo$index.jpg", false)
            assertFalse(AndroidDataAccess.isRootHint(file))
            assertFalse(AndroidDataAccess.isRootHint(file.copy(path = file.parentPath, isDir = true)))
        }
    }

    @Test fun unrelatedAndEscapingPathsDoNotOfferTheRootAction() {
        for (path in listOf("/Android/data", "/tmp/Android/data", "/storage/../Android/data",
            "/storage/emulated/no-user/Android/data", "/sdcard/Download/Android/data",
            "/storage/emulated/0/Android/data/com.example", "/storage/emulated/0/Android/database")) {
            assertFalse(path, AndroidDataAccess.isRootHint(XFile("file", path, true)))
        }
    }
}
