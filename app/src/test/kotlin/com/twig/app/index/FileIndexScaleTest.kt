package com.twig.app.index

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ui.index.IndexNameQuery
import com.twig.app.ui.pane.searchMatcher
import org.junit.Assert.assertNotNull
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.concurrent.withLock
import kotlin.system.measureTimeMillis

/** Opt-in, reproducible host SQLite experiment; never creates a million UI/file objects. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FileIndexScaleTest {
    private fun FileIndexRepository.storageBytes(): Long = lock.withLock {
        listOf("", "-wal", "-shm", "-journal").sumOf { File(file.path + it).length() }
    }

    @Test fun measureExcludedCleanupWithIndependentRecordsAndAliasStubs() {
        val requested = System.getenv("TWIG_INDEX_SCALE_ENTRIES")?.toIntOrNull()
        assumeTrue("Set TWIG_INDEX_SCALE_ENTRIES for excluded cleanup measurements", requested != null)
        val count = checkNotNull(requested)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = FileIndexSource.of("benchmark", "excluded-cleanup-$count", "/", "host")
        File(context.noBackupFilesDir, "file-index/${source.id}.db").delete()
        FileIndexStore(context, 512L * 1024 * 1024).use { store ->
            val repo = store.open(source)
            repo.db.transaction {
                repo.db.execSQL("""INSERT INTO index_directories(id,path,name,present,listing_state,scan_state)
                    VALUES(1,'/','/',1,1,1),(2,'/skip','skip',1,1,1)""")
                repo.db.execSQL("UPDATE index_directories SET parent_id=1 WHERE id=2")
                repo.db.execSQL("""WITH RECURSIVE n(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM n WHERE x<?)
                    INSERT INTO index_directories(id,path,name,parent_id,present,listing_state,scan_state,direct_files,direct_bytes,total_files,total_bytes)
                    SELECT x+2,'/skip/d-'||x,'d-'||x,2,1,1,1,1,10,1,10 FROM n""", arrayOf(count))
                repo.db.execSQL("""INSERT INTO index_entries(directory_id,name,kind,size_bytes,seen_run)
                    SELECT id,'item',0,10,0 FROM index_directories WHERE id>2""")
                repo.db.execSQL("""INSERT INTO index_directories(id,path,name,parent_id,target_id,present,listing_state,scan_state)
                    VALUES(?,'/view','view',1,2,1,1,1)""", arrayOf(count+3))
                repo.db.execSQL("""INSERT INTO index_records(directory_id,run_id,started_ms,finished_ms,trigger,state)
                    VALUES(1,0,100,200,'generate',1),(3,0,100,200,'properties',1)""")
            }
            fun dir(path: String) = IndexEntry(path,path,path.substringAfterLast('/'),IndexKind.DIRECTORY)
            val elapsed = measureTimeMillis {
                repo.begin(dir("/"), "generate")!!.use { writer ->
                    assertTrue(writer.listing("/", listOf(dir("/skip").copy(excludedByRules=true),
                        dir("/view").copy(targetPath="/skip",excludedByRules=true)), coveredMs=300))
                    assertTrue("${writer.failure}", writer.finish())
                }
            }
            repo.db.rawQuery("SELECT COUNT(*) FROM index_entries",null).use { assertTrue(it.moveToFirst()); assertEquals(1,it.getInt(0)) }
            repo.db.rawQuery("SELECT COUNT(*) FROM index_directories",null).use { assertTrue(it.moveToFirst()); assertEquals(4,it.getInt(0)) }
            assertTrue(repo.hasCompletedTaskCovering("/skip/d-1"))
            assertFalse(repo.hasCompletedTaskCovering("/skip"))
            val result = "excluded_directories=$count cleanup_ms=$elapsed retained_files=1 retained_directories=4"
            println(result)
            System.getenv("TWIG_INDEX_SCALE_REPORT")?.let { File(it).appendText(result+"\n") }
        }
    }

    @Test fun measureSmallDirectoryWriteBatches() {
        val requested = System.getenv("TWIG_INDEX_SCALE_ENTRIES")?.toIntOrNull()
        assumeTrue("Set TWIG_INDEX_SCALE_ENTRIES for small-directory measurements", requested != null)
        val count = minOf(checkNotNull(requested), 10000)
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (buffered in listOf(false, true)) {
            val source = FileIndexSource.of("benchmark", "small-directories-$buffered", "/", "host")
            File(context.noBackupFilesDir, "file-index/${source.id}.db").delete()
            FileIndexStore(context, 256L * 1024 * 1024).use { store ->
                val repo = store.open(source)
                fun dir(path: String) = IndexEntry(path, path, path.substringAfterLast('/'), IndexKind.DIRECTORY)
                var writes = 0L
                val elapsed = measureTimeMillis {
                    repo.begin(dir("/"), "benchmark")!!.use { writer ->
                        writer.bufferedListings = buffered
                        val before = repo.candidate("/")!!.revision
                        val children = (0 until count).asSequence().map { dir("/directory-$it-" + "x".repeat(50)) }.asIterable()
                        assertTrue(writer.listing("/", children, coveredMs = 100))
                        repeat(count) { n ->
                            val path = "/directory-$n-" + "x".repeat(50)
                            val files = (0 until 3).map {
                                val file = "$path/file-$it"
                                IndexEntry(file, file, "file-$it", IndexKind.FILE, 10)
                            }
                            assertTrue(writer.listing(path, files, coveredMs = 101))
                        }
                        val finished = writer.finish()
                        assertTrue("${writer.failure}", finished)
                        writes = repo.candidate("/")!!.revision - before
                    }
                }
                repo.acquire(repo.candidate("/")!!)!!.use {
                    assertEquals(count.toLong(), it.totals().directories)
                    assertEquals(count * 3L, it.totals().files)
                }
                val result = "small_directories=$count buffered=$buffered elapsed_ms=$elapsed transactions=$writes"
                println(result)
                System.getenv("TWIG_INDEX_SCALE_REPORT")?.let { File(it).appendText(result + "\n") }
            }
        }
    }

    @Test fun measureDirectoryGraphAndFragmentedCoverage() {
        val count = System.getenv("TWIG_INDEX_SCALE_ENTRIES")?.toIntOrNull()
        assumeTrue("Set TWIG_INDEX_SCALE_ENTRIES for directory graph measurements", count != null)
        val directories = checkNotNull(count)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = FileIndexSource.of("benchmark", "directory-graph-$directories", "/", "host")
        File(context.noBackupFilesDir, "file-index/${source.id}.db").delete()
        FileIndexStore(context, 512L * 1024 * 1024).use { store ->
            val repo = store.open(source)
            repo.db.transaction {
                repo.db.execSQL("""INSERT INTO index_directories(id,path,name,present,listing_state,scan_state,direct_dirs,total_dirs,total_files,total_bytes)
                    VALUES(1,'/','/',1,1,1,2,?, ?, ?)""", arrayOf<Number>(directories+2, directories, directories*10L))
                repo.db.execSQL("""INSERT INTO index_directories(id,path,name,parent_id,present,listing_state,scan_state,direct_dirs,total_dirs,total_files,total_bytes)
                    VALUES(2,'/tree','tree',1,1,1,1,?,?,?,?)""", arrayOf<Number>(directories,directories,directories,directories*10L))
                repo.db.execSQL("""WITH RECURSIVE n(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM n WHERE x<?)
                    INSERT INTO index_directories(id,path,name,parent_id,present,listing_state,scan_state,direct_files,direct_bytes,total_files,total_bytes)
                    SELECT x+2,'/tree/d-'||x,'d-'||x,2,1,1,1,1,10,1,10 FROM n""", arrayOf(directories))
                repo.db.execSQL("""INSERT INTO index_directories(id,path,name,parent_id,target_id,present,listing_state,scan_state)
                    VALUES(?,'/view','view',1,2,1,1,1)""", arrayOf(directories+3))
                repo.db.execSQL("""INSERT INTO index_records(directory_id,run_id,started_ms,finished_ms,trigger,state)
                    SELECT id,1,100,200,'properties',1 FROM index_directories WHERE id BETWEEN 3 AND ?""",
                    arrayOf(minOf(directories,32768)+2))
            }
            fun heap() = Runtime.getRuntime().let { it.totalMemory()-it.freeMemory() }
            val before = heap()
            val publication = measureTimeMillis {
                val entry = IndexEntry("/fresh", "/fresh", "fresh", IndexKind.DIRECTORY)
                repo.begin(entry, "benchmark")!!.use { writer ->
                    assertTrue(writer.listing("/fresh", emptyList(), coveredMs=300))
                    assertTrue("${writer.failure}",writer.finish())
                }
            }
            val coverage = measureTimeMillis { repeat(1000) { assertTrue(repo.hasCompletedTaskCovering("/tree/d-${it+1}")) } }
            val details = measureTimeMillis {
                val totals = checkNotNull(repo.uniqueChildTotals("/", {}))
                assertEquals(directories*10L, totals.values.sumOf { it.knownBytes })
                assertEquals(0L, checkNotNull(totals["/view"]).knownBytes)
            }
            val within = measureTimeMillis {
                assertEquals(directories*10L,repo.directoryWithinRoot("/tree").totals.knownBytes)
            }
            val name = "d-$directories"
            val nameLikes = IndexNameQuery(name).nameLikes
            val expectedPath = "/tree/$name"
            val walked = measureTimeMillis {
                val paths = ArrayList<String>()
                repo.acquire(checkNotNull(repo.candidate("/")))!!.use { reader ->
                    reader.forEach(matchesName = { it == name }, nameLikes = nameLikes) { entry, _, _, _ -> paths += entry.path }
                }
                assertEquals(1, paths.size)
            }
            val offline = measureTimeMillis {
                val paths = ArrayList<String>()
                repo.searchStored("/", nameLikes, { it == name }, {}) { entry -> paths += entry.path; true }
                assertEquals(listOf(expectedPath), paths)
            }
            val result = "directories=$directories tasks=${minOf(directories,32768)} publication_ms=$publication coverage_1000_ms=$coverage details_ms=$details within_ms=$within walk_search_ms=$walked offline_range_search_ms=$offline heap_delta_bytes=${heap()-before}"
            println(result)
            System.getenv("TWIG_INDEX_SCALE_REPORT")?.let { File(it).appendText(result+"\n") }
        }
    }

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
            val root = repo.candidate("/")!!
            repo.db.rawQuery("EXPLAIN QUERY PLAN ${searchChildrenSql()}", arrayOf(root.directoryKey, root.directoryKey)).use { c ->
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
                val pattern = "条目 dat -9999-"
                for (likes in listOf(emptyList(), IndexNameQuery(pattern).nameLikes)) {
                    var rows = 0
                    var matches = 0
                    val elapsed = measureTimeMillis {
                        reader.forEach(matchesName = searchMatcher(pattern), nameLikes = likes,
                            checkpoint = { rows++ }) { _, _, _, _ -> matches++ }
                    }
                    assertEquals("Identical results with and without SQL prefilter", if (count >= 100000) 10 else 0, matches)
                    record("entries=$count keyword_sql_terms=${likes.size} checkpoints=$rows keyword_search_ms=$elapsed")
                }
            }
            repo.acquire(repo.candidate("/g3")!!)!!.use { reader ->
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
            assertNotNull(repo.candidate("/g3"))
            repo.db.rawQuery("SELECT COUNT(*) FROM index_entries", null).use {
                it.moveToFirst(); assertEquals(count.toLong(), it.getLong(0))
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
