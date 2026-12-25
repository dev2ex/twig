package com.twig.app.ui.hex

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
    @Test fun `binary batch shares atomic publication save and undo with text batches`() {
        open(ByteArray(10000) { 1 })
        val prepared = work { prepareByteReplacement(byteArrayOf(1), byteArrayOf(2, 3)) }
        assertEquals(10000L, prepared.result.count)
        work { assertFalse(document.dirty); applyReplacement(prepared); saveOptimized() }
        assertArrayEquals(ByteArray(20000) { if (it % 2 == 0) 2 else 3 }, file.readBytes())
        work { assertTrue(document.undo()); saveOptimized() }
        assertArrayEquals(ByteArray(10000) { 1 }, file.readBytes())
        work { assertTrue(document.redo()) }
        assertEquals(20000, bytes().size)
    }
    @Test fun `batch scratch survives concurrent exports until the last reference is released`() {
        open(byteArrayOf(1, 2))
        val cache = File(file.parentFile, "large-editor")
        fun spools() = cache.listFiles()!!.filter { it.name.startsWith("twig-edit-") }.toSet()
        val before = spools()
        work {
            applyReplacement(prepareByteReplacement(byteArrayOf(1), byteArrayOf(9)))
            val added = spools() - before
            assertTrue(added.isNotEmpty())
            val first = exportSnapshot()
            val second = backupSnapshot()
            assertTrue(document.undo())
            replaceBytes(0, 1, byteArrayOf(3))
            releaseExport(first)
            assertArrayEquals(byteArrayOf(9, 2), readBytes(second, 0, 2))
            releaseExport(second)
            assertTrue(added.none { it.exists() })
        }
    }

    @Test fun `stale binary batch cannot overwrite a newer document revision`() {
        open(byteArrayOf(1, 2, 1))
        val prepared = work { prepareByteReplacement(byteArrayOf(1), byteArrayOf(9)) }
        work { replaceBytes(0, 1, byteArrayOf(8)) }
        try { work { applyReplacement(prepared) }; fail("Expected stale revision") }
        catch (_: IllegalStateException) { }
        work { discardReplacement() }
        assertArrayEquals(byteArrayOf(8, 2, 1), bytes())
    }
    @Test fun `cancelled binary preparation leaves document clean and can be retried`() {
        open(ByteArray(200000) { 1 })
        var active = true
        try {
            work { prepareByteReplacement(byteArrayOf(1), byteArrayOf(2), active = { active },
                progress = { _, _ -> active = false }) }
            fail("Expected cancellation")
        } catch (_: java.io.InterruptedIOException) { }
        work {
            assertFalse(document.dirty); assertFalse(document.undo())
            val retry = prepareByteReplacement(byteArrayOf(1), byteArrayOf())
            applyReplacement(retry); assertEquals(0L, document.size)
        }
    }
    @Test fun `source change during binary scan rejects the batch before publication`() {
        open(ByteArray(200000) { 1 })
        var changed = false
        try {
            work { prepareByteReplacement(byteArrayOf(1), byteArrayOf(2), progress = { _, _ ->
                if (!changed) { file.appendBytes(byteArrayOf(3)); changed = true }
            }) }
            fail("Expected external source conflict")
        } catch (_: LargeEditorSession.SourceChanged) { }
        work { assertFalse(document.dirty); assertEquals(200000L, document.size) }
    }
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
    @Test fun `all known remote sizes open lazily with one bounded first page`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val local = LocalFileSystem()
        for (size in listOf(1L, 65535L, 65536L, 65537L, 1048576L, 1048577L)) {
            var fetched = 0L
            FsRegistry.register(object : FileSystem by local {
                override val scheme = "hex-network"
                override fun stat(path: String) = XFile(scheme, path, false, size = size, lastModified = 1)
                override fun openInput(entry: XFile): java.io.InputStream = error("Known-size Hex must not preload")
                override fun openRandom(entry: XFile) = object : RandomSource {
                    override fun length() = size
                    override fun readAt(at: Long, bytes: ByteArray, offset: Int, length: Int): Int {
                        val count = minOf(length.toLong(), size - at).toInt()
                        fetched += count; bytes.fill(7, offset, offset + count); return count
                    }
                    override fun close() {}
                }
            })
            val editor = HexEditorSession(app); store.put("size-$size", editor)
            runBlocking { editor.work {
                openBytes(XFile("hex-network", "/virtual", false))
                assertEquals(size, document.size); assertEquals("size=$size", 0L, fetched)
                assertArrayEquals(byteArrayOf(7), readBytes(document.snapshot(), 0, 1))
                assertEquals("size=$size", minOf(size, 65536), fetched)
                readBytes(document.snapshot(), 0, 1); assertEquals(minOf(size, 65536), fetched)
            }.await() }
        }
    }
    @Test fun `unread small remote base cannot be fabricated after an external edit`() {
        file.writeBytes(ByteArray(128 * 1024) { 7 })
        val local = LocalFileSystem()
        FsRegistry.register(object : FileSystem by local {
            override val scheme = "hex-network"
            override fun openInput(entry: XFile): java.io.InputStream = error("Unexpected full preload")
        })
        work { openBytes(XFile("hex-network", file.path, false)); replaceBytes(0, 1, byteArrayOf(9)) }
        file.writeBytes(byteArrayOf(42))
        work {
            try { verifySource(); fail() } catch (_: LargeEditorSession.SourceChanged) { }
            assertFalse(completeVersionAvailable()); assertTrue(document.dirty)
            try { exportSnapshot(); fail() } catch (_: IllegalStateException) { }
        }
    }
    @Test fun `unknown length Hex uses the same fallback stream and remains editable`() {
        val original = ByteArray(2 * 1024 * 1024) { it.toByte() }
        file.writeBytes(original)
        var streams = 0
        val local = LocalFileSystem()
        FsRegistry.register(object : FileSystem by local {
            override val scheme = "hex-network"
            override fun stat(path: String) = local.stat(path)?.copy(size = 0)
            override fun openInput(entry: XFile): java.io.InputStream { streams++; return file.inputStream() }
            override fun openRandom(entry: XFile): RandomSource = error("Fallback must own the bytes")
        })
        work {
            openBytes(XFile("hex-network", file.path, false))
            assertEquals(original.size.toLong(), document.size); assertEquals(1, streams)
            assertArrayEquals(original.copyOfRange(65535, 65540), readBytes(document.snapshot(), 65535, 5))
            replaceBytes(65536, 1, byteArrayOf(7)); document.undo()
            assertArrayEquals(original.copyOfRange(65535, 65540), readBytes(document.snapshot(), 65535, 5))
        }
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

    @Test fun `fully viewed small remote bytes remain exportable after external change`() {
        file.writeBytes(byteArrayOf(0, -1, 3))
        val local = LocalFileSystem()
        FsRegistry.register(object : FileSystem by local {
            override val scheme = "hex-network"
            override fun openInput(entry: XFile) = file.inputStream()
        })
        work {
            openBytes(XFile("hex-network", file.path, false))
            readBytes(document.snapshot(), 0, 3)
            replaceBytes(0, 1, byteArrayOf(9))
        }
        file.writeBytes(byteArrayOf(42))
        work {
            try { verifySource(); fail() } catch (_: LargeEditorSession.SourceChanged) { }
            assertTrue(completeVersionAvailable())
            val snapshot = exportSnapshot(); val bytes = ByteArray(3); snapshot.readFully(0, bytes)
            assertArrayEquals(byteArrayOf(9, -1, 3), bytes)
        }
    }
    @Test fun `a source change during unknown length fallback cannot become the new save baseline`() {
        file.writeBytes(byteArrayOf(0, -1, 3))
        val local = LocalFileSystem()
        FsRegistry.register(object : FileSystem by local {
            override val scheme = "hex-network"
            override fun stat(path: String) = local.stat(path)?.copy(size = 0)
            override fun openInput(entry: XFile): java.io.InputStream {
                val input = file.readBytes().inputStream()
                val changedTime = file.lastModified() + 2000
                file.writeBytes(byteArrayOf(42)); file.setLastModified(changedTime)
                return input
            }
        })
        work {
            try { openBytes(XFile("hex-network", file.path, false)); fail() }
            catch (_: LargeEditorSession.SourceChanged) { }
            assertFalse(initialized)
        }
    }

    @Test fun `retry after a failed length probe discards stale preloaded bytes`() {
        file.writeBytes(byteArrayOf(0, -1, 3))
        var unknown = true
        var streams = 0
        val local = LocalFileSystem()
        FsRegistry.register(object : FileSystem by local {
            override val scheme = "hex-network"
            override fun stat(path: String) = local.stat(path)?.let { if (unknown) it.copy(size = 0) else it }
            override fun openInput(entry: XFile): java.io.InputStream {
                streams++
                val input = file.readBytes().inputStream()
                file.writeBytes(byteArrayOf(42)); unknown = false
                return input
            }
        })
        work {
            try { openBytes(XFile("hex-network", file.path, false)); fail() }
            catch (_: LargeEditorSession.SourceChanged) { }
            openBytes(XFile("hex-network", file.path, false))
            assertEquals(1L, document.size); assertEquals(1, streams)
            assertArrayEquals(byteArrayOf(42), readBytes(document.snapshot(), 0, 1))
        }
    }

    @Test fun `a lazy source cannot adopt a new version with its previous byte count`() {
        file.writeBytes(byteArrayOf(1, 2, 3))
        val local = LocalFileSystem()
        var stats = 0
        FsRegistry.register(object : FileSystem by local {
            override val scheme = "hex-network"
            override fun stat(path: String): XFile? {
                // Between the reader capturing its size and the session accepting its stamp.
                if (++stats == 3) file.writeBytes(byteArrayOf(1, 2, 3, 4, 5))
                return local.stat(path)
            }
            override fun openInput(entry: XFile): java.io.InputStream = error("Known source must stay lazy")
        })
        work {
            try { openBytes(XFile("hex-network", file.path, false)); fail() }
            catch (_: LargeEditorSession.SourceChanged) { }
            assertFalse(initialized)
            openBytes(XFile("hex-network", file.path, false))
            assertEquals(5L, document.size)
            assertArrayEquals(byteArrayOf(4, 5), readBytes(document.snapshot(), 3, 2))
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
        val error = assertThrows(HexEditorSession.InvalidInput::class.java) {
            HexEditorSession.parseBytes("0".repeat(256 * 1024 + 1))
        }
        assertEquals(HexEditorSession.InputError.TOO_LONG, error.reason)
        assertArrayEquals(byteArrayOf(), HexEditorSession.parseBytes(""))
        assertArrayEquals(byteArrayOf(0x12, 0x34), HexEditorSession.parseBytes("0X120x34"))
        for (input in listOf("F", "0Z", "AA-FF", "12 345", "0x", "0X", "0xAA 0x", "0x 0x", "A0xB", "0xA B", ",")) {
            try { HexEditorSession.parseBytes(input); fail(input) } catch (_: IllegalArgumentException) { }
        }
    }
}
