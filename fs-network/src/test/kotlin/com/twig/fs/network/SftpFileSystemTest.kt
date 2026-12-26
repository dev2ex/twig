package com.twig.fs.network

import com.twig.core.CopyEngine
import com.twig.core.FsRegistry
import com.twig.core.TransferCheckpoint
import com.twig.core.UnixPermissions
import com.twig.core.XFile
import com.twig.core.edit.readFully
import com.twig.fs.local.LocalFileSystem
import org.apache.sshd.common.file.nativefs.NativeFileSystemFactory
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionListener
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.server.shell.InvertedShellWrapper
import org.apache.sshd.server.shell.ProcessShell
import org.apache.sshd.sftp.server.SftpEventListener
import org.apache.sshd.sftp.server.DirectoryHandle
import org.apache.sshd.sftp.server.FileHandle
import org.apache.sshd.sftp.SftpModuleProperties
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.apache.sshd.sftp.server.SftpErrorStatusDataHandler
import org.apache.sshd.sftp.server.SftpSubsystemEnvironment
import org.apache.sshd.sftp.server.SftpFileSystemAccessor
import org.apache.sshd.sftp.server.SftpSubsystemProxy
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.CopyOption
import java.nio.file.FileSystemException
import java.nio.file.Path
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SftpFileSystemTest {

    private lateinit var server: SshServer
    private lateinit var home: File
    private lateinit var fs: SftpFileSystem

    @Volatile private var dropAfterCreate = false
    @Volatile private var dropAfterMove = false
    @Volatile private var rejectCrossDirectoryMove = false
    @Volatile private var blankServerErrors = false
    @Volatile private var caseInsensitiveRename = false
    @Volatile private var rejectWriteAt: Long? = null
    private val sessions = AtomicInteger()
    private val caseRenameFailures = AtomicInteger()
    private val directoryReads = AtomicInteger()
    private val fileReads = AtomicInteger()
    private val firstReadOffset = AtomicLong(-1)

    @Volatile private var dropEditorWrite = false
    private val editorWrites = java.util.Collections.synchronizedList(ArrayList<Pair<Long, Int>>())
    @Before
    fun setup() {
        home = File.createTempFile("sftphome", "").let { it.delete(); it.mkdirs(); it }

        server = SshServer.setUpDefaultServer().apply {
            port = 0
            keyPairProvider = SimpleGeneratorHostKeyProvider(
                File.createTempFile("hostkey", ".ser").toPath(),
            )
            passwordAuthenticator = PasswordAuthenticator { u, p, _ -> u == "u" && p == "p" }
            subsystemFactories = listOf(
                SftpSubsystemFactory().apply {
                    fileSystemAccessor = object : SftpFileSystemAccessor {
                        override fun resolveLocalFilePath(
                            subsystem: SftpSubsystemProxy, rootDir: Path, remotePath: String,
                        ): Path {
                            val path = super.resolveLocalFilePath(subsystem, rootDir, remotePath)
                            val original = path.resolveSibling("abc")
                            return if (caseInsensitiveRename && path.fileName?.toString() == "Abc" &&
                                !Files.exists(path) && Files.exists(original)
                            ) original else path
                        }
                    }
                    errorStatusDataHandler = object : SftpErrorStatusDataHandler {
                        override fun resolveErrorMessage(
                            environment: SftpSubsystemEnvironment, id: Int, thrown: Throwable,
                            subStatus: Int, command: Int, vararg args: Any?,
                        ): String = if (blankServerErrors) "" else
                            SftpErrorStatusDataHandler.DEFAULT.resolveErrorMessage(
                                environment, id, thrown, subStatus, command, *args,
                            )
                    }
                    addSftpEventListener(object : SftpEventListener {
                        override fun written(session: ServerSession, remoteHandle: String, handle: org.apache.sshd.sftp.server.FileHandle,
                            offset: Long, data: ByteArray, dataOffset: Int, dataLen: Int, thrown: Throwable?) {
                            if (thrown == null) {
                                editorWrites.add(offset to dataLen)
                                if (dropEditorWrite) { dropEditorWrite = false; session.close(true) }
                            }
                        }
                        override fun writing(session: ServerSession, remoteHandle: String, handle: FileHandle,
                                             offset: Long, data: ByteArray, dataOffset: Int, dataLen: Int) {
                            if (offset == rejectWriteAt) {
                                rejectWriteAt = null
                                throw java.io.IOException("Injected write failure")
                            }
                        }
                        override fun reading(session: ServerSession, remoteHandle: String, handle: FileHandle,
                                             offset: Long, data: ByteArray, dataOffset: Int, dataLen: Int) {
                            fileReads.incrementAndGet()
                            firstReadOffset.compareAndSet(-1, offset)
                        }
                        override fun readingEntries(session: ServerSession, remoteHandle: String, handle: DirectoryHandle) {
                            directoryReads.incrementAndGet()
                        }
                        override fun moving(session: ServerSession, srcPath: Path, dstPath: Path, opts: Collection<CopyOption>) {
                            if (caseInsensitiveRename && srcPath == dstPath) {
                                caseRenameFailures.incrementAndGet()
                                throw FileSystemException(srcPath.toString(), dstPath.toString(), "Failure")
                            }
                            if (rejectCrossDirectoryMove && srcPath.parent != dstPath.parent) {
                                throw FileSystemException(srcPath.toString(), dstPath.toString(), "Cross-device link")
                            }
                        }
                        override fun moved(
                            session: ServerSession, srcPath: Path, dstPath: Path, opts: Collection<CopyOption>,
                            thrown: Throwable?,
                        ) {
                            if (thrown == null && dropAfterMove) {
                                dropAfterMove = false
                                session.close(true)
                            }
                        }
                        override fun created(session: ServerSession, path: Path, attrs: MutableMap<String, *>, thrown: Throwable?) {
                            // Simulates "the request landed, the reply never made it back"
                            if (thrown == null && dropAfterCreate) {
                                dropAfterCreate = false
                                session.close(true)
                            }
                        }
                    })
                },
            )
            addSessionListener(object : SessionListener {
                override fun sessionCreated(session: Session) { sessions.incrementAndGet() }
            })
            fileSystemFactory = VirtualFileSystemFactory(home.toPath())
        }
        server.start()

        fs = SftpFileSystem(SftpConfig("localhost", server.port, "u", "p"))
        FsRegistry.register(LocalFileSystem())
        FsRegistry.register(fs)
    }

    @Test fun interactiveLoginPromptsOnceOnCancellationAndAllowsAnotherAttempt() {
        var prompts = 0
        val remote = SftpFileSystem(SftpConfig("localhost", server.port, "u", sessionLogin = { fingerprint, login ->
            check(fingerprint.isNotEmpty())
            if (++prompts == 1) throw SftpFileSystem.LoginCancelled()
            login("p")
        }))
        try {
            assertEquals(SftpFileSystem.LoginCancelled::class.java, runCatching { remote.list(XFile(remote.scheme, "/", true)) }.exceptionOrNull()?.javaClass)
            assertEquals(1, prompts)
            remote.list(XFile(remote.scheme, "/", true))
            assertEquals(2, prompts)
        } finally {
            remote.disconnect()
        }
    }

    @Test
    fun caseOnlyRenameRetriesWhenV3ReportsGenericFailureForAnAlias() {
        caseInsensitiveRename = true
        File(home, "abc").writeText("contents")

        assertEquals("/Abc", fs.rename(XFile(fs.scheme, "/abc", false), "Abc").path)
        assertEquals(1, caseRenameFailures.get())
        assertEquals(listOf("Abc"), home.list()?.toList())
        assertEquals("contents", File(home, "Abc").readText())
    }

    @After
    fun tearDown() {
        fs.disconnect()
        server.stop()
        home.deleteRecursively()
    }

    @Test fun lostSelectiveWriteReplyPreservesSnapshotAndDoesNotReplayMutation() {
        val initial = ByteArray(1024 * 1024) { (it % 251).toByte() }
        val target = File(home, "lost-write.bin").apply { writeBytes(initial) }
        val scratch = File.createTempFile("lost-write", "").apply { delete(); mkdirs() }
        try {
            com.twig.core.edit.RemoteEditFile(fs, XFile(fs.scheme, "/lost-write.bin", false), scratch).use { remote ->
                com.twig.core.edit.EditSpool(scratch).use { history -> com.twig.core.edit.EditSpool(scratch).use { added ->
                    val original = com.twig.core.edit.PreservedReader(remote, history)
                    val doc = com.twig.core.edit.ByteDocument(original, added)
                    doc.replace(700000, 4, byteArrayOf(1, 2, 3, 4))
                    val plan = com.twig.core.edit.SavePlan.between(doc.savedSnapshot(), doc.snapshot())
                    val stamp = remote.stamp(); dropEditorWrite = true
                    assertThrows(com.twig.core.edit.InPlaceSave.PartialSave::class.java) {
                        remote.saveInPlace(original, doc.snapshot(), plan, stamp, scratch)
                    }
                    assertEquals(listOf(700000L to 4), editorWrites.toList())
                    val expected = initial.copyOf().also { byteArrayOf(1, 2, 3, 4).copyInto(it, 700000) }
                    // A stale original read handle is discarded; an explicit later attempt may reopen it.
                    runCatching { remote.retainOriginal(remote.stamp()) }
                    remote.replace(doc.snapshot(), remote.stamp())
                    org.junit.Assert.assertArrayEquals(expected, target.readBytes())
                    assertTrue(doc.undo()); remote.replace(doc.snapshot(), remote.stamp())
                    org.junit.Assert.assertArrayEquals(initial, target.readBytes())
                } }
            }
        } finally { scratch.deleteRecursively() }
    }

    @Test fun selectiveWriteWithoutFsyncReportsAcknowledgedOnly() {
        org.apache.sshd.sftp.SftpModuleProperties.OPENSSH_EXTENSIONS.set(server, "posix-rename@openssh.com=1")
        val target = File(home, "acknowledged.bin").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        fs.openRandomWrite(XFile(fs.scheme, "/acknowledged.bin", false)).use { writer ->
            assertEquals(1, writer.writeAt(1, byteArrayOf(8), 0, 1))
            assertFalse(writer.sync())
        }
        org.junit.Assert.assertArrayEquals(byteArrayOf(1, 8, 3, 4), target.readBytes())
    }

    @Test fun largeEditorSelectiveSaveChangesOnlyItsRangesAndRetainsUndo() {
        val initial = ByteArray(1024 * 1024 + 17) { (it % 251).toByte() }
        val target = File(home, "selective.bin").apply { writeBytes(initial) }
        val scratch = File.createTempFile("selective-sftp", "").apply { delete(); mkdirs() }
        try {
            fs.openRandomWrite(XFile(fs.scheme, "/selective.bin", false)).use { writer ->
                assertEquals(initial.size.toLong(), writer.length())
                assertTrue(writer.sync()) // MINA advertises fsync@openssh.com; exercise the actual packet.
            }
            org.junit.Assert.assertArrayEquals(initial, target.readBytes())
            com.twig.core.edit.RemoteEditFile(fs, XFile(fs.scheme, "/selective.bin", false), scratch).use { remote ->
                com.twig.core.edit.EditSpool(scratch).use { history -> com.twig.core.edit.EditSpool(scratch).use { added ->
                    val original = com.twig.core.edit.PreservedReader(remote, history)
                    val doc = com.twig.core.edit.ByteDocument(original, added)
                    fun save(): com.twig.core.edit.RemoteEditFile.SelectiveResult {
                        val plan = com.twig.core.edit.SavePlan.between(doc.savedSnapshot(), doc.snapshot())
                        assertFalse(remote.prefersReplacement(plan))
                        return remote.saveInPlace(original, doc.snapshot(), plan, remote.stamp(), scratch).also { doc.markSaved(doc.snapshot()) }
                    }
                    doc.replace(700000, 4, byteArrayOf(1, 2, 3, 4)); save()
                    assertEquals(listOf(700000L to 4), editorWrites.toList())
                    org.junit.Assert.assertArrayEquals(initial.copyOf().also { byteArrayOf(1, 2, 3, 4).copyInto(it, 700000) }, target.readBytes())
                    doc.replace(doc.size, 0, byteArrayOf(8, 9)); save()
                    assertEquals(initial.size + 2L, target.length())
                    doc.replace(doc.size - 1000, 1000, byteArrayOf()); save()
                    assertEquals(initial.size - 998L, target.length())
                    doc.replace(doc.size - 100, 0, byteArrayOf(6, 7)); save()
                    while (doc.undo()) save()
                    org.junit.Assert.assertArrayEquals(initial, target.readBytes())
                    assertEquals(listOf("selective.bin"), home.list()!!.toList())
                } }
            }
        } finally { scratch.deleteRecursively() }
    }

    @Test fun largeEditorStreamsReplacementAndRetainsOriginalAcrossUndo() {
        val original = "record 中文😀\r\n".repeat(20000).toByteArray()
        val diskFile = File(home, "editor.txt").apply { writeBytes(original) }
        val scratch = File.createTempFile("editor-scratch", "").apply { delete(); mkdirs() }
        try {
            com.twig.core.edit.RemoteEditFile(fs, XFile(fs.scheme, "/editor.txt", false), scratch).use { remote ->
                com.twig.core.edit.EditSpool(scratch).use { additions ->
                    val doc = com.twig.core.edit.ByteDocument(remote, additions)
                    val small = ByteArray(20); remote.readFully(120000, small)
                    org.junit.Assert.assertArrayEquals(original.copyOfRange(120000, 120020), small)
                    doc.replace(0, 0, "header\n".toByteArray())
                    org.junit.Assert.assertNull(remote.replace(doc.snapshot(), remote.stamp()))
                    org.junit.Assert.assertArrayEquals("header\n".toByteArray() + original, diskFile.readBytes())
                    org.junit.Assert.assertTrue(doc.undo())
                    org.junit.Assert.assertNull(remote.replace(doc.snapshot(), remote.stamp()))
                    org.junit.Assert.assertArrayEquals(original, diskFile.readBytes())
                    org.junit.Assert.assertTrue(home.list()!!.none { it.endsWith("twigbackup") || it.endsWith("twigpart") })
                }
            }
        } finally { scratch.deleteRecursively() }
    }

    @Test
    fun tarGzipPreservesSftpMetadataLinksAndConnectionRoot() {
        val source = File(home, "srv/source").apply { mkdirs() }
        val script = File(source, "run.sh").apply { writeText("#!/bin/sh\nexit 0\n") }
        Files.setPosixFilePermissions(script.toPath(), PosixFilePermissions.fromString("rwxr-x---"))
        script.setLastModified(1600000000000)
        Files.createSymbolicLink(File(source, "cycle").toPath(), Path.of("."))
        Files.createSymbolicLink(File(source, "missing").toPath(), Path.of("nowhere"))
        val rooted = SftpFileSystem(SftpConfig("localhost", server.port, "u", "p", path = "srv"), "sftp-tar")
        FsRegistry.register(rooted)
        val destination = Files.createTempDirectory("sftp-tar-output").toFile()
        try {
            val item = rooted.list(rooted.root()).single()
            val entries = rooted.list(item).associateBy { it.name }
            val metadata = rooted.unixMetadata(entries.getValue("run.sh"))!!
            assertEquals(0x1E8, metadata.mode and 0xFFF) // 0750.
            assertEquals((Files.getAttribute(script.toPath(), "unix:uid") as Number).toLong(), metadata.uid)
            assertEquals((Files.getAttribute(script.toPath(), "unix:gid") as Number).toLong(), metadata.gid)
            assertEquals(1600000000000, metadata.modified)
            assertNull(metadata.changed)
            assertTrue(rooted.unixMetadata(entries.getValue("missing"))!!.isSymbolicLink)
            assertEquals("nowhere", rooted.linkTarget(entries.getValue("missing")))
            val archive = File(destination, "sftp.tar.gz")
            val local = LocalFileSystem()
            com.twig.fs.archive.ArchiveWriter.compress(listOf(item), local.resolve(destination.path),
                XFile("file", archive.path, false), com.twig.fs.archive.ArchiveWriter.Format.TAR_GZ)
            val seen = mutableSetOf<String>()
            java.util.zip.GZIPInputStream(archive.inputStream()).use { gzip ->
                org.apache.commons.compress.archivers.tar.TarArchiveInputStream(gzip).use { tar ->
                    while (true) {
                        val entry = tar.nextTarEntry ?: break
                        seen += entry.name
                        when (entry.name) {
                            "source/run.sh" -> {
                                assertEquals(0x1E8, entry.mode and 0xFFF)
                                assertEquals(metadata.uid, entry.longUserId)
                                assertEquals(metadata.gid, entry.longGroupId)
                                assertEquals(metadata.modified, entry.lastModifiedDate.time)
                                assertEquals(script.readText(), tar.readBytes().decodeToString())
                            }
                            "source/cycle", "source/missing" -> {
                                assertTrue(entry.isSymbolicLink)
                                assertEquals(if (entry.name.endsWith("cycle")) "." else "nowhere", entry.linkName)
                            }
                        }
                    }
                }
            }
            assertEquals(setOf("source/", "source/run.sh", "source/cycle", "source/missing"), seen)
            assertTrue(rooted.list(rooted.root()).isNotEmpty())
        } finally {
            rooted.disconnect()
            FsRegistry.unregister(rooted.scheme)
            destination.deleteRecursively()
        }
    }

    @Test
    fun copyingLocalToSftpPreservesPermissionsAndTimeWithoutCopyingForeignOwnership() {
        val directory = Files.createTempDirectory("sftp-metadata-local").toFile()
        try {
            val file = File(directory, "run").apply { writeText("script"); setLastModified(1600000000123) }
            val local = LocalFileSystem()
            val item = local.resolve(file.path).copy(unixMode = 0x81E9, unixUid = 900001, unixGid = 900002)
            val applied = mutableListOf<com.twig.core.TransferAttributes>()
            val destination = object : com.twig.core.FileSystem by fs, com.twig.core.UnixMetadataSource by fs,
                com.twig.core.UnixMetadataWrite {
                override fun applyMetadata(file: XFile, attributes: com.twig.core.TransferAttributes): com.twig.core.MetadataResult {
                    applied += attributes
                    return fs.applyMetadata(file, attributes)
                }
                override fun createSymbolicLink(parent: XFile, name: String, target: String) = fs.createSymbolicLink(parent, name, target)
            }
            FsRegistry.register(destination)
            val checkpoint = com.twig.core.TransferCheckpoint()
            CopyEngine.transfer(listOf(item), fs.root(), false, checkpoint = checkpoint)
            val output = fs.stat("/run")!!
            assertEquals("script", File(home, "run").readText())
            assertEquals(0x1E9, output.unixMode!! and 0xFFF)
            assertEquals(1600000000000L, output.lastModified)
            assertEquals(output.lastModified, checkpoint.outputs.values.single().lastModified)
            assertNull(applied.single().uid)
            assertNull(applied.single().gid)
            assertTrue(checkpoint.metadataFailures.isEmpty())
            val link = fs.createSymbolicLink(fs.root(), "relative-link", "run")
            assertEquals("run", fs.linkTarget(link))
            assertEquals("run", Files.readSymbolicLink(File(home, "relative-link").toPath()).toString())
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun connectionsToTheSameServerShareOwnershipEvenWithDifferentRoots() {
        val from = File(home, "from").apply { mkdirs() }
        File(from, "payload").writeText("same user namespace")
        File(home, "to").mkdir()
        val source = SftpFileSystem(SftpConfig("localhost", server.port, "u", "p", path = "from"), "sftp-source")
        val target = SftpFileSystem(SftpConfig("localhost", server.port, "u", "p", path = "to"), "sftp-target")
        var applied: com.twig.core.TransferAttributes? = null
        val destination = object : com.twig.core.FileSystem by target, com.twig.core.UnixMetadataSource by target,
            com.twig.core.UnixMetadataWrite {
            override fun applyMetadata(file: XFile, attributes: com.twig.core.TransferAttributes): com.twig.core.MetadataResult {
                applied = attributes
                return target.applyMetadata(file, attributes)
            }
            override fun createSymbolicLink(parent: XFile, name: String, value: String) = target.createSymbolicLink(parent, name, value)
        }
        FsRegistry.register(source); FsRegistry.register(destination)
        try {
            val item = source.list(source.root()).single()
            val info = source.unixMetadata(item)!!
            CopyEngine.transfer(listOf(item), target.root(), false)
            assertEquals(info.uid, applied!!.uid)
            assertEquals(info.gid, applied!!.gid)
            assertEquals("same user namespace", File(home, "to/payload").readText())
        } finally {
            source.disconnect(); target.disconnect()
            FsRegistry.unregister(source.scheme); FsRegistry.unregister(target.scheme)
        }
    }

    @Test
    fun metadataOnASftpLinkNeverChangesItsTarget() {
        val target = File(home, "target").apply { writeText("unchanged"); setLastModified(1600000000000) }
        val permissions = Files.getPosixFilePermissions(target.toPath())
        Files.createSymbolicLink(File(home, "link").toPath(), Path.of("target"))
        val result = fs.applyMetadata(fs.stat("/link")!!, com.twig.core.TransferAttributes(mode = 0, modified = 1700000000000))
        assertTrue(result.complete)
        assertEquals(permissions, Files.getPosixFilePermissions(target.toPath()))
        assertEquals(1600000000000L, target.lastModified())
        assertEquals("unchanged", target.readText())
        val cannotChownLink = fs.applyMetadata(fs.stat("/link")!!, com.twig.core.TransferAttributes(uid = 900001))
        assertFalse(cannotChownLink.complete)
        assertEquals(permissions, Files.getPosixFilePermissions(target.toPath()))
    }

    @Test
    fun uploadListDownload() {
        fs.openOutput(XFile("sftp", "/hello.txt", false)).use { it.write("hi-sftp".toByteArray()) }

        val listed = fs.list(fs.root()).map { "${it.name}:${it.size}" }
        assertEquals(listOf("hello.txt:7"), listed)

        val text = fs.openInput(XFile("sftp", "/hello.txt", false))
            .bufferedReader().use { it.readText() }
        assertEquals("hi-sftp", text)
    }

    @Test
    fun countChildrenSaturatesBothKindsWithoutClosingTheConnection() {
        SftpModuleProperties.MAX_READDIR_DATA_SIZE.set(server, 1024)
        repeat(120) {
            File(home, "dir-$it").mkdir()
            File(home, "file-$it").writeText("")
        }
        val counts = fs.countChildren(fs.root(), 2) { true }!!
        assertEquals(2, counts.directories)
        assertEquals(2, counts.files)
        assertEquals(2, counts.visibleDirectories)
        assertEquals(2, counts.visibleFiles)
        val connections = sessions.get()
        val countReads = directoryReads.get()
        assertEquals(240, fs.list(fs.root()).size)
        assertTrue("bounded count must stop before an ordinary listing", directoryReads.get() - countReads > countReads)
        assertEquals(connections, sessions.get())
    }

    @Test
    fun countChildrenKeepsTheRareKindExactAndCachesHiddenCountsSeparately() {
        File(home, "dir").mkdir()
        File(home, ".hidden-dir").mkdir()
        repeat(12) { File(home, "file-$it").writeText("") }
        File(home, ".hidden-file").writeText("")
        val counts = fs.countChildren(fs.root(), 2) { true }!!
        assertEquals(2, counts.directories)
        assertEquals(2, counts.files)
        assertEquals(1, counts.visibleDirectories)
        assertEquals(2, counts.visibleFiles)
    }

    @Test
    fun countChildrenCanCancelDuringEnumerationAndKeepTheSharedConnection() {
        repeat(40) { File(home, "file-$it").writeText("") }
        var checks = 0
        assertNull(fs.countChildren(fs.root(), 1000) { ++checks < 8 })
        assertEquals(9, checks)
        val connections = sessions.get()
        assertEquals(40, fs.list(fs.root()).size)
        assertEquals(connections, sessions.get())
    }

    @Test
    fun countChildrenFollowsDirectoryLinksAndHonorsTheMountedRoot() {
        File(home, "mounted/dir").mkdirs()
        File(home, "mounted/file").writeText("")
        File(home, "outside").writeText("")
        Files.createSymbolicLink(File(home, "mounted/link").toPath(), Path.of("dir"))
        val sub = SftpFileSystem(SftpConfig("localhost", server.port, "u", "p", path = "mounted"))
        try {
            val counts = sub.countChildren(sub.root(), 1000) { true }!!
            assertEquals(2, counts.directories)
            assertEquals(1, counts.files)
        } finally { sub.disconnect() }
    }

    @Test
    fun mkdirRenameDelete() {
        val d = fs.mkdir(fs.root(), "sub")
        assertTrue(File(home, "sub").isDirectory)

        val renamed = fs.rename(d, "sub2")
        assertEquals("/sub2", renamed.path)
        assertTrue(File(home, "sub2").isDirectory)

        fs.delete(renamed)
        assertFalse(File(home, "sub2").exists())
    }

    /**
     * Same as the FTP case: a connection rooted at a sub-directory has to translate every
     * request argument, and [SftpFileSystem.serverPath] is also what the git viewer, the
     * terminal and remote commands call to get back to a real path.
     */
    @Test
    fun rootedAtSubdirectory() {
        File(home, "srv/inner").mkdirs()
        File(home, "srv/inner/deep.txt").writeText("deep")
        File(home, "outside.txt").writeText("must stay invisible")

        val sub = SftpFileSystem(SftpConfig("localhost", server.port, "u", "p", path = "srv"))
        try {
            assertEquals(listOf("/inner"), sub.list(sub.root()).map { it.path })
            assertEquals(listOf("/inner/deep.txt"), sub.list(XFile("sftp", "/inner", true)).map { it.path })
            assertTrue(sub.exists(XFile("sftp", "/inner/deep.txt", false)))
            assertFalse(sub.exists(XFile("sftp", "/outside.txt", false)))

            assertEquals(
                "deep",
                sub.openInput(XFile("sftp", "/inner/deep.txt", false)).bufferedReader().use { it.readText() },
            )

            sub.openOutput(XFile("sftp", "/written.txt", false)).use { it.write("w".toByteArray()) }
            assertEquals("w", File(home, "srv/written.txt").readText())
            assertFalse(File(home, "written.txt").exists())

            sub.mkdir(sub.root(), "made")
            assertTrue(File(home, "srv/made").isDirectory)

            sub.rename(XFile("sftp", "/written.txt", false), "moved.txt")
            assertTrue(File(home, "srv/moved.txt").isFile)

            sub.delete(XFile("sftp", "/moved.txt", false))
            assertFalse(File(home, "srv/moved.txt").exists())
            assertTrue(File(home, "outside.txt").isFile)

            // What a shell command would be handed, as opposed to what the tree shows
            assertEquals("/srv/inner", sub.serverPath("/inner"))
            assertEquals("/srv", sub.serverPath("/"))

            // …and back: a command's output names server paths (git worktree list), which
            // have to return to tree paths; outside the root there is nothing to show
            assertEquals("/inner", sub.visiblePath("/srv/inner"))
            assertEquals("/", sub.visiblePath("/srv"))
            assertNull(sub.visiblePath("/outside.txt"))
            assertNull(sub.visiblePath("/srvother/x"))
        } finally {
            sub.disconnect()
        }
    }

    @Test
    fun crossDirectoryMoveRecoversACommittedRenameAfterLostReply() {
        val source = File(home, "source").apply { mkdir() }
        File(source, "child").writeText("moved directory")
        val target = File(home, "target").apply { mkdir() }
        dropAfterMove = true

        CopyEngine.transfer(listOf(fs.stat("/source")!!), fs.stat("/target")!!, move = true)

        assertFalse(source.exists())
        assertEquals("moved directory", File(target, "source/child").readText())
        assertEquals(0, fileReads.get())
        assertEquals(2, sessions.get())
    }

    @Test
    fun crossDeviceRenameFailureFallsBackToCopyAndDelete() {
        val source = File(home, "source").apply { writeText("cross-device") }
        val target = File(home, "target").apply { mkdir() }
        rejectCrossDirectoryMove = true

        CopyEngine.transfer(listOf(fs.stat("/source")!!), fs.stat("/target")!!, move = true)

        assertFalse(source.exists())
        assertEquals("cross-device", File(target, "source").readText())
        assertTrue(fileReads.get() > 0)
    }

    @Test
    fun sameConnectionCopyUsesAdvertisedCopyDataAndReportsChunks() {
        SftpModuleProperties.OPENSSH_EXTENSIONS.set(server, "copy-data=1")
        val chunk = 16 * 1024 * 1024
        val payload = ByteArray(chunk + 137) { (it % 251).toByte() }
        File(home, "source").writeBytes(payload)
        File(home, "destination").mkdir()
        val source = fs.stat("/source")!!
        val destination = fs.stat("/destination")!!
        val progress = mutableListOf<Long>()
        CopyEngine.transfer(listOf(source), destination, move = false,
            listener = object : CopyEngine.ProgressListener {
                override fun onFileBytes(copied: Long, size: Long) { progress.add(copied) }
            },
            checkpoint = com.twig.core.TransferCheckpoint(),
        )
        assertEquals(listOf(0L, chunk.toLong(), payload.size.toLong()), progress)
        assertEquals(0, fileReads.get())
        assertTrue(payload.contentEquals(File(home, "destination/source").readBytes()))
    }

    @Test
    fun sameConnectionCopyStreamsWhenCopyDataIsNotAdvertised() {
        File(home, "source").writeText("streamed content")
        File(home, "destination").mkdir()
        CopyEngine.transfer(
            listOf(fs.stat("/source")!!), fs.stat("/destination")!!, move = false,
            checkpoint = com.twig.core.TransferCheckpoint(),
        )

        assertTrue(fileReads.get() > 0)
        assertEquals("streamed content", File(home, "destination/source").readText())
    }

    private fun enableCopyCommand() {
        SftpModuleProperties.OPENSSH_EXTENSIONS.set(server, "hardlink@openssh.com=1")
        server.commandFactory = org.apache.sshd.server.command.CommandFactory { _, command ->
            InvertedShellWrapper(ProcessShell("/bin/sh", "-c", command))
        }
    }

    @Test
    fun sameConnectionCopyRunsCpUsingSftpCreatedHardLink() {
        enableCopyCommand()
        server.fileSystemFactory = NativeFileSystemFactory.INSTANCE
        fs = SftpFileSystem(SftpConfig("localhost", server.port, "u", "p", path = home.absolutePath))
        FsRegistry.register(fs)

        val content = "copied by cp"
        val destination = File(home, "dest ' files").apply { mkdir() }
        File(home, "source").writeText(content)
        File(destination, "source").writeText("old content")

        CopyEngine.transfer(listOf(fs.stat("/source")!!), fs.stat("/${destination.name}")!!, move = false,
            checkpoint = com.twig.core.TransferCheckpoint(),
        )

        assertEquals(0, fileReads.get())
        assertEquals(content, File(destination, "source").readText())
        assertEquals(listOf("source"), destination.list()!!.toList())
        assertEquals(content, File(home, "source").readText())
    }

    @Test
    fun sameConnectionCopyStreamsWhenShellCannotSeeSftpPaths() {
        enableCopyCommand()
        File(home, "source").writeText("content from virtual filesystem")
        val destination = File(home, home.name).apply { mkdir() }
        CopyEngine.transfer(listOf(fs.stat("/source")!!), fs.stat("/${destination.name}")!!, move = false,
            checkpoint = com.twig.core.TransferCheckpoint(),
        )

        assertTrue(fileReads.get() > 0)
        assertEquals("content from virtual filesystem", File(destination, "source").readText())
        assertEquals(listOf("source"), destination.list()!!.toList())
    }

    @Test
    fun copyLocalToSftpViaCopyEngine() {
        val local = File.createTempFile("upsftp", ".txt").apply { writeText("payload-sftp") }
        val localX = FsRegistry.of("file").resolve(local.absolutePath)

        CopyEngine.transfer(listOf(localX), fs.root(), move = false)

        assertEquals("payload-sftp", File(home, local.name).readText())
    }

    @Test
    fun uploadRetryOverwritesUnconfirmedTailAfterRejectedWrite() {
        val block = 1024 * 1024
        val payload = ByteArray(3 * block) { (it % 251 + 1).toByte() }
        val local = File.createTempFile("upsftp", ".bin").apply { writeBytes(payload) }
        try {
            val source = FsRegistry.of("file").resolve(local.absolutePath)
            val checkpoint = TransferCheckpoint()
            rejectWriteAt = block.toLong()
            assertThrows(Exception::class.java) {
                CopyEngine.transfer(listOf(source), fs.root(), move = false, checkpoint = checkpoint)
            }
            val partial = checkpoint.partials.values.single()
            assertEquals(block.toLong(), partial.confirmedSize)
            assertTrue(File(home, partial.file.name).length() > block)
            assertFalse(File(home, local.name).exists())

            CopyEngine.transfer(listOf(source), fs.root(), move = false, checkpoint = checkpoint)

            assertArrayEquals(payload, File(home, local.name).readBytes())
            assertTrue(checkpoint.partials.isEmpty())
        } finally {
            local.delete()
        }
    }

    @Test
    fun downloadCopiesWholeFileAndResumesFromLocalPartial() {
        val payload = ByteArray(2 * 1024 * 1024 + 19) { (it % 251).toByte() }
        val remote = File(home, "download.bin").apply { writeBytes(payload) }
        val source = fs.stat("/${remote.name}")!!
        val directory = Files.createTempDirectory("sftp-download").toFile()
        try {
            val local = FsRegistry.of("file")
            val fresh = File(directory, "fresh").apply { mkdir() }
            CopyEngine.transfer(listOf(source), local.resolve(fresh.path), move = false)
            assertArrayEquals(payload, File(fresh, remote.name).readBytes())

            val resume = File(directory, "resume").apply { mkdir() }
            val destination = local.resolve(resume.path)
            val offset = 700_123
            val partial = File(resume, ".download.twigpart").apply {
                outputStream().use { it.write(payload, 0, offset) }
            }
            val checkpoint = TransferCheckpoint()
            checkpoint.partial(checkpoint.key(source, destination),
                TransferCheckpoint.Partial(local.resolve(partial.path), remote.name))
            firstReadOffset.set(-1)

            CopyEngine.transfer(listOf(source), destination, move = false, checkpoint = checkpoint)

            assertEquals(offset.toLong(), firstReadOffset.get())
            assertArrayEquals(payload, File(resume, remote.name).readBytes())
            assertTrue(checkpoint.partials.isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun deleteRecursiveRemovesNonEmptyDir() {
        fs.mkdir(fs.root(), "d")
        fs.openOutput(XFile("sftp", "/d/inner.txt", false)).use { it.write("x".toByteArray()) }

        fs.delete(XFile("sftp", "/d", true))
        assertFalse(File(home, "d").exists())
    }

    /** One stat round trip, real metadata — `resolve` here is a non-statting stub by design. */
    @Test
    fun statReportsTypeSizeAndTime() {
        File(home, "a.txt").writeText("hello")
        File(home, "sub").mkdirs()

        val f = fs.stat("/a.txt")!!
        assertEquals(5L, f.size)
        assertFalse(f.isDir)
        assertTrue("mtime should be filled in", f.lastModified > 0)
        assertTrue(fs.stat("/sub")!!.isDir)
        assertNull(fs.stat("/nope.txt"))
    }

    @Test
    fun listingAndStatCarryUnixPermissions() {
        val file = File(home, "a.txt").apply { writeText("hello") }
        val dir = File(home, "sub").apply { mkdirs() }
        Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-r-----"))
        Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwxr-x---"))

        val listed = fs.list(fs.root()).associateBy { it.name }
        for ((name, permissions) in mapOf("a.txt" to "rw-r-----", "sub" to "rwxr-x---")) {
            assertEquals(permissions, UnixPermissions.symbolic(listed.getValue(name).unixMode!!))
            assertEquals(permissions, UnixPermissions.symbolic(fs.stat("/$name")!!.unixMode!!))
        }
    }

    @Test
    fun symbolicLinksKeepTheirIdentityAndFollowTargetsForBrowsingAndReading() {
        File(home, "target.txt").writeText("payload")
        File(home, "target-dir").mkdirs()
        File(home, "target-dir/keep.txt").writeText("keep")
        Files.createSymbolicLink(File(home, "file-link").toPath(), Path.of("target.txt"))
        Files.createSymbolicLink(File(home, "dir-link").toPath(), Path.of("target-dir"))
        Files.createSymbolicLink(File(home, "broken-link").toPath(), Path.of("missing.txt"))

        val listed = fs.list(fs.root()).associateBy { it.name }
        for (name in listOf("file-link", "dir-link", "broken-link")) {
            val entry = listed.getValue(name)
            assertTrue(entry.isSymbolicLink)
            assertEquals(0xA000, entry.unixMode!! and 0xF000)
            assertEquals(entry, fs.stat("/$name"))
        }
        assertEquals("target.txt", listed.getValue("file-link").linkTarget)
        assertEquals(7L, listed.getValue("file-link").size)
        assertEquals("payload", fs.openInput(listed.getValue("file-link")).bufferedReader().use { it.readText() })
        assertTrue(listed.getValue("dir-link").isDir)
        assertEquals(listOf("keep.txt"), fs.list(listed.getValue("dir-link")).map { it.name })
        assertEquals("missing.txt", listed.getValue("broken-link").linkTarget)
        assertFalse(listed.getValue("broken-link").isDir)
        assertEquals(-1L, listed.getValue("broken-link").size)
        assertTrue(fs.exists(listed.getValue("broken-link")))
        assertFalse(listed.getValue("target.txt").isSymbolicLink)

        // Deletion must be safe even for callers holding a navigation stub without link metadata.
        fs.delete(XFile("sftp", "/dir-link", isDir = true))
        assertEquals("keep", File(home, "target-dir/keep.txt").readText())
        assertNull(fs.stat("/dir-link"))
        val renamed = fs.rename(listed.getValue("broken-link"), "renamed-link")
        assertNull(fs.stat("/broken-link"))
        assertTrue(fs.exists(renamed))
        assertEquals("missing.txt", fs.stat("/renamed-link")!!.linkTarget)
        fs.delete(renamed)
        assertNull(fs.stat("/renamed-link"))
    }

    @Test
    fun rootedConnectionPreservesRawLinkTargets() {
        File(home, "srv").mkdirs()
        File(home, "srv/target.txt").writeText("data")
        Files.createSymbolicLink(File(home, "srv/link").toPath(), Path.of("target.txt"))
        val sub = SftpFileSystem(SftpConfig("localhost", server.port, "u", "p", path = "srv"))
        try {
            val link = sub.list(sub.root()).single { it.name == "link" }
            assertEquals("/link", link.path)
            assertEquals("target.txt", link.linkTarget)
            assertEquals(4L, link.size)
            assertEquals(link, sub.stat("/link"))
        } finally {
            sub.disconnect()
        }
    }

    // ---- retries (2026-09-17 review) ----

    /** A server's "no such file" is an answer, not a dropped connection: no reconnect, no second try. */
    @Test
    fun aServerErrorIsNotRetried() {
        fs.list(fs.root())
        val before = sessions.get()
        assertThrows(Exception::class.java) { fs.delete(XFile("sftp", "/missing.txt", false)) }
        assertEquals("no new session was opened", before, sessions.get())
    }

    @Test
    fun blankServerErrorsRetainTheirStatusWithoutReconnecting() {
        fs.list(fs.root())
        blankServerErrors = true
        val before = sessions.get()
        val missing = XFile("sftp", "/missing.txt", false)
        for (operation in listOf<() -> Unit>(
            { fs.openInput(missing).close() },
            { fs.rename(missing, "renamed.txt") },
            { fs.mkdir(XFile("sftp", "/missing-parent", true), "child") },
        )) {
            val failure = assertThrows(SFTPException::class.java, operation)
            assertEquals(Response.StatusCode.NO_SUCH_FILE, failure.statusCode)
            assertTrue(failure.message!!.contains("NO_SUCH_FILE"))
            assertEquals("", failure.cause!!.message)
        }
        assertEquals(before, sessions.get())
    }

    @Test
    fun reconnectFailureRetainsTheOriginalWriteFailure() {
        fs.list(fs.root())
        server.passwordAuthenticator = PasswordAuthenticator { _, _, _ -> false }
        dropAfterCreate = true
        val failure = assertThrows(Exception::class.java) { fs.mkdir(fs.root(), "made") }
        assertTrue("the first attempt landed", File(home, "made").isDirectory)
        assertEquals(1, failure.suppressed.size)
        assertTrue(failure.suppressed.single() is SFTPException)
    }

    /**
     * ★ The connection drops after mkdir was carried out but before the reply arrived. The
     * old retry repeated the mkdir on a new connection and reported "already exists" for an
     * operation that had succeeded.
     */
    @Test
    fun aWriteThatLandedBeforeTheDropIsNotRepeated() {
        fs.list(fs.root())
        dropAfterCreate = true
        fs.mkdir(fs.root(), "made") // must not throw
        assertTrue(File(home, "made").isDirectory)
        assertFalse("the drop really happened", dropAfterCreate)
        // and the file system is usable afterwards
        assertEquals(listOf("made"), fs.list(fs.root()).map { it.name })
    }
}
