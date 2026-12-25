package com.twig.core.edit

import com.twig.core.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.*
import kotlin.random.Random

class RemoteSelectiveSaveTest {
    @get:Rule val temp = TemporaryFolder()
    private class Backend : FileSystem, RandomWrite {
        override val scheme = "selective-test"
        override val displayName = scheme
        val initial = ByteArray(1024 * 1024 + 17) { (it % 251).toByte() }
        val files = linkedMapOf("/source" to initial.copyOf())
        var bytesRead = 0L
        var bytesWritten = 0L
        var bytesUploaded = 0L
        var time = 1L
        var failure = ""
        var writeLimit = Int.MAX_VALUE
        var stable = true
        var opens = 0
        var readFailure = false
        val writes = ArrayList<WriteRange>()
        val data get() = files.getValue("/source")
        override fun root() = XFile(scheme, "/", true)
        override fun resolve(path: String) = if (path == "/") root() else stat(path) ?: error("Missing")
        override fun stat(path: String) = files[path]?.let { XFile(scheme, path, false, it.size.toLong(), time) }
        override fun list(dir: XFile) = files.keys.mapNotNull { stat(it) }
        override fun exists(file: XFile) = file.path in files
        override fun openInput(file: XFile): InputStream = ByteArrayInputStream(files.getValue(file.path))
        override fun openRandom(file: XFile): RandomSource = object : RandomSource {
            override fun length() = file.size
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                if (readFailure) { readFailure = false; throw IOException("Read transport dropped") }
                val bytes = files.getValue(file.path)
                if (position >= bytes.size) return -1
                val n = minOf(length, bytes.size - position.toInt()); bytesRead += n
                bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + n); return n
            }
            override fun close() {}
        }
        override fun openRandomWrite(file: XFile): RandomWriteHandle {
            opens++
            if (failure == "open") throw IOException("Open refused")
            return object : RandomWriteHandle {
                override fun length() = data.size.toLong()
                override fun writeAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                    if (failure == "write" && writes.isNotEmpty()) throw IOException("Lost WRITE reply")
                    if (failure == "zero") return 0
                    val n = minOf(length, writeLimit)
                    val bytes = if (position + n > data.size) data.copyOf((position + n).toInt()) else data
                    buffer.copyInto(bytes, position.toInt(), offset, offset + n)
                    files[file.path] = bytes; bytesWritten += n; time++; writes.add(WriteRange(position, n.toLong()))
                    return n
                }
                override fun truncate(length: Long) {
                    if (failure == "truncate") throw IOException("Truncate failed")
                    files[file.path] = data.copyOf(length.toInt()); time++
                }
                override fun sync(): Boolean {
                    if (failure == "sync") throw IOException("Sync failed")
                    return stable
                }
                override fun close() { if (failure == "close") throw IOException("Close acknowledgement lost") }
            }
        }
        override fun openOutput(file: XFile, append: Boolean): OutputStream = object : ByteArrayOutputStream() {
            override fun close() { val bytes = toByteArray(); files[file.path] = bytes; bytesUploaded += bytes.size }
        }
        override fun createFile(parent: XFile, name: String) = XFile(scheme, "/$name", false)
        override fun mkdir(parent: XFile, name: String): XFile = error("Unused")
        override fun delete(file: XFile) { files.remove(file.path) }
        override fun rename(file: XFile, newName: String): XFile {
            val path = "/$newName"; check(path !in files)
            files[path] = files.remove(file.path)!!; return stat(path)!!
        }
    }
    private fun scenario(body: (Backend, RemoteEditFile, PreservedReader, ByteDocument) -> Unit) {
        val fs = Backend()
        RemoteEditFile(fs, fs.stat("/source")!!, temp.root).use { remote ->
            EditSpool(temp.root).use { history -> EditSpool(temp.root).use { additions ->
                val original = PreservedReader(remote, history)
                body(fs, remote, original, ByteDocument(original, additions))
            } }
        }
    }
    private fun save(remote: RemoteEditFile, original: PreservedReader, doc: ByteDocument): RemoteEditFile.SelectiveResult {
        val snapshot = doc.snapshot(); val plan = SavePlan.between(doc.savedSnapshot(), snapshot)
        assertFalse(remote.prefersReplacement(plan))
        val result = remote.saveInPlace(original, snapshot, plan, remote.stamp(), temp.root)
        doc.markSaved(snapshot)
        return result
    }
    private fun ByteReader.bytes() = ByteArray(size.toInt()).also { readFully(0, it) }

    @Test fun `small patch writes exactly its bytes and caches one page not the full remote file`() = scenario { fs, remote, original, doc ->
        doc.replace(700000, 10, ByteArray(10) { 9 })
        val plan = SavePlan.between(doc.savedSnapshot(), doc.snapshot())
        assertEquals(65536L, remote.retainedBytesNeeded(plan)); assertEquals(0L, fs.bytesRead)
        assertTrue(save(remote, original, doc).stableStorage)
        assertEquals(10L, fs.bytesWritten); assertEquals(65536L, fs.bytesRead)
        assertEquals(listOf(WriteRange(700000, 10)), fs.writes)
        assertArrayEquals(fs.initial.copyOf().also { it.fill(9, 700000, 700010) }, fs.data)
        assertTrue(doc.undo()); save(remote, original, doc)
        assertArrayEquals(fs.initial, fs.data)
    }
    @Test fun `append reads zero original bytes and truncate retains only the affected original pages`() = scenario { fs, remote, original, doc ->
        doc.replace(doc.size, 0, byteArrayOf(8, 9)); save(remote, original, doc)
        assertEquals(0L, fs.bytesRead); assertEquals(2L, fs.bytesWritten)
        doc.replace(doc.size - 1000, 1000, byteArrayOf()); save(remote, original, doc)
        assertEquals(65553L, fs.bytesRead)
        assertTrue(doc.undo()); save(remote, original, doc)
        assertTrue(doc.undo()); save(remote, original, doc)
        assertArrayEquals(fs.initial, fs.data)
    }
    @Test fun `tail insertion stages only its suffix and restores after undo`() = scenario { fs, remote, original, doc ->
        doc.replace(doc.size - 1000, 0, byteArrayOf(1, 2, 3)); save(remote, original, doc)
        assertEquals(1003L, fs.bytesWritten)
        assertTrue(fs.bytesRead < 70000)
        assertTrue(doc.undo()); save(remote, original, doc)
        assertArrayEquals(fs.initial, fs.data)
    }
    @Test fun `one hundred random selective saves and undo preserve all old and current bytes`() = scenario { fs, remote, original, doc ->
        val random = Random(833)
        var expected = fs.initial.copyOf()
        repeat(100) {
            val at = if (it % 3 == 0) expected.size - 200 else random.nextInt(expected.size - 100)
            val remove = if (it % 3 == 0) random.nextInt(10) else 10
            val add = random.nextBytes(if (it % 3 == 0) random.nextInt(10) else 10)
            doc.replace(at.toLong(), remove.toLong(), add)
            expected = expected.copyOfRange(0, at) + add + expected.copyOfRange(at + remove, expected.size)
            save(remote, original, doc); assertArrayEquals(expected, fs.data)
        }
        while (doc.undo()) save(remote, original, doc)
        assertArrayEquals(fs.initial, fs.data)
        assertArrayEquals(fs.initial, original.bytes())
        assertTrue(fs.bytesRead <= fs.initial.size)
    }
    @Test fun `short writes loop and acknowledged only sync is reported without claiming stable storage`() = scenario { fs, remote, original, doc ->
        fs.writeLimit = 3; fs.stable = false
        doc.replace(200000, 20, ByteArray(20) { 8 })
        assertFalse(save(remote, original, doc).stableStorage)
        assertEquals(20L, fs.bytesWritten)
        assertEquals(7, fs.writes.size)
    }
    @Test fun `partial write truncate sync close and zero progress failures retain exact editable snapshots`() {
        for (failure in listOf("write", "truncate", "sync", "close", "zero")) scenario { fs, remote, original, doc ->
            val at = fs.initial.size - 50
            doc.replace(at.toLong(), 50, ByteArray(40) { 6 })
            val expected = fs.initial.copyOfRange(0, at) + ByteArray(40) { 6 }
            fs.failure = failure; fs.writeLimit = 3
            val plan = SavePlan.between(doc.savedSnapshot(), doc.snapshot())
            assertThrows(failure, InPlaceSave.PartialSave::class.java) {
                remote.saveInPlace(original, doc.snapshot(), plan, remote.stamp(), temp.root)
            }
            assertArrayEquals(expected, doc.snapshot().bytes())
            fs.failure = ""
            remote.replace(doc.snapshot(), remote.stamp())
            assertArrayEquals(expected, fs.data)
            assertTrue(doc.undo()); remote.replace(doc.snapshot(), remote.stamp())
            assertArrayEquals(fs.initial, fs.data)
        }
    }
    @Test fun `open failure and cancellation never mutate and read failure permits a fresh reader later`() = scenario { fs, remote, original, doc ->
        doc.replace(700000, 1, byteArrayOf(6)); val plan = SavePlan.between(doc.savedSnapshot(), doc.snapshot())
        fs.readFailure = true
        assertThrows(IOException::class.java) { remote.saveInPlace(original, doc.snapshot(), plan, remote.stamp(), temp.root) }
        fs.failure = "open"
        assertThrows(IOException::class.java) { remote.saveInPlace(original, doc.snapshot(), plan, remote.stamp(), temp.root) }
        fs.failure = ""
        assertThrows(InterruptedIOException::class.java) { remote.saveInPlace(original, doc.snapshot(), plan, remote.stamp(), temp.root) { false } }
        assertArrayEquals(fs.initial, fs.data); assertTrue(fs.writes.isEmpty())
        save(remote, original, doc)
        assertEquals(6.toByte(), fs.data[700000])
    }
    @Test fun `selective versus complete replacement has byte exact output and measured IO bounds`() {
        val size = 1024 * 1024 + 17
        val cases = listOf(Triple(700000, 10, ByteArray(10) { 9 }), Triple(size, 0, byteArrayOf(8, 9)),
            Triple(size - 1000, 1000, byteArrayOf()), Triple(size - 1000, 0, byteArrayOf(1, 2, 3)))
        val expectedSelective = listOf(65536L to 10L, 0L to 2L, 65553L to 0L, 65553L to 1003L)
        for ((index, edit) in cases.withIndex()) {
            for (replacement in listOf(false, true)) scenario { fs, remote, original, doc ->
                doc.replace(edit.first.toLong(), edit.second.toLong(), edit.third)
                val expected = fs.initial.copyOfRange(0, edit.first) + edit.third + fs.initial.copyOfRange(edit.first + edit.second, size)
                if (replacement) {
                    remote.replace(doc.snapshot(), remote.stamp())
                    assertEquals(size.toLong(), fs.bytesRead)
                    assertEquals(expected.size.toLong(), fs.bytesUploaded)
                    assertEquals(0L, fs.bytesWritten)
                } else {
                    save(remote, original, doc)
                    assertEquals(expectedSelective[index].first, fs.bytesRead)
                    assertEquals(expectedSelective[index].second, fs.bytesWritten)
                    assertEquals(0L, fs.bytesUploaded)
                }
                assertArrayEquals(expected, fs.data)
            }
        }
    }

    @Test fun `remote cost includes complete original retention and keeps large truncation selective`() = scenario { fs, remote, original, doc ->
        doc.replace(doc.size / 2, 0, byteArrayOf(9))
        assertFalse(remote.prefersReplacement(SavePlan.between(doc.savedSnapshot(), doc.snapshot())))
        save(remote, original, doc)
        assertTrue(doc.undo()); save(remote, original, doc)
        doc.replace(100, doc.size - 100, byteArrayOf())
        assertFalse(remote.prefersReplacement(SavePlan.between(doc.savedSnapshot(), doc.snapshot())))
        save(remote, original, doc)
        assertEquals(100, fs.data.size)
        assertTrue(doc.undo())
        assertTrue(remote.prefersReplacement(SavePlan.between(doc.savedSnapshot(), doc.snapshot())))
        remote.replace(doc.snapshot(), remote.stamp())
        assertArrayEquals(fs.initial, fs.data)
    }

    @Test fun `large structural shift chooses replacement and full replacement followed by patch keeps undo`() = scenario { fs, remote, original, doc ->
        doc.replace(0, 0, byteArrayOf(8))
        assertTrue(remote.prefersReplacement(SavePlan.between(doc.savedSnapshot(), doc.snapshot())))
        remote.replace(doc.snapshot(), remote.stamp()); doc.markSaved(doc.snapshot())
        doc.replace(1, 1, byteArrayOf(4)); save(remote, original, doc)
        assertEquals(1L, fs.bytesWritten)
        assertTrue(doc.undo()); save(remote, original, doc)
        assertTrue(doc.undo()); remote.replace(doc.snapshot(), remote.stamp())
        assertArrayEquals(fs.initial, fs.data)
    }
}
