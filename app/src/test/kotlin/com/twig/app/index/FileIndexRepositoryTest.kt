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
            it.listing("/", listOf(dir("/child")), coveredMs = 200); it.reused("/child"); it.finish()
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
            parent.listing("/", listOf(dir("/child")), coveredMs = 200); parent.reused("/child"); parent.finish()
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
