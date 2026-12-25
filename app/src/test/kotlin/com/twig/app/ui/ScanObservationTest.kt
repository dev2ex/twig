package com.twig.app.ui

import com.twig.app.index.completedTaskRoots

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.twig.app.index.*
import com.twig.app.UnixOsShadow
import com.twig.core.FileSystem
import com.twig.core.FsRegistry
import com.twig.core.SearchSource
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import com.twig.fs.local.priv.JvmPrivilegedProcess
import com.twig.fs.local.priv.PrivilegedFs
import com.twig.fs.local.priv.PrivilegedLauncher
import com.twig.fs.local.priv.PrivilegedShell
import kotlinx.coroutines.flow.take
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
import java.util.concurrent.CancellationException
import com.twig.app.ui.pane.DirStat
import com.twig.app.ui.pane.TreemapScanner
import com.twig.app.ui.pane.isScanRegularFile
import com.twig.app.ui.pane.scanDirStat
import com.twig.app.ui.pane.scanSearch

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34], shadows = [UnixOsShadow::class])
class ScanObservationTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var store: FileIndexStore
    private lateinit var repo: FileIndexRepository
    private val registered = ArrayList<String>()
    private var previousLocal: FileSystem? = null
    private var previousElevation: PrivilegedFs? = null
    private var previousDocuments: ((String) -> FileSystem?)? = null

    @Before fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        File(context.noBackupFilesDir, "file-index").deleteRecursively()
        store = FileIndexStore(context, 64L * 1024 * 1024)
        repo = store.open(FileIndexSource.of("test", "scanner", "root", "ordinary"))
        previousLocal = FsRegistry.unregister("file")
        previousElevation = LocalFileSystem.elevation
        previousDocuments = LocalFileSystem.documentAccess
        LocalFileSystem.elevation = null
        LocalFileSystem.documentAccess = null
        FsRegistry.register(LocalFileSystem())
    }

    @After fun cleanup() {
        LocalFileSystem.elevation = previousElevation
        LocalFileSystem.documentAccess = previousDocuments
        registered.forEach(FsRegistry::unregister)
        FsRegistry.unregister("file")
        previousLocal?.let(FsRegistry::register)
        store.close()
    }

    private fun register(fs: FileSystem): FileSystem = fs.also { FsRegistry.register(it); registered += it.scheme }
    private fun key(file: XFile) = file.path
    private fun metadata(file: XFile) = IndexEntry(key(file), file.path, file.name, when {
        file.isSymbolicLink -> IndexKind.SYMLINK
        file.isDir -> IndexKind.DIRECTORY
        !file.isScanRegularFile() -> IndexKind.SPECIAL
        else -> IndexKind.FILE
    }, file.size.takeIf { it >= 0 }, file.lastModified.takeIf { it > 0 })
    private val observations: ScanObservationFactory get() = { root ->
        FileIndexObservation.begin(repo, root, "test-scan", ::metadata, ::key)
    }
    private fun candidate(root: XFile) = repo.candidate(key(root))!!
    private fun totals(root: XFile) = repo.acquire(candidate(root))!!.use { it.totals() }
    private fun prepare(root: XFile): Long {
        repo.begin(metadata(root), "previous")!!.use { w ->
            w.listing(key(root), emptyList(), coveredMs = 100)
            w.finish()
        }
        return candidate(root).revision
    }
    private fun remote(failing: Set<String> = emptySet()) = FakeFileSystem("observed-remote",
        mapOf("/" to listOf("child", "empty", "root-file"), "/child" to listOf("deep-file"), "/empty" to emptyList()),
        mapOf("/root-file" to "123", "/child/deep-file" to "12345"), failing = failing)

    @Test fun fileEntriesReuseTheirCurrentParentIdentity() {
        val root = XFile("test", "/", true)
        var parentKeys = 0
        val observer = checkNotNull(FileIndexObservation.begin(repo, root, "generate", ::metadata, {
            if (it.path == "/") parentKeys++
            it.path
        }))
        repeat(500) { observer.entry(root, XFile("test", "/f$it", false, size = 1)) }
        observer.listed(root, com.twig.core.ListingState.COMPLETE, 100)
        observer.finished(IndexAttempt.COMPLETE)
        assertTrue("Parent identity must not be recomputed per file: $parentKeys", parentKeys <= 4)
        assertEquals(500L, totals(root).files)
    }

    @Test fun allThreeScannersBuildCompleteObservationsWithoutExtraBackendWork() = runBlocking {
        for (operation in 0..2) {
            repo.clear()
            val fs = register(remote()) as FakeFileSystem
            when (operation) {
                0 -> assertEquals(2, scanSearch(fs.root(), "file", observations).toList().size)
                1 -> assertEquals(DirStat(2, 2, 8), scanDirStat(fs.root(), observations = observations).toList().last())
                2 -> assertEquals(8L, TreemapScanner(temp.root, observations).scanRoot(fs.root()).size)
            }
            assertEquals(IndexScanState.COMPLETE, candidate(fs.root()).scanState)
            assertEquals(IndexTotals(2, 2, 8, 0, 0, IndexScanState.COMPLETE), totals(fs.root()))
            assertEquals(listOf("/", "/child", "/empty"), fs.listed)
            assertTrue(fs.opened.isEmpty())
            assertTrue(totals(XFile(fs.scheme, "/empty", true)).exact)
        }
    }

    @Test fun unreadableChildrenAreExcludedAndRefreshReplacesThePreviousGeneration() = runBlocking {
        for (operation in 0..2) {
            repo.clear()
            val fs = register(remote(setOf("/child"))) as FakeFileSystem
            val previous = prepare(fs.root())
            when (operation) {
                0 -> assertEquals(listOf("/root-file"), scanSearch(fs.root(), "file", observations).toList().map { it.path })
                1 -> assertEquals(3L, scanDirStat(fs.root(), observations = observations).toList().last().bytes)
                2 -> assertEquals(3L, TreemapScanner(temp.root, observations).scanRoot(fs.root()).size)
            }
            assertNotEquals(previous, candidate(fs.root()).revision)
            assertEquals(IndexAttempt.COMPLETE, candidate(fs.root()).lastAttempt)
        }
    }

    @Test fun skippedChildrenDoNotInterruptScanningOrBecomeReusableEmptyDirectories() = runBlocking {
        val fs = register(remote(setOf("/child")))
        scanSearch(fs.root(), "no-hit", observations).toList()
        assertEquals(IndexScanState.COMPLETE, candidate(fs.root()).scanState)
        assertTrue(repo.candidate(key(XFile(fs.scheme, "/child", true))) == null)
        assertEquals(1L, totals(fs.root()).skippedDirectories)
        assertEquals(IndexScanState.COMPLETE, candidate(XFile(fs.scheme, "/empty", true)).scanState)
        assertTrue(totals(XFile(fs.scheme, "/empty", true)).exact)
    }

    @Test fun opaqueListingParentsRemainLiveWithoutInventingHierarchicalPaths() = runBlocking {
        val base = remote()
        val root = XFile("observed-opaque", "opaque-root", true)
        val child = XFile(root.scheme, "content://different-id", true, displayName = "folder")
        val leaf = XFile(root.scheme, "unrelated:key", false, size = 7, displayName = "needle")
        register(object : FileSystem by base {
            override val scheme = root.scheme
            override fun root() = root
            override fun list(dir: XFile) = when (dir.path) {
                root.path -> listOf(child)
                child.path -> listOf(leaf)
                else -> error("Unexpected listing")
            }
        })
        assertEquals(listOf(leaf), scanSearch(root, "needle", observations).toList())
        assertTrue(repo.candidate(child.path) == null)
        assertTrue(repo.candidate(root.path) == null)
    }

    @Test fun localEmptyAndUnreadableDirectoriesHaveDifferentCoverage() = runBlocking {
        val empty = XFile("file", temp.newFolder("empty").path, true)
        val missing = XFile("file", File(temp.root, "missing").path, true)
        scanSearch(empty, "", observations).toList()
        assertTrue(runCatching { scanSearch(missing, "", observations).toList() }.isFailure)
        assertEquals(IndexScanState.COMPLETE, candidate(empty).scanState)
        assertTrue(repo.candidate(missing.path) == null)
        assertTrue(totals(empty).exact)
        val outcome = repo.db.rawQuery("SELECT r.state FROM index_records r JOIN index_directories d ON d.id=r.directory_id WHERE d.path=?", arrayOf(key(missing))).use {
            it.moveToFirst(); IndexAttempt.entries[it.getInt(0)]
        }
        assertEquals(IndexAttempt.FAILED, outcome)
    }

    @Test fun localScansRecordLinksButNeverFollowTheirContentsOrCycles() = runBlocking {
        val directory = temp.newFolder("links")
        File(directory, "data").writeText("123")
        val outside = temp.newFolder("outside")
        File(outside, "escaped-needle").writeText("123456789")
        Files.createSymbolicLink(File(directory, "outside-link").toPath(), outside.toPath())
        Files.createSymbolicLink(File(directory, "cycle-link").toPath(), directory.toPath())
        val root = XFile("file", directory.path, true)
        assertTrue(scanSearch(root, "escaped-needle", observations).toList().isEmpty())
        assertEquals(IndexScanState.COMPLETE, candidate(root).scanState)
        assertEquals(1L, totals(root).files)
        assertEquals(DirStat(1, 0, 3), scanDirStat(root, observations = observations).toList().last())
        val tree = TreemapScanner(temp.root, observations).scanRoot(root)
        assertEquals(3L, tree.size)
        assertEquals(3, tree.children!!.size)
        assertTrue(tree.children!!.filter { it.file.isSymbolicLink }.all { it.size == 0L && !it.isDir })
    }

    @Test fun remoteLinksAreRecordedWithoutListingTheirTargetsAcrossAllThreeScanners() = runBlocking {
        val root = XFile("observed-remote-links", "/", true)
        val directoryLink = XFile(root.scheme, "/directory-link", true, isSymbolicLink = true, linkTarget = "/outside")
        val fileLink = XFile(root.scheme, "/file-link", false, size = 100, isSymbolicLink = true, linkTarget = "/outside/data")
        val cycle = XFile(root.scheme, "/cycle", true, isSymbolicLink = true, linkTarget = "/")
        val broken = XFile(root.scheme, "/broken", false, size = -1, isSymbolicLink = true, linkTarget = "/missing")
        val regular = XFile(root.scheme, "/data", false, size = 3)
        val entries = listOf(directoryLink, fileLink, cycle, broken, regular)
        val listed = ArrayList<String>()
        val base = remote()
        register(object : FileSystem by base {
            override val scheme = root.scheme
            override fun root() = root
            override fun list(dir: XFile): List<XFile> {
                listed += dir.path
                check(dir.path == "/") { "A descendant link was traversed" }
                return entries
            }
        })
        for (operation in 0..2) {
            repo.clear(); listed.clear()
            when (operation) {
                0 -> assertEquals(entries.toSet(), scanSearch(root, "", observations).toList().toSet())
                1 -> assertEquals(DirStat(1, 0, 3), scanDirStat(root, observations = observations).toList().last())
                2 -> {
                    val tree = TreemapScanner(temp.root, observations).scanRoot(root)
                    assertEquals(3L, tree.size)
                    assertEquals(entries.size, tree.children!!.size)
                    assertTrue(tree.children!!.filter { it.file.isSymbolicLink }.all { it.size == 0L && !it.isDir })
                }
            }
            assertEquals(listOf("/"), listed)
            assertEquals(IndexScanState.COMPLETE, candidate(root).scanState)
            assertEquals(IndexTotals(1, 0, 3, 0, 0, IndexScanState.COMPLETE), totals(root))
            repo.acquire(candidate(root))!!.use { reader ->
                val stored = ArrayList<IndexEntry>()
                reader.forEach { entry, _, _, _ -> stored += entry }
                assertEquals(entries.map { it.path }.toSet(), stored.map { it.path }.toSet())
                assertEquals(4, stored.count { it.kind == IndexKind.SYMLINK })
            }
        }
    }

    @Test fun searchResultLimitIsPropagatedEvenWhenTheOnlyListingIsReadable() = runBlocking {
        val fs = register(FakeFileSystem("observed-limit", mapOf("/" to (1..5020).map { "hit$it" }),
            (1..5020).associate { "/hit$it" to "x" }))
        assertEquals(5000, scanSearch(fs.root(), "hit", observations).toList().size)
        assertEquals(IndexAttempt.LIMITED, candidate(fs.root()).lastAttempt)
        assertEquals(IndexScanState.INTERRUPTED, candidate(fs.root()).scanState)
        assertEquals(5000L, totals(fs.root()).files)
    }

    @Test fun depthLimitPropagatesWithoutTraversingBeyondTheExistingBudget() = runBlocking {
        val directories = LinkedHashMap<String, List<String>>()
        var path = "/"
        repeat(67) {
            directories[path] = listOf("d")
            path = path.trimEnd('/') + "/d"
        }
        directories[path] = emptyList()
        val fs = register(FakeFileSystem("observed-depth", directories)) as FakeFileSystem
        scanSearch(fs.root(), "missing", observations).toList()
        assertEquals(65, fs.listed.size)
        assertEquals(IndexAttempt.LIMITED, candidate(fs.root()).lastAttempt)
        assertEquals(IndexScanState.INTERRUPTED, candidate(fs.root()).scanState)
        fs.listed.clear()
        scanDirStat(fs.root(), observations = observations).toList()
        assertEquals(65, fs.listed.size)
        assertEquals(IndexAttempt.LIMITED, candidate(fs.root()).lastAttempt)
    }

    @Test fun earlyCollectorCancellationLeavesAnInterruptedRecord() = runBlocking {
        val fs = register(FakeFileSystem("observed-cancel", mapOf("/" to (1..2000).map { "hit$it" }),
            (1..2000).associate { "/hit$it" to "x" }))
        val previous = prepare(fs.root())
        assertEquals(1, scanSearch(fs.root(), "hit", observations).take(1).toList().size)
        assertTrue(candidate(fs.root()).revision > previous)
        assertEquals(IndexAttempt.CANCELLED, candidate(fs.root()).lastAttempt)
        repo.begin(metadata(fs.root()), "next")!!.close()
    }

    @Test fun cancelledTreemapDoesNotAdvertiseCompletedCoverage() {
        val base = remote()
        lateinit var scanner: TreemapScanner
        val fs = register(object : FileSystem by base {
            override val scheme = "observed-map-cancel"
            override fun root() = base.root().copy(scheme = scheme)
            override fun list(dir: XFile): List<XFile> {
                scanner.stop = true
                return base.list(dir).map { it.copy(scheme = scheme) }
            }
        })
        val previous = prepare(fs.root())
        scanner = TreemapScanner(temp.root, observations)
        assertEquals(0L, scanner.scanRoot(fs.root()).size)
        assertTrue(candidate(fs.root()).revision > previous)
        assertEquals(IndexAttempt.CANCELLED, candidate(fs.root()).lastAttempt)
    }

    @Test fun nativeSearchDoesNotCreateAnIndexAndCancellationDoesNotStartARecursiveFallback() = runBlocking {
        val base = remote()
        var cancelled = false
        val fs = register(object : FileSystem by base, SearchSource {
            override val scheme = "observed-native"
            override fun root() = base.root().copy(scheme = scheme)
            override fun search(root: XFile, query: String, limit: Int): List<XFile> {
                if (cancelled) throw CancellationException()
                return listOf(XFile(scheme, "movie", false, displayName = "Other title"))
            }
        })
        var created = 0
        val factory: ScanObservationFactory = { created++; observations(it) }
        assertEquals(1, scanSearch(fs.root(), "original-title", factory).toList().size)
        assertEquals(0, created)
        cancelled = true
        try {
            scanSearch(fs.root(), "query", factory).toList()
            fail("Native cancellation must propagate")
        } catch (_: CancellationException) { }
        assertEquals(0, created)
        assertTrue(base.listed.isEmpty())
    }

    @Test fun storageAndAdapterFailuresDoNotLoseLiveResults() = runBlocking {
        val fs = register(remote())
        val previous = prepare(fs.root())
        for (storageFailure in listOf(true, false)) {
            val factory: ScanObservationFactory = { root ->
                val observer = FileIndexObservation.begin(repo, root, "failing",
                    { file -> if (!storageFailure && !file.isDir) error("metadata unavailable") else metadata(file) }, ::key)
                if (storageFailure) repo.db.execSQL("CREATE TEMP TRIGGER reject_observation BEFORE INSERT ON index_entries BEGIN SELECT RAISE(FAIL, 'disk failure'); END")
                observer
            }
            try {
                assertEquals(2, scanSearch(fs.root(), "file", factory).toList().size)
                assertTrue(candidate(fs.root()).revision > previous)
                assertEquals(IndexAttempt.FAILED, candidate(fs.root()).lastAttempt)
            } finally {
                if (storageFailure) repo.db.execSQL("DROP TRIGGER reject_observation")
            }
        }
    }

    @Test fun unavailableOptionalStoreDoesNotFailTheLiveTask() = runBlocking {
        val fs = register(remote())
        assertEquals(2, scanSearch(fs.root(), "file") { error("storage unavailable") }.toList().size)
        assertTrue(repo.candidate(key(fs.root())) == null)
    }

    @Test fun privilegedSingleProcessReportsPartialExitAndMarksCoverageInterrupted() = runBlocking {
        val path = File(temp.root, "denied")
        var fail = false
        var launches = 0
        val records = listOf("drwxr-xr-x|0|1700000000.0|$path/empty",
            "-rw-r--r--|4|1700000000.0|$path/name|with\nnewline").joinToString("\\0", postfix = "\\0")
        val shell = PrivilegedShell(PrivilegedLauncher { command ->
            if (command == null) JvmPrivilegedProcess(ProcessBuilder("/bin/sh").start()) else {
                launches++
                assertTrue(command.startsWith("export LC_ALL=C; exec find -H "))
                JvmPrivilegedProcess(ProcessBuilder("/bin/sh", "-c",
                    "printf '%b' ${PrivilegedShell.quote(records)}\nexit ${if (fail) 1 else 0}").start())
            }
        })
        try {
            LocalFileSystem.elevation = PrivilegedFs(shell)
            val root = XFile("file", path.path, true)
            assertEquals(1, scanSearch(root, "newline", observations).toList().size)
            assertEquals(IndexScanState.COMPLETE, candidate(root).scanState)
            assertTrue(totals(XFile("file", "$path/empty", true)).exact)
            val previous = candidate(root).revision
            fail = true
            assertTrue(runCatching { scanSearch(root, "newline", observations).toList() }.isFailure)
            assertTrue(candidate(root).revision > previous)
            assertEquals(IndexAttempt.FAILED, candidate(root).lastAttempt)
            assertEquals(2, launches)
        } finally {
            LocalFileSystem.elevation = null
            shell.close()
        }
    }
    @Test fun privilegedExpectedSkipsLeaveReusableCompleteIndex() = runBlocking {
        val path = File(temp.root, "system-root")
        val records = listOf("drwxr-xr-x|0|1700000000|$path/denied",
            "drwxr-xr-x|0|1700000000|$path/good",
            "-rw-r--r--|4|1700000000|$path/good/data").joinToString("\\0", postfix = "\\0")
        PrivilegedShell(PrivilegedLauncher { command ->
            JvmPrivilegedProcess(if (command == null) ProcessBuilder("/bin/sh").start() else
                ProcessBuilder("/bin/sh", "-c", "printf '%b' ${PrivilegedShell.quote(records)}\n" +
                    "printf '%s\\n' ${PrivilegedShell.quote("find: $path/denied: Permission denied")} >&2\nexit 1").start())
        }).use { shell ->
            LocalFileSystem.elevation = PrivilegedFs(shell)
            val root = XFile("file", path.path, true)
            assertEquals(1, scanSearch(root, "data", observations).toList().size)
            assertEquals(IndexScanState.COMPLETE, candidate(root).scanState)
            assertEquals(IndexAttempt.COMPLETE, candidate(root).lastAttempt)
            assertEquals(1L, totals(root).skippedDirectories)
            assertEquals(1L, totals(root).files)
            assertTrue(totals(root).exact)
            assertTrue(root.path in repo.completedTaskRoots())
        }
    }

    @Test fun unexpectedObserverExceptionsDoNotInterruptResultsOrLeaveAScopeBusy() = runBlocking {
        val fs = register(remote())
        val previous = prepare(fs.root())
        val factory: ScanObservationFactory = { root ->
            val delegate = observations(root)!!
            object : ScanObservation by delegate {
                override fun entry(parent: XFile, file: XFile) = error("observer failure")
            }
        }
        assertEquals(2, scanSearch(fs.root(), "file", factory).toList().size)
        assertTrue(candidate(fs.root()).revision > previous)
        assertEquals(IndexAttempt.FAILED, candidate(fs.root()).lastAttempt)
        repo.begin(metadata(fs.root()), "next")!!.close()
    }

    @Test fun explicitlySelectedDirectoryAliasCanOwnAnIndex() = runBlocking {
        val directory = temp.newFolder("alias-target")
        File(directory, "data").writeText("123")
        val alias = File(temp.root, "alias")
        Files.createSymbolicLink(alias.toPath(), directory.toPath())
        val root = FsRegistry.of("file").stat(alias.path)!!
        assertTrue(root.isDir)
        assertTrue(root.isSymbolicLink)
        assertEquals(1, scanSearch(root, "data", observations).toList().size)
        assertEquals(IndexScanState.COMPLETE, candidate(root).scanState)
        assertEquals(3L, totals(root).knownBytes)
    }

}
