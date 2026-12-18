package com.twig.app.share

import android.app.Application
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import androidx.test.core.app.ApplicationProvider
import com.twig.core.FsRegistry
import com.twig.fs.local.LocalFileSystem
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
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

    private fun child(parent: String, name: String): String {
        provider.queryChildDocuments(parent, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID), sortOrder = null).use {
            while (it.moveToNext()) if (it.getString(0) == name) return it.getString(1)
        }
        error("Missing child $name")
    }

    @Test fun `only a fresh handle can reuse a grant after restarting the same share`() {
        assertEquals(0, provider.queryRoots(null).count)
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
        start(cfg.copy(scope = scope.copy(path = File(dir, "a").path)))
        assertThrows(FileNotFoundException::class.java) { provider.queryDocument(id, null) }
    }

    @Test fun `all sources exposes local storage and SAF stays read only with writable LAN`() {
        val port = ServerSocket(0).use { it.localPort }
        val docs = start(cfg.copy(scope = ShareScope.AllSources, lan = true, readOnly = false, port = port))
        assertNotNull(WebShare.session!!.server)
        val root = docs.children(docs.resolve(docs.rootId)).first { it.file?.path == "/" }
        assertTrue(provider.isChildDocument(docs.rootId, root.id))
        val id = File(dir, "a/data.txt").absolutePath.split('/').filter { it.isNotEmpty() }.fold(root.id, ::child)
        assertThrows(FileNotFoundException::class.java) { provider.openDocument(id, "rw", null) }
        assertEquals(6L, docs.open(id).size())
        WebShare.stop(app)
        WebShare.start(app, cfg.copy(lan = true, saf = false, port = port), "LAN")
        assertEquals(0, provider.queryRoots(null).count)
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
}
