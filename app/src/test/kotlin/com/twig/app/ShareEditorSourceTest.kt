package com.twig.app

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.provider.DocumentsContract.Document
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ui.hex.HexEditorSession
import com.twig.app.ui.TextViewerActivity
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
@Config(sdk = [24], application = ShareEditorSourceTest.GrantApplication::class)
class ShareEditorSourceTest {
    class GrantApplication : Application() {
        var readableUri: Uri? = null
        var writableUri: Uri? = null
        override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int): Int {
            val allowedUri = when (modeFlags) {
                Intent.FLAG_GRANT_READ_URI_PERMISSION -> readableUri
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION -> writableUri
                else -> null
            }
            return if (uri == allowedUri) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }
    }

    class SourceProvider : ContentProvider() {
        lateinit var file: File
        var unknownSize = false
        var documentFlags = Document.FLAG_SUPPORTS_WRITE
        var writeOpens = 0
        override fun onCreate() = true
        override fun getType(uri: Uri) = "text/plain"
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?) =
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, Document.COLUMN_FLAGS)).apply {
                addRow(arrayOf<Any?>("external.txt", if (unknownSize) null else file.length(), documentFlags))
            }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (mode != "r") writeOpens++
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    }
    private val app: GrantApplication get() = ApplicationProvider.getApplicationContext()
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

    @Test fun `text viewer forwards only the original URI grants when launched or reopened`() {
        val entry = fs.wrap(uri, "external.txt", 0)
        app.readableUri = uri
        val readOnly = TextViewerActivity.fileIntent(app, entry)
        assertEquals(uri, readOnly.data)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, readOnly.flags)

        app.writableUri = uri
        val writable = TextViewerActivity.fileIntent(app, entry)
        assertEquals(uri, writable.data)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION, writable.flags)

        val other = TextViewerActivity.fileIntent(app, fs.wrap(uri.buildUpon().appendPath("other").build(), "other.txt", 0))
        assertEquals(0, other.flags)
    }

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

    @Test fun `writable external text saves back to the URI and truncates the old tail`() {
        file.writeText("Original text with a long tail")
        app.writableUri = uri
        val session = textSession()
        work(session) {
            openUnified(fs.wrap(uri), Charsets.UTF_8)
            assertTrue(writable)
            edit(documentBom.toLong(), document.size, "新内容")
            assertEquals(0, provider.writeOpens)
            saveOptimized()
            assertEquals("新内容", file.readText())
            edit(document.size, document.size, " and a longer second save")
            saveOptimized()
            assertEquals("新内容 and a longer second save", file.readText())
            assertEquals(uri.toString(), currentFile().path)
            assertEquals(2, provider.writeOpens)
            assertFalse(document.dirty)
        }
    }

    @Test fun `revoked writes and provider read only flags prevent saving`() {
        file.writeText("original")
        app.writableUri = uri
        work(textSession()) {
            openUnified(fs.wrap(uri), Charsets.UTF_8)
            edit(document.size, document.size, " edited")
            app.writableUri = null
            assertFalse(writable)
            assertTrue(runCatching { saveOptimized() }.isFailure)
            assertEquals(0, provider.writeOpens)
        }
        app.writableUri = uri
        provider.documentFlags = Document.FLAG_SUPPORTS_DELETE
        assertFalse(fs.stat(uri.toString()).canWrite)
        assertTrue(runCatching { fs.openOutput(fs.wrap(uri), false) }.isFailure)
        assertEquals("original", file.readText())
        assertEquals(0, provider.writeOpens)
    }

    @org.robolectric.annotation.Implements(android.system.Os::class)
    class PipeOs {
        companion object {
            @JvmStatic @org.robolectric.annotation.Implementation
            @Suppress("UNUSED_PARAMETER")
            fun lseek(fd: java.io.FileDescriptor, offset: Long, whence: Int): Long =
                throw android.system.ErrnoException("lseek", android.system.OsConstants.ESPIPE)
        }
    }

    @Test @Config(shadows = [PipeOs::class])
    fun `known size pipe reopens a stream for backward reads`() {
        file.writeText("descriptor")
        org.robolectric.Shadows.shadowOf(app.contentResolver).registerInputStreamSupplier(uri) {
            "0123456789".byteInputStream()
        }
        fs.openRandom(fs.wrap(uri)).use { source ->
            val bytes = ByteArray(3)
            assertEquals(3, source.readAt(7, bytes, 0, 3))
            assertEquals("789", bytes.decodeToString())
            assertEquals(3, source.readAt(1, bytes, 0, 3))
            assertEquals("123", bytes.decodeToString())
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
