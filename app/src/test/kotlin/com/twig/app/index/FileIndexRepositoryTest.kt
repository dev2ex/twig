package com.twig.app.index

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
class FileIndexRepositoryTest {
    private lateinit var context: Context
    private lateinit var store: FileIndexStore
    private lateinit var repo: FileIndexRepository
    private var clock = 1000L
    private val source = FileIndexSource.of("test", "account", "/", "ordinary")
    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        File(context.noBackupFilesDir, "file-index").deleteRecursively()
        store = FileIndexStore(context, 64L * 1024 * 1024) { clock++ }; repo = store.open(source)
    }
    @After fun cleanup() { store.close() }
    private fun dir(path: String) = IndexEntry(path, path, path.substringAfterLast('/').ifEmpty { "/" }, IndexKind.DIRECTORY)
    private fun file(path: String, size: Long? = 10, time: Long? = 20) = IndexEntry(path, path, path.substringAfterLast('/'), IndexKind.FILE, size, time)
    private fun scan(root: String = "/", entries: List<IndexEntry> = listOf(file("/one")), time: Long = 100) {
        repo.begin(dir(root), "test")!!.use { writer ->
            assertTrue(writer.listing(root, entries, coveredMs = time)); assertTrue("${writer.failure}", writer.finish())
        }
    }
    private fun reader(key: String = "/") = repo.acquire(repo.candidates(key).single())!!
    private fun totals(key: String = "/") = reader(key).use { it.totals() }
    private fun count(sql: String) = repo.db.rawQuery(sql, null).use { it.moveToFirst(); it.getLong(0) }
    private fun directoryId(path: String) = repo.db.rawQuery("SELECT id FROM index_directories WHERE path=?", arrayOf(path)).use { it.moveToFirst(); it.getLong(0) }
    private fun tree() {
        repo.begin(dir("/"), "test")!!.use { w ->
            assertTrue(w.listing("/", listOf(dir("/child"), file("/outside", 3)), coveredMs = 100))
            assertTrue(w.listing("/child", listOf(dir("/child/deep"), file("/child/inside", 5)), coveredMs = 110))
            assertTrue(w.listing("/child/deep", listOf(file("/child/deep/nested", 7)), coveredMs = 120))
            assertTrue(w.finish())
        }
    }
    private fun alias(path: String, target: String) = dir(path).copy(targetPath=target)

    @Test fun managementShowsEveryExplicitRecordAlongsideTheSourceRoot() {
        scan("/a",listOf(file("/a/one",3)))
        scan("/b",listOf(file("/b/two",5)))
        assertEquals(listOf("/a","/b"),repo.browse(null).map { it.entry.path })
        assertTrue(repo.browse(null).all { it.indexedMs != null })
        tree()
        scan("/independent",listOf(file("/independent/item")))
        assertEquals(listOf("/","/independent"),repo.browse(null).map { it.entry.path })
        val children=repo.browse("/")
        val child=children.single { it.entry.path=="/child" }
        assertEquals(2L,child.totals!!.files)
        assertEquals(1L,child.totals!!.directories)
        assertEquals(12L,child.totals!!.knownBytes)
        assertNull(child.indexedMs)
        assertEquals(20L,children.single { it.entry.path=="/outside" }.entry.mtimeMs)
    }

    @Test fun managementReadsIncompleteRecordsAndRelocatesAliasChildren() {
        tree()
        repo.begin(dir("/unfinished"),"test")!!.use { w ->
            w.observe("/unfinished",file("/unfinished/partial",9))
            w.finish(IndexAttempt.LIMITED)
        }
        assertTrue(repo.browse(null).all { it.indexedMs != null })
        assertEquals(listOf("/unfinished/partial"),repo.browse("/unfinished").map { it.entry.path })
        repo.begin(dir("/links"),"test")!!.use { w ->
            w.listing("/links",listOf(alias("/links/child","/child")),coveredMs=100)
            w.finish()
        }
        assertEquals(setOf("/links/child/deep","/links/child/inside"),repo.browse("/links/child").map { it.entry.path }.toSet())
    }

    @Test fun forgettingScopeStopsWritersAndDeletesOnlyItsStoredFacts() {
        tree()
        scan("/child2",listOf(file("/child2/retained")))
        val writer=repo.begin(dir("/child"),"generate")!!
        writer.observe("/child",file("/child/buffered"))
        repo.forget("/child")
        assertFalse(writer.observe("/child",file("/child/reappeared")))
        assertEquals(0L,count("SELECT COUNT(*) FROM index_directories WHERE path='/child' OR path LIKE '/child/%'"))
        assertEquals(0L,count("SELECT COUNT(*) FROM index_entries WHERE name IN ('inside','nested','buffered','reappeared')"))
        assertEquals(listOf("/child2/retained"),repo.browse("/child2").map { it.entry.path })
        assertTrue(repo.candidates("/").single().knownChanged)
    }

    @Test fun forgettingCanonicalDataDetachesAliasesWithoutDanglingForeignKeys() {
        tree()
        repo.begin(dir("/links"),"test")!!.use { w ->
            w.listing("/links",listOf(alias("/links/child","/child")),coveredMs=100)
            w.finish()
        }
        repo.forget("/child")
        assertTrue(repo.browse("/links/child").isEmpty())
        assertFalse(repo.db.rawQuery("PRAGMA foreign_key_check",null).use { it.moveToFirst() })
    }

    @Test fun managementSearchReadsFragmentsAndHonorsPathBoundaries() {
        scan("/a",listOf(file("/a/song.mp3")))
        scan("/ab",listOf(file("/ab/song.mp3")))
        val found=ArrayList<String>()
        repo.searchStored("/","%mp3%",{}) { found += it.path; true }
        assertEquals(setOf("/a/song.mp3","/ab/song.mp3"),found.toSet())
        found.clear()
        repo.searchStored("/a","%mp3%",{}) { found += it.path; true }
        assertEquals(listOf("/a/song.mp3"),found)
    }

    @Test fun bufferedSmallDirectoriesCommitTogetherAndPublishExactTotals() {
        repo.begin(dir("/"), "generate")!!.use { w ->
            w.bufferedListings = true; w.clockNanos = { 0L }
            val before = repo.candidates("/").single().revision
            assertTrue(w.listing("/", (0 until 100).map { dir("/d$it") }, coveredMs = 100))
            repeat(100) { assertTrue(w.listing("/d$it", listOf(file("/d$it/item", 2)), coveredMs = 100)) }
            assertEquals("Buffered traversal must not hold a database transaction", false, repo.db.inTransaction())
            assertEquals(0L, count("SELECT COUNT(*) FROM index_entries"))
            assertTrue("${w.failure}", w.finish())
            assertEquals(100L, totals().files)
            assertEquals(200L, totals().knownBytes)
            assertTrue("Small directories must share transactions", repo.candidates("/").single().revision - before < 10)
        }
    }

    @Test fun bufferedEventsFlushWhenTheirAgeReachesTheTimeBound() {
        repo.begin(dir("/"), "generate")!!.use { w ->
            var nanos = 0L
            w.bufferedListings = true; w.clockNanos = { nanos }
            assertTrue(w.observe("/", file("/one")))
            assertEquals(0L, count("SELECT COUNT(*) FROM index_entries"))
            nanos = 60_000_000L
            assertTrue(w.observe("/", file("/two")))
            assertEquals(2L, count("SELECT COUNT(*) FROM index_entries"))
            assertFalse(repo.db.inTransaction())
            assertTrue(w.finish(IndexAttempt.CANCELLED))
            assertEquals(IndexScanState.INTERRUPTED, repo.candidates("/").single().scanState)
        }
    }

    @Test fun bufferedCancellationPreservesCompletedListingsWithoutPromotingDescendants() {
        repo.begin(dir("/"), "properties")!!.use { w ->
            w.bufferedListings = true; w.retainCompletedRoot = true; w.clockNanos = { 0L }
            assertTrue(w.listing("/", listOf(dir("/done"), dir("/unfinished")), coveredMs = 100))
            assertTrue(w.listing("/done", listOf(file("/done/item", 2)), coveredMs = 100))
            assertTrue(w.observe("/unfinished", file("/unfinished/partial", 3)))
            assertTrue(w.finish(IndexAttempt.CANCELLED))
        }
        assertEquals(2L, count("SELECT COUNT(*) FROM index_entries"))
        assertEquals(IndexScanState.COMPLETE, repo.candidates("/done").single().scanState)
        assertEquals(IndexScanState.INTERRUPTED, repo.candidates("/unfinished").single().scanState)
        assertTrue(repo.completedTaskRoots().isEmpty())
    }

    @Test fun failedBufferedBatchRollsBackItsEntriesAndNeverPublishesOldCoverage() {
        scan()
        repo.begin(dir("/"), "properties")!!.use { w ->
            w.bufferedListings = true; w.retainCompletedRoot = true; w.clockNanos = { 0L }
            assertTrue(w.observe("/", file("/new")))
            assertTrue(w.observe("/", file("/wrong/parent")))
            assertFalse(w.finish())
        }
        assertEquals(0L, count("SELECT COUNT(*) FROM index_entries WHERE name='new'"))
        assertEquals(IndexScanState.INTERRUPTED, repo.candidates("/").single().scanState)
        assertTrue(repo.completedTaskRoots().isEmpty())
    }

    @Test fun completeParentRebuildRemovesAllDescendantRecordsButKeepsIndexedData() {
        val children = listOf("/a/complete", "/a/cancelled", "/a/failed", "/a/deep/nested")
        for ((index, path) in children.withIndex()) repo.begin(dir(path), "old")!!.use { w ->
            assertTrue(w.listing(path, listOf(file("$path/item", 1)), coveredMs = 100))
            assertTrue(w.finish(when (index) { 1 -> IndexAttempt.CANCELLED; 2 -> IndexAttempt.FAILED; else -> IndexAttempt.COMPLETE }))
        }
        scan("/ab/child", listOf(file("/ab/child/item", 1)))
        scan("/outside", listOf(file("/outside/item", 1)))
        repo.begin(dir("/a"), "generate")!!.use { w ->
            assertTrue(w.listing("/a", listOf(dir("/a/complete"), dir("/a/cancelled"), dir("/a/failed"),
                dir("/a/deep"), alias("/a/view", "/outside")), coveredMs = 200))
            assertTrue(w.listing("/a/deep", listOf(dir("/a/deep/nested")), coveredMs = 200))
            for (path in children + "/outside") assertTrue(w.listing(path, listOf(file("$path/item", 2)), coveredMs = 200))
            assertTrue("${w.failure}", w.finish())
        }
        val records = repo.db.rawQuery("SELECT d.path FROM index_records r JOIN index_directories d ON d.id=r.directory_id", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }
        assertEquals(setOf("/a", "/ab/child", "/outside"), records)
        assertEquals(6L, count("SELECT COUNT(*) FROM index_entries"))
        assertEquals(2L, totals("/a/deep/nested").knownBytes)
        assertEquals(2L, totals("/a/view").knownBytes)
    }

    @Test fun incompleteParentRebuildsKeepDescendantRecords() {
        for (outcome in listOf(IndexAttempt.CANCELLED, IndexAttempt.FAILED, IndexAttempt.LIMITED)) {
            val parent = "/case-${outcome.name}"
            val child = "$parent/child"
            scan(child, listOf(file("$child/item", 1)))
            repo.begin(dir(parent), "generate")!!.use { w ->
                assertTrue(w.listing(parent, listOf(dir(child)), coveredMs = 200))
                assertTrue(w.listing(child, listOf(file("$child/item", 2)), coveredMs = 200))
                assertTrue(w.finish(outcome))
            }
            assertEquals(1L, count("SELECT COUNT(*) FROM index_records WHERE directory_id=${directoryId(child)}"))
        }
    }

    @Test fun wholeSystemRebuildKeepsOnlyItsOwnTaskRecord() {
        scan("/child/deep", listOf(file("/child/deep/nested", 1)))
        tree()
        assertEquals(1L, count("SELECT COUNT(*) FROM index_records"))
        assertEquals(directoryId("/"), count("SELECT directory_id FROM index_records"))
        assertEquals(3L, count("SELECT COUNT(*) FROM index_entries"))
    }

    @Test fun parentThatBorrowsAnActiveChildDoesNotConsolidateItsTaskRecords() {
        repo.begin(dir("/a/child"), "child")!!.use { child ->
            repo.begin(dir("/a"), "generate")!!.use { parent ->
                assertTrue(parent.listing("/a", listOf(dir("/a/child")), coveredMs = 100))
                assertTrue(parent.finish())
                assertTrue(child.listing("/a/child", listOf(file("/a/child/item")), coveredMs = 100))
                assertTrue(child.finish())
            }
        }
        assertEquals(2L, count("SELECT COUNT(*) FROM index_records"))
    }

    @Test fun freshParentScanClearsInheritedInvalidationsAndConsolidatesRecords() {
        tree()
        scan("/child/deep", listOf(file("/child/deep/nested", 7)))
        scan("/untouched", listOf(file("/untouched/item", 3)))
        repo.markChanged()
        tree()
        for (path in listOf("/", "/child", "/child/deep")) {
            assertFalse("Fresh coverage must clear old descendant invalidation: $path", repo.candidates(path).single().knownChanged)
        }
        assertTrue("Unvisited detached coverage must retain its invalidation", repo.candidates("/untouched").single().knownChanged)
        assertEquals(1L, count("SELECT COUNT(*) FROM index_records"))
    }

    @Test fun sourceChangesDuringTraversalStillInvalidateFreshListings() {
        repo.begin(dir("/fresh"), "generate")!!.use { w ->
            assertTrue(w.listing("/fresh", listOf(dir("/fresh/child")), coveredMs = 100))
            repo.markChanged()
            assertTrue(w.listing("/fresh/child", listOf(file("/fresh/child/item")), coveredMs = 101))
            assertTrue(w.finish())
        }
        assertTrue(repo.candidates("/fresh").single().knownChanged)
        assertTrue(repo.candidates("/fresh/child").single().knownChanged)
    }

    @Test fun aliasesStoreOneCopyAndResolveSearchThroughTheSelectedEntry() {
        repo.begin(dir("/"),"aliases")!!.use { w ->
            assertTrue(w.listing("/",listOf(dir("/actual"),alias("/view","/actual")),coveredMs=100))
            assertTrue(w.listing("/actual",listOf(file("/actual/item",7)),coveredMs=100))
            val finished = w.finish()
            assertTrue("${w.failure}", finished)
        }
        assertEquals(1L,count("SELECT COUNT(*) FROM index_entries"))
        assertEquals(directoryId("/actual"),count("SELECT target_id FROM index_directories WHERE path='/view'"))
        assertEquals(7L,totals().knownBytes)
        assertEquals(1L,totals().files)
        assertEquals(7L,totals("/view").knownBytes)
        val names=ArrayList<String>()
        reader("/view").use { it.forEach { e,_,_,_ -> names+=e.path } }
        assertEquals(listOf("/view/item"),names)
        names.clear()
        reader().use { it.forEach { e,_,_,_ -> if(e.kind==IndexKind.FILE) names+=e.path } }
        assertEquals(1,names.size)
        reader().use { r ->
            var bytes=0L
            r.directories("/",{}) { bytes+=it.totals.knownBytes }
            assertEquals(r.totals().knownBytes,bytes)
        }
    }

    @Test fun nestedMountAliasesResolveThroughTheFinalTargetForDetailsAndSearch() {
        repo.begin(dir("/"), "nested-aliases")!!.use { w ->
            w.listing("/", listOf(dir("/data"), dir("/data_mirror")), coveredMs = 100)
            w.listing("/data", listOf(dir("/data/user"), dir("/data/data")), coveredMs = 100)
            w.listing("/data/data", listOf(dir("/data/data/app")), coveredMs = 100)
            w.listing("/data/data/app", listOf(file("/data/data/app/item", 51)), coveredMs = 100)
            w.listing("/data/user", listOf(alias("/data/user/0", "/data/data")), coveredMs = 100)
            w.listing("/data_mirror", listOf(alias("/data_mirror/null", "/data/user")), coveredMs = 100)
            assertTrue("${w.failure}", w.finish())
        }
        val logical = "/data_mirror/null/0"
        assertEquals("/data/data", repo.contentPath(logical))
        assertEquals("/data/data/app", repo.contentPath("$logical/app"))
        reader("/data_mirror").use { read ->
            assertEquals(51L, read.directory(logical).totals.knownBytes)
            val children = ArrayList<IndexDirectory>()
            read.directories(logical, {}) { children += it }
            assertEquals(listOf("$logical/app"), children.map { it.entry.path })
            assertEquals(51L, children.single().totals.knownBytes)
            val leaves = ArrayList<IndexEntry>()
            read.children("$logical/app", 2000, {}) { leaves += it }
            assertEquals(listOf("$logical/app/item"), leaves.map { it.path })
            val hits = ArrayList<String>()
            read.forEach { entry, _, _, _ -> hits += entry.path }
            assertTrue("$logical/app/item" in hits)
        }
    }

    @Test fun aliasFirstAndTargetFirstUseTheSameScanRecordAndWriterScope() {
        repo.begin(alias("/view","/actual"),"alias-first")!!.use { w ->
            assertNull(repo.begin(dir("/actual"),"duplicate"))
            assertTrue(w.listing("/actual",listOf(file("/actual/item",7)),coveredMs=100))
            assertTrue(w.finish())
        }
        val record=directoryId("/actual")
        assertEquals(record,count("SELECT directory_id FROM index_records"))
        scan("/actual",listOf(file("/actual/item",9)))
        assertEquals(1L,count("SELECT COUNT(*) FROM index_records"))
        assertEquals(9L,totals("/view").knownBytes)
        assertEquals(1L,count("SELECT COUNT(*) FROM index_entries"))
    }

    @Test fun externalAliasTargetsContributeToParentTotalsAndKeepLogicalChildPaths() {
        repo.begin(dir("/storage"),"external")!!.use { w ->
            assertTrue(w.listing("/storage",listOf(alias("/storage/emulated","/data/media")),coveredMs=100))
            assertNull(repo.begin(dir("/data/media"),"already-owned"))
            assertTrue(w.listing("/data/media",listOf(dir("/data/media/0")),coveredMs=100))
            assertTrue(w.listing("/data/media/0",listOf(file("/data/media/0/item",11)),coveredMs=100))
            assertTrue("${w.failure}",w.finish())
        }
        assertEquals(11L,totals("/storage").knownBytes)
        val paths=ArrayList<String>()
        reader("/storage").use { it.forEach { e,_,_,_ -> paths+=e.path } }
        assertEquals(setOf("/storage/emulated","/storage/emulated/0","/storage/emulated/0/item"),paths.toSet())
        assertEquals(11L,totals("/storage/emulated/0").knownBytes)
    }

    @Test fun removingAnAliasNeverDeletesItsTargetAndCyclesDoNotMultiplyTotals() {
        scan("/actual",listOf(file("/actual/item",7)))
        repo.begin(dir("/"),"aliases",setOf("/actual"))!!.use { w ->
            w.listing("/",listOf(dir("/actual"),alias("/view","/actual")),coveredMs=100)
            w.finish()
        }
        repo.begin(dir("/"),"remove-alias",setOf("/actual"))!!.use { w ->
            w.listing("/",listOf(dir("/actual")),coveredMs=200); w.finish()
        }
        assertEquals(7L,totals("/actual").knownBytes)
        repo.begin(dir("/actual"),"cycle")!!.use { w ->
            assertTrue(w.listing("/actual",listOf(file("/actual/item",7),alias("/actual/back","/actual")),coveredMs=300))
            assertTrue(w.finish())
        }
        assertEquals(7L,totals("/actual").knownBytes)
        assertEquals(1L,totals("/actual").files)
    }

    @Test fun aParentWaitsForAnAlreadyRunningExternalAliasTarget() {
        val target=repo.begin(dir("/data/media"),"target")!!
        val parent=repo.begin(dir("/storage"),"parent")!!
        try {
            assertTrue(parent.listing("/storage",listOf(alias("/storage/emulated","/data/media")),coveredMs=100))
            assertTrue(parent.listing("/data/media",listOf(file("/data/media/stale",99)),coveredMs=100))
            assertTrue(parent.finish())
            assertEquals(IndexAttempt.RUNNING,repo.candidates("/storage").single().lastAttempt)
            assertTrue(repo.scanning("/storage"))
            assertTrue(target.listing("/data/media",listOf(file("/data/media/fresh",7)),coveredMs=200))
            assertTrue(target.finish())
            assertEquals(IndexAttempt.COMPLETE,repo.candidates("/storage").single().lastAttempt)
            assertEquals(7L,totals("/storage").knownBytes)
            assertEquals(0L,count("SELECT COUNT(*) FROM index_entries WHERE name='stale'"))
        } finally { parent.close(); target.close() }
    }

    @Test fun aLaterParentBorrowsTargetsClaimedThroughAnExternalAlias() {
        val aliasWriter=repo.begin(dir("/storage"),"view")!!
        assertTrue(aliasWriter.listing("/storage",listOf(alias("/storage/emulated","/data/media")),coveredMs=100))
        val parent=repo.begin(dir("/data"),"parent")!!
        try {
            assertTrue(parent.listing("/data",listOf(dir("/data/media")),coveredMs=100))
            assertTrue(parent.listing("/data/media",listOf(file("/data/media/stale",99)),coveredMs=100))
            assertTrue(parent.finish())
            assertEquals(IndexAttempt.RUNNING,repo.candidates("/data").single().lastAttempt)
            assertTrue(aliasWriter.listing("/data/media",listOf(file("/data/media/fresh",7)),coveredMs=200))
            assertTrue(aliasWriter.finish())
            assertEquals(7L,totals("/data").knownBytes)
            assertEquals(7L,totals("/storage").knownBytes)
        } finally { parent.close(); aliasWriter.close() }
    }

    @Test fun changedExternalTargetsKeepTheirContainingAliasScopeKnownChanged() {
        scan("/target",listOf(file("/target/item",7)))
        repo.markChanged()
        repo.begin(dir("/views"),"reuse-changed",setOf("/target"))!!.use { w ->
            assertTrue(w.listing("/views",listOf(alias("/views/alias","/target")),coveredMs=200))
            assertTrue(w.finish())
        }
        assertTrue(repo.candidates("/views").single().knownChanged)
    }

    @Test fun parentExclusionsKeepIndependentVolumeIndexesReusableAndOutOfRootQueries() {
        scan("/media",listOf(file("/media/private-item",7)))
        repo.begin(dir("/"),"root")!!.use { w ->
            assertTrue(w.listing("/",listOf(dir("/media").copy(excludedFromParent=true),
                alias("/view","/media").copy(excludedFromParent=true),file("/system-file",3)),coveredMs=200))
            assertTrue(w.finish())
        }
        assertEquals(IndexScanState.COMPLETE,repo.candidates("/").single().scanState)
        assertEquals(3L,totals().knownBytes)
        assertEquals(1L, count("SELECT COUNT(*) FROM index_records WHERE directory_id=${directoryId("/media")}"))
        assertEquals(7L,totals("/media").knownBytes)
        val paths=ArrayList<String>()
        reader().use { r ->
            r.forEach { entry,_,_,_ -> paths+=entry.path }
            r.directories("/",{}) { fail("Excluded volume must not be a root usage tile") }
        }
        assertEquals(listOf("/system-file"),paths)
        scan("/media",listOf(file("/media/new-item",11)))
        assertEquals(11L,totals("/media").knownBytes)
        assertEquals(3L,totals().knownBytes)
    }

    @Test fun parentRebuildPreservesRuleExcludedTasksAndTheirDescendants() {
        scan("/a/skip", listOf(file("/a/skip/old", 7)))
        scan("/a/skip/deep", listOf(file("/a/skip/deep/old", 11)))
        scan("/a/skip-more", listOf(file("/a/skip-more/old", 13)))
        scan("/a/keep", listOf(file("/a/keep/old", 3)))
        repo.begin(dir("/a"), "generate")!!.use { w ->
            w.listing("/a", listOf(dir("/a/skip").copy(excludedByRules = true), dir("/a/keep")), coveredMs = 200)
            w.listing("/a/keep", listOf(file("/a/keep/new", 5)), coveredMs = 200)
            assertTrue(w.finish())
        }
        val records = repo.db.rawQuery("SELECT d.path FROM index_records r JOIN index_directories d ON d.id=r.directory_id", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }
        assertEquals(setOf("/a", "/a/skip", "/a/skip/deep"), records)
        assertEquals(5L, totals("/a").knownBytes)
        assertEquals(11L, totals("/a/skip/deep").knownBytes)
    }

    @Test fun taskCoverageStopsAtExcludedEdgesAndUnknownParentRelationships() {
        tree()
        scan("/detached", listOf(file("/detached/old", 3)))
        // A directory can remain complete from an older task, without its own task record.
        repo.db.execSQL("DELETE FROM index_records WHERE directory_id=?", arrayOf(directoryId("/detached")))
        assertFalse(repo.hasCompletedTaskCovering("/detached"))
        assertTrue(repo.hasCompletedTaskCovering("/child/deep"))
        repo.db.execSQL("UPDATE index_directories SET rules_excluded=1 WHERE path='/child'")
        assertFalse(repo.hasCompletedTaskCovering("/child/deep"))
        repo.db.execSQL("UPDATE index_directories SET rules_excluded=0,excluded_from_parent=1 WHERE path='/child'")
        assertFalse(repo.hasCompletedTaskCovering("/child/deep"))
        scan("/child", listOf(dir("/child/deep")))
        scan("/child/deep", listOf(file("/child/deep/new", 5)))
        assertTrue("A selected independent scope ignores its incoming exclusion edge", repo.hasCompletedTaskCovering("/child/deep"))
    }

    @Test fun rootRefreshDeletesUnrecordedExcludedContentsAndRetainsOnlyTheDirectoryStub() {
        tree()
        repo.begin(dir("/"), "generate")!!.use { w ->
            assertTrue(w.listing("/", listOf(dir("/child").copy(excludedFromParent = true), file("/outside", 9)), coveredMs = 200))
            assertTrue(w.finish())
        }
        assertEquals(1L, count("SELECT COUNT(*) FROM index_entries"))
        assertEquals(0L, count("SELECT COUNT(*) FROM index_directories WHERE path='/child/deep'"))
        assertEquals(IndexScanState.UNVISITED, repo.candidates("/child").single().scanState)
        assertFalse(repo.hasCompletedTaskCovering("/child"))
        assertEquals(9L, totals().knownBytes)
        assertTrue(repo.hasCompletedTaskCovering("/"))
    }

    @Test fun excludedCleanupKeepsRecordedDescendantsAndClearsUnrecordedSpinesAndSiblings() {
        tree()
        scan("/child/deep/kept", listOf(file("/child/deep/kept/inside", 11)))
        repo.begin(dir("/child/deep/failed"), "failed")!!.use { w ->
            w.listing("/child/deep/failed", listOf(file("/child/deep/failed/partial", 13)), coveredMs = 100)
            assertTrue(w.finish(IndexAttempt.FAILED))
        }
        repo.begin(dir("/"), "generate")!!.use { w ->
            w.listing("/", listOf(dir("/child").copy(excludedByRules = true)), coveredMs = 200)
            assertTrue(w.finish())
        }
        assertEquals(2L, count("SELECT COUNT(*) FROM index_entries"))
        assertEquals(11L, totals("/child/deep/kept").knownBytes)
        assertEquals(IndexAttempt.FAILED, repo.candidates("/child/deep/failed").single().lastAttempt)
        assertEquals(IndexScanState.UNVISITED, repo.candidates("/child/deep").single().scanState)
        assertTrue(repo.hasCompletedTaskCovering("/child/deep/kept"))
        assertFalse(repo.hasCompletedTaskCovering("/child/deep"))
        assertEquals(3L, count("SELECT COUNT(*) FROM index_records"))
        assertEquals(0L, totals().knownBytes)
    }

    @Test fun partialParentListingsDoNotPurgeExcludedContents() {
        tree()
        repo.begin(dir("/"), "generate")!!.use { w ->
            w.listing("/", listOf(dir("/child").copy(excludedByRules = true)), IndexListing.PARTIAL, coveredMs = 200)
            assertTrue(w.finish(IndexAttempt.CANCELLED))
        }
        assertEquals(3L, count("SELECT COUNT(*) FROM index_entries"))
    }

    @Test fun excludedCleanupKeepsExternalRecordedAliasContentsButNotUnrecordedAliasContents() {
        tree()
        repo.begin(dir("/view"), "independent")!!.use { w ->
            w.listing("/view", listOf(alias("/view/child", "/child")), coveredMs = 100)
            w.listing("/child", listOf(file("/child/inside", 17)), coveredMs = 100)
            assertTrue(w.finish())
        }
        repo.begin(dir("/"), "generate", setOf("/view"))!!.use { w ->
            w.listing("/", listOf(dir("/child").copy(excludedByRules = true), dir("/view").copy(excludedByRules = true)), coveredMs = 200)
            assertTrue(w.finish())
        }
        assertEquals(17L, totals("/child").knownBytes)
        assertEquals(17L, totals("/view").knownBytes)
        repo.db.execSQL("DELETE FROM index_records WHERE directory_id=?", arrayOf(directoryId("/view")))
        repo.begin(dir("/"), "generate")!!.use { w ->
            w.listing("/", listOf(dir("/child").copy(excludedByRules = true), dir("/view").copy(excludedByRules = true)), coveredMs = 300)
            assertTrue(w.finish())
        }
        assertEquals(0L, count("SELECT COUNT(*) FROM index_entries"))
        assertFalse(repo.hasCompletedTaskCovering("/child"))
    }

    @Test fun refreshingRootDoesNotInheritDirtyExcludedStorageThroughItsAncestors() {
        repo.begin(dir("/"), "old")!!.use { w ->
            w.listing("/", listOf(dir("/data")), coveredMs = 100)
            w.listing("/data", listOf(dir("/data/media"), file("/data/item", 3)), coveredMs = 100)
            w.listing("/data/media", listOf(file("/data/media/private", 7)), coveredMs = 100)
            assertTrue(w.finish())
        }
        scan("/data/media", listOf(file("/data/media/private", 7)))
        scan("/data/media/deep", listOf(file("/data/media/deep/private", 11)))
        repo.markChanged()
        repo.begin(dir("/"), "generate")!!.use { w ->
            w.listing("/", listOf(dir("/data")), coveredMs = 200)
            w.listing("/data", listOf(dir("/data/media").copy(excludedFromParent = true),
                file("/data/item", 5)), coveredMs = 200)
            assertTrue(w.finish())
        }
        assertFalse(repo.candidates("/").single().knownChanged)
        assertEquals(5L, totals().knownBytes)
        assertTrue("Excluded storage still requires a fresh independent scan", repo.candidates("/data/media").single().knownChanged)
        assertTrue("Full data scope still includes its dirty storage", repo.candidates("/data").single().knownChanged)
        assertEquals(3L, count("SELECT COUNT(*) FROM index_records"))
        store.close(); store = FileIndexStore(context, 64L * 1024 * 1024) { clock++ }; repo = store.open(source)
        assertFalse(repo.candidates("/").single().knownChanged)
        assertEquals(5L, totals().knownBytes)
    }

    @Test fun schemaStoresOnlyThreeTablesAndNoFilePathsOrVersions() {
        tree()
        repo.db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'index_%'", null).use {
            val tables = buildSet { while(it.moveToNext()) add(it.getString(0)) }
            assertEquals(setOf("index_directories", "index_entries", "index_records"), tables)
        }
        repo.db.rawQuery("PRAGMA table_info(index_entries)", null).use {
            val columns = buildSet { while(it.moveToNext()) add(it.getString(1)) }
            assertFalse(columns.any { name -> name in setOf("path", "entry_key", "parent_key", "born_rev", "dead_rev") })
        }
        assertEquals(3, count("SELECT COUNT(*) FROM index_entries").toInt())
    }
    @Test fun directoryIdsRemainStableAndRecordsUpdateInPlace() {
        scan(); val id = directoryId("/")
        scan(entries = listOf(file("/new", 7)))
        assertEquals(id, directoryId("/")); assertEquals(1L, count("SELECT COUNT(*) FROM index_records"))
        assertEquals(7L, totals().knownBytes)
        val names = ArrayList<String>(); reader().use { it.forEach { e,_,_,_ -> names += e.path } }
        assertEquals(listOf("/new"), names)
    }
    @Test fun independentlyScannedChildAttachesToParentWithoutLosingItsContents() {
        scan("/child", listOf(file("/child/inside", 7)))
        val id = directoryId("/child")
        assertTrue(repo.candidates("/").isEmpty())
        repo.begin(dir("/"), "parent", setOf("/child"))!!.use {
            it.listing("/", listOf(dir("/child")), coveredMs = 200); it.finish()
        }
        assertEquals(id, directoryId("/child")); assertEquals(7L, totals().knownBytes)
        assertEquals(IndexScanState.COMPLETE, repo.candidates("/").single().scanState)
    }
    @Test fun sameDirectoryAndParentFirstChildrenReceiveNoDatabaseWriter() {
        repo.begin(dir("/"), "parent")!!.use { parent ->
            assertNull(repo.begin(dir("/"), "same")); assertNull(repo.begin(dir("/child"), "child"))
            parent.listing("/", listOf(file("/a", 3)), coveredMs = 100); parent.finish()
        }
        assertEquals(1L, count("SELECT COUNT(*) FROM index_records")); assertEquals(3L, totals().knownBytes)
    }
    @Test fun childFirstParentBorrowsTheEntireChildScopeAndWaitsForIt() {
        val child = repo.begin(dir("/child"), "child")!!
        val parent = repo.begin(dir("/"), "parent")!!
        try {
            assertTrue(child.listing("/child", listOf(file("/child/fresh", 9)), coveredMs = 100))
            assertTrue(parent.listing("/", listOf(dir("/child"), file("/outside", 3)), coveredMs = 101))
            assertTrue(parent.listing("/child", listOf(file("/child/stale", 99)), coveredMs = 102))
            parent.finish()
            assertEquals(IndexAttempt.RUNNING, repo.candidates("/").single().lastAttempt)
            child.finish()
            assertEquals(12L, totals().knownBytes)
            assertEquals(IndexAttempt.COMPLETE, repo.candidates("/").single().lastAttempt)
            assertEquals(1L, count("SELECT COUNT(*) FROM index_entries WHERE name='fresh'"))
            assertEquals(0L, count("SELECT COUNT(*) FROM index_entries WHERE name='stale'"))
        } finally { child.close(); parent.close() }
    }
    @Test fun childCancellationDoesNotMakeTheBorrowingParentComplete() {
        val child = repo.begin(dir("/child"), "child")!!
        repo.begin(dir("/"), "parent")!!.use { parent ->
            parent.listing("/", listOf(dir("/child")), coveredMs = 100); parent.finish()
        }
        child.close()
        assertEquals(IndexAttempt.LIMITED, repo.candidates("/").single().lastAttempt)
        assertEquals(IndexScanState.INTERRUPTED, repo.candidates("/").single().scanState)
    }
    @Test fun unrelatedDirectoriesCanInterleaveDirectoryCommits() {
        val a = repo.begin(dir("/a"), "a")!!; val b = repo.begin(dir("/b"), "b")!!
        try {
            a.listing("/a", listOf(file("/a/one", 2)), coveredMs = 100)
            b.listing("/b", listOf(file("/b/two", 3)), coveredMs = 101)
            b.finish(); a.finish()
            assertEquals(2L, totals("/a").knownBytes); assertEquals(3L, totals("/b").knownBytes)
        } finally { a.close(); b.close() }
    }
    @Test fun skippedCompletedChildrenDoNotPreventASeparateChildRefresh() {
        scan("/child", listOf(file("/child/old", 2)))
        repo.begin(dir("/"), "skip-child", setOf("/child"))!!.use { parent ->
            scan("/child", listOf(file("/child/new", 8)))
            parent.listing("/", listOf(dir("/child")), coveredMs = 200); parent.finish()
        }
        assertEquals(8L, totals().knownBytes)
    }
    @Test fun aLaterRefreshOfAnExcludedChildCannotBeDeletedByTheOlderParent() {
        scan("/child",listOf(file("/child/old",2)))
        repo.begin(dir("/"),"initial-parent",setOf("/child"))!!.use {
            it.listing("/",listOf(dir("/child")),coveredMs=100); it.finish()
        }
        repo.begin(dir("/"),"parent",setOf("/child"))!!.use { parent ->
            scan("/child",listOf(file("/child/new",8)))
            parent.listing("/",emptyList(),coveredMs=200); parent.finish()
        }
        assertEquals(8L,totals("/child").knownBytes)
        assertEquals(IndexAttempt.LIMITED,repo.candidates("/").single().lastAttempt)
    }
    @Test fun separateWorkerThreadsCanWriteUnrelatedScopesWithoutWaitingForScanCompletion() {
        val pool=java.util.concurrent.Executors.newFixedThreadPool(2)
        val bothStarted=java.util.concurrent.CyclicBarrier(2)
        try {
            val tasks=(1..2).map { n -> pool.submit<Boolean> {
                val path="/scope$n"
                val writer=repo.begin(dir(path),"parallel")!!
                writer.use {
                    bothStarted.await(10,java.util.concurrent.TimeUnit.SECONDS)
                    it.listing(path,(1..1000).map { i -> file("$path/f$i",n.toLong()) },coveredMs=200) && it.finish()
                }
            } }
            tasks.forEach { assertTrue(it.get(20,java.util.concurrent.TimeUnit.SECONDS)) }
            assertEquals(1000L,totals("/scope1").knownBytes)
            assertEquals(2000L,totals("/scope2").knownBytes)
        } finally { pool.shutdownNow() }
    }
    @Test fun parentDeletionCannotEraseAnEarlierChildWriter() {
        tree()
        val child = repo.begin(dir("/child"), "child")!!
        repo.begin(dir("/"), "parent")!!.use { parent ->
            parent.listing("/", emptyList(), coveredMs = 200); parent.finish()
        }
        child.listing("/child", listOf(file("/child/fresh", 11)), coveredMs = 300); child.finish()
        assertEquals(11L, totals("/child").knownBytes)
        assertEquals(IndexAttempt.LIMITED, repo.candidates("/").single().lastAttempt)
    }
    @Test fun completedDirectoryCommitsSurviveCancellationButUnfinishedListingsNeverDeleteOldChildren() {
        tree()
        repo.begin(dir("/"), "partial")!!.use { writer ->
            writer.listing("/", listOf(dir("/child"), file("/outside", 4)), coveredMs = 200)
            writer.listing("/child", listOf(file("/child/new", 7)), state = IndexListing.PARTIAL, coveredMs = 201)
            writer.finish(IndexAttempt.CANCELLED)
        }
        assertEquals(4L, reader().use { it.directory().directBytes })
        assertEquals(1L, count("SELECT COUNT(*) FROM index_entries WHERE name='inside'"))
        assertEquals(IndexScanState.INTERRUPTED, repo.candidates("/").single().scanState)
    }
    @Test fun unreadableChildrenAreExcludedAndNotConfusedWithAnEmptyListing() {
        tree()
        repo.begin(dir("/child"), "denied")!!.use { w -> w.listed("/child", IndexListing.UNREADABLE, 200); w.finish(IndexAttempt.FAILED) }
        assertEquals(3L, totals().knownBytes); assertEquals(1L, totals().skippedDirectories)
        assertEquals(1L, count("SELECT COUNT(*) FROM index_entries WHERE name='inside'"))
        assertTrue(repo.candidates("/child").isEmpty())
    }
    @Test fun readersInvalidateOnUpdatesWithoutRetainingOldRows() {
        tree(); reader().use { read ->
            scan("/child", listOf(file("/child/new", 11)))
            assertTrue(runCatching { read.totals() }.exceptionOrNull() is IndexChangedException)
            assertEquals(14L, totals().knownBytes)
        }
        assertEquals(2L, count("SELECT COUNT(*) FROM index_entries"))
    }
    @Test fun aWriteDuringResultDeliveryInvalidatesTheReaderBeforeItCanReportSuccess() {
        scan()
        reader().use { read ->
            val error=runCatching { read.forEach { _,_,_,_ -> scan(entries=listOf(file("/new",7))) } }.exceptionOrNull()
            assertTrue(error is IndexChangedException)
        }
    }
    @Test fun directoryAndFileKindChangesCleanUpDescendants() {
        tree(); scan(entries = listOf(file("/child", 23)))
        assertEquals(IndexTotals(1,0,23,0,0,IndexScanState.COMPLETE), totals())
        repo.begin(dir("/"), "restore")!!.use { w ->
            w.listing("/", listOf(dir("/child")), coveredMs = 200)
            w.listing("/child", listOf(file("/child/new", 31)), coveredMs = 201); w.finish()
        }
        assertEquals(31L, totals().knownBytes); assertEquals(1L, count("SELECT COUNT(*) FROM index_entries"))
    }
    @Test fun sourceIdentitySeparatesAccountsAndAccessContexts() {
        assertNotEquals(source, FileIndexSource.of("test", "other", "/", "ordinary"))
        assertNotEquals(source, FileIndexSource.of("test", "account", "/", "elevated"))
    }
    @Test fun filtersResultLimitsAndDisplayNamesRetainRealFilePaths() {
        val display = file("/known", 5, 30).copy(name = "Shown name")
        scan(entries = listOf(file("/zero", 0), display, file("/unknown", null)))
        reader().use { r ->
            val hits = ArrayList<IndexEntry>(); r.forEach(IndexFilter(minBytes=1, minMtimeMs=25)) { e,_,_,_ -> hits += e }
            assertEquals(listOf(display), hits)
            assertTrue(r.forEach(limit=1) { _,_,_,_ -> })
            assertTrue(runCatching { r.forEach(checkpoint={ throw java.util.concurrent.CancellationException() }) { _,_,_,_ -> } }.isFailure)
        }
    }
    @Test fun missingSizesSpecialFilesAndEmptyDirectoriesHaveAccurateSummaries() {
        repo.begin(dir("/"), "mixed")!!.use { w ->
            w.listing("/", listOf(file("/zero",0), file("/unknown",null), file("/known",3),
                file("/special").copy(kind=IndexKind.SPECIAL), dir("/empty")), coveredMs=100)
            w.listing("/empty", emptyList(), coveredMs=101); w.finish()
        }
        assertEquals(IndexTotals(3,1,3,1,1,IndexScanState.COMPLETE), totals())
    }
    @Test fun processRestartMarksUnfinishedDirectoriesAndRecordsInterrupted() {
        tree(); val pending = repo.begin(dir("/"), "interrupted")!!
        repo.abandon(pending); store.close(); store=FileIndexStore(context,64L*1024*1024) { clock++ }; repo=store.open(source)
        assertEquals(IndexAttempt.INTERRUPTED, repo.candidates("/").single().lastAttempt)
        assertEquals(IndexScanState.INTERRUPTED, repo.candidates("/").single().scanState)
    }
    @Test fun clearDisablesOldProducersAndAllowsANewWriter() {
        tree(); val old=repo.begin(dir("/"), "old")!!; repo.clear()
        scan(entries=listOf(file("/new", 3)))
        old.listing("/",listOf(file("/stale",99)),coveredMs=100); old.finish()
        assertEquals(3L, totals().knownBytes)
    }
    @Test fun directoryRefreshUpdatesAncestorsWithoutUpdatingTheirListingTime() {
        tree(); val before=repo.candidates("/").single().coveredMs
        scan("/child",listOf(file("/child/new",17)),200)
        assertEquals(20L,totals().knownBytes); assertEquals(before,repo.candidates("/").single().coveredMs)
    }
    @Test fun failedBatchRollsBackThatBatchAndMarksTheTaskFailed() {
        scan(); val w=repo.begin(dir("/"),"failure")!!
        repo.db.execSQL("CREATE TEMP TRIGGER fail_insert BEFORE INSERT ON index_entries BEGIN SELECT RAISE(FAIL,'disk failure'); END")
        try { assertFalse(w.listing("/",listOf(file("/new",99)),coveredMs=200)) }
        finally { repo.db.execSQL("DROP TRIGGER fail_insert"); w.close() }
        assertEquals(1L,count("SELECT COUNT(*) FROM index_entries WHERE name='one'"))
        assertEquals(IndexAttempt.FAILED,repo.candidates("/").single().lastAttempt)
    }
    @Test fun duplicateListingsAndUnobservedParentsFailTheWriter() {
        repo.begin(dir("/"),"invalid")!!.use { w ->
            w.listing("/",emptyList(),coveredMs=100); assertFalse(w.listing("/",emptyList(),coveredMs=100))
        }
        repo.begin(dir("/"),"invalid")!!.use { w -> assertFalse(w.listing("/missing",emptyList(),coveredMs=100)) }
    }
    @Test fun manualDatabaseDeletionRecreatesTheConnectionAfterOwnersDrain() {
        tree(); val held=reader(); assertTrue(repo.file.delete()); assertNull(store.openExisting(source))
        assertTrue(repo.retired)
        assertTrue(runCatching { store.open(source) }.isFailure)
        held.close(); repo=store.open(source); scan(entries=listOf(file("/new",23)))
        assertEquals(23L,totals().knownBytes)
    }
    @Test fun manualDatabaseDeletionWithoutOwnersRebuildsImmediately() {
        tree(); val previous=repo; assertTrue(repo.file.delete()); repo=store.open(source)
        assertNotSame(previous,repo); scan(); assertEquals(10L,totals().knownBytes)
    }
    @Test fun retirementWaitsForWritersAndReaders() {
        tree(); val held=reader(); val w=repo.begin(dir("/child"),"child")!!
        store.remove(source); assertNull(repo.begin(dir("/other"),"other")); w.close()
        assertTrue(repo.file.exists()); held.close(); assertFalse(repo.file.exists())
    }
    @Test fun startupDoesNotReuseACompleteLookingRootWithAnInterruptedTask() {
        tree()
        repo.db.execSQL("UPDATE index_records SET state=?,traversal_done=0 WHERE directory_id=?",
            arrayOf(IndexAttempt.RUNNING.ordinal,directoryId("/")))
        store.close(); store=FileIndexStore(context,64L*1024*1024) { clock++ }; repo=store.open(source)
        assertEquals(IndexAttempt.INTERRUPTED,repo.candidates("/").single().lastAttempt)
        assertEquals(IndexScanState.INTERRUPTED,repo.candidates("/").single().scanState)
    }
    @Test fun oldCacheLayoutsAreDiscardedRatherThanMigrated() {
        scan(); repo.db.version=3; store.close()
        store=FileIndexStore(context,64L*1024*1024) { clock++ }; repo=store.open(source)
        assertTrue(repo.candidates("/").isEmpty())
        assertEquals(0L,count("SELECT COUNT(*) FROM index_entries"))
        assertEquals(3L,count("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name LIKE 'index_%'"))
    }
    @Test fun budgetFailureLeavesAnInterruptedListingAndPreservesUnseenOldFiles() {
        scan(); store.close(); store=FileIndexStore(context,512L*1024) { clock++ }; repo=store.open(source)
        repo.begin(dir("/"),"budget")!!.use { w ->
            val entries=(1..5000).asSequence().map { file("/$it-"+"x".repeat(1000)) }.asIterable()
            assertFalse(w.listing("/",entries,coveredMs=200))
            assertNotNull(w.failure)
        }
        assertEquals(1L,count("SELECT COUNT(*) FROM index_entries WHERE name='one'"))
        assertNotEquals(IndexScanState.COMPLETE,repo.candidates("/").single().scanState)
    }
    @Test fun repeatedInvalidationsSkipDirtyRowsButStillInvalidateReadersAndWriters() {
        tree()
        repo.markChanged()
        repo.begin(dir("/"), "refresh")!!.use { writer ->
            reader().use { stale ->
                // Pin the primary SQLite connection so total_changes measures the writes below.
                repo.db.transaction {
                    val before = count("SELECT total_changes()")
                    repo.markChanged()
                    assertEquals(before, count("SELECT total_changes()"))
                }
                try { stale.totals(); fail("Every mutation must invalidate an existing reader") }
                catch (_: IndexChangedException) { }
            }
            assertTrue(writer.listing("/", listOf(file("/fresh", 5)), coveredMs = 200))
            assertTrue(writer.finish())
        }
        assertTrue("Mutation during a writer must survive publication", repo.candidates("/").single().knownChanged)
        scan()
        assertFalse(repo.candidates("/").single().knownChanged)
        repo.markChanged()
        assertTrue("Freshly scanned rows must be invalidated again", repo.candidates("/").single().knownChanged)
        assertEquals(1L, count("SELECT COUNT(*) FROM index_entries WHERE known_changed=1"))
    }

    @Test fun mutationsRemainKnownUntilAFullSuccessfulRefresh() {
        scan(); repo.markChanged(); assertTrue(repo.candidates("/").single().knownChanged)
        scan(); assertFalse(repo.candidates("/").single().knownChanged)
    }
    @Test fun directoryAndFileLookupsUseIntegerParentIndexes() {
        tree()
        val plan=repo.db.rawQuery("EXPLAIN QUERY PLAN ${searchChildrenSql()}",arrayOf("/","/")).use {
            buildList { while(it.moveToNext()) add(it.getString(3)) }
        }
        assertTrue(plan.toString(),plan.any { it.contains("directory_id=?") })
        assertTrue(plan.toString(),plan.any { it.contains("parent_id=?") })
    }
}
