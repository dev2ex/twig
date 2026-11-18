package com.twig.app.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.SavedConnection
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexAttempt
import com.twig.app.index.IndexScanOptions
import com.twig.app.index.IndexScanState
import com.twig.app.secure.Secrets
import com.twig.core.FileSystem
import com.twig.core.FsRegistry
import com.twig.core.XFile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class IncrementalIndexScanTest {
    private lateinit var ctx: Context
    private lateinit var scheme: String
    private lateinit var fs: FileSystem
    private lateinit var fake: FakeFileSystem
    private val dirs = linkedMapOf("/" to listOf("child", "root.txt"), "/child" to listOf("old.txt"))
    private val files = linkedMapOf("/root.txt" to "a", "/child/old.txt" to "bb")
    private val times = linkedMapOf("/" to 1000L, "/child" to 1000L)
    private var onStat: (String) -> Unit = {}
    private val links = HashSet<String>()
    private fun root() = fs.root()
    private fun hits(events: List<FileSearchEvent>) = events.filterIsInstance<FileSearchEvent.Hit>().map { it.file.path }.toSet()
    private fun candidate(path: String = "/") = FileIndexes.candidates(ctx, XFile(scheme, path, true)).single().candidate
    private suspend fun scan(options: IndexScanOptions) = searchFiles(ctx, root(), "*", forceLive = true,
        requestScan = { options }).toList().also { assertFalse(it.contains(FileSearchEvent.Failed)) }

    @Before fun setup() {
        ctx = ApplicationProvider.getApplicationContext()
        FileIndexes.resetForTests(ctx)
        File(ctx.noBackupFilesDir, "file-index").deleteRecursively()
        Secrets.reset(ctx)
        ctx.getSharedPreferences(ConnectionStore.FILE, 0).edit().clear().commit()
        val connection = SavedConnection("ftp", "incremental-index-test", user = "alice")
        ConnectionStore.save(ctx, connection)
        scheme = Connections.schemeOf(connection)
        fake = FakeFileSystem(scheme, dirs, files)
        fun metadata(file: XFile) = if (file.isDir) file.copy(lastModified = times[file.path] ?: 0L,
            isSymbolicLink = file.path in links) else file
        fs = object : FileSystem by fake {
            override fun root() = metadata(fake.root())
            override fun stat(path: String): XFile { onStat(path); return metadata(fake.resolve(path)) }
            override fun list(dir: XFile) = fake.list(dir).map(::metadata)
        }
        FsRegistry.register(fs)
        Connections.ensure(ctx, connection)
    }
    @After fun cleanup() {
        FileIndexes.resetForTests(ctx)
        FsRegistry.unregister(scheme)
        Secrets.reset(ctx)
    }

    @Test fun aPreviouslyCompletedSelectedRootCannotSkipItsOwnTask() = runBlocking {
        val before = scan(IndexScanOptions(skipScanned = false))
        val saved = candidate()
        val recorded = saved.coveredMs
        dirs["/child"] = listOf("new.txt")
        files["/child/new.txt"] = "new contents"
        times["/"] = 2000; times["/child"] = 2000
        fake.listed.clear()
        val reused = scan(IndexScanOptions())
        assertNotEquals(hits(before), hits(reused))
        assertTrue("/child/new.txt" in hits(reused))
        assertFalse("/child/old.txt" in hits(reused))
        assertNull(reused.filterIsInstance<FileSearchEvent.Source>().single().selection)
        assertEquals(listOf("/", "/", "/child"), fake.listed)
        assertTrue(candidate().coveredMs!! >= recorded!!)
        assertTrue(candidate().revision > saved.revision)
    }

    @Test fun unchangedDirectoryTimesDoNotHideChangesWithoutCompletedChildTasks() = runBlocking {
        scan(IndexScanOptions())
        files["/child/old.txt"] = "longer contents"
        dirs["/child"] = listOf("old.txt", "new.txt"); files["/child/new.txt"] = "new"
        fake.listed.clear()
        val found = hits(scan(IndexScanOptions()))
        assertTrue("/child/new.txt" in found)
        assertEquals(listOf("/", "/", "/child"), fake.listed)
        assertEquals(19L, directoryStats(ctx, root()).toList().last().bytes)
    }

    @Test fun unvisitedChildrenAreScannedUnderAnIndexedParent() = runBlocking {
        val source = FileIndexes.candidates(ctx, root())
        assertTrue(source.isEmpty())
        val observer = FileIndexes.observations(ctx, "limited")(root())!!
        observer.entry(root(), fs.stat("/child")!!)
        observer.entry(root(), fs.stat("/root.txt")!!)
        observer.listed(root(), com.twig.core.ListingState.COMPLETE)
        observer.finished(IndexAttempt.LIMITED)
        fake.listed.clear()
        assertTrue("/child/old.txt" in hits(scan(IndexScanOptions())))
        assertEquals(listOf("/", "/", "/child"), fake.listed)
        assertEquals(IndexScanState.COMPLETE, candidate().scanState)
    }

    @Test fun clearingTheOptionRefreshesNamesSizesAndDirectoryCoverage() = runBlocking {
        scan(IndexScanOptions())
        dirs["/child"] = listOf("new.txt"); files["/child/new.txt"] = "new contents"
        fake.listed.clear()
        val events = scan(IndexScanOptions.FULL)
        assertEquals(setOf("/child", "/root.txt", "/child/new.txt"), hits(events))
        assertEquals(listOf("/", "/child"), fake.listed)
        assertEquals(13L, directoryStats(ctx, root()).toList().last().bytes)
    }

    @Test fun reusingKnownChangedRecordsDoesNotAdvertiseThemAsFresh() = runBlocking {
        searchFiles(ctx, fs.stat("/child")!!, "no-match", forceLive = true).toList()
        scan(IndexScanOptions())
        FileIndexes.mutated(ctx)
        assertTrue(candidate().knownChanged)
        scan(IndexScanOptions())
        assertTrue(candidate().knownChanged)
    }

    @Test fun statisticsAndUsageFollowTheChosenReusePolicy() = runBlocking {
        searchFiles(ctx, fs.stat("/child")!!, "no-match", forceLive = true).toList()
        scan(IndexScanOptions())
        files["/child/old.txt"] = "longer contents"
        val cachedStats = directoryStats(ctx, root(), forceLive = true, requestScan = { IndexScanOptions() }).toList().last()
        assertEquals(3L, cachedStats.bytes)
        assertEquals(1, cachedStats.liveDirectories)
        assertTrue(cachedStats.indexes.isEmpty())
        val scanner = TreemapScanner(ctx.cacheDir, FileIndexes.observations(ctx, "usage", IndexScanOptions()))
        val usage = readUsage(ctx, root(), scanner, forceLive = true, scanOptions = IndexScanOptions())
        usage.indexed!!.use {
            assertEquals(3L, usage.root.size)
            assertEquals(2, scanner.scanned)
        }
        assertEquals(16L, directoryStats(ctx, root(), forceLive = true, requestScan = { IndexScanOptions.FULL }).toList().last().bytes)
    }

    @Test fun independentlyScannedChildAttachesWithoutReplacingItsRecordedTime() = runBlocking {
        val child = fs.stat("/child")!!
        searchFiles(ctx, child, "*", forceLive = true).toList()
        val recorded = candidate("/child").coveredMs
        times["/child"] = 2000
        fake.listed.clear()
        assertTrue("/child/old.txt" in hits(scan(IndexScanOptions())))
        assertFalse("/child" in fake.listed)
        assertEquals(recorded, candidate("/child").coveredMs)
        assertEquals(3L, directoryStats(ctx, root()).toList().last().bytes)
        // Disabling task skipping must refresh the recorded child contents.
        dirs["/child"] = listOf("new.txt"); files["/child/new.txt"] = "new"
        assertTrue("/child/new.txt" in hits(scan(IndexScanOptions(skipScanned = false))))
    }

    @Test fun directorySymlinksRemainLeavesWhenSkippingCompletedTasks() = runBlocking {
        dirs["/"] = listOf("alias", "child", "root.txt")
        dirs["/alias"] = listOf("hidden.txt"); files["/alias/hidden.txt"] = "hidden"
        links += "/alias"
        scan(IndexScanOptions.FULL)
        fake.listed.clear()
        val events = scan(IndexScanOptions())
        assertFalse("/alias" in fake.listed)
        assertFalse("/alias/hidden.txt" in hits(events))
        val alias = events.filterIsInstance<FileSearchEvent.Hit>().single { it.file.path == "/alias" }.file
        assertTrue(alias.isSymbolicLink)
    }

    @Test fun mutationBeforeCompletedSubtreeReuseAbortsAndReleasesTheReadLease() = runBlocking {
        searchFiles(ctx, fs.stat("/child")!!, "no-match", forceLive = true).toList()
        val observations: com.twig.app.index.ScanObservationFactory = { selected ->
            val delegate = FileIndexes.observations(ctx, "mutation-test", IndexScanOptions())(selected)!!
            object : com.twig.app.index.ScanObservation by delegate {
                override fun completedSubtree(directory: XFile): com.twig.app.index.CachedScanSubtree? {
                    if (directory.path == "/child") FileIndexes.mutated(ctx)
                    return delegate.completedSubtree(directory)
                }
            }
        }
        assertTrue(runCatching { scanSearch(root(), "*", observations).toList() }.isFailure)
        assertTrue(candidate("/child").knownChanged)
    }

    @Test fun propertiesReportAChangedAccessContextWhileChoosingOptions() = runBlocking {
        scan(IndexScanOptions())
        val result = directoryStats(ctx, root(), forceLive = true,
            requestScan = { throw SecurityException("Access changed before the dialog") }).toList().last()
        assertTrue(result.failed)
    }

    @Test fun aCompletedChildTaskSkipsAllDescendantMetadataAndStaging() = runBlocking {
        dirs["/child"] = listOf("deep")
        dirs["/child/deep"] = listOf("old.txt")
        files["/child/deep/old.txt"] = "bb"
        searchFiles(ctx, fs.stat("/child")!!, "no-match", forceLive = true).toList()
        val source = FileIndexes.candidates(ctx, fs.stat("/child")!!).single().source
        val repo = FileIndexes.runtime(ctx).repository(source)
        repo.db.execSQL("CREATE TEMP TRIGGER reject_child_staging BEFORE INSERT ON index_entries WHEN (SELECT path FROM index_directories WHERE id=NEW.directory_id)='/child' BEGIN SELECT RAISE(FAIL,'Completed child tasks must not stage descendants'); END")
        onStat = { if (it.startsWith("/child")) throw AssertionError("Completed child task must not stat descendants") }
        fake.listed.clear()
        try {
            val result = directoryStats(ctx, root(), forceLive = true, requestScan = { IndexScanOptions() }).toList().last()
            assertFalse(result.failed)
            assertEquals(2, result.files)
            assertEquals(2, result.dirs)
            assertEquals(3L, result.bytes)
            assertEquals(listOf("/", "/"), fake.listed)
            assertEquals(IndexScanState.COMPLETE, candidate().scanState)
        } finally { repo.db.execSQL("DROP TRIGGER reject_child_staging") }
    }

    @Test fun completedTaskSearchRespectsTheRemainingTraversalDepth() = runBlocking {
        dirs["/child"] = listOf("deep")
        dirs["/child/deep"] = listOf("old.txt")
        files["/child/deep/old.txt"] = "bb"
        searchFiles(ctx, fs.stat("/child")!!, "no-match", forceLive = true).toList()
        dirs["/"] = dirs.getValue("/") + "other"
        dirs["/other"] = listOf("inside.txt"); files["/other/inside.txt"] = "x"
        searchFiles(ctx, fs.stat("/other")!!, "no-match", forceLive = true).toList()
        onStat = { throw AssertionError("Cached depth limits must not probe the filesystem") }
        val visited = ArrayList<String>()
        observedScan(root(), FileIndexes.observations(ctx, "depth-limited", IndexScanOptions())) { observation ->
            val result = walkTree(root(), maxDepth = 2, forSize = false, stopped = { false }, observation = observation) { _, file ->
                visited += file.path
            }
            assertTrue(result.limited)
            result.attempt()
        }
        assertEquals(setOf("/child", "/root.txt", "/child/deep", "/other", "/other/inside.txt"), visited.toSet())
        assertEquals(IndexAttempt.LIMITED, candidate().lastAttempt)
        assertEquals(IndexScanState.COMPLETE, candidate("/child").scanState)
    }

    @Test fun completedTaskOnlyScanningNeverProbesDirectoryTimesOrReplaysListings() = runBlocking {
        searchFiles(ctx, fs.stat("/child")!!, "no-match", forceLive = true).toList()
        onStat = { throw AssertionError("Completed-task-only scanning must not stat any directory") }
        val observer = FileIndexes.observations(ctx, "task-only", IndexScanOptions())(root())!!
        try {
            assertTrue(observer.reusesSubtrees)
            assertNull(observer.completedSubtree(root()))
        } finally { observer.finished(com.twig.app.index.IndexAttempt.CANCELLED) }
        fake.listed.clear()
        val events = scan(IndexScanOptions())
        assertTrue("/child/old.txt" in hits(events))
        assertEquals(listOf("/", "/"), fake.listed)
    }

    @Test fun completedTaskOnlyScanningWithoutProperChildTasksKeepsTheOriginalWalker() = runBlocking {
        scan(IndexScanOptions.FULL)
        val observer = FileIndexes.observations(ctx, "task-only", IndexScanOptions())(root())!!
        try { assertFalse(observer.reusesSubtrees) }
        finally { observer.finished(com.twig.app.index.IndexAttempt.CANCELLED) }
        dirs["/other"] = emptyList()
        searchFiles(ctx, fs.stat("/other")!!, "no-match", forceLive = true).toList()
        val next = FileIndexes.observations(ctx, "task-only", IndexScanOptions())(root())!!
        try { assertTrue(next.reusesSubtrees) }
        finally { next.finished(com.twig.app.index.IndexAttempt.CANCELLED) }
        val child = FileIndexes.observations(ctx, "task-only", IndexScanOptions())(fs.stat("/child")!!)!!
        try { assertFalse("Unrelated completed tasks must not change the selected subtree walker", child.reusesSubtrees) }
        finally { child.finished(com.twig.app.index.IndexAttempt.CANCELLED) }
    }

    @Test fun aCompletedSelectedRootStillSkipsItsCompletedChildTasks() = runBlocking {
        searchFiles(ctx, fs.stat("/child")!!, "no-match", forceLive = true).toList()
        scan(IndexScanOptions.FULL)
        val source = FileIndexes.candidates(ctx, root()).single().source
        val tasks = FileIndexes.runtime(ctx).repository(source).completedTaskRoots()
        assertTrue("/" in tasks && "/child" in tasks)
        dirs["/child"] = listOf("new.txt"); files["/child/new.txt"] = "new"
        dirs["/"] = dirs.getValue("/") + "new-root.txt"; files["/new-root.txt"] = "new"
        times["/"] = 2000; times["/child"] = 2000
        fake.listed.clear()
        onStat = { if (it.startsWith("/child")) throw AssertionError("A completed selected root must not prevent child-task reuse") }
        val events = scan(IndexScanOptions())
        assertTrue("/new-root.txt" in hits(events))
        assertTrue("/child/old.txt" in hits(events))
        assertFalse("/child/new.txt" in hits(events))
        assertEquals(listOf("/", "/"), fake.listed)
    }

    @Test fun completedDirectoryStateWithoutACompletedTaskDoesNotQualifyForTaskSkipping() = runBlocking {
        scan(IndexScanOptions.FULL)
        val source = FileIndexes.candidates(ctx, root()).single().source
        FileIndexes.runtime(ctx).repository(source).db.delete("index_records", null, null)
        dirs["/child"] = listOf("new.txt"); files["/child/new.txt"] = "new"
        val events = scan(IndexScanOptions())
        assertTrue("/child/new.txt" in hits(events))
        assertFalse("/child/old.txt" in hits(events))
    }

    @Test fun usageReusesCompletedChildSummariesAndOpensDetailsLazilyAfterPublication() = runBlocking {
        dirs["/child"] = listOf("deep")
        dirs["/child/deep"] = listOf("old.txt")
        files["/child/deep/old.txt"] = "bb"
        searchFiles(ctx, fs.stat("/child")!!, "no-match", forceLive = true).toList()
        onStat = { if (it.startsWith("/child")) throw AssertionError("Usage must not stat a completed child task") }
        val scanner = TreemapScanner(ctx.cacheDir, FileIndexes.observations(ctx, "usage", IndexScanOptions()))
        val result = readUsage(ctx, root(), scanner, forceLive = true, scanOptions = IndexScanOptions())
        result.indexed!!.use { indexed ->
            assertEquals(3L, result.root.size)
            assertEquals(2, scanner.scanned) // Only the selected directory's direct entries.
            val child = result.root.children!!.single { it.isDir }
            assertTrue(child.children!!.isEmpty())
            indexed.show(child, indexed.prepare(child, probe = false))
            assertEquals(listOf("deep"), child.children!!.map { it.name })
        }
    }

    @Test
    @Config(sdk = [34])
    fun benchmarkCompletedChildTasksVersusFullScan() = runBlocking {
        val count = System.getenv("TWIG_INDEX_REUSE_BENCH_ENTRIES")?.toIntOrNull()
        org.junit.Assume.assumeTrue("Set TWIG_INDEX_REUSE_BENCH_ENTRIES to run the comparison", count != null)
        require(count!! >= 1000 && count % 100 == 0)
        dirs.clear(); files.clear()
        dirs["/"] = (0 until 100).map { "g$it" }
        repeat(100) { group ->
            val children = (0 until count / 100).map { "file-$it.dat" }
            dirs["/g$group"] = children
            for (name in children) files["/g$group/$name"] = "x"
        }
        repeat(100) { group -> searchFiles(ctx, fs.stat("/g$group")!!, "no-match", forceLive = true).toList() }
        val tasks = kotlin.system.measureTimeMillis {
            val result = directoryStats(ctx, root(), forceLive = true, requestScan = { IndexScanOptions() }).toList().last()
            assertEquals(count, result.files)
            assertEquals(1, result.liveDirectories)
        }
        val full = kotlin.system.measureTimeMillis {
            val result = directoryStats(ctx, root(), forceLive = true, requestScan = { IndexScanOptions.FULL }).toList().last()
            assertEquals(count, result.files)
        }
        val report = "entries=$count stats_tasks_ms=$tasks stats_full_ms=$full"
        println(report)
        System.getenv("TWIG_INDEX_REUSE_BENCH_REPORT")?.let { File(it).appendText(report + "\n") }
        Unit
    }

    @Test fun cancelledScanChoiceDoesNotStartTraversal() = runBlocking {
        scan(IndexScanOptions())
        val revision = candidate().revision
        fake.listed.clear()
        try {
            searchFiles(ctx, root(), "*", forceLive = true, requestScan = { throw java.util.concurrent.CancellationException() }).toList()
            fail("The cancelled choice must cancel its request")
        } catch (_: java.util.concurrent.CancellationException) { }
        assertTrue(fake.listed.isEmpty())
        assertEquals(revision, candidate().revision)
    }
}
