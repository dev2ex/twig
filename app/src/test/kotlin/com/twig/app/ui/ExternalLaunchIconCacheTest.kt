package com.twig.app.ui

import android.app.Activity
import org.robolectric.Robolectric
import com.twig.app.OpenFiles
import com.twig.core.XFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The system default for a file type can only change while another app is in front, so the
 * file-association icon cache is dropped after an external launch — not on every resume.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExternalLaunchIconCacheTest {
    @Test fun `the external launch is reported once`() {
        assertFalse("nothing was launched yet", FileIcons.consumeExternalLaunch())
        FileIcons.noteExternalLaunch()
        assertTrue(FileIcons.consumeExternalLaunch())
        assertFalse("the flag is consumed, not repeated", FileIcons.consumeExternalLaunch())
    }

    @Test fun `handing a file to another app is an external launch`() {
        val host = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            assertTrue(OpenFiles.openWith(host.get(), XFile("file", "/sdcard/notes.txt", isDir = false)))
            assertTrue(FileIcons.consumeExternalLaunch())
        } finally {
            host.pause().stop().destroy()
        }
    }
}
