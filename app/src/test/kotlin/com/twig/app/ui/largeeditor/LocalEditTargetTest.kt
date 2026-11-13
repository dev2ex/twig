package com.twig.app.ui.largeeditor

import android.content.Context
import android.system.OsConstants
import android.system.StructStat
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class LocalEditTargetTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var file: File
    @Before fun setup() { file = File(context.cacheDir, "stamp-${UUID.randomUUID()}.txt").apply { writeText("sample") } }
    @After fun cleanup() { file.delete() }
    private fun info(inode: Long = 200, changed: Long = 20) =
        StructStat(100, inode, OsConstants.S_IFREG or 0x180, 1, 0, 0, 0, file.length(), 1, 10, changed, 4096, 1)

    @Test fun `viewing does not request write access even when the entry was declared writable`() {
        assertTrue(file.setReadOnly())
        org.junit.Assume.assumeFalse("Host must enforce read-only permissions", file.canWrite())
        LocalEditTarget(file, true, context, { info() }, { info() }).use { target ->
            val bytes = ByteArray(6)
            assertEquals(6, target.read(0, bytes, 0, bytes.size))
            assertEquals("sample", String(bytes))
        }
    }

    @Test fun `write access is acquired on mutation and the same reader sees the saved bytes`() {
        LocalEditTarget(file, true, context, { info() }, { info() }).use { target ->
            target.stamp()
            target.write(0, byteArrayOf(83), 0, 1)
            target.truncate(3); target.sync()
            val bytes = ByteArray(3)
            assertEquals(3, target.read(0, bytes, 0, bytes.size))
            assertEquals("Sam", String(bytes))
        }
    }

    @Test fun `first read changing only ctime does not invalidate the content stamp`() {
        var changed = 20L
        LocalEditTarget(file, true, context, { info(changed = changed) }, { info(changed = changed) }).use { target ->
            val stamp = target.stamp()
            changed = 26
            val bytes = ByteArray(6)
            assertEquals(6, target.read(0, bytes, 0, bytes.size))
            assertEquals("sample", String(bytes))
            assertEquals(stamp, target.stamp())
        }
    }
    @Test fun `same-size replacement is rejected even with identical modification time`() {
        var path = info()
        LocalEditTarget(file, true, context, { path }, { info() }).use { target ->
            target.stamp()
            path = info(inode = 201)
            assertThrows(IllegalStateException::class.java) { target.stamp() }
        }
    }
    @Test fun `size changes remain visible with the modification time preserved`() {
        LocalEditTarget(file, true, context, { info() }, { info() }).use { target ->
            val before = target.stamp()
            val modified = file.lastModified()
            file.appendText("!")
            assertTrue(file.setLastModified(modified))
            assertNotEquals(before, target.stamp())
        }
    }
    @Test fun `modification time changes remain visible with the size preserved`() {
        LocalEditTarget(file, true, context, { info() }, { info() }).use { target ->
            val before = target.stamp()
            assertTrue(file.setLastModified(file.lastModified() + 2000))
            assertNotEquals(before, target.stamp())
        }
    }
}
