package com.twig.app.ui

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.core.app.ApplicationProvider
import com.twig.app.index.FileIndexSource
import com.twig.app.index.FileIndexStore
import com.twig.app.index.IndexEntry
import com.twig.app.index.IndexKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class IndexSearchCancellationTest {
    @Test fun cancellingCoroutineInterruptsSqlBeforeItReturnsAnyRows() = runBlocking {
        SQLiteDatabase.create(null).use { db ->
            val started = CountDownLatch(1)
            val failure = AtomicReference<Exception>()
            val job = launch(Dispatchers.IO) {
                cancellableIndexSearch { signal ->
                    try {
                        // The aggregate cannot return a row until all recursive work finishes.
                        db.rawQuery("""WITH RECURSIVE work(n) AS (
                            VALUES(0) UNION ALL SELECT n+1 FROM work WHERE n<10000000
                        ) SELECT sum(n) FROM work""", null, signal).use { cursor ->
                            started.countDown()
                            cursor.moveToFirst()
                        }
                    } catch (e: Exception) {
                        failure.set(e)
                        throw e
                    }
                }
            }
            try {
                assertTrue("Query did not start", started.await(5, TimeUnit.SECONDS))
                withTimeout(5000) { job.cancelAndJoin() }
                assertTrue("SQLite must receive cancellation before returning a row: ${failure.get()}",
                    failure.get() is OperationCanceledException)
                // Cancellation must release the statement and leave the connection usable.
                db.rawQuery("SELECT 1", null).use { assertTrue(it.moveToFirst()) }
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test fun candidateQueryHonorsCancellationEvenWithoutMatches() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = FileIndexSource.of("test", "cancelled-candidates", "/", "ordinary")
        FileIndexStore(context, 64L * 1024 * 1024).use { store ->
            val repo = store.open(source)
            repo.begin(IndexEntry("/", "/", "/", IndexKind.DIRECTORY), "test")!!.use { writer ->
                assertTrue(writer.listing("/", emptyList(), coveredMs = 100))
                assertTrue(writer.finish())
            }
            repo.acquire(repo.candidates("/").single())!!.use { reader ->
                try {
                    reader.searchCandidates("%missing%", 65, CancellationSignal().apply { cancel() }, {}) { _, _ ->
                        fail("A cancelled query must not deliver candidates")
                        true
                    }
                    fail("A cancelled query must not finish as an empty search")
                } catch (_: OperationCanceledException) {
                    // Expected even though there are no rows at which to run a checkpoint.
                }
            }
        }
    }
}
