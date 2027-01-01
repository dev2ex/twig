package com.twig.core.edit

import com.twig.core.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.*

class RemoteEditFileTest {
    @get:Rule val temp = TemporaryFolder()
    private class Backend : FileSystem {
        override val scheme = "test-remote"
        override val displayName = scheme
        val files = linkedMapOf("/source" to ByteArray(300000) { (it % 251).toByte() })
        var reads = 0L
        var time = 1L
        var failUpload = false
        var failBackup = false
        var failCommit = false
        var commitThenDisconnect = false
        var failCleanup = false
        var closed = false
        override fun root() = XFile(scheme, "/", true)
        override fun resolve(path: String) = if (path == "/") root() else stat(path) ?: error("Missing: $path")
        override fun stat(path: String): XFile? = files[path]?.let { XFile(scheme, path, false, it.size.toLong(), time) }
        override fun list(dir: XFile) = files.keys.mapNotNull { stat(it) }
        override fun exists(file: XFile) = files.containsKey(file.path)
        override fun openInput(file: XFile): InputStream = ByteArrayInputStream(files.getValue(file.path))
        override fun openRandom(file: XFile): RandomSource = object : RandomSource {
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                check(!closed)
                val bytes = files.getValue(file.path)
                if (position == bytes.size.toLong()) return -1
                val n = minOf(length, bytes.size - position.toInt()); reads += n
                bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + n); return n
            }
            override fun length() = file.size
            override fun close() { closed = true }
        }
        override fun openOutput(file: XFile, append: Boolean): OutputStream = object : ByteArrayOutputStream() {
            override fun close() {
                files[file.path] = toByteArray()
                if (failUpload) throw IOException("Disconnected during upload close")
            }
        }
        override fun mkdir(parent: XFile, name: String): XFile = error("Unused")
        override fun delete(file: XFile) {
            if (failCleanup && file.path.endsWith("twigbackup")) throw IOException("Cleanup failed")
            files.remove(file.path)
        }
        override fun rename(file: XFile, newName: String): XFile {
            check(closed) { "Remote source handle must close before renaming" }
            if (newName.endsWith("twigbackup") && failBackup) throw IOException("Backup rename failed")
            val commit = file.path.endsWith("twigpart")
            if (commit && failCommit) throw IOException("Commit rename failed")
            val dest = "/$newName"
            check(dest !in files) { "Never overwrite during rename" }
            files[dest] = files.remove(file.path) ?: error("Source missing")
            if (commit && commitThenDisconnect) throw IOException("Lost successful rename acknowledgement")
            return stat(dest)!!
        }
    }

    private fun scenario(body: (Backend, RemoteEditFile, ByteDocument, ByteArray) -> Unit) {
        val fs = Backend(); val initial = fs.files.getValue("/source").copyOf()
        RemoteEditFile(fs, fs.resolve("/source"), temp.root).use { remote ->
            EditSpool(temp.root).use { additions -> body(fs, remote, ByteDocument(remote, additions), initial) }
        }
    }
    private fun ByteReader.bytes() = ByteArray(size.toInt()).also { readFully(0, it) }

    @Test fun cancelledSnapshotNeverPublishesItsStagedPrefix() {
        val backend = Backend()
        val staged = temp.newFile()
        var sent = false
        val fs = object : FileSystem by backend {
            override fun openOutput(file: XFile, append: Boolean) = StagedUpload(staged) { _, _ -> sent = true }
        }
        RemoteEditFile(fs, fs.resolve("/source"), temp.root).use { remote ->
            EditSpool(temp.root).use { additions ->
                val snapshot = ByteDocument(remote, additions).snapshot()
                var checks = 0
                assertThrows(FsException::class.java) {
                    remote.replace(snapshot, remote.stamp(), retainBase = false) { ++checks == 1 }
                }
                assertEquals(2, checks)
                assertFalse(sent)
                assertFalse(staged.exists())
            }
        }
    }

    @Test fun `open is lazy and repeated page reads hit disk instead of network`() = scenario { fs, remote, _, initial ->
        assertEquals(0L, fs.reads)
        val bytes = ByteArray(10); remote.readFully(120000, bytes)
        assertEquals(65536L, fs.reads)
        remote.readFully(120001, bytes)
        assertEquals(65536L, fs.reads)
        assertArrayEquals(initial.copyOfRange(120001, 120011), bytes)
    }

    @Test fun `replacement freezes original and repeated save undo remain byte exact`() = scenario { fs, remote, doc, initial ->
        doc.replace(1, 1, byteArrayOf(9, 8, 7))
        var expected = initial.copyOfRange(0, 1) + byteArrayOf(9, 8, 7) + initial.copyOfRange(2, initial.size)
        assertNull(remote.replace(doc.snapshot(), remote.stamp()))
        assertEquals(initial.size.toLong(), fs.reads)
        assertArrayEquals(expected, fs.files.getValue("/source"))
        assertTrue(fs.files.keys.none { it.endsWith("twigbackup") })
        assertArrayEquals(initial, remote.bytes())
        assertTrue(doc.undo()); expected = doc.snapshot().bytes()
        assertNull(remote.replace(doc.snapshot(), remote.stamp()))
        assertArrayEquals(initial, expected); assertArrayEquals(initial, fs.files.getValue("/source"))
    }

    @Test fun `upload failure leaves old target and editable snapshot intact`() = scenario { fs, remote, doc, initial ->
        doc.replace(0, 4, byteArrayOf(5)); val expected = doc.snapshot().bytes()
        fs.failUpload = true
        assertThrows(FsException::class.java) { remote.replace(doc.snapshot(), remote.stamp()) }
        assertArrayEquals(initial, fs.files.getValue("/source")); assertArrayEquals(expected, doc.snapshot().bytes())
        assertFalse(remote.uncertain)
    }

    @Test fun `failed commit restores old name and keeps new upload for rescue`() = scenario { fs, remote, doc, initial ->
        doc.replace(0, 0, byteArrayOf(5)); fs.failCommit = true
        assertThrows(FsException::class.java) { remote.replace(doc.snapshot(), remote.stamp()) }
        assertArrayEquals(initial, fs.files.getValue("/source")); assertTrue(remote.uncertain)
        assertTrue(fs.files.keys.any { it.endsWith("twigpart") })
        assertThrows(IllegalStateException::class.java) { remote.stamp() }
    }

    @Test fun `lost commit acknowledgement retains old backup without overwriting successful result`() = scenario { fs, remote, doc, initial ->
        doc.replace(0, 0, byteArrayOf(5)); val expected = doc.snapshot().bytes()
        fs.commitThenDisconnect = true
        assertThrows(FsException::class.java) { remote.replace(doc.snapshot(), remote.stamp()) }
        assertArrayEquals(expected, fs.files.getValue("/source"))
        assertArrayEquals(initial, fs.files.entries.single { it.key.endsWith("twigbackup") }.value)
        assertTrue(remote.uncertain)
        remote.retainOriginal("outcome-unknown")
        assertArrayEquals(expected, doc.snapshot().bytes())
    }

    @Test fun `backup rename failure never deletes original or complete upload`() = scenario { fs, remote, doc, initial ->
        doc.replace(0, 0, byteArrayOf(5)); fs.failBackup = true
        assertThrows(FsException::class.java) { remote.replace(doc.snapshot(), remote.stamp()) }
        assertArrayEquals(initial, fs.files.getValue("/source"))
        assertTrue(fs.files.keys.any { it.endsWith("twigpart") }); assertTrue(remote.uncertain)
    }

    @Test fun `cleanup failure is reported as saved with backup warning`() = scenario { fs, remote, doc, initial ->
        doc.replace(0, 0, byteArrayOf(5)); val expected = doc.snapshot().bytes(); fs.failCleanup = true
        assertNotNull(remote.replace(doc.snapshot(), remote.stamp()))
        assertArrayEquals(expected, fs.files.getValue("/source"))
        assertArrayEquals(initial, fs.files.entries.single { it.key.endsWith("twigbackup") }.value)
        assertFalse(remote.uncertain)
    }

    @Test fun `conflict and cancellation stop before any remote mutation`() = scenario { fs, remote, doc, initial ->
        val stamp = remote.stamp(); fs.time++
        assertThrows(IllegalStateException::class.java) { remote.replace(doc.snapshot(), stamp) }
        assertThrows(InterruptedIOException::class.java) { remote.replace(doc.snapshot(), remote.stamp()) { false } }
        assertEquals(setOf("/source"), fs.files.keys); assertArrayEquals(initial, fs.files.getValue("/source"))
    }
}
