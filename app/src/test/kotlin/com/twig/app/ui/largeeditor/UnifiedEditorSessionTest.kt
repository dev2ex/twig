package com.twig.app.ui.largeeditor

import android.app.Application
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.twig.core.*
import com.twig.core.edit.*
import com.twig.fs.local.LocalFileSystem
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.charset.Charset
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class UnifiedEditorSessionTest {
    private val store = ViewModelStore()
    private lateinit var directory: File
    private lateinit var file: File
    private lateinit var session: LargeEditorSession
    @Before fun setup() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        directory = File(app.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        file = File(directory, "text.txt")
        session = LargeEditorSession(app); store.put("editor", session)
        FsRegistry.register(LocalFileSystem())
    }
    @After fun cleanup() { store.clear(); directory.deleteRecursively(); FsRegistry.unregister("unified-network"); FsRegistry.unregister("saf") }
    private fun <T> work(block: LargeEditorSession.() -> T): T = runBlocking { session.work(block).await() }
    private fun open(text: String, charset: Charset = Charsets.UTF_8) {
        file.writeBytes(TextEncoding.encode(text, charset))
        work { openUnified(XFile("file", file.path, false), charset) }
    }
    @Test fun `small documents reserve their total line count and keep the largest count after undo`() {
        open("row\n".repeat(8))
        work {
            assertEquals(9L, lineNumberWidthHint)
            edit(document.size, document.size, "\n".repeat(91))
            assertEquals(1L, lineLocation(0).number)
            assertEquals(100L, lineNumberWidthHint)
            document.undo(); lineLocation(0)
            assertEquals(100L, lineNumberWidthHint)
        }
    }

    @Test fun `large remote documents seed gutter width from only the first MiB`() {
        val prefix = "\n".repeat(100) + "x".repeat(EditorLimits.SMALL_FILE_BYTES.toInt() - 100)
        file.writeText(prefix + "\n".repeat(10000))
        var downloaded = 0L
        val local = LocalFileSystem()
        FsRegistry.register(object : FileSystem by local {
            override val scheme = "unified-network"
            override fun openRandom(file: XFile): RandomSource {
                val reader = local.openRandom(file)
                return object : RandomSource by reader {
                    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int =
                        reader.readAt(position, buffer, offset, length).also { if (it > 0) downloaded += it }
                }
            }
        })
        work {
            openUnified(XFile("unified-network", file.path, false), Charsets.UTF_8)
            assertFalse(fullText)
            assertEquals(101L, lineNumberWidthHint)
            assertEquals(EditorLimits.SMALL_FILE_BYTES, downloaded)
            lineLocation(0)
            assertEquals(EditorLimits.SMALL_FILE_BYTES, downloaded)
            assertNull(lineLocation(document.size).number)
        }
    }

    @Test fun `small Big5 and stateful documents remain editable with bounded display windows`() {
        for (name in listOf("Big5", "Shift_JIS", "ISO-2022-JP")) {
            val app = ApplicationProvider.getApplicationContext<Application>()
            val next = LargeEditorSession(app); store.put(name, next)
            val charset = Charset.forName(name)
            val text = "日本\r\n".repeat(6000)
            file.writeBytes(TextEncoding.encode(text, charset))
            runBlocking {
                next.work {
                    openUnified(XFile("file", file.path, false), charset)
                    assertTrue(fullText); assertTrue(writable)
                    assertTrue(window(0).text.length <= TextWindow.WINDOW_BYTES / 2)
                    edit(0, 0, "!"); saveReplacement()
                    assertEquals("!$text", String(file.readBytes(), charset))
                    document.undo(); saveReplacement()
                    assertEquals(text, String(file.readBytes(), charset))
                }.await()
            }
        }
    }
    @Test fun `small Unicode edits preserve source BOM and only write changed bytes`() {
        val bom = byteArrayOf(-17, -69, -65)
        file.writeBytes(bom + "abcdefghij".toByteArray())
        work {
            openUnified(XFile("file", file.path, false), Charsets.UTF_8)
            edit(8, 10, "E"); edit(16, 18, "I")
            assertEquals(2L, plan().writeBytes)
            assertEquals(SaveKind.OVERWRITE, plan().kind)
            saveOptimized()
            assertArrayEquals(bom + "abcdEfghIj".toByteArray(), file.readBytes())
            assertFalse(document.dirty)
            document.undo(); assertTrue(document.dirty)
            saveOptimized()
            assertArrayEquals(bom + "abcdEfghij".toByteArray(), file.readBytes())
        }
    }
    @Test fun `one MiB is inclusive and edited small documents retain their mode until reopen`() {
        open("a".repeat(EditorLimits.SMALL_FILE_BYTES.toInt()))
        assertTrue(session.fullText)
        work { edit(document.size, document.size, "tail") }
        assertTrue(session.fullText)
        assertTrue(session.document.size > EditorLimits.SMALL_FILE_BYTES * 2)
        val next = LargeEditorSession(ApplicationProvider.getApplicationContext()); store.put("large", next)
        file.writeText("a".repeat(EditorLimits.SMALL_FILE_BYTES.toInt() + 1))
        runBlocking { next.work { openUnified(XFile("file", file.path, false), Charsets.UTF_8) }.await() }
        assertFalse(next.fullText)
    }
    @Test fun `unchanged stateful bytes remain exact until an explicit UTF8 conversion`() {
        val cs = Charset.forName("ISO-2022-JP")
        val original = byteArrayOf(27, 40, 66) + "plain".toByteArray()
        file.writeBytes(original)
        work {
            openUnified(XFile("file", file.path, false), cs)
            assertEquals(SaveKind.UNCHANGED, plan().kind)
            saveReplacement(); assertArrayEquals(original, file.readBytes())
            saveAsUtf8(); assertArrayEquals("plain".toByteArray(), file.readBytes())
        }
    }
    @Test fun `full Unicode save as rescues accepted edits after an external source change`() {
        open("original")
        file.writeText("external change")
        work {
            assertEquals("original", window(0).text)
            edit(0, document.size, "accepted")
            assertTrue(window(0).text.startsWith("accepted"))
            assertNotNull(find(ReplaceRequest("accepted", "", ReplaceMode.LITERAL), 0, false, JavaRegexRunner, { true }))
            try { saveOptimized(); fail() } catch (_: IllegalStateException) { }
            val output = exportSnapshot()
            val copy = File(directory, "rescued.txt")
            copy.outputStream().use { output.copyTo(it) }
            adoptSaved(XFile("file", copy.path, false), XFile("file", directory.path, true), output)
            edit(document.size, document.size, "!"); saveOptimized()
            assertEquals("accepted!", copy.readText())
            assertEquals("external change", file.readText())
        }
    }

    @Test fun `Save as marks only its exported content saved and preserves later accepted edits`() {
        open("original")
        work {
            edit(0, document.size, "snapshot")
            val output = exportSnapshot(); val content = document.snapshot()
            edit(document.size, document.size, " late")
            val copy = File(directory, "snapshot.txt")
            copy.outputStream().use { output.copyTo(it) }
            adoptSaved(XFile("file", copy.path, false), XFile("file", directory.path, true), output, content = content)
            assertTrue(document.dirty)
            assertEquals("snapshot late", selectedText(0, document.size))
            assertEquals("snapshot", copy.readText())
            saveOptimized(); assertEquals("snapshot late", copy.readText())
            assertEquals("original", file.readText())
        }
    }

    @Test fun `Save as adopts an opaque destination using its returned parent for subsequent saves`() {
        open("original")
        val copy = File(directory, "provider-copy.txt")
        val parent = XFile("unified-network", "opaque:parent", true)
        val destination = XFile("unified-network", "opaque:new-document-id", false, displayName = copy.name)
        FsRegistry.register(object : FileSystem by LocalFileSystem() {
            override val scheme = "unified-network"
            override fun stat(path: String): XFile? = null
            override fun parentOf(file: XFile): XFile? = error("Opaque identities require the returned parent")
            override fun list(dir: XFile): List<XFile> {
                assertEquals(parent, dir)
                return listOf(destination.copy(size = copy.length(), lastModified = copy.lastModified()))
            }
            override fun atomicOverwrite() = true
            override fun openOutput(file: XFile, append: Boolean): java.io.OutputStream {
                assertEquals(destination.path, file.path)
                return copy.outputStream()
            }
            override fun openRandom(file: XFile): RandomSource = error("Use the immutable exported bytes")
        })
        work {
            edit(0, document.size, "exported")
            val output = exportSnapshot()
            copy.outputStream().use { output.copyTo(it) }
            adoptSaved(destination, parent, output)
            assertEquals(destination.path, currentFile().path)
            edit(document.size, document.size, "!"); saveReplacement()
            assertEquals("exported!", copy.readText())
            document.undo(); saveReplacement()
            assertEquals("exported", copy.readText())
            assertEquals("original", file.readText())
        }
    }

    @Test fun `capacity rejection keeps original selection bytes revision and undo history intact`() {
        open("original")
        work {
            val revision = document.revision
            try { edit(0, document.size, "x".repeat((EditorLimits.FULL_TEXT_BYTES / 2 + 1).toInt())); fail() }
            catch (_: IllegalArgumentException) { }
            assertEquals(revision, document.revision)
            assertEquals("original", selectedText(0, document.size))
            assertFalse(document.canUndo)
        }
    }
    @Test fun `batch expansion beyond Unicode capacity leaves the document and undo history unchanged`() {
        val text = "a".repeat(1024)
        open(text)
        work {
            val revision = document.revision
            try {
                prepareReplacement(ReplaceRequest("a", "b".repeat(16 * 1024), ReplaceMode.LITERAL), JavaRegexRunner, { true })
                fail("Oversized batch must not be published")
            } catch (_: IllegalArgumentException) { }
            assertEquals(revision, document.revision)
            assertFalse(document.canUndo)
            assertEquals(text, selectedText(0, document.size))
            assertEquals(text, file.readText())
        }
    }

    @Test fun `unmappable output preserves editing and source until UTF8 conversion succeeds`() {
        open("café", Charset.forName("windows-1252"))
        work {
            edit(document.size, document.size, "😀")
            try { saveReplacement(); fail() } catch (_: LargeEditorSession.UnmappableOutput) { }
            assertTrue(writable); assertTrue(document.dirty)
            assertArrayEquals(TextEncoding.encode("café", charset), file.readBytes())
            saveAsUtf8()
            assertEquals("café😀", file.readText()); assertEquals(Charsets.UTF_8, charset)
            document.undo(); saveReplacement()
            assertEquals("café", file.readText())
        }
    }
    @Test fun `remote unknown size probes once and uses the same stream for disk-backed continuation`() {
        val text = "a".repeat(EditorLimits.SMALL_FILE_BYTES.toInt() + 10)
        file.writeText(text)
        var opens = 0; var bytesRead = 0
        val local = LocalFileSystem()
        FsRegistry.register(object : FileSystem by local {
            override val scheme = "unified-network"
            override fun stat(path: String) = local.stat(path)?.copy(scheme = scheme, size = 0)
            override fun openInput(file: XFile): java.io.InputStream {
                opens++
                return object : java.io.FilterInputStream(file.let { java.io.FileInputStream(it.path) }) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int = `in`.read(b, off, len).also { if (it > 0) bytesRead += it }
                }
            }
        })
        work { openUnified(XFile("unified-network", file.path, false), Charsets.UTF_8); window(document.size - 64) }
        assertFalse(session.fullText)
        assertEquals(1, opens); assertEquals(text.length, bytesRead)
    }
    private class Documents(private val file: File) : android.content.ContentProvider() {
        var flags = android.provider.DocumentsContract.Document.FLAG_SUPPORTS_WRITE
        override fun onCreate() = true
        override fun query(uri: android.net.Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?) =
            android.database.MatrixCursor(projection!!).apply {
                addRow(projection.map { when (it) {
                    android.provider.DocumentsContract.Document.COLUMN_FLAGS -> flags
                    android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID -> "root:text"
                    android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME -> file.name
                    android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE -> "text/plain"
                    android.provider.DocumentsContract.Document.COLUMN_SIZE -> file.length()
                    android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED -> file.lastModified()
                    else -> null
                } })
            }
        override fun getType(uri: android.net.Uri) = "text/plain"
        override fun insert(uri: android.net.Uri, values: android.content.ContentValues?): android.net.Uri? = error("unused")
        override fun update(uri: android.net.Uri, values: android.content.ContentValues?, selection: String?, args: Array<out String>?) = error("unused")
        override fun delete(uri: android.net.Uri, selection: String?, args: Array<out String>?) = error("unused")
    }
    @Test fun `SAF editing uses the original document URI and requires content write permission`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        file.writeText("original")
        val provider = Documents(file).apply {
            attachInfo(app, android.content.pm.ProviderInfo().apply { authority = "unified.documents"; grantUriPermissions = true; exported = true })
        }
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("unified.documents", provider)
        val tree = android.provider.DocumentsContract.buildTreeDocumentUri("unified.documents", "root:")
        val uri = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, "root:text")
        app.contentResolver.takePersistableUriPermission(tree,
            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        org.robolectric.Shadows.shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { file.inputStream() }
        org.robolectric.Shadows.shadowOf(app.contentResolver).registerOutputStreamSupplier(uri) { file.outputStream() }
        FsRegistry.register(com.twig.app.SafFileSystem(app))
        val entry = XFile("saf", uri.toString(), false, displayName = file.name)
        work {
            openUnified(entry, Charsets.UTF_8)
            assertTrue(fullText); assertTrue(writable)
            edit(0, document.size, "edited"); saveReplacement()
            assertEquals("edited", file.readText()); assertEquals(uri.toString(), currentFile().path)
            document.undo(); saveReplacement(); assertEquals("original", file.readText())
        }
        val local = LocalFileSystem()
        val saf = FsRegistry.of("saf")
        FsRegistry.register(object : FileSystem by local {
            override fun stat(path: String) = if (path == "/routed/source.txt") saf.stat(uri.toString()) else local.stat(path)
        })
        val routed = LargeEditorSession(app); store.put("routed", routed)
        runBlocking { routed.work {
            openUnified(XFile("file", "/routed/source.txt", false), Charsets.UTF_8)
            assertTrue(writable); assertEquals("saf", currentFile().scheme)
            edit(0, document.size, "routed"); saveReplacement(); assertEquals("routed", file.readText())
        }.await() }
        FsRegistry.register(local)
        provider.flags = android.provider.DocumentsContract.Document.FLAG_SUPPORTS_RENAME
        assertFalse(session.writable)
    }

    @Test fun `remote small files use a complete decode without another download`() {
        val text = "日本\n".repeat(1000)
        val cs = Charset.forName("Shift_JIS")
        file.writeBytes(TextEncoding.encode(text, cs))
        var downloaded = 0
        val local = LocalFileSystem()
        FsRegistry.register(object : FileSystem by local {
            override val scheme = "unified-network"
            override fun stat(path: String) = local.stat(path)?.copy(scheme = scheme)
            override fun openInput(file: XFile): java.io.InputStream {
                downloaded += file.let { File(it.path).length().toInt() }
                return java.io.FileInputStream(file.path)
            }
            override fun openRandom(file: XFile): RandomSource = error("Small files must use prefetched bytes")
        })
        work { openUnified(XFile("unified-network", file.path, false), cs); assertEquals(text, selectedText(0, document.size)) }
        assertTrue(session.fullText); assertEquals(file.length().toInt(), downloaded)
    }
}
