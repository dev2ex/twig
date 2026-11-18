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
    private val source = FileIndexSource.of("test", "account", "opaque-root", "ordinary")
    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        File(context.noBackupFilesDir, "file-index").deleteRecursively()
        store = FileIndexStore(context, 64L * 1024 * 1024) { clock++ }
        repo = store.open(source)
    }
    @After fun cleanup() { store.close() }
    private fun dir(key: String) = IndexEntry(key, key, key, IndexKind.DIRECTORY)
    private fun file(key: String, size: Long? = 10, time: Long? = 20) = IndexEntry(key, key, key, IndexKind.FILE, size, time)
    private fun scan(root: String = "root", entries: List<IndexEntry> = listOf(file("one")), time: Long = 100) {
        repo.begin(dir(root), "test")!!.use { w ->
            assertTrue(w.listing(root, entries, coveredMs = time)); assertTrue(w.finish())
        }
    }
    private fun reader(key: String = "root") = repo.acquire(repo.candidates(key).single())!!
    private fun totals(key: String = "root") = reader(key).use { it.totals() }
    private fun count(sql: String) = repo.db.rawQuery(sql, null).use { it.moveToFirst(); it.getLong(0) }
    private fun tree() {
        repo.begin(dir("root"), "test")!!.use { w ->
            w.listing("root", listOf(dir("child"), file("outside", 3)), coveredMs = 100)
            w.listing("child", listOf(dir("deep"), file("inside", 5)), coveredMs = 110)
            w.listing("deep", listOf(file("nested", 7)), coveredMs = 120)
            assertTrue(w.finish())
        }
    }
    @Test fun sourceIdentitySeparatesAccountsRootsAndAccessContexts() {
        assertEquals(source, FileIndexSource.of("test", "account", "opaque-root", "ordinary"))
        assertNotEquals(source, FileIndexSource.of("test", "other", "opaque-root", "ordinary"))
        assertNotEquals(source, FileIndexSource.of("test", "account", "different", "ordinary"))
        assertNotEquals(source, FileIndexSource.of("test", "account", "opaque-root", "elevated"))
        assertNotEquals(FileIndexSource.of("a", "bc", "", "d"), FileIndexSource.of("ab", "c", "", "d"))
    }
    @Test fun missingSizesAndUnsupportedLeavesDoNotBlockCompletedTotals() {
        scan(entries = emptyList())
        assertEquals(IndexTotals(0,0,0,0,0,IndexScanState.COMPLETE), totals())
        scan(entries = listOf(file("zero", 0), file("unknown", null), file("known", 3),
            IndexEntry("special", "special", "special", IndexKind.SPECIAL)))
        assertEquals(IndexScanState.COMPLETE, repo.candidates("root").single().scanState)
        assertEquals(3L, totals().files); assertEquals(3L, totals().knownBytes)
        assertEquals(1L, totals().unknownSizeFiles); assertEquals(1L, totals().unsupportedEntries)
        assertTrue(totals().exact)
        assertEquals(1, repo.candidates("root", requireExactSizes = true).size)
    }
    @Test fun subtreeUpdateChangesAncestorTotalsAndSearchWithoutDuplicatingCurrentRows() {
        tree()
        assertEquals(15L, totals().knownBytes)
        val parentTime = repo.candidates("root").single().coveredMs
        scan("child", listOf(file("new", 11)), time = 500)
        assertEquals(IndexTotals(2,1,14,0,0,IndexScanState.COMPLETE), totals())
        assertEquals(11L, totals("child").knownBytes)
        assertTrue(repo.candidates("deep").isEmpty())
        assertEquals(parentTime, repo.candidates("root").single().coveredMs)
        assertEquals(500L, repo.candidates("child").single().coveredMs)
        val found = ArrayList<String>()
        reader().use { it.forEach { e, _, _, _ -> found += e.key } }
        assertEquals(setOf("child", "outside", "new"), found.toSet())
        assertEquals(4L, count("SELECT COUNT(*) FROM index_entries"))
        assertEquals(1, repo.candidates("child").size)
    }
    @Test fun independentlyScannedChildConnectsToParentWithoutLosingItsSubtree() {
        scan("child", listOf(file("inside", 7)))
        assertTrue(repo.candidates("root").isEmpty())
        repo.begin(dir("root"), "limited")!!.use { w ->
            w.listing("root", listOf(dir("child")), coveredMs = 200)
            w.finish(IndexAttempt.LIMITED)
        }
        assertEquals(7L, totals().knownBytes)
        assertEquals(7L, totals("child").knownBytes)
        assertEquals(IndexScanState.INTERRUPTED, repo.candidates("root").single().scanState)
        assertEquals(3L, count("SELECT COUNT(*) FROM index_entries"))
    }
    @Test fun partialChildUpdatesAncestorsWithoutPretendingTheyWereScanned() {
        repo.begin(dir("root"), "test")!!.use { w ->
            w.listing("root", listOf(dir("child")), coveredMs = 100)
            w.finish()
        }
        assertEquals(IndexScanState.INTERRUPTED, repo.candidates("root").single().scanState)
        scan("child", listOf(file("inside", 8)), 200)
        assertEquals(8L, totals().knownBytes)
        assertEquals(IndexScanState.COMPLETE, repo.candidates("root").single().scanState)
        assertEquals(100L, repo.candidates("root").single().coveredMs)
    }
    @Test fun unreadableChildrenAreRecordedAndExcludedWhileRootFailuresPublishNothing() {
        repo.begin(dir("root"), "test")!!.use { w ->
            w.listing("root", listOf(dir("denied"), file("known", 3)), coveredMs = 100)
            w.listed("denied", IndexListing.UNREADABLE, 110)
            assertTrue(w.finish())
        }
        assertEquals(IndexTotals(1,1,3,0,0,IndexScanState.COMPLETE,1), totals())
        assertTrue(repo.candidates("denied").isEmpty())
        repo.begin(dir("failed"), "test")!!.use { w -> w.listed("failed", IndexListing.UNREADABLE, 200); w.finish() }
        assertTrue(repo.candidates("failed").isEmpty())
    }
    @Test fun interruptedOrFailedRefreshPreservesCompleteVisibleData() {
        tree()
        val old = repo.candidates("root").single().revision
        for (outcome in listOf(IndexAttempt.CANCELLED, IndexAttempt.FAILED, IndexAttempt.LIMITED)) {
            repo.begin(dir("root"), "refresh")!!.use { w ->
                w.listing("root", listOf(file("replacement", 999)), coveredMs = 300)
                assertTrue(w.finish(outcome))
            }
            assertEquals(old, repo.candidates("root").single().revision)
            assertEquals(15L, totals().knownBytes)
            assertEquals(outcome, repo.candidates("root").single().lastAttempt)
        }
    }
    @Test fun newerChildWinsOverAnOlderParentScanIncludingOldDeletionObservations() {
        tree()
        repo.begin(dir("root"), "older-parent")!!.use { parent ->
            parent.listing("root", listOf(dir("child"), file("outside", 4)), coveredMs = 200)
            parent.listing("child", listOf(file("stale", 999)), coveredMs = 201)
            scan("child", listOf(file("fresh", 20)), 300)
            assertTrue(parent.finish())
        }
        assertEquals(24L, totals().knownBytes)
        assertEquals(20L, totals("child").knownBytes)
        repo.begin(dir("root"), "older-deletion")!!.use { parent ->
            parent.listing("root", emptyList(), coveredMs = 400)
            scan("child", listOf(file("fresher", 30)), 500)
            assertTrue(parent.finish())
        }
        assertEquals(30L, totals().knownBytes)
        assertEquals(30L, totals("child").knownBytes)
    }
    @Test fun olderChildCannotResurrectASubtreeDeletedByANewerParent() {
        tree()
        repo.begin(dir("child"), "old-child")!!.use { child ->
            child.listing("child", listOf(file("stale", 999)), coveredMs = 200)
            scan(entries = listOf(file("outside", 4)), time = 300)
            assertTrue(child.finish())
        }
        assertTrue(repo.candidates("child").isEmpty())
        assertEquals(4L, totals().knownBytes)
    }
    @Test fun readerRevisionKeepsOldTotalsAndUnloadedDetailsUntilClose() {
        tree()
        val snapshot = reader()
        val revision = snapshot.candidate.revision
        scan("child", listOf(file("fresh", 11)), 500)
        assertEquals(15L, snapshot.totals().knownBytes)
        val names = ArrayList<String>()
        snapshot.children("child", 2000, {}) { names += it.key }
        assertEquals(listOf("inside"), names)
        assertEquals(14L, totals().knownBytes)
        assertTrue(count("SELECT COUNT(*) FROM index_entries WHERE dead_rev IS NOT NULL") > 0)
        snapshot.close()
        assertEquals(0L, count("SELECT COUNT(*) FROM index_entries WHERE dead_rev IS NOT NULL"))
        assertTrue(repo.acquire(snapshot.candidate) == null)
        assertTrue(repo.candidates("root").single().revision > revision)
    }
    @Test fun entryKindChangesPreservePinnedRowsAndReplaceCurrentSummaries() {
        tree()
        reader().use { before ->
            scan(entries = listOf(file("child", 23)))
            assertEquals(IndexTotals(1,0,23,0,0,IndexScanState.COMPLETE), totals())
            assertEquals(15L, before.totals().knownBytes)
            val oldChildren = ArrayList<String>()
            before.children("child", 2000, {}) { oldChildren += it.key }
            assertEquals(listOf("inside"), oldChildren)
            reader().use { fileVersion ->
                repo.begin(dir("root"), "restore-directory")!!.use { writer ->
                    assertTrue(writer.listing("root", listOf(dir("child")), coveredMs = 600))
                    assertTrue(writer.listing("child", listOf(file("fresh", 31)), coveredMs = 601))
                    assertTrue(writer.finish())
                }
                assertEquals(IndexTotals(1,1,31,0,0,IndexScanState.COMPLETE), totals())
                val entries = ArrayList<IndexEntry>()
                fileVersion.forEach { entry, _, _, _ -> entries += entry }
                assertEquals(listOf(file("child", 23)), entries)
            }
        }
        assertEquals(3L, count("SELECT COUNT(*) FROM index_entries"))
        assertEquals(0L, count("SELECT COUNT(*) FROM index_entries WHERE dead_rev IS NOT NULL"))
    }
    @Test fun directSummaryQueriesDoNotEnumerateTheSubtreeAndNameQueriesUseParentIndexes() {
        tree()
        reader().use { r ->
            val dirs = ArrayList<IndexDirectory>()
            r.directories("root", {}) { dirs += it }
            assertEquals(1, dirs.size)
            assertEquals(12L, dirs.single().totals.knownBytes)
            val plan = repo.db.rawQuery("EXPLAIN QUERY PLAN ${searchChildrenSql()}", arrayOf(r.candidate.directoryKey, r.candidate.revision.toString(), r.candidate.revision.toString())).use { c ->
                buildList { while(c.moveToNext()) add(c.getString(3)) }
            }
            assertTrue(plan.toString(), plan.any { it.contains("parent_key=?") })
        }
    }
    @Test fun filtersAndResultLimitsPreserveUnknownMetadataAndCancellation() {
        scan(entries = listOf(file("zero",0), file("known",5,30), file("unknown",null)))
        reader().use { r ->
            val hits = ArrayList<String>()
            assertFalse(r.forEach(IndexFilter(minBytes=1,minMtimeMs=25)) { e,_,_,_ -> hits += e.key })
            assertEquals(listOf("known"),hits)
            assertTrue(r.forEach(limit=1) { _,_,_,_ -> })
            assertTrue(runCatching { r.forEach(checkpoint={ throw java.util.concurrent.CancellationException() }) { _,_,_,_ -> } }.isFailure)
        }
    }
    @Test fun processRestartDiscardsStagingAndPreservesTheSharedTree() {
        tree()
        val pending = repo.begin(dir("root"), "interrupted")!!
        pending.listing("root", listOf(file("staged", 999)), coveredMs = 300)
        // Simulate death after committed staging without invoking a producer completion.
        repo.abandon(pending)
        store.close()
        store = FileIndexStore(context,64L*1024*1024) { clock++ }; repo=store.open(source)
        assertEquals(15L,totals().knownBytes)
        assertEquals(IndexAttempt.INTERRUPTED,repo.candidates("root").single().lastAttempt)
        assertEquals(0L,count("SELECT COUNT(*) FROM index_staging"))
    }
    @Test fun sourceRetirementWaitsForReadersAndRejectsFurtherProducers() {
        tree(); val snapshot=reader()
        store.remove(source)
        assertTrue(repo.candidates("root").isEmpty())
        assertNull(repo.begin(dir("other"),"test"))
        assertEquals(15L,snapshot.totals().knownBytes)
        snapshot.close()
        assertFalse(repo.file.exists())
    }
    @Test fun deletingAnOpenDatabaseAllowsTheNextScanToCreateAFreshIndex() {
        tree()
        val previous = repo
        assertTrue(repo.file.delete())
        repo = store.open(source)
        assertNotSame(previous, repo)
        assertTrue(previous.retired)
        assertTrue(repo.candidates("root").isEmpty())
        scan(entries = listOf(file("replacement", 23)))
        assertEquals(23L, totals().knownBytes)
        assertTrue(repo.file.exists())
    }
    @Test fun checkingForDeletedRecordsDiscardsTheConnectionWithoutCreatingADatabase() {
        tree()
        assertTrue(repo.file.delete())
        assertNull(store.openExisting(source))
        assertFalse(repo.file.exists())
        repo = store.open(source)
        scan()
        assertEquals(10L, totals().knownBytes)
    }
    @Test fun deletedDatabaseRecoveryWaitsForExistingReadersToClose() {
        tree()
        val snapshot = reader()
        try {
            assertTrue(repo.file.delete())
            assertNull(store.openExisting(source))
            assertTrue(repo.retired)
            try { store.open(source); fail("A retired reader must drain before recreating the database") }
            catch (_: IllegalStateException) { }
        } finally { snapshot.close() }
        repo = store.open(source)
        scan(entries = listOf(file("replacement", 31)))
        assertEquals(31L, totals().knownBytes)
    }
    @Test fun deletedDatabaseRecoveryCannotPublishAnOldProducerIntoTheNewIndex() {
        tree()
        val pending = repo.begin(dir("root"), "old")!!
        try {
            assertTrue(repo.file.delete())
            assertNull(store.openExisting(source))
            assertTrue(repo.retired)
        } finally { pending.close() }
        repo = store.open(source)
        scan(entries = listOf(file("replacement", 41)))
        assertEquals(41L, totals().knownBytes)
    }
    @Test fun clearingDuringAProducerCannotRepublishTheClearedTree() {
        tree()
        repo.begin(dir("root"),"old")!!.use { w ->
            w.listing("root",listOf(file("stale",99)),coveredMs=300)
            repo.clear(); assertTrue(w.finish())
        }
        assertTrue(repo.candidates("root").isEmpty())
    }
    @Test fun mutationDuringScanPersistsAndConservativeInvalidationIncludesUnopenedSources() {
        repo.begin(dir("root"),"test")!!.use { w ->
            w.listing("root",listOf(file("one")),coveredMs=100); repo.markChanged(); w.finish()
        }
        assertTrue(repo.candidates("root").single().knownChanged)
        scan(); assertFalse(repo.candidates("root").single().knownChanged)
        repo.markChanged(); scan(); assertFalse(repo.candidates("root").single().knownChanged)
        store.close(); store=FileIndexStore(context,64L*1024*1024); store.markAllChanged(); repo=store.open(source)
        assertTrue(repo.candidates("root").single().knownChanged)
    }
    @Test fun storageFailureRollsBackSharedRowsAndAllAncestorSummaries() {
        tree(); val before=repo.candidates("root").single().revision
        repo.begin(dir("child"),"failure")!!.use { w ->
            w.listing("child",listOf(file("new",999)),coveredMs=300)
            repo.db.execSQL("CREATE TEMP TRIGGER fail_publish BEFORE INSERT ON index_entries BEGIN SELECT RAISE(FAIL,'disk failure'); END")
            try { assertFalse(w.finish()) } finally { repo.db.execSQL("DROP TRIGGER fail_publish") }
        }
        assertEquals(before,repo.candidates("root").single().revision)
        assertEquals(15L,totals().knownBytes)
    }
    @Test fun deepChildUpdateRecomputesEveryRecordedAncestor() {
        repo.begin(dir("root"), "deep")!!.use { writer ->
            var parent = "root"
            repeat(500) { level ->
                val child = "level-$level"
                writer.listing(parent, listOf(dir(child)), coveredMs = level.toLong())
                parent = child
            }
            writer.listing(parent, listOf(file("leaf", 7)), coveredMs = 500)
            assertTrue(writer.finish())
        }
        scan("level-499", listOf(file("replacement", 17)), 1000)
        assertEquals(17L, totals().knownBytes)
        assertEquals(500L, totals().directories)
        assertEquals(17L, totals("level-249").knownBytes)
        assertEquals(502L, count("SELECT COUNT(*) FROM index_entries"))
    }

    @Test fun exhaustedBudgetDisablesStagingWithoutReplacingVisibleData() {
        scan(); store.close()
        store = FileIndexStore(context, 512L * 1024) { clock++ }; repo = store.open(source)
        val before = repo.candidates("root").single().revision
        repo.begin(dir("root"), "budget")!!.use { writer ->
            val entries = (1..5000).asSequence().map { file("$it-" + "x".repeat(1000)) }.asIterable()
            assertFalse(writer.listing("root", entries, coveredMs = 200))
            assertNotNull(writer.failure)
        }
        assertEquals(before, repo.candidates("root").single().revision)
        assertEquals(10L, totals().knownBytes)
        assertEquals(IndexAttempt.STORAGE_LIMIT, repo.candidates("root").single().lastAttempt)
    }

    @Test fun duplicateListingsAndNonDirectoryTraversalFailWithoutChangingVisibleRows() {
        scan(); val revision=repo.candidates("root").single().revision
        repo.begin(dir("root"),"invalid")!!.use { w ->
            w.listing("root",listOf(file("leaf")),coveredMs=200)
            assertFalse(w.listing("leaf",emptyList(),coveredMs=200))
        }
        assertEquals(revision,repo.candidates("root").single().revision)
        repo.begin(dir("root"),"invalid")!!.use { w ->
            w.listing("root",emptyList(),coveredMs=200)
            assertFalse(w.listing("root",emptyList(),coveredMs=200))
        }
    }
}
