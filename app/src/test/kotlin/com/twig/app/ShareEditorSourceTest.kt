package com.twig.app

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ui.HexEditorSession
import com.twig.app.ui.largeeditor.LargeEditorSession
import com.twig.core.FsRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24], application = Application::class)
class ShareEditorSourceTest {
    class SourceProvider : ContentProvider() {
        lateinit var file: File
        var unknownSize = false
        override fun onCreate() = true
        override fun getType(uri: Uri) = "text/plain"
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?) =
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
                addRow(arrayOf("external.txt", if (unknownSize) null else file.length()))
            }
        override fun openFile(uri: Uri, mode: String) = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    }
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val store = ViewModelStore()
    private lateinit var file: File
    private lateinit var fs: ShareSourceFileSystem
    private lateinit var provider: SourceProvider
    private val uri = Uri.parse("content://editor-test-source/opaque/item")

    @Before fun setup() {
        file = File(app.cacheDir, "shared-editor-${UUID.randomUUID()}.txt")
        provider = Robolectric.buildContentProvider(SourceProvider::class.java).create(ProviderInfo().apply {
            authority = uri.authority
        }).get().also { it.file = file }
        fs = ShareSourceFileSystem(app)
        FsRegistry.register(fs)
    }
    @After fun cleanup() { store.clear(); FsRegistry.unregister(fs.scheme); file.delete() }
    private fun <T> work(session: LargeEditorSession, block: LargeEditorSession.() -> T): T =
        runBlocking { session.work(block).await() }
    private fun textSession() = LargeEditorSession(app).also { store.put("text", it) }

    @Test fun `external content opens as fully decoded small text without a parent listing`() {
        file.writeText("hello 中文\n")
        val entry = fs.wrap(uri)
        assertNull(fs.parentOf(entry))
        assertTrue(fs.list(entry).isEmpty())
        assertEquals(file.length(), fs.stat(entry.path).size)
        assertEquals("external.txt", fs.stat(entry.path).name)
        val session = textSession()
        work(session) {
            openUnified(entry, Charsets.UTF_8)
            assertTrue(initialized); assertTrue(fullText); assertFalse(writable)
            assertTrue(window(0).text.contains("hello 中文"))
            verifySource()
        }
    }

    @Test fun `large external text stays chunked and reaches the original tail`() {
        file.writeText("row\n".repeat(300000) + "tail")
        val session = textSession()
        work(session) {
            openUnified(fs.wrap(uri), Charsets.UTF_8)
            assertTrue(initialized); assertFalse(fullText); assertFalse(writable)
            assertEquals(file.length(), document.size)
            assertTrue(window(document.size - 4).text.endsWith("tail"))
        }
    }

    @Test fun `missing size metadata opens hex through the unknown length fallback`() {
        val bytes = byteArrayOf(0, -1, 12, 34)
        file.writeBytes(bytes); provider.unknownSize = true
        val session = HexEditorSession(app).also { store.put("hex", it) }
        work(session) {
            openBytes(fs.wrap(uri))
            assertTrue(initialized); assertFalse(writable)
            assertArrayEquals(bytes, readBytes(document.snapshot(), 0, bytes.size))
        }
    }

    @Test fun `shared inline text supplies metadata to the unified editor`() {
        val entry = fs.wrapText("shared 中文\n", "note.txt")
        assertEquals(entry.size, fs.stat(entry.path).size)
        val session = textSession()
        work(session) {
            openUnified(entry, Charsets.UTF_8)
            assertTrue(fullText)
            assertTrue(window(0).text.startsWith("shared 中文"))
        }
    }
}
