package com.twig.app.ui

import android.app.Application
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ui.largeeditor.LargeEditorSession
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
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class HexEditorSessionTest {
    private val store = ViewModelStore()
    private lateinit var file: File
    private lateinit var session: HexEditorSession
    @Before fun setup() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        file = File(app.cacheDir, "hex-${UUID.randomUUID()}.bin")
        session = HexEditorSession(app); store.put("hex", session)
        FsRegistry.register(LocalFileSystem())
    }
    @After fun cleanup() { store.clear(); file.delete(); FsRegistry.unregister("hex-network") }
    private fun <T> work(block: HexEditorSession.() -> T): T = runBlocking { session.work { session.block() }.await() }
    private fun open(bytes: ByteArray) { file.writeBytes(bytes); work { openBytes(XFile("file", file.path, false)) } }
    private fun bytes() = work { readBytes(document.snapshot(), 0, document.size.toInt()) }
    @Test fun `binary editing remains independent of text codec acceptance`() {
        // Reproduce a platform rejecting the placeholder text charset. Binary IO must
        // never consult the text line index or encoding support classification.
        val field = TextEncoding::class.java.getDeclaredField("kinds").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val kinds = field.get(null) as MutableMap<String, Any>
        val unsupported = TextEncoding::class.java.declaredClasses.first { it.simpleName == "Kind" }
            .enumConstants.first { (it as Enum<*>).name == "UNSUPPORTED" }
        val name = Charsets.ISO_8859_1.name()
        val old = kinds.put(name, unsupported)
        try {
            open(byteArrayOf(0, -1, 3))
            work {
                assertTrue(initialized); assertTrue(writable)
                startLineScan(); assertFalse(lineScanRunning.value)
                replaceBytes(1, 1, byteArrayOf(-2)); saveOptimized()
            }
            assertArrayEquals(byteArrayOf(0, -2, 3), file.readBytes())
        } finally { if (old == null) kinds.remove(name) else kinds[name] = old }
    }

    @Test fun `arbitrary binary BOM invalid UTF8 and empty files never need decoding`() {
        val data = byteArrayOf(-1, -2, 0, -1, -128, 3)
        open(data)
        work { assertFalse(fullText); assertTrue(writable); assertEquals(0, documentBom) }
        assertArrayEquals(data, bytes())
        work { replaceBytes(0, 1, byteArrayOf(4)); saveOptimized() }
        assertArrayEquals(byteArrayOf(4, -2, 0, -1, -128, 3), file.readBytes())
    }
    @Test fun `save plans distinguish overwrite append truncate and shifted tail`() {
        open(ByteArray(4096) { it.toByte() })
        work {
            replaceBytes(100, 2, byteArrayOf(7, 8)); assertEquals(SaveKind.OVERWRITE, plan().kind)
            assertEquals(2L, saveOptimized().writeBytes)
            replaceBytes(document.size, 0, byteArrayOf(9, 10)); assertEquals(SaveKind.APPEND, plan().kind); saveOptimized()
            replaceBytes(document.size - 2, 2, byteArrayOf()); assertEquals(SaveKind.TRUNCATE, plan().kind); saveOptimized()
            replaceBytes(4000, 0, byteArrayOf(11)); assertEquals(SaveKind.REWRITE, plan().kind)
            assertEquals(97L, plan().writeBytes); saveOptimized()
            assertEquals(4097L, file.length()); assertEquals(11, file.readBytes()[4000].toInt())
            document.undo(); saveOptimized(); assertEquals(4096L, file.length())
        }
    }
    @Test fun `edits and search span original and inserted binary ranges`() {
        open(byteArrayOf(1, 2, 3, 4, 5))
        work {
            replaceBytes(2, 1, byteArrayOf(8, 9))
            assertEquals(listOf(1L), searchBytes(byteArrayOf(2, 8, 9, 4), false, 10) { true })
            document.undo(); assertTrue(searchBytes(byteArrayOf(8, 9), false, 10) { true }.isEmpty())
            document.redo(); saveReplacement()
        }
        assertArrayEquals(byteArrayOf(1, 2, 8, 9, 4, 5), file.readBytes())
    }
    @Test fun `empty original can append and undo after save`() {
        open(byteArrayOf())
        work {
            replaceBytes(0, 0, byteArrayOf(0, -1)); saveOptimized()
            assertEquals(2L, file.length()); document.undo(); saveOptimized()
            assertEquals(0L, file.length())
        }
    }
    @Test fun `large external conflict preserves edits and cached display without loading new bytes`() {
        open(ByteArray(2 * 1024 * 1024) { it.toByte() })
        work { replaceBytes(0, 1, byteArrayOf(99)); refreshDisplay() }
        val display = work { displaySource() }
        runBlocking { display.load(0) }
        file.writeBytes(byteArrayOf(42))
        work {
            try { verifySource(); fail() } catch (_: LargeEditorSession.SourceChanged) { }
            assertFalse(completeVersionAvailable()); assertTrue(document.dirty)
            try { exportSnapshot(); fail() } catch (_: IllegalStateException) { }
        }
        assertEquals(99.toByte(), display.peek(0, 1)!![0])
        try { runBlocking { display.load(1) }; fail() } catch (_: LargeEditorSession.SourceChanged) { }
        val out = java.io.ByteArrayOutputStream(); work { writeRecovery(out) }
        var manifest = ""; var accepted = false
        java.util.zip.ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break; val bytes = zip.readBytes()
                if (entry.name == "manifest.txt") manifest = String(bytes)
                else if (bytes.contentEquals(byteArrayOf(99))) accepted = true
            }
        }
        assertTrue(manifest.contains("MISSING")); assertTrue(accepted)
        assertArrayEquals(byteArrayOf(42), file.readBytes())
    }
    @Test fun `Save as adopts bytes but leaves later edits dirty and keeps undo`() {
        open(byteArrayOf(0, -1, 3))
        val copy = File(file.parentFile, file.name + ".copy")
        try { work {
            replaceBytes(0, 1, byteArrayOf(9))
            val content = document.snapshot(); val exported = exportSnapshot()
            copy.outputStream().use { exported.copyTo(it) }
            replaceBytes(document.size, 0, byteArrayOf(7))
            adoptSaved(XFile("file", copy.path, false), XFile("file", copy.parent!!, true), exported, content = content)
            assertTrue(document.dirty); saveOptimized(); assertEquals(4L, copy.length())
            document.undo(); saveOptimized(); assertEquals(3L, copy.length())
        } } finally { copy.delete() }
        assertArrayEquals(byteArrayOf(0, -1, 3), file.readBytes())
    }
    @Test fun `known large remote opens without preloading original bytes`() {
        var fetched = 0L
        val size = 8L * 1024 * 1024 * 1024
        val local = LocalFileSystem()
        FsRegistry.register(object : FileSystem by local {
            override val scheme = "hex-network"
            override fun stat(path: String) = XFile(scheme, path, false, size = size, lastModified = 1)
            override fun openRandom(file: XFile) = object : RandomSource {
                override fun length() = size
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                    fetched += length; buffer.fill(7, offset, offset + length); return length
                }
                override fun close() {}
            }
        })
        work {
            openBytes(XFile("hex-network", "/virtual", false)); assertEquals(size, document.size)
            assertEquals(0L, fetched); refreshDisplay()
        }
        runBlocking { work { displaySource() }.load(0) }
        assertEquals(65536L, fetched)
    }
    @Test fun `viewed local bytes allow complete conflict recovery across inserted ranges`() {
        open(byteArrayOf(1, 2, 3, 4))
        work {
            replaceBytes(1, 1, byteArrayOf(8, 9))
            assertArrayEquals(byteArrayOf(1, 8, 9, 3, 4), readBytes(document.snapshot(), 0, 5))
        }
        file.writeBytes(byteArrayOf(42))
        work {
            try { verifySource(); fail() } catch (_: LargeEditorSession.SourceChanged) { }
            assertTrue(completeVersionAvailable())
            overwriteExternal(externalVersion()); assertFalse(document.dirty)
        }
        assertArrayEquals(byteArrayOf(1, 8, 9, 3, 4), file.readBytes())
    }

    @Test fun `small prefetched remote bytes remain exportable after external change`() {
        file.writeBytes(byteArrayOf(0, -1, 3))
        val local = LocalFileSystem()
        FsRegistry.register(object : FileSystem by local {
            override val scheme = "hex-network"
            override fun openInput(entry: XFile) = file.inputStream()
        })
        work { openBytes(XFile("hex-network", file.path, false)); replaceBytes(0, 1, byteArrayOf(9)) }
        file.writeBytes(byteArrayOf(42))
        work {
            try { verifySource(); fail() } catch (_: LargeEditorSession.SourceChanged) { }
            assertTrue(completeVersionAvailable())
            val snapshot = exportSnapshot(); val bytes = ByteArray(3); snapshot.readFully(0, bytes)
            assertArrayEquals(byteArrayOf(9, -1, 3), bytes)
        }
    }
    @Test fun `a source change during remote prefetch cannot become the new save baseline`() {
        file.writeBytes(byteArrayOf(0, -1, 3))
        val local = LocalFileSystem()
        FsRegistry.register(object : FileSystem by local {
            override val scheme = "hex-network"
            override fun openInput(entry: XFile): java.io.InputStream {
                val input = file.readBytes().inputStream()
                file.writeBytes(byteArrayOf(42))
                return input
            }
        })
        work {
            try { openBytes(XFile("hex-network", file.path, false)); fail() }
            catch (_: LargeEditorSession.SourceChanged) { }
            assertFalse(initialized)
        }
    }

    @Test fun `confirmed bytes survive discovering a conflict before they can be displayed`() {
        open(byteArrayOf(1, 2, 3, 4))
        file.writeBytes(byteArrayOf(42))
        work {
            try { replaceBytes(1, 1, byteArrayOf(99)); fail() }
            catch (_: LargeEditorSession.SourceChanged) { }
            assertTrue(document.dirty); assertTrue(sourceConflict)
            val addition = document.snapshot().ranges().single { it.source is EditSpool }
            val retained = ByteArray(addition.length.toInt()); addition.source.readFully(addition.offset, retained)
            assertArrayEquals(byteArrayOf(99), retained)
        }
        assertArrayEquals(byteArrayOf(42), file.readBytes())
    }

    @Test fun `editing rejects malformed hex instead of silently losing nibbles`() {
        assertArrayEquals(byteArrayOf(0, -1, 26), HexEditorSession.parseBytes("0x00, FF 1a"))
        for (input in listOf("F", "0Z", "AA-FF", "12 345")) {
            try { HexEditorSession.parseBytes(input); fail(input) } catch (_: IllegalArgumentException) { }
        }
    }
}
