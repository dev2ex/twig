package com.twig.app.ui.largeeditor

import android.app.Application
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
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

    @Test fun `remote opening and distant highlighting never fetch skipped pages`() {
        val prefix = "\n".repeat(100) + "x".repeat(EditorLimits.SMALL_FILE_BYTES.toInt() - 100)
        file.writeText(prefix + "\n".repeat(10000))
        var downloaded = 0L
        var stats = 0
        val local = LocalFileSystem()
        FsRegistry.register(object : FileSystem by local {
            override val scheme = "unified-network"
            override fun stat(path: String): XFile? {
                stats++
                return local.stat(path)
            }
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
            assertEquals(65536L, downloaded)
            window(0, opening = true)
            assertEquals(2, stats)
            lineLocation(0)
            assertEquals(65536L, downloaded)
            assertNull(lineLocation(document.size).number)
            val page = window(document.size - 8192)
            val viewed = downloaded
            assertTrue(viewed < file.length())
            assertNotNull(highlight(page.start, page.text, "sample.kt"))
            assertEquals(viewed, downloaded)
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
    @Test fun `local replacement updates the timestamp and reopens with saved content`() {
        file.writeText("before")
        assertTrue(file.setLastModified(1_600_000_000_000L))
        val previousModified = file.lastModified()
        work {
            openUnified(XFile("file", file.path, false), Charsets.UTF_8)
            edit(0, document.size, "saved")
            saveReplacement()
        }
        assertTrue(file.lastModified() > previousModified)
        val next = LargeEditorSession(ApplicationProvider.getApplicationContext())
        store.put("reopened", next)
        runBlocking {
            next.work {
                openUnified(XFile("file", file.path, false), Charsets.UTF_8)
                assertEquals("saved", window(0).text)
                assertFalse(document.dirty)
            }.await()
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

    private fun changed() {
        file.writeText("external version with different size")
        work { try { verifySource(); fail() } catch (_: LargeEditorSession.SourceChanged) { } }
    }
    @Test fun `confirmed overwrite reconstructs Unicode and retains undo`() {
        open("original")
        work { edit(0, document.size, "editor") }
        changed()
        work {
            assertTrue(completeVersionAvailable())
            overwriteExternal(externalVersion())
            assertFalse(sourceConflict); assertFalse(document.dirty)
            assertEquals("editor", file.readText())
            document.undo(); assertEquals("original", window(0).text)
            saveOptimized(); assertEquals("original", file.readText())
        }
    }
    @Test fun `overwrite consent cannot authorize a later external generation`() {
        open("original")
        work { edit(0, document.size, "editor") }
        changed()
        val consent = work { externalVersion() }
        file.writeText("newer external version")
        work {
            try { overwriteExternal(consent); fail() } catch (_: LargeEditorSession.SourceChanged) { }
            assertTrue(document.dirty); assertTrue(sourceConflict)
        }
        assertEquals("newer external version", file.readText())
    }
    private fun recovery(): Map<String, ByteArray> {
        val out = java.io.ByteArrayOutputStream()
        work { writeRecovery(out) }
        val entries = linkedMapOf<String, ByteArray>()
        java.util.zip.ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break; entries[entry.name] = zip.readBytes() }
        }
        return entries
    }
    @Test fun `lazy in place conflict keeps accepted input and exports an honest incomplete recipe`() {
        file.writeText("original\n".repeat(130000))
        work { openUnified(XFile("file", file.path, false), Charsets.UTF_8); stopLineScan() }
        file.writeText("external")
        work {
            // Input already visible in the IME must survive discovering the changed source.
            try { edit(0, 8, "ACCEPTED"); fail() } catch (_: LargeEditorSession.SourceChanged) { }
            assertTrue(document.dirty); assertFalse(completeVersionAvailable())
            try { exportSnapshot(); fail() } catch (_: IllegalStateException) { }
        }
        val entries = recovery()
        assertTrue(entries.getValue("manifest.txt").toString(Charsets.UTF_8).contains("MISSING"))
        assertTrue(entries.filterKeys { it.startsWith("payload/") }.values.any { it.contentEquals("ACCEPTED".toByteArray()) })
        assertEquals("external", file.readText())
    }
    @Test fun `lazy atomic replacement can export from its stable old descriptor`() {
        val text = "original\n".repeat(130000)
        var replaced = false
        file.writeText(text)
        work {
            openUnified(XFile("file", file.path, false), Charsets.UTF_8); stopLineScan()
            edit(0, 8, "EDITOR")
            // Robolectric fstat follows its registered path; Android retains the opened inode.
            val originalStat = android.system.Os.stat(file.path)
            org.robolectric.util.ReflectionHelpers.setField(target, "descriptorStat",
                { _: java.io.FileDescriptor -> originalStat })
            org.robolectric.util.ReflectionHelpers.setField(target, "pathStat", { _: String ->
                if (!replaced) originalStat else android.system.StructStat(originalStat.st_dev, originalStat.st_ino + 1,
                    originalStat.st_mode, 1, 0, 0, 0, file.length(), 1, 1, 1, 4096, 1)
            })
            (target as LocalEditTarget).rememberVersion()
        }
        val external = File(directory, "external").apply { writeText("external") }
        assertTrue(external.renameTo(file)); replaced = true
        work {
            try { verifySource(); fail() } catch (_: LargeEditorSession.SourceChanged) { }
            assertTrue(completeVersionAvailable())
            val output = exportSnapshot()
            val saved = java.io.ByteArrayOutputStream(); output.copyTo(saved)
            assertEquals("EDITOR" + text.substring(8), saved.toString("UTF-8"))
            overwriteExternal(externalVersion())
            assertFalse(sourceConflict); assertEquals("EDITOR" + text.substring(8), file.readText())
        }
    }
    @Test fun `explicit backup retains original data for a later in place conflict`() {
        file.writeText("original\n".repeat(130000))
        work {
            openUnified(XFile("file", file.path, false), Charsets.UTF_8); stopLineScan()
            backupSnapshot(); edit(0, 8, "EDITOR")
        }
        changed()
        work {
            assertTrue(completeVersionAvailable())
            val snapshot = exportSnapshot(); val bytes = ByteArray(6); snapshot.readFully(0, bytes)
            assertEquals("EDITOR", bytes.toString(Charsets.UTF_8))
        }
    }
    @Test fun `deleted original ranges are unnecessary for complete recovery`() {
        file.writeText("original\n".repeat(130000))
        work {
            openUnified(XFile("file", file.path, false), Charsets.UTF_8); stopLineScan()
            edit(0, document.size, "only additions")
        }
        changed()
        work {
            assertTrue(completeVersionAvailable())
            overwriteExternal(externalVersion()); assertEquals("only additions", file.readText())
        }
    }

    @Test fun `remote conflict exports retained pages and additions without downloading missing base`() {
        file.writeText("original\n".repeat(350000))
        val local = LocalFileSystem()
        var downloaded = 0L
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
            edit(0, 8, "ACCEPTED")
        }
        val fetched = downloaded
        changed()
        work {
            assertFalse(completeVersionAvailable())
            try { exportSnapshot(); fail() } catch (_: IllegalStateException) { }
        }
        val entries = recovery()
        val manifest = entries.getValue("manifest.txt").toString(Charsets.UTF_8)
        assertTrue(manifest.contains("MISSING"))
        // The eight replacement bytes and every remaining byte of the viewed prefix survive.
        val retained = entries.filterKeys { it.startsWith("payload/") }.values.sumOf { it.size.toLong() }
        assertTrue(fetched >= 65536L)
        assertEquals(fetched, retained)
        assertEquals(fetched, downloaded)
    }
    @Test fun `remote recovery needs only referenced original pages and can explicitly replace`() {
        file.writeText("original\n".repeat(350000))
        val local = LocalFileSystem()
        FsRegistry.register(object : FileSystem by local { override val scheme = "unified-network" })
        work {
            openUnified(XFile("unified-network", file.path, false), Charsets.UTF_8)
            edit(65536, document.size, "")
            edit(0, 8, "EDITOR")
        }
        changed()
        work {
            assertTrue(completeVersionAvailable())
            overwriteExternal(externalVersion())
            assertFalse(sourceConflict); assertFalse(document.dirty)
            assertEquals(65534L, file.length()); assertTrue(file.readText().startsWith("EDITOR"))
            edit(document.size, document.size, "tail"); saveOptimized()
            assertTrue(file.readText().endsWith("tail"))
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

    @Test fun `conflict overwrite adopts the identity returned by rename`() {
        val local = LocalFileSystem()
        val updated = File(directory, "new-id")
        file.writeText("original")
        FsRegistry.register(object : FileSystem by local {
            override val scheme = "unified-network"
            override fun atomicOverwrite() = false
            override fun openInput(file: XFile) = File(file.path).inputStream()
            override fun parentOf(file: XFile) = XFile(scheme, directory.path, true)
            override fun list(dir: XFile) = local.list(dir.copy(scheme = "file")).map { it.copy(scheme = scheme) }
            override fun createFile(parent: XFile, name: String) = local.createFile(parent.copy(scheme = "file"), name)
            override fun delete(file: XFile) = local.delete(file.copy(scheme = "file"))
            override fun rename(file: XFile, newName: String): XFile {
                val name = if (newName == "text.txt") updated.name else newName
                return local.rename(file.copy(scheme = "file"), name).copy(scheme = scheme, displayName = newName)
            }
        })
        work {
            openUnified(XFile("unified-network", file.path, false), Charsets.UTF_8)
            edit(0, document.size, "edited")
            file.writeText("external change")
            assertThrows(LargeEditorSession.SourceChanged::class.java) { verifySource() }
            overwriteExternal(externalVersion())
            assertEquals(updated.path, currentFile().path)
            assertEquals("edited", updated.readText())
            verifySource()
            assertFalse(document.dirty)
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
            val cache = File(directory.parentFile, "large-editor")
            fun originals() = cache.listFiles()!!.filter { it.name.startsWith("editor-original-") }
            val baseline = originals().size
            edit(document.size, document.size, "!"); saveReplacement()
            assertEquals("exported!", copy.readText())
            document.undo(); saveReplacement()
            assertEquals("exported", copy.readText())
            assertEquals(baseline, originals().size)
            document.redo(); saveReplacement()
            assertEquals("exported!", copy.readText())
            assertEquals(baseline, originals().size)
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
    @Test fun `short remote preload cannot publish a truncated document and can be retried`() {
        file.writeText("complete")
        var short = true
        FsRegistry.register(object : FileSystem by LocalFileSystem() {
            override val scheme = "unified-network"
            override fun openInput(file: XFile) =
                (if (short) "com" else "complete").byteInputStream()
        })
        val entry = XFile("unified-network", file.path, false)
        work {
            assertThrows(java.io.EOFException::class.java) { openUnified(entry, Charsets.UTF_8) }
            assertFalse(sourceReady)
            short = false
            openUnified(entry, Charsets.UTF_8)
            assertEquals("complete", displayText())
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
        val modes = mutableListOf<String>()
        override fun openFile(uri: android.net.Uri, mode: String): ParcelFileDescriptor {
            modes.add(mode)
            return org.robolectric.shadow.api.Shadow.newInstanceOf(ParcelFileDescriptor::class.java)
        }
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
    @Implements(ParcelFileDescriptor::class)
    class TestDescriptor {
        @Implementation fun getFileDescriptor() = SafOs.disk.fd
        @Implementation fun close() { SafOs.closes++ }
    }

    @Implements(Os::class)
    @Suppress("UNUSED_PARAMETER")
    class SafOs {
        companion object {
            lateinit var disk: java.io.RandomAccessFile
            lateinit var path: String
            var seekable = true
            var failSync = false
            var closes = 0
            val writes = mutableListOf<Pair<Long, Int>>()
            @Implementation @JvmStatic fun fcntlInt(fd: FileDescriptor, cmd: Int, arg: Int) = OsConstants.O_RDWR
            @Implementation @JvmStatic fun fstat(fd: FileDescriptor) = com.twig.app.TrashOsShadow.stat(path)
            @Implementation @JvmStatic fun lseek(fd: FileDescriptor, offset: Long, whence: Int): Long {
                if (!seekable) throw ErrnoException("seek", OsConstants.ESPIPE)
                return 0
            }
            @Implementation @JvmStatic fun pwrite(fd: FileDescriptor, b: ByteArray, start: Int, count: Int, at: Long): Int {
                writes += at to count
                disk.seek(at)
                disk.write(b, start, count)
                return count
            }
            @Implementation @JvmStatic fun fsync(fd: FileDescriptor) {
                if (failSync) throw ErrnoException("fsync", OsConstants.EIO)
                disk.fd.sync()
            }
        }
    }

    @Test
    @Config(sdk = [34], shadows = [SafOs::class, TestDescriptor::class])
    fun `SAF saves a byte at its offset and never replays an uncertain write`() {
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
        val resolver = org.robolectric.Shadows.shadowOf(app.contentResolver)
        resolver.registerInputStreamSupplier(uri) { file.inputStream() }
        var replacements = 0
        resolver.registerOutputStreamSupplier(uri) { replacements++; file.outputStream() }
        FsRegistry.register(com.twig.app.SafFileSystem(app))
        SafOs.path = file.path
        java.io.RandomAccessFile(file, "rw").use { disk ->
            SafOs.disk = disk
            work {
                openUnified(XFile("saf", uri.toString(), false), Charsets.UTF_8)
                edit(4, 6, "X")
                assertFalse(prefersReplacement(plan()))
                saveOptimized()
                assertEquals("orXginal", file.readText())
                assertEquals(listOf(2L to 1), SafOs.writes)
                assertEquals(listOf("rw"), provider.modes)
                assertEquals(0, replacements)
                assertEquals(1, SafOs.closes)
                document.undo()
                saveOptimized()
                assertEquals("original", file.readText())
                edit(0, 2, "")
                assertTrue(prefersReplacement(plan()))
                saveOptimized()
                assertEquals("riginal", file.readText())
                assertEquals(1, replacements)
                SafOs.seekable = false
                edit(2, 4, "Z")
                saveOptimized()
                assertEquals("rZginal", file.readText())
                assertEquals(2, replacements)
                SafOs.seekable = true
                SafOs.failSync = true
                edit(4, 6, "Y")
                assertThrows(InPlaceSave.PartialSave::class.java) { saveOptimized() }
                assertTrue(failedInPlace)
                assertEquals(2, replacements)
                assertEquals(4, SafOs.closes)
            }
        }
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
        // Simulate a provider that ignores truncation and leaves the original tail.
        org.robolectric.Shadows.shadowOf(app.contentResolver).registerOutputStreamSupplier(uri) {
            java.io.ByteArrayOutputStream()
        }
        runBlocking { routed.work {
            edit(0, document.size, "x")
            assertThrows(InPlaceSave.PartialSave::class.java) { saveReplacement() }
            assertTrue(document.dirty)
            assertTrue(failedInPlace)
        }.await() }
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
