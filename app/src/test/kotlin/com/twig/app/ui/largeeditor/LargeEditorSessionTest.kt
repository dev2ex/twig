package com.twig.app.ui.largeeditor

import android.app.Application
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.twig.core.edit.SaveKind
import com.twig.core.edit.readFully
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class LargeEditorSessionTest {
    @Test fun `cached regex navigation wraps only with complete results and skips current empty hits`() {
        val first = com.twig.core.edit.TextMatch(2, 5, "")
        val last = com.twig.core.edit.TextMatch(9, 9, "")
        val index = LargeEditorSession.SearchIndex(1, listOf(first, last))
        assertEquals(first to false, index.navigate(0, null, false, 2))
        assertEquals(last to false, index.navigate(2, first, false, 2))
        assertEquals(first to true, index.navigate(9, last, false, 2))
        assertEquals(last to true, index.navigate(2, first, true, 2))
        assertEquals(first to false, index.navigate(9, last, true, 2))
        assertNull(index.navigate(9, last, false, 1))
        assertNull(index.navigate(20, null, true, 1))
    }

    private lateinit var directory: File
    private lateinit var file: File
    private lateinit var session: LargeEditorSession
    private val store = ViewModelStore()
    @Before fun setup() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        directory = File(app.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        file = File(directory, "source.txt")
        session = LargeEditorSession(app)
        store.put("session", session)
    }
    @After fun cleanup() { store.clear(); directory.deleteRecursively() }
    private fun <T> work(block: LargeEditorSession.() -> T): T = runBlocking { session.work(block).await() }

    private fun awaitIndexing() {
        repeat(1000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(20, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!session.lineScanRunning.value) return
            Thread.sleep(3)
        }
        fail("Background line indexing did not complete")
    }

    @Test fun `local line scanning survives edits save undo and redo without rebuilding original counts`() {
        file.writeText("row\r\n".repeat(40000))
        work { open(file.path, Charsets.UTF_8) }
        assertFalse(session.lineScanRunning.value)
        session.startLineScan()
        awaitIndexing()
        assertEquals(40001L, work { lineLocation(document.size).number })
        work { edit(0, 0, "中\n"); saveOptimized() }
        assertEquals(40002L, work { lineLocation(document.size).number })
        work { document.undo() }
        assertEquals(40001L, work { lineLocation(document.size).number })
        work { document.redo(); saveReplacement() }
        assertEquals(40002L, work { lineLocation(document.size).number })
        assertEquals("中\n" + "row\r\n".repeat(40000), file.readText())
    }

    @Test fun `remote pages index opportunistically and full scan requires an explicit request`() {
        val local = com.twig.fs.local.LocalFileSystem()
        val downloaded = java.util.concurrent.atomic.AtomicLong()
        val remote = object : com.twig.core.FileSystem by local {
            override val scheme = "editor-lines-remote"
            override fun openRandom(file: com.twig.core.XFile): com.twig.core.RandomSource {
                val disk = RandomAccessFile(file.path, "r")
                return object : com.twig.core.RandomSource {
                    override fun length() = disk.length()
                    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                        disk.seek(position)
                        return disk.read(buffer, offset, length).also { if (it > 0) downloaded.addAndGet(it.toLong()) }
                    }
                    override fun close() = disk.close()
                }
            }
        }
        com.twig.core.FsRegistry.register(remote)
        file.writeText("row\n".repeat(200000))
        try {
            work { open(com.twig.core.XFile(remote.scheme, file.path, false), Charsets.UTF_8) }
            assertFalse(session.lineScanRunning.value)
            assertNull(work { lineLocation(document.size).number })
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(com.twig.core.edit.LineIndex.Jump.NeedsScan,
                work { jumpToLine(150000, false) { true } })
            assertEquals(65536L, downloaded.get())
            work { window(document.size - 8192) }
            assertNull(work { lineLocation(document.size).number })
            assertTrue(downloaded.get() < file.length())
            session.startLineScan()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            session.stopLineScan()
            session.startLineScan() // A cancelled predecessor must not clear the new job's state.
            awaitIndexing()
            assertEquals(200001L, work { lineLocation(document.size).number })
            assertEquals(file.length(), downloaded.get())
            work { edit(0, 0, "\n") }
            assertEquals(200002L, work { lineLocation(document.size).number })
            work { document.undo() }
            assertEquals(200001L, work { lineLocation(document.size).number })
            assertEquals(file.length(), downloaded.get())
        } finally { com.twig.core.FsRegistry.unregister(remote.scheme) }
    }

    @Test fun `batch preview cancellation and commit preserve disk and undo across save`() {
        file.writeText("a=1\r\na=2\r\n")
        work { open(file.path, null) }
        val request = com.twig.core.edit.ReplaceRequest("a=(\\d)", "b=${'$'}1${'$'}1", com.twig.core.edit.ReplaceMode.REGEX_LINES)
        val first = work { prepareReplacement(request, com.twig.core.edit.JavaRegexRunner, { true }) }
        assertEquals(2L, first.result.count)
        assertFalse(work { document.dirty })
        assertEquals("a=1\r\na=2\r\n", file.readText())
        work { discardReplacement() }
        assertFalse(work { document.canUndo })
        val second = work { prepareReplacement(request, com.twig.core.edit.JavaRegexRunner, { true }) }
        work { applyReplacement(second) }
        assertTrue(work { document.dirty })
        work { saveOptimized() }
        assertEquals("b=11\r\nb=22\r\n", file.readText())
        assertTrue(work { document.undo() }); assertFalse(work { document.canUndo })
        work { saveReplacement() }
        assertEquals("a=1\r\na=2\r\n", file.readText())
    }

    @Test fun `cancelled and stale batches cannot overwrite queued edits`() {
        file.writeText("aaaa")
        work { open(file.path, null) }
        val request = com.twig.core.edit.ReplaceRequest("a", "z")
        try {
            work { prepareReplacement(request, com.twig.core.edit.JavaRegexRunner, { false }) }
            fail("Cancellation must fail")
        } catch (_: java.io.InterruptedIOException) { }
        assertFalse(work { document.dirty })
        val prepared = work { prepareReplacement(request, com.twig.core.edit.JavaRegexRunner, { true }) }
        work { edit(4, 4, "!") }
        try { work { applyReplacement(prepared) }; fail("Stale batch must fail") }
        catch (_: IllegalStateException) { }
        work { discardReplacement(); saveOptimized() }
        assertEquals("aaaa!", file.readText())
        assertTrue(work { document.undo() }); assertFalse(work { document.canUndo })
    }

    @Test fun `expired batch scratch is reclaimed while exported snapshots stay readable`() {
        file.writeText("a")
        work { open(file.path, null) }
        val initial = work { prepareReplacement(com.twig.core.edit.ReplaceRequest("a", "b"), com.twig.core.edit.JavaRegexRunner, { true }) }
        work { applyReplacement(initial) }
        val exported = work { exportSnapshot() }
        val expired = work { prepareReplacement(com.twig.core.edit.ReplaceRequest("b", "a"), com.twig.core.edit.JavaRegexRunner, { true }) }
        work { applyReplacement(expired) }
        repeat(140) { n ->
            val from = if (n % 2 == 0) "a" else "b"
            val to = if (n % 2 == 0) "b" else "a"
            work {
                val next = prepareReplacement(com.twig.core.edit.ReplaceRequest(from, to), com.twig.core.edit.JavaRegexRunner, { true })
                applyReplacement(next)
            }
        }
        assertEquals("b", ByteArray(1).also { exported.readFully(0, it) }.toString(Charsets.UTF_8))
        assertThrows(java.io.IOException::class.java) { expired.result.snapshot.readFully(0, ByteArray(1)) }
        work { releaseExport(exported) }
        assertThrows(java.io.IOException::class.java) { exported.readFully(0, ByteArray(1)) }
        work { saveOptimized() }
        assertEquals("a", file.readText())
    }

    @Test fun `single regex replacement retains revision and undo across saving`() {
        file.writeText("a=12\r\nb=34\r\n")
        work { open(file.path, null) }
        val request = com.twig.core.edit.ReplaceRequest("([ab])=(\\d+)", "${'$'}2:${'$'}1", com.twig.core.edit.ReplaceMode.REGEX_LINES)
        val found = work { find(request, 0, false, com.twig.core.edit.JavaRegexRunner, { true })!! }
        work { replaceFound(found); saveOptimized() }
        assertEquals("12:a\r\nb=34\r\n", file.readText())
        try { work { replaceFound(found) }; fail("A stale match must not be applied") }
        catch (_: IllegalStateException) { }
        assertTrue(work { document.undo() })
        work { saveOptimized() }; assertEquals("a=12\r\nb=34\r\n", file.readText())
    }

    @Test fun `queued commits execute in submission order and survive save and undo`() {
        file.writeText("head\n")
        work { open(file.path, null) }
        val tasks = (0 until 200).map { n -> session.work { edit(5L + n, 5L + n, "${n % 10}") } }
        runBlocking { tasks.forEach { it.await() } }
        assertEquals(SaveKind.APPEND, work { plan().kind })
        work { saveOptimized() }
        assertEquals("head\n" + (0 until 200).joinToString("") { "${it % 10}" }, file.readText())
        work { document.undo(); saveOptimized() }
        assertEquals(204, file.length())
    }

    @Test fun `temporary replacement and later in place saving retain original source data`() {
        val original = "中文😀\r\n".repeat(5000)
        file.writeText(original)
        work { open(file.path, null); edit(0, 0, "header\n"); saveReplacement() }
        assertEquals("header\n$original", file.readText())
        work { edit(0, 6, "HEADER"); saveOptimized() }
        assertEquals("HEADER\n$original", file.readText())
        work { document.undo(); document.undo(); saveReplacement() }
        assertEquals(original, file.readText())
    }

    @Test fun `optimized save replaces broad shifts but keeps tail shifts in place and undo valid`() {
        val initial = "a".repeat(900)
        for (at in listOf(450L, 600L, 601L, 899L)) {
            session = LargeEditorSession(ApplicationProvider.getApplicationContext())
            store.put("session-$at", session)
            file = File(directory, "source-$at.txt")
            file.writeText(initial)
            work { open(file.path, null) }
            val previous = work { target }
            work { edit(at, at, "b"); saveOptimized() }
            assertEquals(at <= 600, work { target !== previous })
            assertEquals(initial.take(at.toInt()) + "b" + initial.drop(at.toInt()), file.readText())
            work { document.undo(); saveOptimized() }
            assertEquals(initial, file.readText())
        }
    }

    @Test fun `UTF16 BOM survives text edits and end truncation`() {
        val cs = Charsets.UTF_16LE
        val initial = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "甲😀乙".toByteArray(cs)
        file.writeBytes(initial)
        work { open(file.path, cs); edit(4, 8, "中文"); saveOptimized() }
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "甲中文乙".toByteArray(cs), file.readBytes())
        work { edit(8, 10, ""); saveOptimized() }
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "甲中文".toByteArray(cs), file.readBytes())
    }

    @Test fun `capable remote session patches appends truncates and keeps saved undo`() {
        val local = com.twig.fs.local.LocalFileSystem()
        var written = 0L
        var replacements = 0
        val remote = object : com.twig.core.FileSystem by local, com.twig.core.RandomWrite {
            override val scheme = "editor-selective-session"
            override fun openOutput(file: com.twig.core.XFile, append: Boolean): java.io.OutputStream {
                replacements++; return local.openOutput(file, append)
            }
            override fun openRandomWrite(file: com.twig.core.XFile): com.twig.core.RandomWriteHandle {
                val disk = RandomAccessFile(file.path, "rw")
                return object : com.twig.core.RandomWriteHandle {
                    override fun length() = disk.length()
                    override fun writeAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                        disk.seek(position); disk.write(buffer, offset, length); written += length; return length
                    }
                    override fun truncate(length: Long) = disk.setLength(length)
                    override fun sync(): Boolean { disk.fd.sync(); return true }
                    override fun close() = disk.close()
                }
            }
        }
        com.twig.core.FsRegistry.register(remote)
        val initial = "abcdefghij\n".repeat(100000)
        file.writeText(initial)
        try {
            work { open(com.twig.core.XFile(remote.scheme, file.path, false), Charsets.UTF_8) }
            assertTrue(session.selectiveRemote)
            work { edit(700000, 700003, "XYZ"); saveOptimized() }
            assertEquals(3L, written); assertEquals(0, replacements)
            assertEquals(initial.take(700000) + "XYZ" + initial.drop(700003), file.readText())
            work { edit(document.size, document.size, "tail"); saveOptimized() }
            assertEquals(7L, written)
            work { edit(document.size - 4, document.size, ""); saveOptimized() }
            assertEquals(7L, written)
            work { while (document.undo()) saveOptimized() }
            assertEquals(initial, file.readText()); assertEquals(0, replacements)
        } finally { com.twig.core.FsRegistry.unregister(remote.scheme) }
    }

    @Test fun `remote session routes a tiny patch to replacement and preserves saved undo`() {
        val local = com.twig.fs.local.LocalFileSystem()
        val remote = object : com.twig.core.FileSystem by local { override val scheme = "editor-remote-test" }
        com.twig.core.FsRegistry.register(remote)
        val initial = "中文😀\n".repeat(10000)
        file.writeText(initial)
        try {
            work { open(com.twig.core.XFile(remote.scheme, file.path, false), Charsets.UTF_8) }
            assertTrue(session.remote)
            work { edit(0, 3, "文"); saveOptimized() }
            assertEquals("文" + initial.drop(1), file.readText())
            assertFalse(work { document.dirty })
            work { document.undo(); saveOptimized() }
            assertEquals(initial, file.readText())
        } finally { com.twig.core.FsRegistry.unregister(remote.scheme) }
    }

    @Test fun `external change is detected before overwriting`() {
        file.writeText("original")
        work { open(file.path, null); edit(0, 1, "O") }
        file.writeText("externally changed")
        assertThrows(Exception::class.java) { work { saveOptimized() } }
        assertEquals("externally changed", file.readText())
    }

    @Test fun `one gigabyte sparse UTF8 file opens and appends without materializing it`() {
        val size = 1024L * 1024 * 1024
        RandomAccessFile(file, "rw").use { it.setLength(size); it.seek(0); it.write("text\n".toByteArray()) }
        work { open(file.path, Charsets.UTF_8) }
        val window = work { window(size - 128) }
        assertEquals(size - 128, window.start); assertEquals(size, window.end)
        assertEquals(128, window.text.length)
        work { edit(size, size, "tail"); saveOptimized() }
        assertEquals(size + 4, file.length())
        RandomAccessFile(file, "r").use { it.seek(size); assertEquals(116, it.read()) }
    }
}
