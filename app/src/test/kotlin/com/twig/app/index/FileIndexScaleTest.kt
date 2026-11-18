package com.twig.app.index

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ui.searchMatcher
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.system.measureTimeMillis

/** Opt-in, reproducible host SQLite experiment; never creates a million UI/file objects. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FileIndexScaleTest {
    @Test fun measureSharedWritesSummaryReadsAndSubtreeRefresh() {
        val requested = System.getenv("TWIG_INDEX_SCALE_ENTRIES")?.toIntOrNull()
        assumeTrue("Set TWIG_INDEX_SCALE_ENTRIES=100000 or 1000000", requested != null)
        val count = requested!!
        require(count >= 10 && count % 10 == 0)
        val budgetMiB = System.getenv("TWIG_INDEX_SCALE_BUDGET_MIB")?.toLongOrNull() ?: 512L
        val padding = "x".repeat(System.getenv("TWIG_INDEX_SCALE_PATH_PADDING")?.toIntOrNull() ?: 0)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = FileIndexSource.of("benchmark", "streamed-$count", "/", "host")
        val report = System.getenv("TWIG_INDEX_SCALE_REPORT")?.let(::File)
        fun record(message: String) { println(message); report?.appendText(message + "\n") }
        fun memory() = File("/proc/self/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("VmHWM:") } ?: "peak_rss=unavailable"
        }
        record("entries=$count budget_mib=$budgetMiB path_padding=${padding.length} baseline_${memory()}")
        val database = File(context.noBackupFilesDir, "file-index/${source.id}.db")
        database.delete()
        FileIndexStore(context, budgetMiB * 1024 * 1024).use { store ->
            val repo = store.open(source)
            fun directory(path: String) = IndexEntry(path, path, path.substringAfterLast('/'), IndexKind.DIRECTORY)
            fun entries(group: Int) = (0 until count / 10).asSequence().map { i ->
                val path = "/g$group/${padding}条目-$i-file-$i.dat"
                IndexEntry(path, path, path.substringAfterLast('/'), IndexKind.FILE,
                    if (i % 17 == 0) null else 128L, 1_700_000_000_000L + i)
            }.asIterable()
            val write = measureTimeMillis {
                repo.begin(directory("/"), "benchmark")!!.use { writer ->
                    assertTrue(writer.listing("/", (0..9).map { directory("/g$it") }, coveredMs = 100))
                    for (group in 0..9) assertTrue(writer.listing("/g$group", entries(group), coveredMs = 101L + group))
                    val finished = writer.finish()
                    assertTrue("Publication failed: ${writer.failure}", finished)
                }
            }
            record("entries=$count write_ms=$write bytes=${repo.storageBytes()}")
            val root = repo.candidates("/").single()
            repo.db.rawQuery("EXPLAIN QUERY PLAN ${searchChildrenSql()}", arrayOf(root.directoryKey, root.revision.toString(), root.revision.toString())).use { c ->
                while (c.moveToNext()) record("plan=${c.getString(3)}")
            }
            repo.acquire(root)!!.use { reader ->
                val totals = measureTimeMillis { assertEquals(count.toLong(), reader.totals().files) }
                var hits = 0
                val keyword = searchMatcher("条目")
                val search = measureTimeMillis {
                    assertTrue(reader.forEach(limit = 5000, matchesName = keyword) { _, _, _, _ -> hits++ })
                    assertEquals(5000, hits)
                }
                record("entries=$count root_totals_ms=$totals chinese_search_ms=$search")
            }
            repo.acquire(repo.candidates("/g3").single())!!.use { reader ->
                val totals = measureTimeMillis { assertEquals((count / 10).toLong(), reader.totals().files) }
                val wildcard = searchMatcher("*条目*?.dat")
                var hits = 0
                val search = measureTimeMillis {
                    reader.forEach(IndexFilter(minBytes = 128, maxBytes = 256, minMtimeMs = 1_700_000_000_100),
                        limit = 5000, matchesName = wildcard) { _, _, _, _ -> hits++ }
                }
                assertTrue(hits > 0)
                record("entries=$count subtree_totals_ms=$totals filtered_wildcard_ms=$search")
            }
            val overlap = measureTimeMillis {
                repo.begin(directory("/g3"), "overlap")!!.use { writer ->
                    assertTrue(writer.listing("/g3", entries(3), coveredMs = 1000))
                    val finished = writer.finish()
                    assertTrue("Publication failed: ${writer.failure}", finished)
                }
            }
            assertEquals(1, repo.candidates("/g3").size)
            repo.db.rawQuery("SELECT COUNT(*) FROM index_entries", null).use {
                it.moveToFirst(); assertEquals(count.toLong() + 11, it.getLong(0))
            }
            record("entries=$count overlap_write_ms=$overlap bytes_with_overlap=${repo.storageBytes()}")
            var refreshPeak = 0L
            val refresh = measureTimeMillis {
                repo.begin(directory("/"), "refresh")!!.use { writer ->
                    assertTrue(writer.listing("/", (0..9).map { directory("/g$it") }, coveredMs = 2000))
                    for (group in 0..9) {
                        assertTrue(writer.listing("/g$group", entries(group), coveredMs = 2001L + group))
                        refreshPeak = maxOf(refreshPeak, repo.storageBytes())
                    }
                    val finished = writer.finish()
                    assertTrue("Publication failed: ${writer.failure}", finished)
                }
            }
            record("entries=$count refresh_ms=$refresh refresh_peak_bytes=$refreshPeak final_${memory()}")
        }
        database.delete()
    }
}
