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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class FileIndexRepositoryTest {
    private lateinit var context: Context
    private lateinit var store: FileIndexStore
    private lateinit var repo: FileIndexRepository
    private var clock = 1_000L
    private val source = FileIndexSource.of("test", "account", "opaque-root", "ordinary")

    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        File(context.noBackupFilesDir, "file-index").deleteRecursively()
        store = FileIndexStore(context, 64L * 1024 * 1024) { clock++ }
        repo = store.open(source)
    }

    @After fun cleanup() { store.close() }

    @Test fun conservativeInvalidationIncludesSourcesNotOpenedInTheNewStore() {
        complete()
        store.close()
        store = FileIndexStore(context, 64L * 1024 * 1024)
        store.markAllChanged()
        repo = store.open(source)
        assertTrue(repo.candidates("root").single().knownChanged)
    }

    @Test fun oldTraversalPoliciesAreNotOfferedToIndexedConsumers() {
        repo.begin(dir("root"), "old-policy", policyVersion = 1)!!.use { writer ->
            assertTrue(writer.listing("root", emptyList(), coveredMs = 100))
            assertTrue(writer.finish())
        }
        assertTrue(repo.candidates("root").isEmpty())
        complete()
        assertEquals(IndexCoverage.COMPLETE, repo.candidates("root").single().coverage)
    }

    @Test fun recursiveQueriesUseIndexedParentLookups() {
        complete()
        val candidate = repo.candidates("root").single()
        val plan = repo.db.rawQuery("EXPLAIN QUERY PLAN ${subtreeSql(candidate)} SELECT * FROM selected",
            subtreeArgs(candidate)).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(3)) }
        }
        assertTrue("Each recursive step must look up children by parent: $plan",
            plan.any { it.contains("parent_key=?") })
    }

    private fun dir(key: String) = IndexEntry(key, "path:$key", "name:$key", IndexKind.DIRECTORY)
    private fun file(key: String, size: Long? = 10L, time: Long? = 20L) =
        IndexEntry(key, "path:$key", key, IndexKind.FILE, size, time)

    private fun complete(root: String = "root", entries: List<IndexEntry> = listOf(file("one")), time: Long = 100) {
        repo.begin(dir(root), "test")!!.use { writer ->
            assertTrue(writer.listing(root, entries, coveredMs = time))
            assertTrue(writer.finish())
        }
    }

    private fun reader(key: String = "root") = repo.acquire(repo.candidates(key).first())!!
    private fun rowCount(generation: Long): Long = repo.db.rawQuery(
        "SELECT COUNT(*) FROM index_entries WHERE generation=?", arrayOf(generation.toString()),
    ).use { it.moveToFirst(); it.getLong(0) }

    @Test fun sourceIdentityIsStableOpaqueAndSeparatesAccountRootAndAccess() {
        assertEquals(source, FileIndexSource.of("test", "account", "opaque-root", "ordinary"))
        assertNotEquals(source, FileIndexSource.of("test", "another-account", "opaque-root", "ordinary"))
        assertNotEquals(source, FileIndexSource.of("test", "account", "another-root", "ordinary"))
        assertNotEquals(source, FileIndexSource.of("test", "account", "opaque-root", "elevated"))
        assertNotEquals(FileIndexSource.of("a", "bc", "", "d"), FileIndexSource.of("ab", "c", "", "d"))
        assertTrue(repo.file.canonicalPath.startsWith(File(context.noBackupFilesDir, "file-index").canonicalPath + "/"))
        assertSame(repo, store.open(source))
    }

    @Test fun completeEmptyAndMissingDirectoryAreDifferent() {
        complete(entries = emptyList())
        reader().use { assertEquals(IndexTotals(0, 0, 0, 0, 0, IndexCoverage.COMPLETE), it.totals()) }
        assertTrue(repo.candidates("missing").isEmpty())
    }

    @Test fun unknownMetadataStaysNullAndNamesRemainComplete() {
        complete(entries = listOf(file("known", 5), file("unknown", null, null),
            IndexEntry("link", "link", "link", IndexKind.SYMLINK, 500)))
        reader().use { r ->
            assertEquals(IndexTotals(2, 0, 5, 1, 0, IndexCoverage.COMPLETE), r.totals())
            assertFalse(r.totals().exact)
            val hits = ArrayList<IndexEntry>()
            assertFalse(r.forEach(filter = IndexFilter(minBytes = 1, minMtimeMs = 1)) { entry, _, _, _ -> hits += entry })
            assertEquals(listOf("known"), hits.map { it.key })
            hits.clear()
            r.forEach { entry, _, _, _ -> hits += entry }
            assertNull(hits.single { it.key == "unknown" }.sizeBytes)
        }
    }

    @Test fun partialParentCanSupplyCompleteChildWithItsOwnCoverageTime() {
        repo.begin(dir("root"), "search")!!.use { w ->
            assertTrue(w.listing("root", listOf(dir("child"), dir("denied")), coveredMs = 100))
            assertTrue(w.listing("child", listOf(file("one")), coveredMs = 110))
            assertTrue(w.listing("denied", emptyList(), IndexCoverage.UNREADABLE, coveredMs = 200))
            assertTrue(w.finish())
        }
        assertEquals(IndexCoverage.PARTIAL, repo.candidates("root").single().coverage)
        assertEquals(IndexCoverage.COMPLETE, repo.candidates("child").single().coverage)
        assertEquals(110L, repo.candidates("child").single().coveredMs)
        reader("child").use { assertEquals(10, it.totals().knownBytes) }
    }

    @Test fun cancelledFailedAndLimitedRefreshPreservePreviousCompleteGeneration() {
        complete()
        val old = repo.candidates("root").single().generation
        for (outcome in listOf(IndexAttempt.CANCELLED, IndexAttempt.FAILED, IndexAttempt.LIMITED)) {
            repo.begin(dir("root"), "update")!!.use { w ->
                w.listing("root", listOf(file("replacement")), coveredMs = 500)
                assertTrue(w.finish(outcome))
            }
            assertEquals(old, repo.candidates("root").single().generation)
            assertEquals(outcome, repo.candidates("root").single().lastAttempt)
            reader().use { assertEquals(10, it.totals().knownBytes) }
        }
        repo.begin(dir("root"), "update")!!.use { w ->
            w.listing("root", listOf(dir("unvisited")), coveredMs = 600)
            w.finish()
        }
        assertEquals(old, repo.candidates("root").single().generation)
        assertEquals(IndexAttempt.PARTIAL, repo.candidates("root").single().lastAttempt)
    }

    @Test fun newerCompleteNamesReplaceOldExactSizesWithoutResurrectingMetadata() {
        complete()
        val old = repo.candidates("root").single().generation
        complete(entries = listOf(file("one", null)), time = 200)
        assertTrue(repo.candidates("root").single().generation > old)
        reader().use { assertEquals(1L, it.totals().unknownSizeFiles) }
    }

    @Test fun overlappingScopesRankByCoverageThenDirectoryTimeAndChangedState() {
        repo.begin(dir("root"), "usage")!!.use { w ->
            w.listing("root", listOf(dir("child")), coveredMs = 1000)
            w.listing("child", listOf(file("old")), coveredMs = 100)
            w.finish()
        }
        complete("child", listOf(file("new")), 200)
        assertEquals("child", repo.candidates("child").first().rootKey)
        repo.markChanged(setOf("new"))
        assertEquals("root", repo.candidates("child").first().rootKey)
        assertTrue(repo.candidates("child").last().knownChanged)
        assertEquals(100L, repo.candidates("child").first().coveredMs)
    }

    @Test fun exactSizeSelectionCanPreferOlderCompleteMetadata() {
        repo.begin(dir("root"), "usage")!!.use { w ->
            w.listing("root", listOf(dir("child")), coveredMs = 100)
            w.listing("child", listOf(file("known")), coveredMs = 100)
            w.finish()
        }
        complete("child", listOf(file("unknown", null)), 200)
        assertEquals("child", repo.candidates("child").first().rootKey)
        assertEquals("root", repo.candidates("child", requireExactSizes = true).first().rootKey)
    }

    @Test fun mutationDuringScanIsNotClearedAtActivationAndUnrelatedScopesStayClean() {
        complete()
        complete("other", listOf(file("different")))
        repo.begin(dir("root"), "update")!!.use { w ->
            w.listing("root", listOf(file("one")), coveredMs = 200)
            repo.markChanged(setOf("root"))
            w.finish()
        }
        assertTrue(repo.candidates("root").single().knownChanged)
        assertFalse(repo.candidates("other").single().knownChanged)
        complete(time = 300)
        assertFalse(repo.candidates("root").single().knownChanged)
        repo.markChanged()
        assertTrue(repo.candidates("other").single().knownChanged)
    }

    @Test fun readerPinsOldGenerationAcrossRefreshUntilClosed() {
        complete()
        val snapshot = reader()
        val old = snapshot.candidate.generation
        complete(entries = listOf(file("new", 99)), time = 200)
        try {
            assertEquals(10, snapshot.totals().knownBytes)
            assertEquals(2, rowCount(old))
            reader().use { assertEquals(99, it.totals().knownBytes) }
        } finally { snapshot.close() }
        assertEquals(0, rowCount(old))
        assertNull(repo.acquire(snapshot.candidate))
    }

    @Test fun scopeRemovalWaitsForLeasesAndProducerAndPreventsNewReaders() {
        complete()
        val snapshot = reader()
        val writer = repo.begin(dir("root"), "update")!!
        repo.removeScope(snapshot.candidate.scopeId)
        assertTrue(repo.candidates("root").isEmpty())
        assertNull(repo.begin(dir("root"), "other"))
        assertNull(repo.acquire(snapshot.candidate))
        snapshot.close()
        writer.close()
        assertEquals(0, rowCount(snapshot.candidate.generation))
        complete()
        reader().use { assertTrue(it.totals().exact) }
    }

    @Test fun repeatedListingOrTraversalThroughSymlinkDisablesOnlyTheSink() {
        complete()
        val old = repo.candidates("root").single().generation
        repo.begin(dir("root"), "update")!!.use { w ->
            assertTrue(w.listing("root", listOf(IndexEntry("link", "link", "link", IndexKind.SYMLINK)), coveredMs = 300))
            assertFalse(w.listing("link", listOf(file("escaped")), coveredMs = 400))
            assertNotNull(w.failure)
        }
        assertEquals(old, repo.candidates("root").single().generation)
        reader().use { assertEquals(1, it.totals().files) }
        repo.begin(dir("root"), "update")!!.use { w ->
            assertTrue(w.listing("root", emptyList(), coveredMs = 300))
            assertFalse(w.listing("root", emptyList(), coveredMs = 400))
        }
    }

    @Test fun duplicateWriterIsNotQueuedAndClosingDoesNotCancelAnotherProducer() {
        repo.begin(dir("root"), "search")!!.use { w ->
            assertNull(repo.begin(dir("root"), "usage"))
            repo.begin(dir("other"), "usage")!!.close()
            assertTrue(w.listing("root", emptyList(), coveredMs = 100))
            assertTrue(w.finish())
        }
        reader().use { assertTrue(it.totals().exact) }
    }

    @Test fun opaqueParentRelationsDoNotDependOnPathsOrKeyPrefixes() {
        repo.begin(dir("content://root"), "search")!!.use { w ->
            w.listing("content://root", listOf(dir("unrelated:id")), coveredMs = 100)
            w.listing("unrelated:id", listOf(file("content://root-lookalike")), coveredMs = 110)
            w.finish()
        }
        reader("unrelated:id").use { r ->
            val found = ArrayList<String>()
            r.forEach { entry, parent, _, _ -> assertEquals("unrelated:id", parent); found += entry.key }
            assertEquals(listOf("content://root-lookalike"), found)
        }
        assertTrue(repo.candidates("content://roo").isEmpty())
    }

    @Test fun resultLimitAndCancellationDoNotAlterCoverage() {
        complete(entries = listOf(file("中文一"), file("中文二"), file("Other")))
        reader().use { r ->
            var hits = 0
            assertTrue(r.forEach(limit = 1, matchesName = { it.contains("中文") }) { _, _, _, _ -> hits++ })
            assertEquals(1, hits)
            assertFalse(r.forEach(limit = 2, matchesName = { it.contains("中文") }) { _, _, _, _ -> })
            try {
                r.forEach(checkpoint = { throw java.util.concurrent.CancellationException() }) { _, _, _, _ -> }
                fail("Cancellation must propagate")
            } catch (_: java.util.concurrent.CancellationException) { }
            assertTrue(r.totals().exact)
        }
    }

    @Test fun interruptedStagingIsPrunedOnReopenWithoutLosingActiveGeneration() {
        complete()
        val old = repo.candidates("root").single().generation
        // Simulate process death after a staging transaction committed.
        repo.db.execSQL("UPDATE index_scopes SET pending_generation=999,last_generation=999,attempt_state=?", arrayOf(IndexAttempt.RUNNING.ordinal))
        repo.db.execSQL("INSERT INTO index_entries(scope_id,generation,entry_key,path,name,kind,depth) SELECT id,999,'staged','staged','staged',0,0 FROM index_scopes")
        store.close()
        store = FileIndexStore(context, 64L * 1024 * 1024) { clock++ }
        repo = store.open(source)
        assertEquals(old, repo.candidates("root").single().generation)
        assertEquals(IndexAttempt.INTERRUPTED, repo.candidates("root").single().lastAttempt)
        assertEquals(0, rowCount(999))
        complete(time = 200)
        assertTrue(repo.candidates("root").single().generation > 999)
    }

    @Test fun boundedBatchesHandleLargeListingAndUnsupportedEntriesStayPartial() {
        complete(entries = (1..1100).map { file("file$it") } +
            IndexEntry("unknown-kind", "unknown", "unknown", IndexKind.UNSUPPORTED))
        reader().use { r ->
            assertEquals(1100, r.totals().files)
            assertEquals(IndexCoverage.PARTIAL, r.candidate.coverage)
            assertFalse(r.totals().exact)
        }
    }

    @Test fun activeReaderDoesNotHoldRepositoryMonitorWhileConsumingRows() {
        complete()
        val executor = Executors.newSingleThreadExecutor()
        reader().use { r ->
            try {
                r.forEach { _, _, _, _ ->
                    val done = CountDownLatch(1)
                    executor.submit { repo.markChanged(); done.countDown() }
                    assertTrue("Writers must progress while a reader consumes a row", done.await(5, TimeUnit.SECONDS))
                }
            } finally { executor.shutdownNow() }
        }
    }

    @Test fun storageFailurePreservesOldDataAndDoesNotEscapeProducer() {
        complete()
        val old = repo.candidates("root").single().generation
        repo.db.execSQL("CREATE TEMP TRIGGER reject_index_insert BEFORE INSERT ON index_entries BEGIN SELECT RAISE(FAIL, 'disk failure'); END")
        assertNull(repo.begin(dir("root"), "update"))
        assertEquals(old, repo.candidates("root").single().generation)
        repo.db.execSQL("DROP TRIGGER reject_index_insert")
        repo.begin(dir("root"), "update")!!.use { w ->
            repo.db.execSQL("CREATE TEMP TRIGGER reject_index_insert BEFORE INSERT ON index_entries BEGIN SELECT RAISE(FAIL, 'disk failure'); END")
            assertFalse(w.listing("root", listOf(file("new")), coveredMs = 200))
            assertNotNull(w.failure)
            assertFalse(w.finish())
            repo.db.execSQL("DROP TRIGGER reject_index_insert")
        }
        assertEquals(old, repo.candidates("root").single().generation)
    }
    @Test fun anotherStoreCannotRecoverAnActiveProducersStagingData() {
        val another = FileIndexStore(context, 64L * 1024 * 1024)
        repo.begin(dir("root"), "search")!!.use { w ->
            try {
                another.open(source)
                fail("A second store must not open the same live source")
            } catch (_: IllegalStateException) { }
            assertTrue(w.listing("root", listOf(file("one")), coveredMs = 100))
            assertTrue(w.finish())
        }
        another.close()
        reader().use { assertEquals(1, it.totals().files) }
    }

    @Test fun copiedSourceIdentityCannotEscapeThePrivateDirectory() {
        try {
            source.copy(id = "../outside")
            fail("Invalid file identity must be rejected")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun databaseBudgetFailureDoesNotReplaceAnExistingCompleteIndex() {
        complete()
        val previous = repo.candidates("root").single().generation
        store.close()
        store = FileIndexStore(context, 256L * 1024) { clock++ }
        repo = store.open(source)
        repo.begin(dir("root"), "update")!!.use { w ->
            val entries = (1..2000).map { file("large-$it-" + "x".repeat(1024)) }
            assertFalse(w.listing("root", entries, coveredMs = 200))
            assertNotNull(w.failure)
        }
        assertEquals(previous, repo.candidates("root").single().generation)
        reader().use { assertEquals(1, it.totals().files) }
    }

    @Test fun firstLimitedTraversalCannotClaimCompleteRootCoverage() {
        repo.begin(dir("root"), "search")!!.use { w ->
            w.listing("root", listOf(dir("child")), coveredMs = 100)
            w.listing("child", listOf(file("one")), coveredMs = 110)
            assertTrue(w.finish(IndexAttempt.LIMITED))
        }
        assertEquals(IndexCoverage.PARTIAL, repo.candidates("root").single().coverage)
        assertEquals(IndexCoverage.COMPLETE, repo.candidates("child").single().coverage)
    }

    @Test fun unvisitedPartialScopeHasNoInventedCoverageTimestamp() {
        repo.begin(dir("root"), "search")!!.use { assertTrue(it.finish(IndexAttempt.LIMITED)) }
        val candidate = repo.candidates("root").single()
        assertNull(candidate.coveredMs)
        assertEquals(IndexCoverage.PARTIAL, candidate.coverage)
        reader().use { assertFalse(it.totals().exact) }
    }

    @Test fun producerCancellationPropagatesAndDiscardsItsGeneration() {
        complete()
        val old = repo.candidates("root").single().generation
        val entries = Iterable<IndexEntry> { object : Iterator<IndexEntry> {
            override fun hasNext(): Boolean = throw java.util.concurrent.CancellationException()
            override fun next(): IndexEntry = error("Unreachable")
        } }
        repo.begin(dir("root"), "search")!!.use { w ->
            try {
                w.listing("root", entries, coveredMs = 200)
                fail("Producer cancellation must propagate")
            } catch (_: java.util.concurrent.CancellationException) { }
        }
        assertEquals(old, repo.candidates("root").single().generation)
        assertEquals(IndexAttempt.CANCELLED, repo.candidates("root").single().lastAttempt)
    }

    @Test fun mutationOfEntryOnlyObservedInPendingGenerationSurvivesActivation() {
        complete()
        repo.begin(dir("root"), "update")!!.use { w ->
            w.listing("root", listOf(file("new-entry")), coveredMs = 200)
            repo.markChanged(setOf("new-entry"))
            w.finish()
        }
        assertTrue(repo.candidates("root").single().knownChanged)
    }

    @Test fun sourceRemovalHidesImmediatelyAndDeletesOnlyAfterProducerAndReaderFinish() {
        complete()
        val snapshot = reader()
        val writer = repo.begin(dir("root"), "pending")!!
        val database = repo.file
        store.remove(source)
        assertTrue(database.exists())
        assertTrue(repo.candidates("root").isEmpty())
        assertNull(repo.begin(dir("root"), "new"))
        try {
            store.open(source)
            fail("A retiring source must not accept new work")
        } catch (_: IllegalStateException) { }
        writer.close()
        assertTrue(database.exists())
        assertEquals(1L, snapshot.totals().files)
        snapshot.close()
        assertFalse(database.exists())
        repo = store.open(source)
        assertTrue(repo.candidates("root").isEmpty())
    }

    @Test fun sourceRemovalAlsoDeletesDatabasesNotOpenedInTheCurrentStore() {
        complete()
        val database = repo.file
        store.close()
        store = FileIndexStore(context, 64L * 1024 * 1024)
        store.remove(source)
        assertFalse(database.exists())
        repo = store.open(source)
        assertTrue(repo.candidates("root").isEmpty())
    }

}
