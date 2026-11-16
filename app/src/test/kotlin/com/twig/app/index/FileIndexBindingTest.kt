package com.twig.app.index

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.twig.app.*
import com.twig.app.secure.Secrets
import com.twig.app.ui.FakeFileSystem
import com.twig.app.ui.TreemapScanner
import com.twig.app.ui.scanDirStat
import com.twig.app.ui.scanSearch
import com.twig.core.FileSystem
import com.twig.core.FsRegistry
import com.twig.core.ListingState
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import com.twig.fs.local.priv.PrivilegedFs
import com.twig.fs.local.priv.PrivilegedShell
import com.twig.fs.local.priv.SuLauncher
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34], shadows = [UnixOsShadow::class])
class FileIndexBindingTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var context: Context
    private lateinit var volume: File
    private lateinit var selected: File
    private lateinit var runtime: FileIndexRuntime
    private var volumeId = "reported-uuid-a"
    private var permission = "ordinary-access"
    private var locked = false
    private var reportVolumes = true
    private var oldLocal: FileSystem? = null
    private var oldElevation: PrivilegedFs? = null
    private val registered = ArrayList<String>()
    private var wrapperKey: ByteArray? = null

    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        FileIndexes.resetForTests(context)
        File(context.noBackupFilesDir, "file-index").deleteRecursively()
        context.getSharedPreferences(ConnectionStore.FILE, 0).edit().clear().commit()
        Secrets.wrapper = object : Secrets.Wrapper {
            override fun wrap(dek: ByteArray): String { wrapperKey = dek.copyOf(); return "test-key" }
            override fun unwrap(blob: String) = wrapperKey?.copyOf()
            override fun available() = true
        }
        Secrets.reset(context)
        oldLocal = FsRegistry.unregister("file")
        oldElevation = LocalFileSystem.elevation
        LocalFileSystem.elevation = null
        volume = temp.newFolder("volume")
        selected = File(volume, "selected").apply { mkdir() }
        File(selected, "data").writeText("123")
        runtime = FileIndexRuntime(context,
            volumes = { if (reportVolumes) listOf(IndexVolume(volumeId, volume.path)) else emptyList() },
            permissions = { permission }, locked = { locked })
        FsRegistry.register(LocalFileSystem())
    }

    @After fun cleanup() {
        runtime.close()
        FileIndexes.resetForTests(context)
        Secrets.reset(context)
        Secrets.wrapper = Secrets.AndroidKeystore
        LocalFileSystem.elevation = oldElevation
        FsRegistry.unregister("file")
        oldLocal?.let(FsRegistry::register)
        registered.forEach(FsRegistry::unregister)
    }

    private fun root() = XFile("file", selected.path, true)
    private fun localSource(id: String = volumeId, access: String = permission) = FileIndexSource.of("file", id, "/",
        "$access|mode=${Privileged.active}|uid=${Privileged.uid}")
    private fun repo(source: FileIndexSource = localSource()) = runtime.repository(source)
    private fun candidate(source: FileIndexSource = localSource()) = repo(source).candidates("/selected").single()
    private val observations: ScanObservationFactory get() = { runtime.observe(it, "binding-test") }
    private fun storedFile() = FsRegistry.of("file").list(root()).single()
    private fun network(conn: SavedConnection): FileSystem {
        ConnectionStore.save(context, conn)
        val scheme = Connections.schemeOf(conn)
        val fs = FakeFileSystem(scheme, mapOf("/" to listOf("data", "empty")), mapOf("/data" to "123", "/empty" to ""))
        FsRegistry.register(fs)
        registered += scheme
        Connections.ensure(context, ConnectionStore.all(context).first { it.label() == conn.label() })
        return fs
    }

    @Test fun localScansPersistSourceRelativeMetadataAcrossAllThreeProducers() = runBlocking {
        File(selected, "zero").writeText("")
        val empty = File(selected, "empty").apply { mkdir() }
        for (operation in 0..2) {
            when (operation) {
                0 -> scanSearch(root(), "", observations).toList()
                1 -> scanDirStat(root(), observations = observations).toList()
                2 -> TreemapScanner(temp.root, observations).scanRoot(root())
            }
            assertEquals(IndexCoverage.COMPLETE, candidate().coverage)
            repo().acquire(candidate())!!.use { reader ->
                assertEquals(IndexTotals(2, 1, 3, 0, 0, IndexCoverage.COMPLETE), reader.totals())
                val paths = ArrayList<String>()
                reader.forEach { entry, _, _, _ -> paths += entry.path }
                assertEquals(setOf("/selected/data", "/selected/zero", "/selected/${empty.name}"), paths.toSet())
            }
        }
    }

    @Test fun directoryAliasesReuseTheVolumeAndScopeIdentity() = runBlocking {
        scanSearch(root(), "", observations).toList()
        val previous = candidate().generation
        val alias = File(temp.root, "alias")
        Files.createSymbolicLink(alias.toPath(), selected.toPath())
        scanSearch(FsRegistry.of("file").stat(alias.path)!!, "data", observations).toList()
        assertTrue(candidate().generation > previous)
        assertEquals(1, repo().candidates("/selected").size)
    }

    @Test fun differentReportedVolumeAtTheSamePathDoesNotInheritAnIndex() = runBlocking {
        scanSearch(root(), "", observations).toList()
        val old = localSource()
        volumeId = "reported-uuid-b"
        assertTrue(repo().candidates("/selected").isEmpty())
        scanSearch(root(), "", observations).toList()
        assertNotEquals(old, localSource())
        assertEquals(IndexCoverage.COMPLETE, candidate().coverage)
        assertEquals(IndexCoverage.COMPLETE, candidate(old).coverage)
    }

    @Test fun remountDuringTraversalCannotActivateAnOldVolumeBinding() = runBlocking {
        scanSearch(root(), "", observations).toList()
        val source = localSource()
        val previous = candidate().generation
        val observer = runtime.observe(root(), "update")!!
        observer.entry(root(), storedFile())
        observer.listed(root(), ListingState.COMPLETE, 100)
        volumeId = "replacement-volume"
        observer.finished(IndexAttempt.COMPLETE)
        assertEquals(previous, candidate(source).generation)
        assertEquals(IndexAttempt.CANCELLED, candidate(source).lastAttempt)
    }

    @Test fun lockOrPermissionChangeDiscardsPendingWorkAndBlocksNewBindings() = runBlocking {
        scanSearch(root(), "", observations).toList()
        val source = localSource()
        val previous = candidate().generation
        var observer = runtime.observe(root(), "locked-update")!!
        locked = true
        observer.entry(root(), storedFile())
        observer.finished(IndexAttempt.COMPLETE)
        assertNull(runtime.observe(root(), "locked-new"))
        locked = false
        assertEquals(previous, candidate(source).generation)
        observer = runtime.observe(root(), "grant-update")!!
        observer.entry(root(), storedFile())
        observer.listed(root(), ListingState.COMPLETE, 200)
        permission = "revoked-access"
        observer.finished(IndexAttempt.COMPLETE)
        assertEquals(previous, candidate(source).generation)
        assertTrue(repo().candidates("/selected").isEmpty())
    }

    @Test fun authorizationCheckFailureStillReleasesTheWriter() {
        var fail = false
        FileIndexRuntime(context, volumes = { listOf(IndexVolume(volumeId, volume.path)) },
            permissions = { if (fail) error("permission service unavailable") else "other-context" }).use { other ->
            val observer = other.observe(root(), "test")!!
            observer.entry(root(), storedFile())
            observer.listed(root(), ListingState.COMPLETE, 100)
            fail = true
            observer.finished(IndexAttempt.COMPLETE)
        }
    }

    @Test fun addingElevationDuringOrdinaryTraversalCannotPublishMixedAccessData() {
        val source = localSource()
        val observer = runtime.observe(root(), "test")!!
        PrivilegedShell(SuLauncher("/bin/sh")).use { shell ->
            LocalFileSystem.elevation = PrivilegedFs(shell)
            observer.entry(root(), storedFile())
            observer.finished(IndexAttempt.COMPLETE)
            LocalFileSystem.elevation = null
        }
        assertTrue(repo(source).candidates("/selected").isEmpty())
    }

    @Test fun unknownVolumesAndUnrecognizedPathsKeepUsingLiveTasksWithoutAnIndex() = runBlocking {
        reportVolumes = false
        assertEquals(1, scanSearch(root(), "data", observations).toList().size)
        assertNull(runtime.observe(root(), "test"))
        assertFalse(File(context.noBackupFilesDir, "file-index").exists())
    }

    @Test fun documentRouteSwitchDisablesOnlyTheIndexSink() = runBlocking {
        scanSearch(root(), "", observations).toList()
        val previous = candidate().generation
        val observer = runtime.observe(root(), "provider-update")!!
        observer.entry(root(), XFile("saf", "content://provider/document/unrelated-id", false, size = 7, displayName = "file"))
        observer.finished(IndexAttempt.COMPLETE)
        assertEquals(previous, candidate().generation)
        assertEquals(IndexAttempt.FAILED, candidate().lastAttempt)
    }

    @Test fun productionPrivateSpaceBindingPersistsOnlyUnderNoBackupStorage() = runBlocking {
        PrivateSpace.ensureDirectory(context)
        val private = PrivateSpace.directory(context)
        File(private, "private-index-test").writeText("secret contents")
        val privateSource = FileIndexSource.of("file", "private:${context.packageName}:${private.canonicalPath}", "/",
            "$permission|mode=${Privileged.active}|uid=${Privileged.uid}")
        FileIndexRuntime(context, permissions = { permission }).use { actual ->
            scanSearch(XFile("file", private.path, true), "", { actual.observe(it, "private") }).toList()
            val repo = actual.repository(privateSource)
            assertTrue(repo.file.canonicalPath.startsWith(context.noBackupFilesDir.canonicalPath + "/"))
            assertEquals(IndexCoverage.COMPLETE, repo.candidates("/").single().coverage)
        }
        assertTrue(private.deleteRecursively())
    }

    @Test fun productionNetworkBindingUsesPersistentAccountIdentityAndKeepsZeroLengthsUnknown() = runBlocking {
        val conn = SavedConnection("webdav", "https://index.example/dav", user = "account", password = "secret")
        val fs = network(conn)
        val id = ConnectionStore.indexBinding(context, conn)!!
        val source = FileIndexes.connectionSource(conn.type, id)
        scanSearch(fs.root(), "", FileIndexes.observations(context, "search")).toList()
        val repo = FileIndexes.runtime(context).repository(source)
        val candidate = repo.candidates("/").single()
        assertEquals(IndexCoverage.COMPLETE, candidate.coverage)
        repo.acquire(candidate)!!.use { assertEquals(1L, it.totals().unknownSizeFiles) }
        assertFalse(repo.file.name.contains("secret"))
        assertFalse(context.getSharedPreferences(ConnectionStore.FILE, 0).getString("index_bindings", "")!!.contains("secret"))
        val changed = conn.copy(name = "Renamed server")
        ConnectionStore.save(context, changed)
        assertEquals(id, ConnectionStore.indexBinding(context, changed))
    }

    @Test fun credentialEditRevokesAnInFlightProductionWriterAndRemovesItsDatabase() = runBlocking {
        val conn = SavedConnection("webdav", "https://rotate.example/dav", user = "account", password = "old")
        val fs = network(conn)
        val id = ConnectionStore.indexBinding(context, conn)!!
        val source = FileIndexes.connectionSource(conn.type, id)
        val production = FileIndexes.runtime(context)
        scanSearch(fs.root(), "", FileIndexes.observations(context, "search")).toList()
        val oldFile = production.repository(source).file
        val observer = production.observe(fs.root(), "pending")!!
        val changed = conn.copy(password = "new")
        ConnectionStore.save(context, changed)
        assertFalse(ConnectionStore.indexBindingCurrent(id))
        assertNotEquals(id, ConnectionStore.indexBinding(context, changed))
        observer.entry(fs.root(), XFile(fs.scheme, "/later", false, size = 3))
        observer.finished(IndexAttempt.COMPLETE)
        FileIndexes.resetForTests(context)
        assertFalse(oldFile.exists())
    }

    @Test fun removedConnectionCannotReappearWithItsOldBinding() {
        val conn = SavedConnection("smb", "nas", share = "Public", user = "user")
        ConnectionStore.save(context, conn)
        val before = ConnectionStore.indexBinding(context, conn)!!
        ConnectionStore.remove(context, conn)
        assertNull(ConnectionStore.indexBinding(context, conn))
        ConnectionStore.save(context, conn)
        assertNotEquals(before, ConnectionStore.indexBinding(context, conn))
        assertFalse(ConnectionStore.indexBindingCurrent(before))
    }

    @Test fun endpointAccountRootAndTrustChangesRotateBindingsWhileFirstHostKeyLearningDoesNot() {
        val original = SavedConnection("sftp", "nas", port = 22, user = "alice")
        ConnectionStore.save(context, original)
        val first = ConnectionStore.indexBinding(context, original)!!
        val learned = original.copy(hostKey = "ssh-ed25519:known")
        ConnectionStore.save(context, learned)
        assertEquals(first, ConnectionStore.indexBinding(context, learned))
        var before = learned
        for (after in listOf(learned.copy(hostKey = ""), learned.copy(user = "bob"), learned.copy(share = "other"), learned.copy(host = "other-host"))) {
            val id = ConnectionStore.indexBinding(context, before)!!
            ConnectionStore.replace(context, before, after)
            assertNotEquals(id, ConnectionStore.indexBinding(context, after))
            assertFalse(ConnectionStore.indexBindingCurrent(id))
            before = after
        }
    }

    @Test fun backupImportAlwaysCreatesFreshBindingsForTheRestoredConnections() {
        val conn = SavedConnection("webdav", "https://restore.example/dav", password = "password")
        ConnectionStore.save(context, conn)
        val id = ConnectionStore.indexBinding(context, conn)!!
        ConnectionStore.replaceAll(context, listOf(conn))
        assertNotEquals(id, ConnectionStore.indexBinding(context, conn))
        assertFalse(ConnectionStore.indexBindingCurrent(id))
    }
}
