package com.twig.app.index

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ui.index.IndexNameQuery
import com.twig.app.ui.index.InstantIndexHit
import com.twig.app.ui.index.InstantIndexMatcher
import com.twig.app.ui.index.instantIndexOrder
import com.twig.app.ui.index.mergeInstantIndexHits
import com.twig.app.ui.index.searchInstantIndexLibrary
import com.twig.core.XFile
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class StoredIndexLibraryTest {
    @Test fun instantSearchAppliesEntryTypesBeforeThePerLibraryLimit() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = FileIndexSource.of("file", "entry-types", "/", "saved")
        FileIndexRuntime(context).use { runtime ->
            val folders = (1..55).map { IndexEntry("/match-$it", "/match-$it", "match-$it", IndexKind.DIRECTORY) }
            val file = IndexEntry("/match.txt", "/match.txt", "match.txt", IndexKind.FILE)
            val root = IndexEntry("/", "/", "/", IndexKind.DIRECTORY)
            runtime.repository(source).begin(root, "fixture")!!.use { writer ->
                assertTrue(writer.listing("/", folders + file, coveredMs = 100))
                folders.forEach { assertTrue(writer.listing(it.path, emptyList(), coveredMs = 100)) }
                assertTrue(writer.finish())
            }
            val library = IndexLibrary(source)
            val matcher = InstantIndexMatcher("match")
            val filesOnly = searchInstantIndexLibrary(runtime, library, matcher, includeDirectories = false) {}
            assertEquals(listOf(file.path), filesOnly.map { it.file.path })
            val foldersOnly = searchInstantIndexLibrary(runtime, library, matcher, includeFiles = false) {}
            assertEquals(50, foldersOnly.size)
            assertTrue(foldersOnly.all { it.file.isDir })
        }
    }

    @Test fun instantSearchRequiresAllKeywordsBeforeLimitingAndRanking() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        File(context.noBackupFilesDir, "file-index").deleteRecursively()
        FileIndexRuntime(context, volumes = { error("Search must remain offline") }).use { runtime ->
            fun library(id: String, names: List<String>): IndexLibrary {
                val source = FileIndexSource.of("file", id, "/", "saved")
                val repo = runtime.repository(source)
                repo.begin(IndexEntry("/", "/", "/", IndexKind.DIRECTORY), "fixture")!!.use { writer ->
                    val entries = names.map { name -> IndexEntry("/$name", "/$name", name, IndexKind.FILE) }
                    assertTrue(writer.listing("/", entries, coveredMs = 100))
                    assertTrue(writer.finish())
                }
                return IndexLibrary(source)
            }
            val first = library("first", (1..60).map { "00-预算-$it" } +
                (1..60).map { "10-项目-预算-$it" } + "项目预算.xlsx")
            val second = library("second", listOf(
                "项目预算.docx", "预算-项目.xlsx", "项目.txt",
                "K_under_score.txt", "K.a", "under_score.txt", "K_underXscore.txt",
                "Été-budget.txt", "Été.txt", "Report1.PDF", "report10.pdf",
            ))
            val matcher = InstantIndexMatcher("项目 预算")
            val firstHits = searchInstantIndexLibrary(runtime, first, matcher) {}
            assertEquals(50, firstHits.size)
            assertTrue(firstHits.all { it.file.name.startsWith("10-项目-预算-") })
            val secondHits = searchInstantIndexLibrary(runtime, second, matcher) {}
            assertEquals(setOf("项目预算.docx", "预算-项目.xlsx"), secondHits.map { it.file.name }.toSet())
            val combined = (firstHits + secondHits).sortedWith(instantIndexOrder)
            assertEquals("项目预算.docx", combined.first().file.name)
            assertEquals(52, combined.size)
            val expectedNames = mapOf(
                "k under_score" to setOf("K_under_score.txt"),
                "été budget" to setOf("Été-budget.txt"),
                "*.pdf" to setOf("Report1.PDF", "report10.pdf"),
                "report?.pdf" to setOf("Report1.PDF"),
            )
            for ((pattern, expected) in expectedNames) {
                val popup = searchInstantIndexLibrary(runtime, second, InstantIndexMatcher(pattern)) {}
                val browser = buildSet {
                    runtime.searchStored(second.source, second.root, IndexNameQuery(pattern), {}) {
                        add(it.name)
                        true
                    }
                }
                assertEquals(pattern, expected, popup.map { it.file.name }.toSet())
                assertEquals(pattern, expected, browser)
            }
        }
    }

    @Test fun mediaLibraryRowsAreDeduplicatedAgainstStoredLibraries() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        File(ctx.noBackupFilesDir, "file-index").deleteRecursively()
        FileIndexRuntime(ctx, volumes = { error("Search must remain offline") }).use { runtime ->
            val source = FileIndexSource.of("file", "dedupe", "/", "saved")
            runtime.repository(source).begin(IndexEntry("/", "/", "/", IndexKind.DIRECTORY), "fixture")!!.use { writer ->
                assertTrue(writer.listing("/", listOf(
                    IndexEntry("/known.txt", "/known.txt", "known.txt", IndexKind.FILE),
                ), coveredMs = 100))
                assertTrue(writer.finish())
            }
            val library = IndexLibrary(source)
            val matcher = InstantIndexMatcher("t")
            val indexed = searchInstantIndexLibrary(runtime, library, matcher) {}
            val media = listOf("/known.txt", "/fresh.txt").map { path ->
                InstantIndexHit(null, XFile("file", path, isDir = false), matcher.relevance(path.substringAfterLast('/')))
            }
            val merged = mergeInstantIndexHits(media, indexed)
            assertEquals(2, merged.size)
            assertEquals(setOf("/known.txt", "/fresh.txt"), merged.map { it.file.path }.toSet())
            // The stored row wins: it carries the library label and index metadata.
            assertEquals(library.source, merged.single { it.file.path == "/known.txt" }.library?.source)
            assertNull(merged.single { it.file.path == "/fresh.txt" }.library)
        }
    }

    @Test fun localMetadataDoesNotInspectMountsPathsPermissionsOrTheBackend() {
        val ctx=ApplicationProvider.getApplicationContext<Context>()
        File(ctx.noBackupFilesDir,"file-index").deleteRecursively()
        var locked=false
        val source=FileIndexSource.of("file","offline-fixture","/","saved-context")
        FileIndexRuntime(ctx,volumes={ error("Must not inspect source volumes") },
            permissions={ error("Must not inspect live permission context") },locked={ locked },
            directoryIdentities={ error("Must not inspect mounts") }).use { runtime ->
            val repo=runtime.repository(source)
            val dir=IndexEntry("/offline","/offline","offline",IndexKind.DIRECTORY)
            repo.begin(dir,"fixture")!!.use { writer ->
                writer.listing("/offline",listOf(IndexEntry("/offline/item","/offline/item","item",IndexKind.FILE,4)),coveredMs=100)
                writer.finish()
            }
            assertEquals(source,runtime.libraries().single().source)
            val root=XFile("file","/offline",true,canWrite=false)
            assertEquals(listOf("/offline/item"),runtime.browseLibrary(source,root,false).map { it.entry.path })
            runtime.openStoredRead(source,root)!!.use { read ->
                assertEquals(4L,read.totals().knownBytes)
                read.probe(root)
            }
            for (pattern in listOf("item", "em it", "em\u00a0it")) {
                val hits = ArrayList<XFile>()
                runtime.searchStored(source, root, IndexNameQuery(pattern), {}) { hits += it; true }
                assertEquals(pattern, listOf("/offline/item"), hits.map { it.path })
            }
            locked=true
            try { runtime.browseLibrary(source,root,false); fail("App lock must protect saved names") }
            catch (_: IndexAccessException) { }
            locked=false
            runtime.revoke(source)
            try { runtime.openStoredRead(source,root); fail("Retired sources must stay unavailable") }
            catch (_: IndexAccessException) { }
        }
    }
}
