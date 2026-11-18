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
    private var volumeChecks = 0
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
            volumes = { volumeChecks++; if (reportVolumes) listOf(IndexVolume(volumeId, volume.path)) else emptyList() },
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
            assertEquals(IndexScanState.COMPLETE, candidate().scanState)
            repo().acquire(candidate())!!.use { reader ->
                assertEquals(IndexTotals(2, 1, 3, 0, 0, IndexScanState.COMPLETE), reader.totals())
                val paths = ArrayList<String>()
                reader.forEach { entry, _, _, _ -> paths += entry.path }
                assertEquals(setOf("/selected/data", "/selected/zero", "/selected/${empty.name}"), paths.toSet())
            }
        }
    }

    @Test fun unchangedDirectoryTimesDoNotHideInPlaceFileChanges() = runBlocking {
        val child = File(selected, "child").apply { mkdir() }
        val file = File(child, "data").apply { writeText("old") }
        assertTrue(child.setLastModified(10_000))
        assertTrue(selected.setLastModified(10_000))
        val observations: ScanObservationFactory = { runtime.observe(it, "task-skip", IndexScanOptions()) }
        scanDirStat(root(), observations = observations).toList()
        file.writeText("longer contents")
        assertEquals(10_000L, child.lastModified())
        val result = scanDirStat(root(), observations = observations).toList().last()
        assertEquals(18L, result.bytes)
        repo().acquire(candidate())!!.use { assertEquals(18L, it.totals().knownBytes) }
    }

    @Test fun completedTaskOnlyScanningWithoutChildTasksAvoidsPerDirectoryVolumeChecks() = runBlocking {
        repeat(300) { File(selected, "empty-$it").mkdir() }
        val observations: ScanObservationFactory = { runtime.observe(it, "task-skip", IndexScanOptions()) }
        scanDirStat(root(), observations = observations).toList()
        volumeChecks = 0
        val result = scanDirStat(root(), observations = observations).toList().last()
        assertEquals(300, result.dirs)
        assertEquals(1, result.files)
        assertEquals(3L, result.bytes)
        assertTrue("A fresh subtree must not recheck volumes per directory: $volumeChecks", volumeChecks < 20)
    }

    @Test fun localCompletedTaskDoesNotSkipTheSelectedRoot() = runBlocking {
        scanSearch(root(), "*", observations).toList()
        File(selected, "data").appendText("more")
        File(selected, "new").writeText("new")
        val cached: ScanObservationFactory = { runtime.observe(it, "cached", IndexScanOptions()) }
        assertEquals(setOf("data", "new"), scanSearch(root(), "*", cached).toList().map { it.name }.toSet())
        repo().acquire(candidate())!!.use { assertEquals(10L, it.totals().knownBytes) }
        assertEquals(setOf("data", "new"), scanSearch(root(), "*", observations).toList().map { it.name }.toSet())
        repo().acquire(candidate())!!.use { assertEquals(10L, it.totals().knownBytes) }
    }

    @Test fun directoryAliasesReuseTheVolumeAndScopeIdentity() = runBlocking {
        scanSearch(root(), "", observations).toList()
        val previous = candidate().revision
        val alias = File(temp.root, "alias")
        Files.createSymbolicLink(alias.toPath(), selected.toPath())
        scanSearch(FsRegistry.of("file").stat(alias.path)!!, "data", observations).toList()
        assertTrue(candidate().revision > previous)
        assertEquals(1, repo().candidates("/selected").size)
    }

    @Test fun differentReportedVolumeAtTheSamePathDoesNotInheritAnIndex() = runBlocking {
        scanSearch(root(), "", observations).toList()
        val old = localSource()
        volumeId = "reported-uuid-b"
        assertTrue(repo().candidates("/selected").isEmpty())
        scanSearch(root(), "", observations).toList()
        assertNotEquals(old, localSource())
        assertEquals(IndexScanState.COMPLETE, candidate().scanState)
        assertEquals(IndexScanState.COMPLETE, candidate(old).scanState)
    }

    @Test fun remountDuringTraversalCannotActivateAnOldVolumeBinding() = runBlocking {
        scanSearch(root(), "", observations).toList()
        val source = localSource()
        val previous = candidate().revision
        val observer = runtime.observe(root(), "update")!!
        observer.entry(root(), storedFile())
        observer.listed(root(), ListingState.COMPLETE, 100)
        volumeId = "replacement-volume"
        observer.finished(IndexAttempt.COMPLETE)
        assertTrue(candidate(source).revision > previous)
        assertEquals(IndexScanState.INTERRUPTED, candidate(source).scanState)
        assertEquals(IndexAttempt.CANCELLED, candidate(source).lastAttempt)
    }

    @Test fun lockOrPermissionChangeDiscardsPendingWorkAndBlocksNewBindings() = runBlocking {
        scanSearch(root(), "", observations).toList()
        val source = localSource()
        val previous = candidate().revision
        var observer = runtime.observe(root(), "locked-update")!!
        locked = true
        observer.entry(root(), storedFile())
        observer.finished(IndexAttempt.COMPLETE)
        assertNull(runtime.observe(root(), "locked-new"))
        locked = false
        assertTrue(candidate(source).revision > previous)
        assertEquals(IndexScanState.INTERRUPTED, candidate(source).scanState)
        observer = runtime.observe(root(), "grant-update")!!
        observer.entry(root(), storedFile())
        observer.listed(root(), ListingState.COMPLETE, 200)
        permission = "revoked-access"
        observer.finished(IndexAttempt.COMPLETE)
        assertTrue(candidate(source).revision > previous)
        assertEquals(IndexScanState.INTERRUPTED, candidate(source).scanState)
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
        assertEquals(IndexScanState.INTERRUPTED, candidate(source).scanState)
        assertNull(runtime.openRead(root()))
    }

    @Test fun systemRootPersistsAcrossReopeningAndSeparatesStorageLayouts() {
        val system = XFile("file", "/", true)
        val observer = runtime.observe(system, "system-root")!!
        val directories = ArrayList<XFile>().apply { add(system) }
        var path = ""
        for (part in selected.path.trim('/').split('/')) {
            path += "/$part"
            val child = XFile("file", path, true)
            observer.entry(directories.last(), child)
            directories += child
        }
        observer.entry(directories.last(), storedFile())
        for (directory in directories.asReversed()) observer.listed(directory, ListingState.COMPLETE, 100)
        observer.finished(IndexAttempt.COMPLETE)
        val saved = runtime.candidates(system).single()
        assertTrue(saved.source != localSource())
        runtime.openRead(system)!!.use { assertEquals(3L, it.totals().knownBytes) }
        runtime.close()
        runtime = FileIndexRuntime(context, volumes = { listOf(IndexVolume(volumeId, volume.path)) },
            permissions = { permission }, locked = { false })
        assertEquals(saved.source, runtime.candidates(system).single().source)
        runtime.openRead(system)!!.use { assertEquals(1L, it.totals().files) }
        runtime.repository(saved.source).begin(IndexEntry("/proc", "/proc", "proc", IndexKind.DIRECTORY), "explicit-kernel")!!.use {
            it.listing("/proc", emptyList(), coveredMs = 110)
            it.finish()
        }
        val refresh = runtime.observe(system, "root-update", IndexScanOptions(skipScanned = true))!!
        assertFalse("Root exclusions must also suppress completed kernel-task reuse", refresh.reusesSubtrees)
        refresh.finished(IndexAttempt.CANCELLED)
        volumeId = "replacement-storage-layout"
        assertTrue(runtime.candidates(system).isEmpty())
    }

    @Test fun unknownVolumesAndUnrecognizedPathsKeepUsingLiveTasksWithoutAnIndex() = runBlocking {
        reportVolumes = false
        assertEquals(1, scanSearch(root(), "data", observations).toList().size)
        assertNull(runtime.observe(root(), "test"))
        assertFalse(File(context.noBackupFilesDir, "file-index").exists())
    }

    @Test fun documentRouteSwitchDisablesOnlyTheIndexSink() = runBlocking {
        scanSearch(root(), "", observations).toList()
        val previous = candidate().revision
        val observer = runtime.observe(root(), "provider-update")!!
        observer.entry(root(), XFile("saf", "content://provider/document/unrelated-id", false, size = 7, displayName = "file"))
        observer.finished(IndexAttempt.COMPLETE)
        assertTrue(candidate().revision > previous)
        assertEquals(IndexScanState.INTERRUPTED, candidate().scanState)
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
            assertEquals(IndexScanState.COMPLETE, repo.candidates("/").single().scanState)
        }
        assertTrue(private.deleteRecursively())
    }

    @Test fun productionNetworkBindingUsesPersistentAccountIdentityAndAcceptsZeroLengths() = runBlocking {
        val conn = SavedConnection("webdav", "https://index.example/dav", user = "account", password = "secret")
        val fs = network(conn)
        val id = ConnectionStore.indexBinding(context, conn)!!
        val source = FileIndexes.connectionSource(conn.type, id)
        scanSearch(fs.root(), "", FileIndexes.observations(context, "search")).toList()
        val repo = FileIndexes.runtime(context).repository(source)
        val candidate = repo.candidates("/").single()
        assertEquals(IndexScanState.COMPLETE, candidate.scanState)
        repo.acquire(candidate)!!.use { assertEquals(0L, it.totals().unknownSizeFiles) }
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

    private fun indexed(root: XFile = root(), selection: IndexSelection? = null,
        filter: IndexFilter = IndexFilter(), checkpoint: () -> Unit = {},
        chosen: (IndexSelection) -> Unit = {},
    ): Pair<Boolean?, List<XFile>> {
        val hits = ArrayList<XFile>()
        val truncated = runtime.search(root, selection, filter, { true }, checkpoint, chosen, hits::add)
        return truncated to hits
    }

    @Test fun indexedReadKeepsGenerationAndRestoresTheCurrentAliasWithoutPerResultStats() = runBlocking {
        scanSearch(root(), "", observations).toList()
        val previous = candidate().revision
        val alias = File(temp.root, "read-alias")
        Files.createSymbolicLink(alias.toPath(), selected.toPath())
        val readRoot = XFile("file", alias.path, true)
        val choices = runtime.candidates(readRoot)
        assertEquals(1, choices.size)
        val (truncated, hits) = indexed(readRoot)
        assertEquals(false, truncated)
        assertEquals(listOf(File(alias, "data").path), hits.map { it.path })
        assertEquals(3L, hits.single().size)
        assertEquals(previous, candidate().revision)
    }

    @Test fun partialIndexesAreAutomaticButKnownChangedIndexesRequireAnExplicitSelection() = runBlocking {
        val observer = runtime.observe(root(), "partial")!!
        observer.entry(root(), storedFile())
        observer.listed(root(), ListingState.COMPLETE, 100)
        observer.finished(IndexAttempt.LIMITED)
        assertEquals(false, indexed().first)
        val partial = runtime.candidates(root()).single()
        assertEquals(false, indexed(selection = partial).first)
        scanSearch(root(), "", observations).toList()
        runtime.mutated()
        val changed = runtime.candidates(root()).single()
        assertTrue(changed.candidate.knownChanged)
        assertNull(indexed().first)
        assertEquals(1, indexed(selection = changed).second.size)
    }

    @Test fun failedRootAuthorizationNeverReturnsCachedNames() = runBlocking {
        val conn = SavedConnection("sftp", "read-gate", user = "alice")
        val remote = network(conn)
        val root = remote.root()
        scanSearch(root, "", observations).toList()
        var denied = false
        val gated = object : FileSystem by remote {
            override fun list(dir: XFile): List<XFile> {
                check(!denied) { "Access revoked" }
                return remote.list(dir)
            }
        }
        FsRegistry.register(gated)
        assertEquals(1, runtime.candidates(root).size)
        denied = true
        try { indexed(root); fail("Backend authorization must be checked before exposing names") }
        catch (_: IndexAccessException) { }
    }

    @Test fun lockOrMutationDuringIterationStopsReadingAndReleasesTheLease() = runBlocking {
        scanSearch(root(), "", observations).toList()
        for (change in 0..1) {
            try {
                indexed(checkpoint = { if (change == 0) locked = true else runtime.mutated() })
                fail("Changed access or observations must stop iteration")
            } catch (_: IndexAccessException) { }
            locked = false
        }
        repo().clear()
        assertTrue(repo().candidates("/selected").isEmpty())
    }

    @Test fun aMutationDuringObservationSurvivesActivation() {
        val observer = runtime.observe(root(), "test")!!
        observer.entry(root(), storedFile())
        runtime.mutated()
        observer.listed(root(), ListingState.COMPLETE, 100)
        observer.finished(IndexAttempt.COMPLETE)
        assertTrue(candidate().knownChanged)
    }

    @Test fun chooserHintsCannotCrossSourcesAndUnavailableGenerationsFallBackToLive() = runBlocking {
        scanSearch(root(), "", observations).toList()
        val hint = runtime.candidates(root()).single()
        assertNull(indexed(selection = hint.copy(source = FileIndexSource.of("other", "id", "/", "access"))).first)
        scanSearch(root(), "", observations).toList()
        assertNull(indexed(selection = hint).first)
    }

    @Test fun indexedDirectoryLinksKeepTheirUiTypeWithoutFollowingTheirContents() = runBlocking {
        val target = File(selected, "target").apply { mkdir() }
        File(target, "inside").writeText("x")
        val link = File(selected, "directory-link")
        Files.createSymbolicLink(link.toPath(), target.toPath())
        scanSearch(root(), "", observations).toList()
        val hits = indexed().second
        val stored = hits.single { it.name == link.name }
        assertTrue(stored.isDir)
        assertTrue(stored.isSymbolicLink)
        assertFalse(hits.any { it.path.startsWith(link.path + "/") })
        assertEquals(2, hits.count { it.isDir })
    }

    @Test fun indexedSizeAndTimeBoundsKeepUnknownMetadataOut() = runBlocking {
        File(selected, "empty").writeText("")
        scanSearch(root(), "", observations).toList()
        assertEquals(listOf("data"), indexed(filter = IndexFilter(minBytes = 1, maxBytes = 3)).second.map { it.name })
        assertEquals(listOf("empty"), indexed(filter = IndexFilter(maxBytes = 0)).second.map { it.name })
        assertTrue(indexed(filter = IndexFilter(minMtimeMs = Long.MAX_VALUE)).second.isEmpty())
    }

    @Test fun readGateRejectsAStaleSshTrustSnapshot() {
        val conn = SavedConnection("sftp", "trusted", user = "alice", hostKey = "old")
        ConnectionStore.save(context, conn)
        val id = ConnectionStore.indexBinding(context, conn)!!
        val updated = conn.copy(hostKey = "new")
        ConnectionStore.save(context, updated)
        assertFalse(ConnectionStore.indexBindingCurrent(id))
        assertNull(ConnectionStore.indexBinding(context, conn))
        assertNotNull(ConnectionStore.indexBinding(context, updated))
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
