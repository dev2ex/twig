package com.twig.fs.archive

import com.twig.core.FileSystem
import com.twig.core.RandomSource
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Archives on a **non-local host** (the SMB/WebDAV/SFTP/S3 kind).
 *
 * This path had never been tested, and it differs from local archives in one crucial
 * way: the archive bytes are fetched via `FsRegistry.of(host).openRandom(host)`, and
 * "who the host is" is only **registered at the moment of mounting** by
 * [ArchiveFileSystem.rootOf]. Any call that reads the archive before `rootOf` runs
 * (e.g. [ArchiveFileSystem.needsPassword] scanning for encrypted entries) will try to
 * open the remote path as a local file — local archives work fine while remote ones
 * fail with a plain FileNotFound.
 */
class RemoteArchiveMountTest {

    private lateinit var share: File
    private lateinit var archive: File
    private val zfs = ZipFileSystem()
    private lateinit var host: MountFs

    @Before
    fun setup() {
        share = File.createTempFile("twigremote", "").let { it.delete(); it.mkdirs(); it }
        archive = File(share, "box.zip")
        ZipOutputStream(archive.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("a.txt"))
            z.write("remote content".toByteArray())
            z.closeEntry()
        }
        FsRegistry.register(LocalFileSystem())
        host = MountFs(share)
        FsRegistry.register(host)
        FsRegistry.register(zfs)
    }

    /** The zip file on the remote host (the path is "the path within the share"; it does not exist locally). */
    private fun remoteArchive() =
        XFile("remote", "/box.zip", isDir = false, size = archive.length(), lastModified = archive.lastModified())

    @Test fun concurrentFirstOpensShareOneIndex() {
        val root = zfs.rootOf(remoteArchive())
        val workers = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val requests = List(4) {
                workers.submit<String> {
                    val file = zfs.list(root).single()
                    zfs.openInput(file).bufferedReader().use { it.readText() }
                }
            }
            for (request in requests) assertEquals("remote content", request.get(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(5, host.opens.get())
            assertEquals(host.opens.get(), host.closes.get())
        } finally {
            workers.shutdownNow()
        }
    }

    @Test fun failedDirectoryReadCanBeRetried() {
        val root = zfs.rootOf(remoteArchive())
        val bytes = archive.readBytes()
        archive.writeBytes(byteArrayOf(1, 2, 3))
        org.junit.Assert.assertThrows(java.io.IOException::class.java) { zfs.list(root) }
        archive.writeBytes(bytes)
        assertEquals("a.txt", zfs.list(root).single().name)
        assertEquals(host.opens.get(), host.closes.get())
    }

    @Test
    fun remoteImagesShareDirectoryButOwnTheirDataChannels() {
        val offsets = java.util.concurrent.CopyOnWriteArrayList<Long>()
        FsRegistry.register(object : FileSystem by host {
            override fun openRandom(file: XFile): RandomSource {
                val source = host.openRandom(file)
                return object : RandomSource by source {
                    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                        offsets.add(position)
                        return source.readAt(position, buffer, offset, length)
                    }
                }
            }
        })
        val bytes = ByteArray(512 * 1024).also { java.util.Random(7).nextBytes(it) }
        ZipOutputStream(archive.outputStream()).use { zip ->
            for (name in listOf("a.jpg", "b.jpg")) {
                val entry = ZipEntry(name)
                if (name == "b.jpg") {
                    entry.method = ZipEntry.STORED
                    entry.size = bytes.size.toLong()
                    entry.crc = java.util.zip.CRC32().apply { update(bytes) }.value
                }
                zip.putNextEntry(entry)
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        val root = zfs.rootOf(remoteArchive())
        assertFalse(zfs.needsPassword(archivePath = "/box.zip"))
        val files = zfs.list(root)
        assertEquals(1, host.opens.get())
        offsets.clear()
        zfs.openInput(files[0]).use { first ->
            assertEquals(bytes[0].toInt() and 255, first.read())
            zfs.openInput(files[1]).use { second ->
                org.junit.Assert.assertArrayEquals(bytes, second.readBytes())
            }
            org.junit.Assert.assertArrayEquals(bytes.copyOfRange(1, bytes.size), first.readBytes())
        }
        assertEquals(3, host.opens.get())
        assertEquals(host.opens.get(), host.closes.get())
        assertFalse("No data read should seek to the end record", offsets.any { it >= archive.length() - 22 })
    }

    @Test fun sameSizeReplacementUsesNewProviderRevisionForNamesAndOffsets() {
        val host = remoteArchive().copy(lastModified = 0, revision = "first")
        assertEquals("a.txt", zfs.list(zfs.rootOf(host)).single().name)
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("b.txt"))
            zip.write("remote content".toByteArray())
            zip.closeEntry()
        }
        assertEquals(host.size, archive.length())
        val entry = zfs.list(zfs.rootOf(host.copy(revision = "second"))).single()
        assertEquals("b.txt", entry.name)
        assertEquals("remote content", zfs.openInput(entry).bufferedReader().use { it.readText() })
    }

    @Test fun remountWithNewStampReplacesDirectoryAndOffsets() {
        val root = zfs.rootOf(remoteArchive())
        assertEquals("a.txt", zfs.list(root).single().name)
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("new.jpg"))
            zip.write("different data".toByteArray())
            zip.closeEntry()
        }
        val file = zfs.list(zfs.rootOf(remoteArchive())).single()
        assertEquals("new.jpg", file.name)
        assertEquals("different data", zfs.openInput(file).bufferedReader().use { it.readText() })
    }

    @Test
    fun remoteArchiveListsAndReadsAfterMounting() {
        val root = zfs.rootOf(remoteArchive())
        val kids = zfs.list(root)
        assertEquals(listOf("a.txt"), kids.map { it.name })
        assertEquals("remote content", zfs.openInput(kids[0]).use { it.readBytes() }.toString(Charsets.UTF_8))
    }

    /**
     * ★ **Encryption detection must happen after [ArchiveFileSystem.rootOf]**. The host
     * is only registered at the moment of mounting; before that, `hostOf()` opens the
     * remote path as a local file — it cannot read the bytes, and
     * [ArchiveFileSystem.needsPassword] swallows the exception into "no password needed"
     * (see the runCatching in `firstEncrypted`), so **a remote encrypted archive never
     * pops up the password dialog** — the error only surfaces once the user opens a file
     * inside it. Not erroring, but giving the wrong answer, is the hardest kind of bug to
     * track down.
     */
    @Test
    fun remoteEncryptedArchiveOnlyDetectedAsNeedingAPasswordAfterMounting() {
        val enc = File(share, "enc.zip")
        enc.outputStream().use { os ->
            ZipWriter(os, "secret").use { zw ->
                zw.putNextEntry("s.txt", System.currentTimeMillis(), sizeHint = 3)
                zw.write("hi!".toByteArray())
                zw.closeEntry()
            }
        }
        val remote = XFile("remote", "/enc.zip", isDir = false, size = enc.length(), lastModified = enc.lastModified())

        // Before mounting: the host is not registered yet, so it cannot be detected (but must not throw either)
        assertFalse(zfs.needsPassword(remote.path))

        // After mounting: this is the real answer
        zfs.rootOf(remote)
        org.junit.Assert.assertTrue(zfs.needsPassword(remote.path))
        org.junit.Assert.assertTrue(zfs.checkPassword(remote.path, "secret"))
        assertFalse(zfs.checkPassword(remote.path, "nope"))
    }

    @Test
    fun remoteArchiveIsReadOnlyNoAppendNoRewrite() {
        val root = zfs.rootOf(remoteArchive())
        assertFalse("the remote host cannot be positionally written to, so entries inside the archive must not show as writable", root.canWrite)
        assertFalse(zfs.list(root).first().canWrite)
    }
}
