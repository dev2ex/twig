package com.twig.app.ui.index

import com.twig.app.index.completedTaskRoots

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import android.text.TextUtils
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.MainActivity
import com.twig.app.R
import com.twig.app.SavedConnection
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexAttempt
import com.twig.app.index.IndexScanState
import com.twig.app.secure.Secrets
import com.twig.core.FileSystem
import com.twig.app.FsRegistryRule
import com.twig.core.XFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import com.twig.app.ui.pane.TreemapScanner
import com.twig.app.ui.FakeFileSystem
import com.twig.app.ui.TrashUiTest
import com.twig.app.ui.backgroundAction
import com.twig.app.ui.pane.scanDirStat

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class IncrementalIndexScanTest {
    @get:org.junit.Rule val registry = FsRegistryRule()
    private lateinit var ctx: Context
    private lateinit var scheme: String
    private lateinit var fs: FileSystem
    private lateinit var fake: FakeFileSystem
    private val dirs = linkedMapOf("/" to listOf("child", "root.txt"), "/child" to listOf("old.txt"))
    private val files = linkedMapOf("/root.txt" to "a", "/child/old.txt" to "bb")
    private val times = linkedMapOf("/" to 1000L, "/child" to 1000L)
    private var onStat: (String) -> Unit = {}
    private var beforeList: (String) -> Unit = {}
    private val links = HashSet<String>()
    private fun root() = fs.root()
    private fun hits(events: List<FileSearchEvent>) = events.filterIsInstance<FileSearchEvent.Hit>().map { it.file.path }.toSet()
    private fun candidate(path: String = "/") = FileIndexes.candidate(ctx, XFile(scheme, path, true))!!.candidate
    private suspend fun generate(path: String = "/") = scanDirStat(XFile(scheme,path,true),
        observations=FileIndexes.observations(ctx,"generate")).toList().last()
    private suspend fun search(live: Boolean = false) = searchFiles(ctx,root(),"*",forceLive=live).toList()
    private fun completedTasks(path: String = "/") = FileIndexes.runtime(ctx).let { runtime ->
        val selection = FileIndexes.candidate(ctx, XFile(scheme, path, true))!!
        runtime.repository(selection.source).completedTaskRoots()
    }

    @Before fun setup() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("twig_prefs",0).edit().clear().commit()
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
            override fun list(dir: XFile): List<XFile> {
                beforeList(dir.path)
                return fake.list(dir).map(::metadata)
            }
        }
        registry.register(fs)
        Connections.ensure(ctx, connection)
    }
    @After fun cleanup() {
        FileIndexes.resetForTests(ctx)
        Secrets.reset(ctx)
    }

    @Test fun wideIndexedSearchPreservesPathsAndChecksEachHitParentOnce() = runBlocking {
        dirs.clear(); files.clear()
        dirs["/"] = listOf("cached")
        val children = (0 until 600).map { "child$it" }
        dirs["/cached"] = children
        for (name in children) {
            dirs["/cached/$name"] = listOf("saved.txt")
            files["/cached/$name/saved.txt"] = "saved"
        }
        generate()
        fake.listed.clear()
        val events = search()
        assertFalse(events.contains(FileSearchEvent.Failed))
        assertEquals(1201, hits(events).size)
        for (name in children) assertTrue("/cached/$name/saved.txt" in hits(events))
        assertEquals(601, fake.listed.count { it == "/cached" || it.startsWith("/cached/") })
        assertEquals((children.map { "/cached/$it" } + "/cached").toSet(), fake.listed.filter { it != "/" }.toSet())
    }

    @Test fun generationAlwaysRefreshesPreviouslyCompletedChildren() = runBlocking {
        generate("/child")
        files["/child/old.txt"]="changed contents"
        fake.listed.clear()
        generate()
        assertTrue("/child" in fake.listed)
        assertEquals(17L,FileIndexes.runtime(ctx).openRead(root())!!.use { it.totals().knownBytes })
    }

    @Test fun generationReportsOnlyItsOwnPublishedTask() = runBlocking {
        val competing = FileIndexes.observations(ctx, "generate")(root())!!
        var published = false
        val generate = FileIndexes.observations(ctx, "generate", onPublished = { published = true })
        val withoutWriter = generate(root())!!

        scanDirStat(root(), observations = { competing }).toList()
        scanDirStat(root(), observations = { withoutWriter }).toList()
        assertTrue(FileIndexes.hasCompleteCoverage(ctx, root()))
        assertFalse(published)

        scanDirStat(root(), observations = generate).toList()
        assertTrue(published)
    }

    @Test fun usageReportsTheDirectoryBeforeListingItAndSkipsProgressForIndexedReads() {
        dirs["/child"] = emptyList()
        val scanner = TreemapScanner(ctx.cacheDir)
        var childListed = false
        beforeList = { path ->
            if (path == "/child") {
                assertEquals(path, scanner.currentDirectory)
                childListed = true
            }
        }
        val first = readUsage(ctx, root(), scanner)
        first.indexed!!.close()
        assertTrue(childListed)

        val cachedScanner = TreemapScanner(ctx.cacheDir)
        val cached = readUsage(ctx, root(), cachedScanner)
        cached.indexed!!.close()
        assertNull(cachedScanner.currentDirectory)
    }

    @Test fun backgroundGenerationShowsTheDirectoryDuringAListingAndCanBeCancelled() {
        dirs["/child"] = emptyList()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        beforeList = { path ->
            if (path == "/child") {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
        }
        val host = Robolectric.buildActivity(TrashUiTest.Host::class.java).setup()
        val controller = Robolectric.buildService(IndexScanService::class.java).create()
        val service = controller.get()
        val looper = shadowOf(Looper.getMainLooper())
        fun waitFor(condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!condition() && System.nanoTime() < deadline) {
                looper.idle()
                Thread.sleep(5)
            }
            assertTrue("Generation did not reach the expected state", condition())
        }
        try {
            IndexScanService.start(host.get(), root())
            val session = checkNotNull(IndexScanService.active)
            showIndexScanProgress(host.get(), host.get())
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            service.onStartCommand(null, 0, 1)
            waitFor { entered.count == 0L }
            looper.idleFor(1, TimeUnit.SECONDS)
            val path = dialog.findViewById<TextView>(R.id.index_scan_path)!!
            assertEquals("/child", path.text.toString())
            assertEquals(3, path.minLines)
            assertEquals(3, path.maxLines)
            assertEquals(TextUtils.TruncateAt.END, path.ellipsize)
            val content = path.parent as View
            val width = View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY)
            val height = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            content.measure(width, height)
            val progressHeight = content.measuredHeight
            path.text = "/nested-directory".repeat(40)
            content.measure(width, height)
            assertEquals(progressHeight, content.measuredHeight)
            dialog.onBackPressed()
            assertTrue(dialog.isShowing)

            dialog.backgroundAction().performClick()
            looper.idle()
            assertFalse(dialog.isShowing)
            assertSame(session, IndexScanService.active)
            val notifications = ctx.getSystemService(NotificationManager::class.java)
            val progress = shadowOf(notifications).allNotifications.single {
                it.flags and Notification.FLAG_ONGOING_EVENT != 0
            }
            assertEquals("/child", progress.extras.getCharSequence(Notification.EXTRA_TEXT))
            assertTrue(MainActivity.indexScanIntent(ctx).filterEquals(shadowOf(progress.contentIntent).savedIntent))

            showIndexScanProgress(host.get(), host.get())
            val restored = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(restored.isShowing)
            assertEquals("/child", restored.findViewById<TextView>(R.id.index_scan_path)!!.text.toString())
            service.onStartCommand(shadowOf(progress.actions.single().actionIntent).savedIntent, 0, 2)
            release.countDown()
            waitFor { IndexScanService.active == null }
            looper.idle()
            assertTrue(session.progress.value.outcome?.cancelled == true)
            assertFalse(restored.isShowing)
        } finally {
            release.countDown()
            IndexScanService.active?.cancel()
            waitFor { IndexScanService.active == null }
            controller.destroy()
            host.pause().stop().destroy()
        }
    }

    @Test fun generationWaitsForAnOverlappingChildAndCanBeCancelledWhileWaiting() = runBlocking {
        val child = XFile(scheme, "/child", true)
        val childOwner = FileIndexes.observations(ctx, "generate")(child)!!
        try {
            val firstWaiting = CompletableDeferred<Unit>()
            val first = async {
                generationStats(ctx, root(), onPublished = { fail("Cancelled generation published an index") },
                    onWaiting = { firstWaiting.complete(Unit) }).toList()
            }
            withTimeout(10_000) { firstWaiting.await() }
            assertTrue(fake.listed.isEmpty())
            first.cancelAndJoin()

            val waiting = CompletableDeferred<Unit>()
            val published = CompletableDeferred<Unit>()
            val retry = async {
                generationStats(ctx, root(), onPublished = { published.complete(Unit) },
                    onWaiting = { waiting.complete(Unit) }).toList()
            }
            withTimeout(10_000) { waiting.await() }
            assertTrue(fake.listed.isEmpty())
            assertNull(FileIndexes.candidate(ctx, root()))
            scanDirStat(child, observations = { childOwner }).toList()
            withTimeout(10_000) {
                assertEquals(3L, retry.await().last().bytes)
                published.await()
            }
            assertEquals(setOf("/"), completedTasks())
        } finally {
            childOwner.finished(IndexAttempt.CANCELLED)
        }
    }

    @Test fun overlappingParentPropertiesFinishWithoutWritingAnIndex() = runBlocking {
        val child = XFile(scheme, "/child", true)
        val childOwner = FileIndexes.observations(ctx, "generate")(child)!!
        try {
            val stats = directoryStats(ctx, root()).toList().last()
            assertEquals(3L, stats.bytes)
            assertFalse(stats.incomplete)
            assertNull(FileIndexes.candidate(ctx, root()))
            scanDirStat(child, observations = { childOwner }).toList()
            assertEquals(setOf("/child"), completedTasks("/child"))
        } finally {
            childOwner.finished(IndexAttempt.CANCELLED)
        }
    }

    @Test fun excludingAChildKeepsTheRemainingParentSnapshotReusable() = runBlocking {
        generate()
        val child = XFile(scheme, "/child", true)
        FileIndexes.runtime(ctx).deleteStored(child, exclude = true, source = FileIndexes.candidate(ctx, root())!!.source)

        val stats = directoryStats(ctx, root()).toList().last()
        assertEquals(1L, stats.bytes)
        assertEquals(1, stats.indexes.size)
        val results = search()
        assertEquals(setOf("/root.txt"), hits(results))
        assertNotNull(results.filterIsInstance<FileSearchEvent.Source>().single().selection)
        assertFalse(FileIndexes.hasCompleteCoverage(ctx, child))
    }

    @Test fun completeSnapshotsSurviveFileChangesUntilExplicitGeneration() = runBlocking {
        generate()
        files["/child/old.txt"] = "changed contents"
        val child = XFile(scheme, "/child", true)
        fake.listed.clear()
        repeat(2) { pass ->
            if (pass == 1) FileIndexes.resetForTests(ctx)
            val stats = directoryStats(ctx, child).toList().last()
            assertEquals(2L, stats.bytes)
            assertTrue(stats.indexes.isNotEmpty())
            val usage = readUsage(ctx, child, TreemapScanner(ctx.cacheDir))
            try {
                assertNotNull(usage.indexed)
                assertEquals(2L, usage.root.size)
            } finally { usage.indexed?.close() }
            assertTrue(searchFiles(ctx, child, "*").toList().filterIsInstance<FileSearchEvent.Source>().any { it.selection != null })
        }
        assertFalse("Snapshots must not traverse descendants", fake.listed.any { it != "/child" })
        generate("/child")
        assertEquals(16L, directoryStats(ctx, child).toList().last().bytes)
    }

    @Test fun cancelledSiblingRefreshDoesNotRevokeCompletedAncestorCoverageForUntouchedBranches() = runBlocking {
        dirs["/"] = listOf("child", "sibling", "root.txt")
        dirs["/sibling"] = listOf("saved.txt")
        dirs["/child"] = listOf("old.txt", "done")
        dirs["/child/done"] = listOf("saved.txt")
        files["/child/done/saved.txt"] = "saved"
        files["/sibling/saved.txt"] = "saved"
        generate()
        val child = XFile(scheme, "/child", true)
        val sibling = XFile(scheme, "/sibling", true)
        val observer = checkNotNull(FileIndexes.observations(ctx, "properties")(child))
        val done = XFile(scheme, "/child/done", true)
        observer.entry(child, fs.resolve("/child/old.txt"))
        observer.entry(child, done)
        observer.listed(child, com.twig.core.ListingState.PARTIAL, 200)
        observer.entry(done, fs.resolve("/child/done/saved.txt"))
        observer.listed(done, com.twig.core.ListingState.COMPLETE, 200)
        observer.finished(IndexAttempt.CANCELLED)
        assertEquals(IndexScanState.INTERRUPTED, candidate().scanState)
        assertNull(FileIndexes.runtime(ctx).openRead(root()))
        assertNull(FileIndexes.runtime(ctx).openRead(child))
        assertNull("A cancelled refresh must not promote its completed descendants", FileIndexes.runtime(ctx).openRead(done))
        fake.listed.clear()
        val stats = directoryStats(ctx, sibling).toList().last()
        assertEquals(5L, stats.bytes)
        assertTrue("An untouched sibling retains completed ancestor coverage", stats.indexes.isNotEmpty())
        val usage = readUsage(ctx, sibling, TreemapScanner(ctx.cacheDir))
        try { assertNotNull(usage.indexed) } finally { usage.indexed?.close() }
        assertTrue(searchFiles(ctx, sibling, "*").toList().filterIsInstance<FileSearchEvent.Source>().any { it.selection != null })
        assertEquals(setOf("/sibling"), fake.listed.toSet())
    }

    private suspend fun verifyPartialCoverageRebuildsWholeRoot(operation: String) {
        dirs.clear(); files.clear()
        dirs.putAll(mapOf("/" to listOf("group", "sibling", "top.txt"),
            "/group" to listOf("cached", "live"), "/group/cached" to listOf("deep"),
            "/group/cached/deep" to listOf("saved.txt"), "/group/live" to listOf("nested"),
            "/group/live/nested" to listOf("fresh.txt"), "/sibling" to listOf("nested"),
            "/sibling/nested" to listOf("other.txt")))
        files.putAll(mapOf("/top.txt" to "a", "/group/cached/deep/saved.txt" to "bb",
            "/group/live/nested/fresh.txt" to "ccc", "/sibling/nested/other.txt" to "dddd"))
        generate("/group/cached")
        fake.listed.clear()
        when (operation) {
            "properties" -> assertEquals(10L, directoryStats(ctx, root()).toList().last().bytes)
            "usage" -> assertEquals(10L, readUsage(ctx, root(), TreemapScanner(ctx.cacheDir)).also { it.indexed?.close() }.root.size)
            "search" -> {
                val events = search()
                assertFalse(events.contains(FileSearchEvent.Failed))
                assertTrue(hits(events).containsAll(files.keys))
            }
        }
        assertTrue("Previously cached descendants must be scanned again", "/group/cached/deep" in fake.listed)
        assertEquals(setOf("/"), completedTasks())
        assertEquals(10L, checkNotNull(FileIndexes.runtime(ctx).openRead(root())).use { it.totals().knownBytes })
        assertEquals(5L, checkNotNull(FileIndexes.runtime(ctx).openRead(XFile(scheme, "/group", true))).use { it.totals().knownBytes })

    }

    @Test fun partialPropertiesRebuildsWholeRoot() = runBlocking { verifyPartialCoverageRebuildsWholeRoot("properties") }
    @Test fun partialUsageRebuildsWholeRoot() = runBlocking { verifyPartialCoverageRebuildsWholeRoot("usage") }
    @Test fun partialSearchRebuildsWholeRoot() = runBlocking { verifyPartialCoverageRebuildsWholeRoot("search") }

    private suspend fun verifyStoppedScanDoesNotPromoteDescendants(outcome: IndexAttempt) {
        dirs["/"] = listOf("done", "unfinished")
        dirs["/done"] = listOf("nested")
        dirs["/done/nested"] = listOf("saved.txt")
        dirs["/unfinished"] = listOf("old.txt")
        files["/done/nested/saved.txt"] = "saved"
        files["/unfinished/old.txt"] = "old"
        generate()
        val observer = checkNotNull(FileIndexes.observations(ctx, "properties")(root()))
        val done = fs.resolve("/done"); val nested = fs.resolve("/done/nested")
        observer.entry(root(), done)
        observer.entry(root(), fs.resolve("/unfinished"))
        observer.listed(root(), com.twig.core.ListingState.COMPLETE, 100)
        observer.entry(done, nested)
        observer.listed(done, com.twig.core.ListingState.COMPLETE, 100)
        observer.entry(nested, fs.resolve("/done/nested/saved.txt"))
        observer.listed(nested, com.twig.core.ListingState.COMPLETE, 100)
        observer.finished(outcome)
        assertTrue(completedTasks().isEmpty())
        assertNull(FileIndexes.runtime(ctx).openRead(root()))
        assertNull(FileIndexes.runtime(ctx).openRead(XFile(scheme, "/unfinished", true)))
        assertNull(FileIndexes.runtime(ctx).openRead(done))
    }

    @Test fun cancelledScanDoesNotPromoteCompletedDescendants() = runBlocking {
        verifyStoppedScanDoesNotPromoteDescendants(IndexAttempt.CANCELLED)
    }
    @Test fun limitedScanDoesNotPromoteCompletedDescendants() = runBlocking {
        verifyStoppedScanDoesNotPromoteDescendants(IndexAttempt.LIMITED)
    }

    @Test fun cancelledParentRebuildDoesNotCreateBranchTasks() = runBlocking {
        dirs.clear(); files.clear()
        dirs.putAll(mapOf("/" to listOf("cached", "finished", "unfinished"),
            "/cached" to emptyList(), "/finished" to listOf("saved.txt"),
            "/unfinished" to listOf("done", "queued"),
            "/unfinished/done" to emptyList(), "/unfinished/queued" to emptyList()))
        files["/finished/saved.txt"] = "saved"
        generate("/cached")
        val observer = checkNotNull(FileIndexes.observations(ctx, "properties")(root()))
        fun listed(path: String) {
            val directory = fs.resolve(path)
            fs.list(directory).forEach { observer.entry(directory, it) }
            observer.listed(directory, com.twig.core.ListingState.COMPLETE, 100)
        }
        listed("/")
        listed("/finished")
        listed("/unfinished")
        listed("/unfinished/done")
        observer.finished(IndexAttempt.CANCELLED)
        assertTrue(completedTasks("/cached").isEmpty())
        assertNull(FileIndexes.runtime(ctx).openRead(fs.resolve("/finished")))
        assertNull(FileIndexes.runtime(ctx).openRead(fs.resolve("/unfinished/done")))
    }

    @Test fun allConsumersReuseCoverageFromAParentTask() = runBlocking {
        generate()
        files["/child/old.txt"] = "external change"
        val child = fs.resolve("/child")
        fake.listed.clear()
        assertEquals(2L, directoryStats(ctx, child).toList().last().bytes)
        readUsage(ctx, child, TreemapScanner(ctx.cacheDir)).let { result ->
            try { assertEquals(2L, result.root.size); assertNotNull(result.indexed) }
            finally { result.indexed?.close() }
        }
        val events = searchFiles(ctx, child, "*").toList()
        assertEquals(setOf("/child/old.txt"), hits(events))
        assertTrue(events.filterIsInstance<FileSearchEvent.Source>().all { it.selection != null })
        assertFalse(fake.listed.any { it.startsWith("/child/") })
    }

    @Test fun successfulLiveScanRecordsOnlyItsRoot() = runBlocking {
        directoryStats(ctx, root(), forceLive = true).toList()
        assertEquals(setOf("/"), completedTasks())
    }

    @Test fun completedRootRemainsReusableWhenCancellationArrivesAfterItsLastListing() {
        val observer = checkNotNull(FileIndexes.observations(ctx, "search")(root()))
        observer.entry(root(), fs.resolve("/root.txt"))
        observer.listed(root(), com.twig.core.ListingState.COMPLETE, 100)
        observer.finished(IndexAttempt.CANCELLED)
        assertEquals(setOf("/"), completedTasks())
    }

    @Test fun searchResultLimitDoesNotPromoteCompletedDescendants() = runBlocking {
        dirs["/"] = listOf("done", "flood")
        dirs["/done"] = listOf("saved.txt")
        files["/done/saved.txt"] = "saved"
        dirs["/flood"] = (0..5100).map { "file-$it.txt" }
        dirs.getValue("/flood").forEach { files["/flood/$it"] = "x" }
        val events = search()
        assertFalse(events.contains(FileSearchEvent.Failed))
        assertEquals(5000, events.filterIsInstance<FileSearchEvent.Hit>().size)
        assertTrue(events.filterIsInstance<FileSearchEvent.Finished>().single().truncated)
        assertTrue(completedTasks().isEmpty())
        assertNull(FileIndexes.runtime(ctx).openRead(XFile(scheme, "/flood", true)))
    }
    @Test fun partialTasksAreNeverReusedEvenWhenExplicitlySelected() = runBlocking {
        val observer=FileIndexes.observations(ctx,"generate")(root())!!
        val child=fs.resolve("/child")
        observer.entry(root(),child)
        observer.listed(root(),com.twig.core.ListingState.PARTIAL,100)
        observer.finished(IndexAttempt.LIMITED)
        val partial=FileIndexes.candidate(ctx,root())!!
        assertNull(FileIndexes.runtime(ctx).openRead(root(),partial))
        val events=search()
        assertTrue("/child/old.txt" in hits(events))
        assertTrue(events.filterIsInstance<FileSearchEvent.Source>().all { it.selection==null })
    }
    @Test fun searchReusesCompleteIndexesAndVerifiesHitParents() = runBlocking {
        generate()
        fake.listed.clear()
        val events=search()
        assertEquals(setOf("/child","/child/old.txt","/root.txt"),hits(events))
        assertEquals(1, fake.listed.count { it == "/child" })
        assertTrue(events.filterIsInstance<FileSearchEvent.Source>().any { it.selection!=null })
    }
    @Test fun unindexedParentsRefreshCompleteChildIndexes() = runBlocking {
        generate("/child")
        files["/child/old.txt"]="external change"
        val stat=directoryStats(ctx,root()).toList().last()
        assertEquals(16L,stat.bytes)
        assertEquals(setOf("/"), completedTasks())
        val events=search()
        assertTrue("/child/old.txt" in hits(events))
        assertTrue(events.filterIsInstance<FileSearchEvent.Source>().any { it.selection!=null })
    }
    @Test fun disablingPropertiesIndexDoesNotDisableUsageIndex() = runBlocking {
        generate()
        files["/child/old.txt"]="external change"
        com.twig.app.index.ScanExclusionSettings.setPropertiesUseIndex(ctx,false)
        assertTrue(com.twig.app.index.ScanExclusionSettings.usageUseIndex(ctx))
        assertEquals(16L,directoryStats(ctx,root()).toList().last().bytes)
    }
    @Test fun searchExcludesDirectoriesInBothLiveAndIndexedReads() = runBlocking {
        generate()
        com.twig.app.index.ScanExclusionSettings.saveDirectory(ctx,root(),"/","child")
        assertFalse(hits(search()).any { it.startsWith("/child") })
        assertFalse(hits(search(live=true)).any { it.startsWith("/child") })
    }
    @Test fun actualPropertiesIgnoreExclusionsButRecordingRespectsThem() = runBlocking {
        com.twig.app.index.ScanExclusionSettings.saveDirectory(ctx,root(),"/","child")
        assertEquals(3L,directoryStats(ctx,root(),forceLive=true).toList().last().bytes)
        assertEquals(1L,FileIndexes.runtime(ctx).openRead(root())!!.use { it.totals().knownBytes })
    }
    @Test fun inheritedDirectorySettingsApplyWhenScanningAChildDirectly() = runBlocking {
        com.twig.app.index.ScanExclusionSettings.saveDirectory(ctx,root(),"/","old*")
        assertEquals(2L,generate("/child").bytes) // Ordinary files are never filtered.
        val config=com.twig.app.index.ScanExclusionSettings.load(ctx,root())
        assertEquals("old*",config.directories["/"])
    }
    @Test fun aCompletedDirectoryInsideAnUnfinishedTaskIsNotReusable() = runBlocking {
        val observer=FileIndexes.observations(ctx,"generate")(root())!!
        val child=fs.resolve("/child")
        observer.entry(root(),child)
        observer.entry(child,fs.resolve("/child/old.txt"))
        observer.listed(child,com.twig.core.ListingState.COMPLETE,100)
        observer.listed(root(),com.twig.core.ListingState.PARTIAL,100)
        observer.finished(IndexAttempt.LIMITED)
        assertNull(FileIndexes.runtime(ctx).openRead(child))
    }
    @Test fun actualUsageIgnoresExclusionsWhileItsIndexRespectsThem() {
        com.twig.app.index.ScanExclusionSettings.saveDirectory(ctx,root(),"/","child")
        val result=readUsage(ctx,root(),TreemapScanner(ctx.cacheDir),forceLive=true)
        assertEquals(3L,result.root.size)
        assertTrue(result.root.children!!.any { it.name=="child" })
        assertEquals(1L,FileIndexes.runtime(ctx).openRead(root())!!.use { it.totals().knownBytes })
    }

}
