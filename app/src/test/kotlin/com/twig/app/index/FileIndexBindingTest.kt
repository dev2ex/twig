package com.twig.app.index

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.twig.app.*
import com.twig.app.secure.Secrets
import com.twig.app.ui.FakeFileSystem
import com.twig.app.ui.TreemapScanner
import com.twig.app.ui.ScanLimits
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
    private fun localSource(id: String = volumeId, access: String = permission) =
        FileIndexRuntime.localSource(listOf(IndexVolume(id, volume.canonicalPath)), access)
    private fun repo(source: FileIndexSource = localSource()) = runtime.repository(source)
    private fun candidate(source: FileIndexSource = localSource()) = repo(source).candidate(selected.path)!!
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

    @Test fun descendantCoverageDoesNotQualifyItsParentForReuse() = runBlocking {
        scanDirStat(root(), observations = observations).toList()
        assertTrue(runtime.hasCompleteCoverage(root()))
        assertFalse(runtime.hasCompleteCoverage(XFile("file", volume.path, true)))
        permission = "changed-access"
        assertFalse(runtime.hasCompleteCoverage(root()))
    }

    @Test fun excludedSelectedScopesCanStartIndependentObservationTasks() = runBlocking {
        val excluded = File(selected, "skip").apply { mkdir() }
        File(excluded, "inside").writeText("12345")
        scanDirStat(root(), observations = observations).toList()
        val rules = ScanExclusions(root(), ScanExclusionConfig(directories = mapOf(selected.path to "/skip/")))
        val sink = checkNotNull(runtime.observe(root(), "generate", rules))
        val children = FsRegistry.of(root()).list(root())
        rules.listed(root(), children)
        children.forEach { sink.entry(root(), it) }
        sink.listed(root(), ListingState.COMPLETE, 200)
        sink.finished(IndexAttempt.COMPLETE)
        val scope = XFile("file", excluded.path, true)
        assertFalse("An excluded scope cannot borrow the parent task", runtime.hasCompleteCoverage(scope))
        assertNull(runtime.openRead(scope))
        scanDirStat(scope, observations = { runtime.observe(it, "properties") }).toList()
        runtime.openRead(scope)!!.use { assertEquals(5L, it.totals().knownBytes) }
        assertEquals("properties", repo().db.rawQuery("SELECT trigger FROM index_records WHERE directory_id=(SELECT id FROM index_directories WHERE path=?)",
            arrayOf(excluded.path)).use { assertTrue(it.moveToFirst()); it.getString(0) })
    }

    @Test fun ordinaryFilesInheritCanonicalParentPathsAcrossNestedDirectories() = runBlocking {
        val nested = File(selected, "nested").apply { mkdir() }
        File(nested, "item").writeText("four")
        val identity = com.twig.fs.local.DirectoryIdentity.fromMountInfo(listOf(
            "10 1 8:1 / ${volume.path} rw - ext4 /dev/test rw",
            "11 1 8:1 /canonical ${selected.path} rw - ext4 /dev/test rw"))
        assertNotEquals(selected.path, identity.resolve(selected.path))
        runtime.close()
        runtime = FileIndexRuntime(context, volumes = { listOf(IndexVolume(volumeId, volume.path)) },
            permissions = { permission }, directoryIdentities = { identity })
        scanDirStat(root(), observations = { runtime.observe(it, "generate") }).toList()
        checkNotNull(runtime.openRead(root())).use { read ->
            assertEquals(7L, read.totals().knownBytes)
            val paths = HashSet<String>()
            read.forEach { entry, _, _, _ -> paths += read.file(entry).path }
            assertEquals(setOf("${selected.path}/data", nested.path, "${nested.path}/item"), paths)
        }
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
                assertEquals(setOf("${selected.path}/data", "${selected.path}/zero", "${selected.path}/${empty.name}"), paths.toSet())
            }
        }
    }

    @Test fun unchangedDirectoryTimesDoNotHideInPlaceFileChanges() = runBlocking {
        val child = File(selected, "child").apply { mkdir() }
        val file = File(child, "data").apply { writeText("old") }
        assertTrue(child.setLastModified(10_000))
        assertTrue(selected.setLastModified(10_000))
        val observations: ScanObservationFactory = { runtime.observe(it, "task-skip") }
        scanDirStat(root(), observations = observations).toList()
        file.writeText("longer contents")
        assertEquals(10_000L, child.lastModified())
        val result = scanDirStat(root(), observations = observations).toList().last()
        assertEquals(18L, result.bytes)
        repo().acquire(candidate())!!.use { assertEquals(18L, it.totals().knownBytes) }
    }

    @Test fun completedTaskOnlyScanningWithoutChildTasksAvoidsPerDirectoryVolumeChecks() = runBlocking {
        repeat(300) { File(selected, "empty-$it").mkdir() }
        val observations: ScanObservationFactory = { runtime.observe(it, "task-skip") }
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
        val cached: ScanObservationFactory = { runtime.observe(it, "cached") }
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
        assertNotNull(repo().candidate(selected.path))
    }

    @Test fun generationRefreshesAliasesUsingTheirCanonicalTarget() {
        val target=File(volume,"target").apply { mkdir() }
        File(target,"item").writeText("data")
        val views=File(volume,"views").apply { mkdir() }
        val alias=File(views,"alias").apply { mkdir() }
        val identity=com.twig.fs.local.DirectoryIdentity.fromMountInfo(listOf(
            "10 1 8:1 / ${target.path} rw - ext4 /dev/test rw",
            "11 1 8:1 / ${alias.path} rw - ext4 /dev/test rw"))
        FileIndexRuntime(context,volumes={listOf(IndexVolume(volumeId,volume.path))},permissions={permission},
            directoryIdentities={identity}).use { actual ->
            val targetRoot=XFile("file",target.path,true)
            val seed=actual.observe(targetRoot,"target")!!
            seed.entry(targetRoot,XFile("file",File(target,"item").path,false,4))
            seed.listed(targetRoot,ListingState.COMPLETE,100)
            seed.finished(IndexAttempt.COMPLETE)
            val root=XFile("file",views.path,true)
            val observer=actual.observe(root,"parent")!!
            val view=XFile("file",alias.path,true)
            observer.entry(root,view)
            observer.entry(view,XFile("file",File(alias,"item").path,false,4))
            observer.listed(view,ListingState.COMPLETE,100)
            observer.listed(root,ListingState.COMPLETE,200)
            observer.finished(IndexAttempt.COMPLETE)
            actual.openRead(root)!!.use { assertEquals(4L,it.totals().knownBytes) }
        }
    }

    @Test fun generationPublishesAnIndexAfterSkippingDirectoriesBeyondTheDepthLimit() = runBlocking {
        var directory = selected
        repeat(ScanLimits.MAX_DEPTH) {
            directory = File(directory, "d").apply { mkdir() }
        }
        File(directory, "included").writeText("data")
        val boundary = File(directory, "deep").apply { mkdir() }
        File(boundary, "excluded").writeText("data")

        val result = scanDirStat(root(), observations = { runtime.observe(it, "generate") },
            excludeBeyondDepth = true).toList().last()

        assertFalse(result.incomplete)
        assertEquals(IndexAttempt.COMPLETE, candidate().lastAttempt)
        assertEquals(IndexScanState.COMPLETE, candidate().scanState)
        assertEquals(2, result.files)
        assertNull(repo().candidate(boundary.path)?.takeIf { it.scanState == IndexScanState.COMPLETE })
    }

    @Test fun rootGenerationRecordsCoverageFromAnIncludedStorageAlias() {
        val target = File(volume, "target").apply { mkdir() }
        val identity = com.twig.fs.local.DirectoryIdentity.fromMountInfo(listOf(
            "10 1 8:1 / ${volume.path} rw - ext4 /dev/test rw",
            "11 1 8:1 /target /storage rw - ext4 /dev/test rw",
        ))
        assertEquals(target.path, identity.resolve("/storage"))
        FileIndexRuntime(context, volumes = { listOf(IndexVolume(volumeId, volume.path)) },
            permissions = { permission }, directoryIdentities = { identity }).use { actual ->
            val root = XFile("file", "/", true)
            val view = XFile("file", "/storage", true)
            val rules = ScanExclusions(root, ScanExclusionConfig(directories = mapOf("/" to "!/storage/")))
            var published = false
            val observer = actual.observe(root, "generate", rules, onPublished = { published = true })!!
            observer.entry(root, view)
            observer.listed(root, ListingState.COMPLETE, 100)
            observer.entry(view, XFile("file", "/storage/item", false, 4))
            observer.listed(view, ListingState.COMPLETE, 101)
            observer.finished(IndexAttempt.COMPLETE)
            assertTrue("The scanned alias must complete its canonical directory", published)
        }
    }

    @Test fun differentReportedVolumeAtTheSamePathDoesNotInheritAnIndex() = runBlocking {
        scanSearch(root(), "", observations).toList()
        val old = localSource()
        volumeId = "reported-uuid-b"
        assertTrue(repo().candidate(selected.path) == null)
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
        assertTrue(repo().candidate(selected.path) == null)
    }

    @Test fun accessChangeCancelsTheParentScanWithoutInvalidatingAnExistingChildIndex() = runBlocking {
        val done = File(selected, "done").apply { mkdir() }
        File(done, "item").writeText("saved")
        val directory = XFile("file", done.path, true)
        scanDirStat(directory, observations = observations).toList()
        val observer = checkNotNull(runtime.observe(root(), "properties"))
        observer.entry(root(), directory)
        observer.listed(root(), ListingState.PARTIAL, 100)
        observer.entry(directory, FsRegistry.of("file").list(directory).single())
        observer.listed(directory, ListingState.COMPLETE, 100)
        permission = "revoked-access"
        observer.finished(IndexAttempt.CANCELLED)
        assertNull(runtime.openRead(directory)?.use { it.totals() })
        permission = "ordinary-access"
        assertNull(runtime.openRead(root())?.use { it.totals() })
        assertEquals(5L, runtime.openRead(directory)?.use { it.totals().knownBytes })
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

    @Test fun rootStorageExclusionsAlsoBlockCachedAncestorTasksAndPreserveExplicitDataScans() {
        val repo=repo()
        fun dir(path: String)=IndexEntry(path,path,path.substringAfterLast('/'),IndexKind.DIRECTORY)
        repo.begin(dir("/data"),"seed-data")!!.use { w ->
            w.listing("/data",listOf(dir("/data/media")),coveredMs=100)
            w.listing("/data/media",listOf(IndexEntry("/data/media/item","/data/media/item","item",IndexKind.FILE,7)),coveredMs=100)
            assertTrue(w.finish())
        }
        val system=XFile("file","/",true)
        val data=XFile("file","/data",true)
        val media=XFile("file","/data/media",true)
        val observer=runtime.observe(system,"root")!!
        observer.entry(system,data)
        observer.entry(data,media)
        observer.entry(data,XFile("file","/data/system-file",false,3))
        observer.listed(media,ListingState.UNREADABLE,200)
        observer.listed(data,ListingState.COMPLETE,200)
        observer.listed(system,ListingState.COMPLETE,200)
        observer.finished(IndexAttempt.COMPLETE)
        repo.acquire(repo.candidate("/")!!)!!.use { read ->
            assertEquals(3L,read.totals().knownBytes)
            assertEquals(IndexScanState.COMPLETE,read.totals().scanState)
            assertEquals(3L,read.directory("/data").totals.knownBytes)
            read.directories("/",{}) { child ->
                if(child.entry.path=="/data") {
                    assertEquals(3L,child.totals.knownBytes)
                    assertEquals(IndexScanState.COMPLETE,child.scanState)
                }
            }
            val paths=ArrayList<String>()
            read.forEach { entry,_,_,_ -> paths+=entry.path }
            assertFalse(paths.any { it.startsWith("/data/media") })
        }
        repo.acquire(repo.candidate("/data")!!)!!.use { read ->
            assertEquals(3L,read.totals().knownBytes)
            assertEquals(IndexScanState.INTERRUPTED, read.totals().scanState)
            val paths=ArrayList<String>()
            read.forEach { entry,_,_,_ -> paths+=entry.path }
            assertFalse("Unrecorded excluded contents must be purged", "/data/media/item" in paths)
        }
        assertFalse(repo.hasCompletedTaskCovering("/data/media"))
        repo.begin(dir("/data"),"explicit-refresh")!!.use { w ->
            w.listing("/data",listOf(dir("/data/media")),coveredMs=300)
            w.listing("/data/media",listOf(IndexEntry("/data/media/new","/data/media/new","new",IndexKind.FILE,11)),coveredMs=300)
            assertTrue(w.finish())
        }
        repo.acquire(repo.candidate("/")!!)!!.use { assertEquals(0L,it.totals().knownBytes) }
        repo.acquire(repo.candidate("/data")!!)!!.use { assertEquals(11L,it.totals().knownBytes) }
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
        val saved = runtime.candidate(system)!!
        assertEquals(localSource(),saved.source)
        runtime.openRead(system)!!.use { assertEquals(3L, it.totals().knownBytes) }
        runtime.close()
        runtime = FileIndexRuntime(context, volumes = { listOf(IndexVolume(volumeId, volume.path)) },
            permissions = { permission }, locked = { false })
        assertEquals(saved.source, runtime.candidate(system)!!.source)
        runtime.openRead(system)!!.use { assertEquals(1L, it.totals().files) }
        runtime.repository(saved.source).begin(IndexEntry("/proc", "/proc", "proc", IndexKind.DIRECTORY), "explicit-kernel")!!.use {
            it.listing("/proc", emptyList(), coveredMs = 110)
            it.finish()
        }
        val refresh = runtime.observe(system, "root-update")!!
        refresh.finished(IndexAttempt.CANCELLED)
        volumeId = "replacement-storage-layout"
        assertTrue(runtime.candidate(system) == null)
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
        FileIndexRuntime(context, permissions = { permission }).use { actual ->
            scanSearch(XFile("file", private.path, true), "", { actual.observe(it, "private") }).toList()
            val repo = actual.repository(actual.candidate(XFile("file",private.path,true))!!.source)
            assertTrue(repo.file.canonicalPath.startsWith(context.noBackupFilesDir.canonicalPath + "/"))
            assertEquals(IndexScanState.COMPLETE, repo.candidate(private.canonicalPath)!!.scanState)
        }
        assertTrue(private.deleteRecursively())
    }

    @Test fun productionNetworkBindingUsesPersistentAccountIdentityAndAcceptsZeroLengths() = runBlocking {
        val conn = SavedConnection("webdav", "https://index.example/dav", user = "account", password = "secret")
        val fs = network(conn)
        val source = FileIndexes.connectionSource(conn.label())
        assertEquals("47641a156a068ab80c6af790e50d4ede014f32f410518c4fb4bbff50630661df", source.id)
        scanSearch(fs.root(), "", FileIndexes.observations(context, "search")).toList()
        val repo = FileIndexes.runtime(context).repository(source)
        val candidate = repo.candidate("/")!!
        assertEquals(IndexScanState.COMPLETE, candidate.scanState)
        repo.acquire(candidate)!!.use { assertEquals(0L, it.totals().unknownSizeFiles) }
        assertFalse(repo.file.name.contains("secret"))
        assertFalse(context.getSharedPreferences(ConnectionStore.FILE, 0).contains("index_bindings"))
        val changed = conn.copy(name = "Renamed server")
        ConnectionStore.save(context, changed)
        assertEquals(source, FileIndexes.connectionSource(changed.label()))
    }

    @Test fun credentialEditRevokesAnInFlightProductionWriterAndRemovesItsDatabase() = runBlocking {
        val conn = SavedConnection("webdav", "https://rotate.example/dav", user = "account", password = "old")
        val fs = network(conn)
        val source = FileIndexes.connectionSource(conn.label())
        val production = FileIndexes.runtime(context)
        scanSearch(fs.root(), "", FileIndexes.observations(context, "search")).toList()
        val oldFile = production.repository(source).file
        val observer = production.observe(fs.root(), "pending")!!
        val changed = conn.copy(password = "new")
        val revision = ConnectionStore.indexRevision(conn.label())
        ConnectionStore.save(context, changed)
        assertTrue(ConnectionStore.indexRevision(conn.label()) > revision)
        assertEquals(source, FileIndexes.connectionSource(changed.label()))
        assertFalse(ConnectionStore.indexConnectionCurrent(context, conn))
        observer.entry(fs.root(), XFile(fs.scheme, "/later", false, size = 3))
        observer.finished(IndexAttempt.COMPLETE)
        FileIndexes.resetForTests(context)
        assertFalse(oldFile.exists())
        Connections.ensure(context, changed)
        FsRegistry.register(fs)
        scanSearch(fs.root(), "", FileIndexes.observations(context, "search")).toList()
        val rebuilt = FileIndexes.runtime(context)
        rebuilt.openRead(fs.root())!!.use { assertEquals(3L, it.totals().knownBytes) }
        assertEquals(oldFile, rebuilt.repository(source).file)
    }

    @Test fun removedConnectionReusesItsStableIdentityWithANewAccessRevision() {
        val conn = SavedConnection("smb", "nas", share = "Public", user = "user")
        ConnectionStore.save(context, conn)
        val before = FileIndexes.connectionSource(conn.label())
        val revision = ConnectionStore.indexRevision(conn.label())
        ConnectionStore.remove(context, conn)
        assertFalse(ConnectionStore.indexConnectionCurrent(context, conn))
        ConnectionStore.save(context, conn)
        assertEquals(before, FileIndexes.connectionSource(conn.label()))
        assertTrue(ConnectionStore.indexRevision(conn.label()) > revision)
    }

    @Test fun sourceIdentityTracksLabelsWhileAccessEditsRevokeSnapshotsAndFirstTrustLearningDoesNot() {
        val original = SavedConnection("sftp", "nas", port = 22, user = "alice")
        ConnectionStore.save(context, original)
        val first = FileIndexes.connectionSource(original.label())
        val firstRevision = ConnectionStore.indexRevision(original.label())
        val learned = original.copy(hostKey = "ssh-ed25519:known")
        ConnectionStore.save(context, learned)
        assertEquals(first, FileIndexes.connectionSource(learned.label()))
        assertEquals(firstRevision, ConnectionStore.indexRevision(learned.label()))
        var before = learned
        for (after in listOf(learned.copy(hostKey = ""), learned.copy(user = "bob"), learned.copy(share = "other"), learned.copy(host = "other-host"))) {
            val id = FileIndexes.connectionSource(before.label())
            val revision = ConnectionStore.indexRevision(before.label())
            ConnectionStore.replace(context, before, after)
            assertEquals(before.label() != after.label(), id != FileIndexes.connectionSource(after.label()))
            assertTrue(ConnectionStore.indexRevision(before.label()) > revision)
            before = after
        }
    }

    private fun indexed(root: XFile = root(), selection: IndexSelection? = null,
        filter: IndexFilter = IndexFilter(), checkpoint: () -> Unit = {},
        chosen: (IndexSelection) -> Unit = {},
    ): Pair<Boolean?, List<XFile>> {
        val hits = ArrayList<XFile>()
        val truncated = runtime.openRead(root, selection)?.use { read ->
            chosen(read.selection)
            read.forEach(filter, 5000, checkpoint = checkpoint) { entry, _, _, _ -> hits += read.file(entry) }
        }
        return truncated to hits
    }

    @Test fun indexedReadKeepsGenerationAndRestoresTheCurrentAliasWithoutPerResultStats() = runBlocking {
        scanSearch(root(), "", observations).toList()
        val previous = candidate().revision
        val alias = File(temp.root, "read-alias")
        Files.createSymbolicLink(alias.toPath(), selected.toPath())
        val readRoot = XFile("file", alias.path, true)
        val choices = runtime.candidate(readRoot)
        assertNotNull(choices)
        val (truncated, hits) = indexed(readRoot)
        assertEquals(false, truncated)
        assertEquals(listOf(File(alias, "data").path), hits.map { it.path })
        assertEquals(3L, hits.single().size)
        assertEquals(previous, candidate().revision)
    }

    @Test fun partialIndexesCannotBeReused() = runBlocking {
        val observer = runtime.observe(root(), "partial")!!
        observer.entry(root(), storedFile())
        observer.listed(root(), ListingState.COMPLETE, 100)
        observer.finished(IndexAttempt.LIMITED)
        assertNull(indexed().first)
        val partial = runtime.candidate(root())!!
        assertNull(indexed(selection = partial).first)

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
        assertNotNull(runtime.candidate(root))
        denied = true
        try { indexed(root); fail("Backend authorization must be checked before exposing names") }
        catch (_: IndexAccessException) { }
    }

    @Test fun lockOrIndexWriteDuringIterationStopsReadingAndReleasesTheLease() = runBlocking {
        scanSearch(root(), "", observations).toList()
        for (change in 0..1) {
            try {
                indexed(checkpoint = { if (change == 0) locked = true else repo().forget(selected.path) })
                fail("Changed access or observations must stop iteration")
            } catch (_: IndexAccessException) {
            } catch (_: IndexChangedException) { }
            locked = false
        }
        repo().clear()
        assertTrue(repo().candidate(selected.path) == null)
    }

    @Test fun chooserHintsCannotCrossSourcesAndUnavailableGenerationsFallBackToLive() = runBlocking {
        scanSearch(root(), "", observations).toList()
        val hint = runtime.candidate(root())!!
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

    @Test fun generatedIndexKeepsLiveSearchLinkTypesAndSizeFilters() = runBlocking {
        val target = File(selected, "target").apply { mkdir() }
        val inside = File(target, "inside").apply { writeText("content") }
        val directoryLink = File(selected, "directory-link")
        val fileLink = File(selected, "file-link")
        Files.createSymbolicLink(directoryLink.toPath(), target.toPath())
        Files.createSymbolicLink(fileLink.toPath(), inside.toPath())
        val live = scanSearch(root(), "*link").toList().associateBy { it.path }
        assertEquals(setOf(directoryLink.path, fileLink.path), live.keys)
        scanDirStat(root(), observations = { runtime.observe(it, "generate") }).toList()
        val indexed = indexed().second.filter { it.name.endsWith("-link") }.associateBy { it.path }
        assertEquals(live.mapValues { it.value.isDir to it.value.size },
            indexed.mapValues { it.value.isDir to it.value.size })
        assertTrue(indexed.values.all { it.isSymbolicLink })
        assertTrue(indexed(filter = IndexFilter(maxBytes = inside.length())).second.any { it.path == fileLink.path })

        val config = ScanExclusionConfig(directories = mapOf(selected.path to "/directory-link/"))
        val filteredLive = scanSearch(root(), "*link") {
            runtime.observe(it, "search", ScanExclusions(it, config))
        }.toList()
        assertEquals(listOf(fileLink.path), filteredLive.map { it.path })
        scanDirStat(root(), observations = { runtime.observe(it, "generate", ScanExclusions(it, config)) }).toList()
        assertEquals(listOf(fileLink.path), indexed().second.filter { it.name.endsWith("-link") }.map { it.path })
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
        val revision = ConnectionStore.indexRevision(conn.label())
        val updated = conn.copy(hostKey = "new")
        ConnectionStore.save(context, updated)
        assertTrue(ConnectionStore.indexRevision(conn.label()) > revision)
        assertFalse(ConnectionStore.indexConnectionCurrent(context, conn))
        assertTrue(ConnectionStore.indexConnectionCurrent(context, updated))
    }

    @Test fun backupImportInvalidatesTheCacheWithoutChangingSourceIdentity() {
        val conn = SavedConnection("webdav", "https://restore.example/dav", password = "password")
        ConnectionStore.save(context, conn)
        val revision = ConnectionStore.indexRevision(conn.label())
        val source = FileIndexes.connectionSource(conn.label())
        ConnectionStore.replaceAll(context, listOf(conn))
        assertEquals(source, FileIndexes.connectionSource(conn.label()))
        assertTrue(ConnectionStore.indexRevision(conn.label()) > revision)
    }

    @Test fun pendingNetworkRemovalSurvivesRuntimeRestartAndLeavesLocalIndexesUntouched() = runBlocking {
        val conn = SavedConnection("webdav", "https://restart.example/dav", user = "account")
        val fs = network(conn)
        val production = FileIndexes.runtime(context)
        val source = FileIndexes.connectionSource(conn.label())
        scanSearch(fs.root(), "", FileIndexes.observations(context, "search")).toList()
        val networkFile = production.repository(source).file
        scanDirStat(root(), observations = observations).toList()
        val localFile = repo().file
        FileIndexes.resetForTests(context)
        // Model process death after the new connection preferences land, before queued deletion.
        context.getSharedPreferences(ConnectionStore.FILE, 0).edit()
            .putStringSet("index_pending_removal", setOf(source.id)).commit()
        FileIndexes.runtime(context)
        FileIndexes.resetForTests(context)
        assertFalse(networkFile.exists())
        assertTrue(localFile.exists())
        assertEquals(3L, runtime.openRead(root())!!.use { it.totals().knownBytes })
        assertTrue(ConnectionStore.pendingIndexRemovals(context).isEmpty())
    }
}
