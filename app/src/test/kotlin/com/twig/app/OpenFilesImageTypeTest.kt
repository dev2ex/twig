package com.twig.app

import com.twig.core.XFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Which extensions count as an image ([OpenFiles.isImage]).
 *
 * The modern still-image formats are only images where the platform decoder can
 * actually read them: HEIF from Android 9, AVIF from Android 12. Below that the
 * file must stay outside the image type table, or the built-in viewer would only
 * say "load failed" while the system resolver could still hand it to an app that
 * understands it.
 */
@RunWith(RobolectricTestRunner::class)
class OpenFilesImageTypeTest {

    private fun file(name: String) = XFile("file", "/pictures/$name", isDir = false)

    @Test @Config(sdk = [34])
    fun `modern formats are images on a recent Android`() {
        assertTrue(OpenFiles.isImage(file("shot.avif")))
        assertTrue(OpenFiles.isImage(file("shot.HEIC")))
        assertTrue(OpenFiles.isImage(file("shot.heif")))
        assertTrue(OpenFiles.isImage(file("shot.jpg")))
    }

    @Test @Config(sdk = [24])
    fun `avif is not an image before Android 12`() {
        assertFalse(OpenFiles.isImage(file("shot.avif")))
        assertFalse(OpenFiles.isImage(file("shot.heic")))
        assertTrue(OpenFiles.isImage(file("shot.jpg")))
    }

    @Test @Config(sdk = [28])
    fun `heif arrives one release before avif`() {
        assertTrue(OpenFiles.isImage(file("shot.heic")))
        assertFalse(OpenFiles.isImage(file("shot.avif")))
    }

    @Test @Config(sdk = [30])
    fun `avif becomes an image in Android 11`() {
        assertFalse(OpenFiles.isImage(file("shot.avif")))
    }

    @Test @Config(sdk = [31])
    fun `avif is an image in Android 12`() {
        assertTrue(OpenFiles.isImage(file("shot.avif")))
    }

    @Test @Config(sdk = [34])
    fun `directories are never images`() {
        assertFalse(OpenFiles.isImage(XFile("file", "/pictures", isDir = true)))
    }

    @Test @Config(sdk = [34])
    fun `mime types are spelled out for the modern formats`() {
        assertEquals("image/avif", OpenFiles.mimeOf("shot.avif"))
        assertEquals("image/heic", OpenFiles.mimeOf("shot.heic"))
        assertEquals("image/heif", OpenFiles.mimeOf("shot.heif"))
    }
}
