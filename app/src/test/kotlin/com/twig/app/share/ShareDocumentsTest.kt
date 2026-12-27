package com.twig.app.share

import android.app.Application
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import androidx.test.core.app.ApplicationProvider
import com.twig.core.FileSystem
import com.twig.core.FsRegistry
import com.twig.core.RandomWrite
import com.twig.core.RandomWriteHandle
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.net.BindException
import java.net.ServerSocket
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ShareDocumentsTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val provider = ShareDocumentsProvider()
    private val dir = Files.createTempDirectory("twig-documents").toFile()
    private val scope = ShareScope.Dir("file", dir.path, "Shared")
    private val cfg = ShareConfig(scope, lan = false, saf = true)

    @Before fun setup() {
        provider.attachInfo(app, android.content.pm.ProviderInfo().apply {
            authority = "${app.packageName}.documents"
            exported = true
            grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"
            writePermission = readPermission
        })
        FsRegistry.register(LocalFileSystem())
        File(dir, "a").mkdir()
        File(dir, "a/data.txt").writeText("abcdef")
        File(dir, "ab").mkdir()
    }

    @After fun cleanup() {
        WebShare.stop(app)
        FsRegistry.unregister("file")
        dir.deleteRecursively()
        app.getSharedPreferences(ShareStore.FILE, 0).edit().clear().commit()
    }

    private fun start(config: ShareConfig = cfg): ShareDocuments {
        WebShare.start(app, config, "Shared")
        return requireNotNull(WebShare.session?.documents)
    }

    private fun startOnFreePort(label: String, config: (Int) -> ShareConfig) {
        repeat(5) {
            val port = ServerSocket(0).use { it.localPort }
            try {
                WebShare.start(app, config(port), label)
                return
            } catch (_: BindException) {
                // Another socket can take the probed port between close and bind; retry.
            }
        }
        error("Could not bind a free share port")
    }

    private fun child(parent: String, name: String): String {
        provider.queryChildDocuments(parent, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID), sortOrder = null).use {
            while (it.moveToNext()) if (it.getString(0) == name) return it.getString(1)
        }
        error("Missing child $name")
    }

    @Test fun `only a fresh handle can reuse a grant after restarting the same share`() {
        assertEquals(0, provider.queryRoots(null).use { it.count })
        val docs = ServerSocket(0).use {
            val config = cfg.copy(port = it.localPort)
            ShareStore.save(app, config)
            assertEquals(config, ShareStore.load(app))
            start(config)
        }
        provider.queryRoots(null).use { roots ->
            assertEquals(1, roots.count)
            assertTrue(roots.moveToFirst())
            assertEquals(app.applicationInfo.icon, roots.getInt(roots.getColumnIndexOrThrow(Root.COLUMN_ICON)))
        }
        assertNull(WebShare.session!!.server)
        assertNull(WebShare.session!!.beacon)
        val a = child(docs.rootId, "a")
        val id = child(a, "data.txt")
        assertTrue(provider.isChildDocument(a, id))
        assertFalse(provider.isChildDocument(child(docs.rootId, "ab"), id))
        assertFalse(provider.isChildDocument(a, "$a/../ab"))
        val reader = docs.open(id)
        val bytes = ByteArray(3)
        assertEquals(3, reader.read(2, 3, bytes))
        assertEquals("cde", String(bytes))
        WebShare.stop(app)
        assertThrows(FileNotFoundException::class.java) { provider.queryDocument(id, null) }
        val next = start()
        assertThrows(FileNotFoundException::class.java) { reader.read(0, 1, bytes) }
        assertEquals(6L, next.open(id).size())
        WebShare.stop(app)
        val narrow = start(cfg.copy(scope = scope.copy(path = File(dir, "a").path)))
        assertEquals(narrow.resolve(narrow.rootId).file?.path, narrow.resolve(a).file?.path)
        assertFalse(provider.isChildDocument(docs.rootId, id))
        assertTrue(provider.isChildDocument(a, id))
        assertThrows(FileNotFoundException::class.java) { provider.queryDocument(docs.rootId, null) }
    }

    @Test fun `a subtree grant survives broader shares without granting siblings`() {
        val a = start(cfg.copy(scope = scope.copy(path = File(dir, "a").path))).rootId
        val id = child(a, "data.txt")
        WebShare.stop(app)
        assertEquals(43, a.length)
        assertEquals("$a/data.txt", id)
        val prefs = app.getSharedPreferences(ShareStore.FILE, 0)
        assertEquals(1, prefs.all.keys.count { it.startsWith("root.") })
        val parent = start()
        assertEquals(parent.resolve(child(parent.rootId, "a")).file?.path, parent.resolve(a).file?.path)
        val sibling = child(parent.rootId, "ab")
        assertFalse(provider.isChildDocument(a, sibling))
        assertFalse(provider.isChildDocument(a, parent.rootId))
        assertEquals(6L, parent.open(id).size())
        WebShare.stop(app)
        val all = start(cfg.copy(scope = ShareScope.AllSources))
        assertEquals(id, child(a, "data.txt"))
        assertTrue(provider.isChildDocument(a, id))
        assertFalse(provider.isChildDocument(a, sibling))
        assertEquals(6L, all.open(id).size())
        assertEquals(2, prefs.all.keys.count { it.startsWith("root.") })
        assertThrows(FileNotFoundException::class.java) { all.resolve("$a/../ab") }
        assertThrows(FileNotFoundException::class.java) { all.resolve("unknown/data.txt") }
        WebShare.stop(app)
        start(cfg.copy(scope = scope.copy(path = File(dir, "ab").path)))
        assertThrows(FileNotFoundException::class.java) { provider.queryDocument(a, null) }
        assertFalse(provider.isChildDocument(a, id))
    }

    @Test fun `a nested all sources grant stays usable when only that subtree is shared`() {
        val folder = File(dir, "~a + 文").apply { mkdir() }
        File(folder, "test.txt").writeText("test")
        val all = start(cfg.copy(scope = ShareScope.AllSources))
        val root = all.children(all.resolve("all")).first { it.file?.path == "/" }
        val tree = folder.path.split('/').filter { it.isNotEmpty() }.fold(root.id, ::child)
        val id = child(tree, "test.txt")
        WebShare.stop(app)
        val narrow = start(cfg.copy(scope = scope.copy(path = folder.path)))
        assertTrue(provider.isChildDocument(tree, id))
        assertFalse(provider.isChildDocument("all", id))
        assertFalse(provider.isChildDocument(root.id, id))
        assertEquals(4L, narrow.open(id).size())
        WebShare.stop(app)
        val parent = start()
        assertEquals(4L, parent.open(id).size())
        assertEquals(folder.path, parent.resolve(narrow.rootId).file?.path)
    }

    @Test fun `all sources exposes local storage and SAF stays read only with writable LAN`() {
        startOnFreePort("Shared") {
            cfg.copy(scope = ShareScope.AllSources, lan = true, readOnly = false, port = it)
        }
        val docs = requireNotNull(WebShare.session?.documents)
        assertNotNull(WebShare.session!!.server)
        val root = docs.children(docs.resolve(docs.rootId)).first { it.file?.path == "/" }
        assertTrue(provider.isChildDocument(docs.rootId, root.id))
        val id = File(dir, "a/data.txt").absolutePath.split('/').filter { it.isNotEmpty() }.fold(root.id, ::child)
        assertThrows(FileNotFoundException::class.java) { provider.openDocument(id, "rw", null) }
        assertEquals(6L, docs.open(id).size())
        WebShare.stop(app)
        startOnFreePort("LAN") { cfg.copy(lan = true, saf = false, port = it) }
        assertEquals(0, provider.queryRoots(null).use { it.count })
        assertThrows(FileNotFoundException::class.java) { provider.queryDocument(id, null) }
    }

    @Test fun `private roots and links swapped into a cached listing are rejected`() {
        val docs = start()
        val id = child(child(docs.rootId, "a"), "data.txt")
        val file = File(dir, "a/data.txt")
        file.delete()
        Files.createSymbolicLink(file.toPath(), File(dir, "ab").toPath())
        assertThrows(FileNotFoundException::class.java) { docs.open(id) }
        WebShare.stop(app)
        val blocked = start(cfg.copy(scope = scope.copy(path = app.filesDir.path)))
        assertThrows(FileNotFoundException::class.java) { provider.queryDocument(blocked.rootId, null) }
    }

    private fun flags(id: String) = provider.queryDocument(id, arrayOf(Document.COLUMN_FLAGS)).use {
        assertTrue(it.moveToFirst())
        it.getInt(0)
    }

    @Test fun `write access is opt in and never includes the share or a mount`() {
        val docs = start()
        val a = child(docs.rootId, "a")
        val id = child(a, "data.txt")
        assertEquals(0, flags(a))
        assertEquals(0, flags(id))
        assertThrows(FileNotFoundException::class.java) { provider.createDocument(a, "text/plain", "file") }
        assertThrows(FileNotFoundException::class.java) { provider.renameDocument(id, "renamed") }
        assertThrows(FileNotFoundException::class.java) { provider.deleteDocument(id) }
        assertThrows(FileNotFoundException::class.java) { provider.openDocument(id, "w", null) }
        WebShare.stop(app)
        val all = start(cfg.copy(scope = ShareScope.AllSources, safReadOnly = false))
        assertEquals(0, flags(all.rootId))
        val mount = all.children(all.resolve(all.rootId)).first { it.file?.path == "/" }
        assertEquals(0, flags(mount.id) and (Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_DELETE))
        assertThrows(FileNotFoundException::class.java) { provider.renameDocument(mount.id, "other") }
    }

    @Test fun `creation and rename cannot escape the share or replace existing entries`() {
        val docs = start(cfg.copy(safReadOnly = false))
        provider.queryRoots(null).use {
            assertTrue(it.moveToFirst())
            assertTrue(it.getInt(it.getColumnIndexOrThrow(Root.COLUMN_FLAGS)) and Root.FLAG_SUPPORTS_CREATE != 0)
        }
        assertEquals(Document.FLAG_DIR_SUPPORTS_CREATE, flags(docs.rootId))
        assertThrows(FileNotFoundException::class.java) { provider.deleteDocument(docs.rootId) }
        val a = child(docs.rootId, "a")
        for (name in listOf("data.txt", "..", "../escape", "a/b", "a\\b", "a\u0000b")) {
            assertThrows(FileNotFoundException::class.java) { provider.createDocument(a, "text/plain", name) }
        }
        val file = provider.createDocument(a, "text/plain", "new.txt")
        assertEquals(file, child(a, "new.txt"))
        assertTrue(flags(file) and Document.FLAG_SUPPORTS_WRITE != 0)
        assertThrows(FileNotFoundException::class.java) { provider.renameDocument(file, "data.txt") }
        assertThrows(FileNotFoundException::class.java) { provider.renameDocument(file, "../escape") }
        val renamed = provider.renameDocument(file, "renamed.txt")
        assertEquals(renamed, child(a, "renamed.txt"))
        assertThrows(FileNotFoundException::class.java) { provider.queryDocument(file, null) }
        provider.deleteDocument(renamed)
        assertFalse(File(dir, "a/renamed.txt").exists())
        assertEquals("abcdef", File(dir, "a/data.txt").readText())
    }

    @Test fun `case-only rename excludes the source but still protects other entries`() {
        val docs = start(cfg.copy(safReadOnly = false))
        val a = child(docs.rootId, "a")
        val id = child(a, "data.txt")
        val renamed = provider.renameDocument(id, "DATA.txt")
        assertEquals(renamed, child(a, "DATA.txt"))
        assertEquals("abcdef", File(dir, "a/DATA.txt").readText())
        assertThrows(FileNotFoundException::class.java) { provider.createDocument(a, "text/plain", "data.txt") }
        val other = provider.createDocument(a, "text/plain", "other.txt")
        assertThrows(FileNotFoundException::class.java) { provider.renameDocument(other, "data.txt") }
        assertEquals("abcdef", File(dir, "a/DATA.txt").readText())
    }

    @Test fun `native read write append truncate and revocation`() {
        val docs = start(cfg.copy(safReadOnly = false))
        val a = child(docs.rootId, "a")
        val id = child(a, "data.txt")
        val file = File(dir, "a/data.txt")
        docs.open(id, "wt").release(commit = false)
        assertEquals("abcdef", file.readText())
        val rw = docs.open(id, "rw")
        rw.activate()
        assertThrows(IllegalStateException::class.java) { docs.open(id, "rw") }
        assertThrows(FileNotFoundException::class.java) { provider.deleteDocument(a) }
        rw.write(2, 2, "XY".toByteArray())
        rw.sync()
        val buffer = ByteArray(6)
        assertEquals(6, rw.read(0, 6, buffer))
        assertEquals("abXYef", String(buffer))
        rw.release()
        docs.open(id, "wa").apply {
            activate()
            write(0, 1, byteArrayOf(33))
            release()
        }
        assertEquals("abXYef!", file.readText())
        val writer = docs.open(id, "rwt")
        writer.activate()
        assertEquals(0L, writer.size())
        writer.write(0, 2, "ok".toByteArray())
        WebShare.stop(app)
        assertThrows(FileNotFoundException::class.java) { writer.write(0, 1, byteArrayOf(1)) }
        assertEquals("ok", file.readText())
    }

    @Implements(StorageManager::class)
    class ProxyStorage {
        companion object {
            var accessMode = 0
            lateinit var callback: ProxyFileDescriptorCallback
        }

        @Implementation
        fun openProxyFileDescriptor(mode: Int, proxy: ProxyFileDescriptorCallback, handler: Handler): ParcelFileDescriptor {
            accessMode = mode
            callback = proxy
            check(handler.looper == ShareDocuments.io.looper)
            // No kernel descriptor in this shadow. Drive the captured callbacks directly.
            return org.robolectric.shadow.api.Shadow.newInstanceOf(ParcelFileDescriptor::class.java)
        }
    }

    @Test
    @Config(shadows = [ProxyStorage::class])
    fun `provider passes the requested access mode and revokes proxy callbacks`() {
        val docs = start(cfg.copy(safReadOnly = false))
        val id = child(child(docs.rootId, "a"), "data.txt")
        provider.openDocument(id, "rw", null)
        assertEquals(ParcelFileDescriptor.MODE_READ_WRITE, ProxyStorage.accessMode)
        val proxy = ProxyStorage.callback
        assertEquals(2, proxy.onWrite(1, 2, "XY".toByteArray()))
        proxy.onFsync()
        val buffer = ByteArray(6)
        assertEquals(6, proxy.onRead(0, buffer.size, buffer))
        assertEquals("aXYdef", String(buffer))
        WebShare.stop(app)
        assertThrows(ErrnoException::class.java) { proxy.onWrite(0, 1, byteArrayOf(1)) }
        proxy.onRelease()
        assertEquals("aXYdef", File(dir, "a/data.txt").readText())
    }

    @Test fun `positioned backend handles short writes and never retries a lost reply`() {
        val calls = mutableListOf<Long>()
        var loseReply = false
        var syncs = 0
        val backend = object : FileSystem by LocalFileSystem(), RandomWrite {
            override fun openRandomWrite(file: XFile) = object : RandomWriteHandle {
                val out = RandomAccessFile(file.path, "rw")
                override fun length() = out.length()
                override fun truncate(length: Long) = out.setLength(length)
                override fun writeAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                    calls += position
                    out.seek(position)
                    out.write(buffer, offset, 1)
                    if (loseReply) throw IOException("Lost reply")
                    return 1
                }
                override fun sync(): Boolean { syncs++; return true }
                override fun close() = out.close()
            }
        }
        FsRegistry.register(backend)
        val docs = start(cfg.copy(safReadOnly = false))
        val id = child(child(docs.rootId, "a"), "data.txt")
        val handle = docs.open(id, "rw")
        handle.activate()
        assertEquals(3, handle.write(1, 3, "123".toByteArray()))
        assertTrue(handle.sync())
        loseReply = true
        assertThrows(IOException::class.java) { handle.write(5, 1, byteArrayOf(33)) }
        assertThrows(IllegalStateException::class.java) { handle.write(5, 1, byteArrayOf(33)) }
        handle.release()
        assertEquals(listOf(1L, 2L, 3L, 5L), calls)
        assertEquals(1, syncs)
        assertEquals("a123e!", File(dir, "a/data.txt").readText())
    }

    @Test fun `WebDAV supports sequential replacement and refuses random mutation and stale uploads`() {
        val port = ServerSocket(0).use { it.localPort }
        val server = HttpServer(port, null, ShareHandler(app, cfg.copy(readOnly = false), ShareRoot(app, scope)))
        val dav = com.twig.fs.network.WebDavFileSystem(com.twig.fs.network.DavConfig("http://127.0.0.1:$port/"), "testdav")
        FsRegistry.register(dav)
        server.start()
        try {
            val subtree = start(cfg.copy(scope = ShareScope.Dir(dav.scheme, "/a", "DAV")))
            val saved = child(subtree.rootId, "data.txt")
            WebShare.stop(app)
            val all = start(cfg.copy(scope = ShareScope.AllSources))
            assertEquals(saved, child(subtree.rootId, "data.txt"))
            assertEquals(0, all.flags(all.resolve(saved)))
            WebShare.stop(app)
            val docs = start(cfg.copy(scope = ShareScope.Dir(dav.scheme, "/", "DAV"), safReadOnly = false))
            assertEquals(saved, child(subtree.rootId, "data.txt"))
            assertTrue(provider.isChildDocument(subtree.rootId, saved))
            val folder = provider.createDocument(docs.rootId, Document.MIME_TYPE_DIR, "test")
            val id = provider.createDocument(folder, "text/plain", "data.txt")
            val target = File(dir, "test/data.txt")
            assertThrows(FileNotFoundException::class.java) { docs.open(id, "rw") }
            docs.open(id, "w").apply {
                activate()
                write(0, 2, "ab".toByteArray())
                sync()
                assertEquals("ab", target.readText())
                write(2, 1, "c".toByteArray())
                release()
            }
            assertEquals("abc", target.readText())
            docs.open(id, "wt").apply {
                activate()
                assertThrows(IllegalArgumentException::class.java) { write(3, 1, byteArrayOf(1)) }
                release()
            }
            assertEquals("abc", target.readText())
            docs.open(id, "w").apply {
                activate()
                write(0, 1, byteArrayOf(42))
                target.writeText("changed externally")
                assertThrows(IllegalStateException::class.java) { sync() }
                release()
            }
            assertEquals("changed externally", target.readText())
            val moved = provider.renameDocument(id, "other.txt")
            provider.deleteDocument(moved)
            provider.deleteDocument(folder)
            assertFalse(File(dir, "test").exists())
        } finally {
            WebShare.stop(app)
            FsRegistry.unregister(dav.scheme)
            server.stop()
        }
    }
}
