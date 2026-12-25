package com.twig.app.ui.index

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.SavedConnection
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexAttempt
import com.twig.app.index.ScanExclusionSettings
import com.twig.app.secure.Secrets
import com.twig.app.FsRegistryRule
import com.twig.core.ListingState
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
import java.util.concurrent.CancellationException
import com.twig.app.ui.pane.TreemapException
import com.twig.app.ui.pane.TreemapScanner
import com.twig.app.ui.FakeFileSystem
import com.twig.app.ui.pane.scanSearch

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class IndexedStatsUsageTest {
    @get:org.junit.Rule val registry = FsRegistryRule()
    private lateinit var ctx: Context
    private lateinit var fs: FakeFileSystem
    private lateinit var root: XFile
    private var serial = 0
    private val files = mutableMapOf("/a" to "123", "/empty" to "", "/branch/x" to "12345", "/branch/deep/y" to "1234567")
    private val dirs = mutableMapOf("/" to listOf("a", "empty", "branch", "empty-dir"),
        "/branch" to listOf("x", "deep"), "/branch/deep" to listOf("y"), "/empty-dir" to emptyList())

    @Before fun setup() {
        ctx = ApplicationProvider.getApplicationContext()
        FileIndexes.resetForTests(ctx)
        File(ctx.noBackupFilesDir, "file-index").deleteRecursively()
        ctx.getSharedPreferences(ConnectionStore.FILE, 0).edit().clear().commit()
        Secrets.reset(ctx)
        connect()
    }

    private fun connect(type: String = "smb") {
        val conn = SavedConnection(type, "stats-usage-${serial++}", share = "public", user = "alice")
        ConnectionStore.save(ctx, conn)
        val scheme = Connections.schemeOf(conn)
        fs = FakeFileSystem(scheme, dirs, files)
        registry.register(fs)
        Connections.ensure(ctx, conn)
        root = fs.root()
    }
    private fun seed() = runBlocking {
        scanSearch(root, "no-matches", FileIndexes.observations(ctx, "test")).toList()
        fs.listed.clear()
    }
    private fun usage(forceLive: Boolean = false) = readUsage(ctx, root, TreemapScanner(ctx.cacheDir), forceLive)

    @Test fun fragmentedCoverageRebuildsOneRootAndReadsTheNewSummary() = runBlocking {
        dirs["/"] = (0 until 64).map { "cached-$it" }
        for (name in dirs.getValue("/")) {
            val directory = XFile(root.scheme, "/$name", true)
            dirs[directory.path] = emptyList()
            val observer = checkNotNull(FileIndexes.runtime(ctx).observe(directory, "seed"))
            observer.listed(directory, ListingState.COMPLETE, 100)
            observer.finished(IndexAttempt.COMPLETE)
        }
        val stat = directoryStats(ctx, root).toList().last()
        assertFalse(stat.failed)
        assertEquals(64, stat.dirs)
        assertEquals(1, stat.indexes.size)
        assertTrue(dirs.getValue("/").all { "/$it" in fs.listed })
        FileIndexes.runtime(ctx).openRead(root)!!.use { assertEquals(64L, it.totals().directories) }
    }

    @After fun cleanup() {
        FileIndexes.resetForTests(ctx)
        Secrets.reset(ctx)
    }

    @Test fun propertiesReuseExactMetadataWithOnlyTheRootAuthorizationListing() = runBlocking {
        seed()
        val saved = FileIndexes.candidate(ctx, root)!!
        fs.listed.clear()
        val stat = directoryStats(ctx, root).toList().last()
        assertEquals(4, stat.files); assertEquals(3, stat.dirs); assertEquals(15L, stat.bytes)
        assertEquals(listOf(saved), stat.indexes)
        assertFalse(stat.incomplete)
        assertEquals(listOf("/"), fs.listed)
        assertEquals(saved, FileIndexes.candidate(ctx, root)!!)
    }

    @Test fun subtreeUpdateCreatesItsOwnScopeAndSelectionTotalsDoNotDoubleCount() = runBlocking {
        seed()
        val branch = fs.resolve("/branch")
        val aggregate = selectionStats(ctx, listOf(branch, fs.resolve("/branch/deep/y"), fs.resolve("/a"), fs.resolve("/empty"))).toList().last()
        assertEquals(4, aggregate.files); assertEquals(2, aggregate.dirs); assertEquals(15L, aggregate.bytes)
        assertEquals(1, aggregate.indexes.size)
        val refreshed = directoryStats(ctx, branch, forceLive = true).toList().last()
        assertTrue(refreshed.indexes.isEmpty()); assertEquals(1, refreshed.liveDirectories)
        assertEquals(12L, refreshed.bytes)
        assertEquals("/branch", FileIndexes.candidate(ctx, branch)?.candidate?.rootPath)
    }

    @Test fun childRefreshImmediatelyChangesAncestorStatisticsSearchAndUsage() = runBlocking {
        seed()
        val before = FileIndexes.candidate(ctx, root)!!
        files.remove("/branch/x")
        files["/branch/replacement"] = "123456789"
        dirs["/branch"] = listOf("replacement", "deep")
        val child = fs.resolve("/branch")
        assertEquals(16L, directoryStats(ctx, child, forceLive = true).toList().last().bytes)
        fs.listed.clear()
        val parent = directoryStats(ctx, root).toList().last()
        assertEquals(19L, parent.bytes)
        assertEquals(before.candidate.coveredMs, parent.indexes.single().candidate.coveredMs)
        val search = searchFiles(ctx, root, "replacement").toList()
        assertEquals(listOf("replacement"), search.filterIsInstance<FileSearchEvent.Hit>().map { it.file.name })
        val snapshot = usage()
        try {
            assertEquals(19L, snapshot.root.size)
            assertEquals(16L, snapshot.root.children!!.single { it.name == "branch" }.size)
        } finally { snapshot.indexed?.close() }
        assertEquals(listOf("/", "/", "/branch", "/"), fs.listed)
    }

    @Test fun zeroAndMissingLengthsReuseCompletedScansAcrossNetworkBackends() = runBlocking {
        for (type in listOf("sftp", "ftp", "webdav")) {
            connect(type)
            seed()
            val saved = FileIndexes.candidate(ctx, root)!!
            fs.listed.clear()
            val stat = directoryStats(ctx, root).toList().last()
            assertEquals(15L, stat.bytes)
            assertFalse(stat.incomplete)
            assertEquals(listOf(saved), stat.indexes)
            assertEquals(listOf("/"), fs.listed)
            assertEquals(15L, directoryStats(ctx, root, forceLive = true).toList().last().bytes)

            val original = fs
            registry.register(object : com.twig.core.FileSystem by original {
                override fun list(dir: XFile): List<XFile> = original.list(dir).map {
                    when (it.path) {
                        "/empty" -> it.copy(size = -1)
                        "/a" -> it.copy(unixMode = 0x1000)
                        else -> it
                    }
                }
            })
            val live = directoryStats(ctx, root, forceLive = true).toList().last()
            assertEquals(12L, live.bytes)
            assertFalse(live.incomplete)
            val reused = directoryStats(ctx, root).toList().last()
            assertEquals(12L, reused.bytes)
            assertFalse(reused.incomplete)
            assertEquals(1, reused.indexes.size)
            for (forceLive in listOf(false, true)) {
                val snapshot = usage(forceLive)
                try {
                    assertEquals(12L, snapshot.root.size)
                    assertFalse(snapshot.root.incomplete)
                    assertEquals(0L, snapshot.root.children!!.single { it.name == "empty" }.size)
                    assertEquals(0L, snapshot.root.children!!.single { it.name == "a" }.size)
                    if (!forceLive) assertNotNull(snapshot.indexed)
                } finally { snapshot.indexed?.close() }
            }
        }
    }

    @Test fun partialStatisticsAreNotReusedAndFailedAccessDoesNotDisplayConfirmedZero() = runBlocking {
        val observer=FileIndexes.observations(ctx,"limited")(root)!!
        observer.entry(root,fs.resolve("/a"))
        observer.listed(root,ListingState.PARTIAL,100)
        observer.finished(IndexAttempt.LIMITED)
        val partial=FileIndexes.candidate(ctx,root)!!
        assertNull(FileIndexes.runtime(ctx).openRead(root,partial))
        fs.listed.clear()
        val stat=directoryStats(ctx,root).toList().last()
        assertFalse(stat.incomplete)
        assertEquals(15L,stat.bytes)
        assertEquals(1, stat.indexes.size)
        val original=fs
        registry.register(object : com.twig.core.FileSystem by original {
            override fun list(dir: XFile): List<XFile> = error("Access revoked")
        })
        val failed=directoryStats(ctx,root).toList().last()
        assertTrue(failed.failed); assertTrue(failed.incomplete)
    }

    @Test fun skippedUnreadableDirectoriesAreReusedAcrossConsumersWithoutRetryingTheSubtree() = runBlocking {
        val original = fs
        registry.register(object : com.twig.core.FileSystem by original {
            override fun list(dir: XFile): List<XFile> {
                if (dir.path == "/branch") throw com.twig.core.FsException("STATUS_OBJECT_NAME_INVALID")
                return original.list(dir)
            }
        })
        val live = directoryStats(ctx, root, forceLive = true).toList().last()
        assertFalse(live.incomplete)
        assertEquals(1, live.skippedDirectories)
        assertEquals(3L, live.bytes)
        val saved = FileIndexes.candidate(ctx, root)!!
        assertEquals(com.twig.app.index.IndexScanState.COMPLETE, saved.candidate.scanState)
        fs.listed.clear()
        val reused = directoryStats(ctx, root).toList().last()
        assertEquals(listOf(saved), reused.indexes)
        assertFalse(reused.incomplete)
        assertEquals(1, reused.skippedDirectories)
        assertEquals(3L, reused.bytes)
        assertEquals(listOf("/"), fs.listed)
        fs.listed.clear()
        val search = searchFiles(ctx, root, "*").toList()
        assertEquals(saved, search.filterIsInstance<FileSearchEvent.Source>().single().selection)
        assertEquals(4, search.filterIsInstance<FileSearchEvent.Hit>().size)
        assertEquals(listOf("/", "/"), fs.listed)
        fs.listed.clear()
        val snapshot = usage()
        try {
            assertNotNull(snapshot.indexed)
            assertEquals(saved, snapshot.root.index)
            assertFalse(snapshot.root.incomplete)
            assertEquals(1, snapshot.root.skippedDirectories)
            assertEquals(3L, snapshot.root.size)
            assertEquals(listOf("/"), fs.listed)
        } finally { snapshot.indexed?.close() }
        val liveUsage = usage(forceLive = true)
        assertFalse(liveUsage.root.incomplete)
        assertEquals(1, liveUsage.root.skippedDirectories)
        assertEquals(3L, liveUsage.root.size)
        val refreshed = directoryStats(ctx, root, forceLive = true).toList().last()
        assertTrue(refreshed.indexes.isEmpty())
        assertFalse(refreshed.incomplete)
        assertEquals(3L, refreshed.bytes)
    }

    @Test fun unreadableStartingDirectoryReportsFailureForEveryConsumer() = runBlocking {
        val original = fs
        registry.register(object : com.twig.core.FileSystem by original {
            override fun list(dir: XFile): List<XFile> = throw com.twig.core.FsException("Access denied")
        })
        val stat = directoryStats(ctx, root, forceLive = true).toList().last()
        assertTrue(stat.failed)
        assertTrue(stat.incomplete)
        assertEquals(0, stat.skippedDirectories)
        assertTrue(searchFiles(ctx, root, "*", forceLive = true).toList().contains(FileSearchEvent.Failed))
        assertTrue(runCatching { usage(forceLive = true) }.exceptionOrNull() is TreemapException)
    }

    @Test fun usageLoadsOneVisibleDirectoryAtATimeAndKeepsDirectoryTotals() {
        seed()
        val result = usage()
        try {
            val session = result.indexed!!
            assertEquals(15L, result.root.size)
            val branch = result.root.children!!.single { it.name == "branch" }
            assertEquals(12L, branch.size)
            assertTrue(branch.children!!.all { it.isDir })
            val details = session.prepare(branch)
            assertTrue(branch.children!!.all { it.isDir }) // Worker preparation never mutates visible lists.
            session.show(branch, details)
            assertEquals(setOf("deep", "x"), branch.children!!.map { it.name }.toSet())
            assertTrue(result.root.children!!.all { it.isDir }) // Previous file detail was released.
            assertEquals(listOf("/", "/branch"), fs.listed)
            session.show(result.root, session.prepare(result.root))
            assertEquals(setOf("a", "empty", "branch", "empty-dir"), result.root.children!!.map { it.name }.toSet())
        } finally { result.indexed?.close() }
    }

    @Test fun forcedLiveUsageKeepsLiveDetailsAndRecordsObservations() {
        val result = usage(forceLive = true)
        try {
            assertNull(result.indexed)
            assertEquals(15L, result.root.size)
            val branch = result.root.children!!.single { it.name == "branch" }
            assertTrue(branch.children!!.isEmpty())
            assertTrue(result.layered)
            assertFalse(result.root.incomplete)
        } finally { result.indexed?.close() }
    }

    @Test fun partialCoverageUsageRescansFilesWithoutRetainingDescendantNodes() = runBlocking {
        val names = (1..6000).map { "photo$it.jpg" }
        dirs["/branch/deep"] = names
        files.remove("/branch/deep/y")
        names.forEach { files["/branch/deep/$it"] = "x" }
        directoryStats(ctx, fs.resolve("/branch"), forceLive = true).toList()
        fs.listed.clear()
        val scanner = TreemapScanner(ctx.cacheDir)
        val result = readUsage(ctx, root, scanner)
        result.indexed!!.use {
            assertEquals(6008L, result.root.size)
            assertEquals(6005L, result.root.children!!.single { it.name == "branch" }.size)
            assertTrue(result.root.children!!.filter { it.isDir }.all { it.children!!.isEmpty() })
        }
        assertTrue("/branch/deep" in fs.listed)
        FileIndexes.runtime(ctx).openRead(root)!!.use { assertEquals(6008L, it.totals().knownBytes) }
    }

    @Test fun freshUsageNavigatesNewlyRecordedLayersAndReleasesPreviousDetails() {
        val initial = usage()
        assertEquals(15L, initial.root.size)
        assertNotNull(initial.indexed)
        val branch = initial.root.children!!.single { it.name == "branch" }
        assertTrue(branch.children!!.isEmpty())
        UsageNavigation(ctx, false, initial).use { navigation ->
            fs.listed.clear()
            val page = navigation.prepare(branch) {}
            assertSame(initial.analysis,navigation.analysis)
            assertSame(initial.analysis,page.analysis)
            assertEquals(15L,page.analysis.totalBytes)
            assertEquals(root,page.analysis.root)
            navigation.show(branch, page)
            assertEquals(listOf("/branch"), fs.listed)
            assertEquals(setOf("deep", "x"), branch.children!!.map { it.name }.toSet())
            assertTrue(branch.children!!.all { it.parent === branch })
            assertTrue(initial.root.children!!.isEmpty())
            val deep = branch.children!!.single { it.name == "deep" }
            navigation.show(deep, navigation.prepare(deep) {})
            assertEquals(listOf("/branch", "/branch/deep"), fs.listed)
            assertEquals(listOf("y"), deep.children!!.map { it.name })
            assertTrue(branch.children!!.isEmpty())
            navigation.show(initial.root, navigation.prepare(initial.root) {})
            assertEquals(setOf("a", "empty", "branch", "empty-dir"), initial.root.children!!.map { it.name }.toSet())
            assertEquals(15L, initial.root.size)
        }
    }

    @Test fun firstPropertiesReadUsesTheGeneratedSummaryWithExclusions() = runBlocking {
        ScanExclusionSettings.saveDirectory(ctx, root, "/", "/branch/deep")
        val first = directoryStats(ctx, root).toList().last()
        assertEquals(8L, first.bytes)
        assertEquals(1, first.indexes.size)
        assertEquals(0, first.liveDirectories)
        assertEquals(1, fs.listed.count { it == "/branch" })
        assertFalse("/branch/deep" in fs.listed)
        fs.listed.clear()
        assertEquals(first, directoryStats(ctx, root).toList().last())
        assertEquals(listOf("/"), fs.listed)
    }

    @Test fun firstUsageReadUsesTheGeneratedLayerWithExclusions() {
        ScanExclusionSettings.saveDirectory(ctx, root, "/", "/branch/deep")
        val first = usage()
        UsageNavigation(ctx, false, first).use { navigation ->
            assertNotNull(first.indexed)
            assertEquals(8L, first.root.size)
            assertEquals(1, fs.listed.count { it == "/branch" })
            assertFalse("/branch/deep" in fs.listed)
            val branch = first.root.children!!.single { it.name == "branch" }
            assertEquals(5L, branch.size)
            fs.listed.clear()
            val page = navigation.prepare(branch) {}
            assertEquals(listOf("x"), page.root.children!!.map { it.name })
            assertEquals(listOf("/branch"), fs.listed)
        }
        fs.listed.clear()
        val second = usage()
        second.indexed!!.use {
            assertEquals(first.root.size, second.root.size)
            assertEquals(first.root.index, second.root.index)
            assertEquals(listOf("/"), fs.listed)
        }
    }

    @Test fun usageWithoutIndexListsOnlyTheRequestedLayerAfterTheFirstScan() {
        ScanExclusionSettings.setUsageUseIndex(ctx, false)
        try {
            ScanExclusionSettings.saveDirectory(ctx, root, "/", "/branch/deep")
            val initial = usage()
            assertNull(initial.indexed)
            assertEquals(15L, initial.root.size)
            UsageNavigation(ctx, false, initial).use { navigation ->
                val branch = initial.root.children!!.single { it.name == "branch" }
                fs.listed.clear()
                navigation.show(branch, navigation.prepare(branch) {})
                assertEquals(listOf("/branch"), fs.listed)
                assertEquals(12L, branch.size)
                val deep = branch.children!!.single { it.name == "deep" }
                assertEquals(7L, deep.size)
                navigation.show(deep, navigation.prepare(deep) {})
                assertEquals(listOf("y"), deep.children!!.map { it.name })
                navigation.show(initial.root, navigation.prepare(initial.root) {})
                assertEquals(listOf("/branch", "/branch/deep", "/"), fs.listed)
                assertEquals(15L, initial.root.size)
            }
        } finally {
            ScanExclusionSettings.setUsageUseIndex(ctx, true)
        }
    }

    @Test fun liveUsageBoundsDirectDetailsAndConservesAllOmittedBytes() {
        val names = (1..2100).map { "folder$it" }
        dirs.clear(); files.clear(); dirs["/"] = names + "top"
        files["/top"] = "abc"
        names.forEach { dirs["/$it"] = listOf("leaf"); files["/$it/leaf"] = "x" }
        val result = usage(forceLive = true)
        assertTrue(result.layered)
        assertEquals(2103L, result.root.size)
        assertEquals(2002, result.root.children!!.size)
        assertTrue(result.root.children!!.filter { it.isDir }.all { it.children!!.isEmpty() })
        val group = result.root.children!!.single { it.aggregated > 0 }
        assertEquals(100, group.aggregated)
        assertEquals(100L, group.size)
        assertFalse(group.file.canWrite)
        assertEquals(result.root.size, result.root.children!!.sumOf { it.size })
    }

    @Test fun indexedNavigationRetainsRevisionChecksInsteadOfOpeningANewerSnapshot() = runBlocking {
        seed()
        val initial = usage()
        val branch = initial.root.children!!.single { it.name == "branch" }
        UsageNavigation(ctx, false, initial).use { navigation ->
            directoryStats(ctx, root, forceLive = true).toList()
            assertTrue(runCatching { navigation.prepare(branch) {} }.isFailure)
        }
    }

    @Test fun largeVisibleFileListsAreGroupedWithoutLosingBytesOrCreatingBackendTargets() {
        val names = (1..2050).map { "item$it" }
        dirs.clear(); dirs["/"] = names
        files.clear(); names.forEachIndexed { index, name -> files["/$name"] = "x".repeat(index + 1) }
        seed()
        val result = usage()
        try {
            assertNotNull(result.indexed)
            assertEquals(2001, result.root.children!!.size)
            val group = result.root.children!!.single { it.aggregated > 0 }
            assertEquals(50, group.aggregated)
            assertEquals("twig-index-summary", group.file.scheme)
            assertFalse(group.file.canWrite)
            assertEquals(result.root.size, result.root.children!!.sumOf { it.size })
        } finally { result.indexed?.close() }
    }

    @Test fun openingUsageReadsOnlyTheCurrentLayerRegardlessOfDescendantFileCount() {
        val names = (1..6000).map { "photo$it.jpg" }
        dirs["/branch/deep"] = names
        files.remove("/branch/deep/y")
        names.forEach { files["/branch/deep/$it"] = "x" }
        seed()
        var checkpoints = 0
        val result = readUsage(ctx, root, TreemapScanner(ctx.cacheDir)) { checkpoints++ }
        try {
            assertNotNull(result.indexed)
            assertTrue("Usage must not iterate the subtree: $checkpoints checkpoints", checkpoints < 30)
            assertEquals(6008L, result.root.size)
            assertTrue(result.root.children!!.single { it.name == "branch" }.children!!.isEmpty())
        } finally { result.indexed?.close() }
    }

    @Test fun largeDirectDirectoryListsAreGroupedUsingStoredTotals() {
        val names = (1..2100).map { "folder$it" }
        dirs.clear(); files.clear(); dirs["/"] = names
        names.forEach { dirs["/$it"] = listOf("leaf"); files["/$it/leaf"] = "x" }
        seed()
        val result = usage()
        try {
            assertNotNull(result.indexed)
            assertEquals(2001, result.root.children!!.size)
            assertEquals(2100L, result.root.size)
            assertEquals(result.root.size, result.root.children!!.sumOf { it.size })
            assertEquals(100, result.root.children!!.single { it.aggregated > 0 }.aggregated)
        } finally { result.indexed?.close() }
    }

    @Test fun anOpenUsageReaderInvalidatesOnRefreshWithoutRetainingOldData() = runBlocking {
        seed()
        val result = usage()
        val old = result.root.index!!
        try {
            files["/branch/x"] = "changed-and-longer"
            directoryStats(ctx, root, forceLive = true).toList()
            assertNotEquals(old.candidate.revision, FileIndexes.candidate(ctx, root)!!.candidate.revision)
            val branch = result.root.children!!.single { it.name == "branch" }
            assertTrue(runCatching { result.indexed!!.prepare(branch) }.isFailure)
            val fresh = usage()
            try {
                val current = fresh.root.children!!.single { it.name == "branch" }
                assertEquals(18L, fresh.indexed!!.prepare(current).single { it.name == "x" }.size)
            } finally { fresh.indexed?.close() }
        } finally { result.indexed?.close() }
    }

    @Test fun indexWritesAndCancellationStopUsageReadsWithoutLeakingLeases() {
        seed()
        val result = usage()
        try {
            val selection = FileIndexes.candidate(ctx, root)!!
            FileIndexes.runtime(ctx).repository(selection.source).forget("/branch")
            try { result.indexed!!.prepare(result.root); fail("An index write must stop this snapshot") }
            catch (_: com.twig.app.index.IndexChangedException) { }
        } finally { result.indexed?.close() }
        var count = 0
        try {
            readUsage(ctx, root, TreemapScanner(ctx.cacheDir), selected = FileIndexes.candidate(ctx, root)!!) {
                if (++count > 2) throw CancellationException()
            }
            fail("Cancellation must propagate")
        } catch (_: CancellationException) { }
        FileIndexes.resetForTests(ctx)
    }
}
