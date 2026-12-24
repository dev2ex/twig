package com.twig.app.ui.index

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.SavedConnection
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexScanState
import com.twig.app.index.IndexEntry
import com.twig.app.index.IndexKind
import com.twig.app.index.IndexFilter
import com.twig.app.secure.Secrets
import com.twig.app.FsRegistryRule
import com.twig.core.XFile
import kotlinx.coroutines.flow.take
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
import com.twig.app.ui.FakeFileSystem

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class IndexedSearchTest {
    @get:org.junit.Rule val registry = FsRegistryRule()
    private lateinit var context: Context
    private lateinit var root: XFile
    private lateinit var scheme: String

    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        FileIndexes.resetForTests(context)
        File(context.noBackupFilesDir, "file-index").deleteRecursively()
        Secrets.reset(context)
        context.getSharedPreferences(ConnectionStore.FILE, 0).edit().clear().commit()
        val conn = SavedConnection("ftp", "indexed-search-test", user = "alice")
        ConnectionStore.save(context, conn)
        scheme = Connections.schemeOf(conn)
        val fs = FakeFileSystem(scheme, mapOf("/" to listOf("目录", "条目.TXT", "İmage_KK.txt", "100%_done.txt", "Ångström.TXT", "Straẞe.TXT"), "/目录" to listOf("条目2.txt")),
            mapOf("/条目.TXT" to "a", "/目录/条目2.txt" to "bb", "/İmage_KK.txt" to "c",
                "/100%_done.txt" to "d", "/Ångström.TXT" to "e", "/Straẞe.TXT" to "f"))
        registry.register(fs)
        Connections.ensure(context, conn)
        root = fs.root()
    }

    @After fun cleanup() {
        FileIndexes.resetForTests(context)
        Secrets.reset(context)
    }

    private fun hits(events: List<FileSearchEvent>) = events.filterIsInstance<FileSearchEvent.Hit>().map { it.file.path }.toSet()
    private fun source(events: List<FileSearchEvent>) = events.filterIsInstance<FileSearchEvent.Source>().single().selection

    @Test fun firstSearchRecordsAndSecondSearchReusesTheSameGenerationAndMatcher() = runBlocking {
        val live = searchFiles(context, root, "条目").toList()
        assertNull(source(live))
        assertEquals(setOf("/条目.TXT", "/目录/条目2.txt"), hits(live))
        val saved = FileIndexes.candidate(context, root)!!
        val indexed = searchFiles(context, root, "*条目*.t?t").toList()
        assertEquals(hits(live), hits(indexed))
        assertEquals(saved, source(indexed))
        assertEquals(saved, FileIndexes.candidate(context, root)!!)
        assertEquals(FileSearchEvent.Finished(false), indexed.last())
    }

    @Test fun indexedSearchMatchesLiveUnicodeWildcardsAndEscapedSqlCharacters() = runBlocking {
        for (pattern in listOf("image", "kk", "ång", "100%_", "*条目*.t?t", "*K*.txt", "条目",
            "txt 条目", "100%_\u00a0txt", "txt image", "kk i", "txt straße", "txt missing")) {
            val live = searchFiles(context,root,pattern,forceLive=true).toList()
            val indexed = searchFiles(context,root,pattern).toList()
            assertNotNull("No index for $pattern", source(indexed))
            assertEquals("Mismatch for $pattern",hits(live),hits(indexed))
        }
    }

    @Test fun indexedSearchRespectsDirectoryRulesChangedAfterIndexing() = runBlocking {
        searchFiles(context,root,"条目",forceLive=true).toList()
        com.twig.app.index.ScanExclusionSettings.saveDirectory(context,root,"/","目录")
        try {
            val indexed = searchFiles(context,root,"条目").toList()
            assertNotNull(source(indexed))
            assertEquals(setOf("/条目.TXT"),hits(indexed))
            val live = searchFiles(context,root,"条目",forceLive=true).toList()
            assertEquals(hits(live),hits(indexed))
        } finally { com.twig.app.index.ScanExclusionSettings.saveDirectory(context,root,"/","") }
    }

    @Test fun indexedSearchIsScopedToSelectedSubdirectory() = runBlocking {
        searchFiles(context,root,"条目",forceLive=true).toList()
        val child = XFile(scheme,"/目录",true)
        val indexed = searchFiles(context,child,"条目").toList()
        assertNotNull(source(indexed))
        assertEquals(setOf("/目录/条目2.txt"),hits(indexed))
    }

    @Test fun forcedChildUpdateKeepsOneSharedDirectoryRecord() = runBlocking {
        searchFiles(context, root, "条目").toList()
        val child = XFile(scheme, "/目录", true)
        val before = FileIndexes.candidate(context, child)!!
        assertEquals("/目录", before.candidate.rootPath)
        assertNotNull(source(searchFiles(context, child, "条目").toList()))
        val refreshed = searchFiles(context, child, "条目", forceLive = true).toList()
        assertNull(source(refreshed))
        val choices = FileIndexes.candidate(context, child)
        assertEquals("/目录", choices?.candidate?.rootPath)
        assertEquals(IndexScanState.COMPLETE, choices?.candidate?.scanState)
    }

    @Test fun refreshRejectsAnOldExplicitSelectionAndAllowsAutomaticReuse() = runBlocking {
        searchFiles(context, root, "条目").toList()
        val initial = FileIndexes.candidate(context, root)!!
        searchFiles(context, root, "条目", forceLive = true).toList()
        assertEquals(listOf(FileSearchEvent.Failed), searchFiles(context, root, "条目", selection = initial).toList())
        assertNotNull(source(searchFiles(context, root, "条目").toList()))
    }

    @Test fun liveAndIndexedFiltersAgreeWithoutMakingTheRecordedScopePartial() = runBlocking {
        val filter = com.twig.app.index.IndexFilter(maxBytes = 1)
        val live = searchFiles(context, root, "条目", filter = filter).toList()
        assertEquals(setOf("/条目.TXT"), hits(live))
        val indexed = searchFiles(context, root, "条目", filter = filter).toList()
        assertEquals(hits(live), hits(indexed))
        assertEquals(IndexScanState.COMPLETE, source(indexed)!!.candidate.scanState)
    }

    @Test fun cancellingAnIndexedRequestReleasesItsGenerationLease() = runBlocking {
        searchFiles(context, root, "条目").toList()
        for (pattern in listOf("条目", "*")) {
            assertEquals(1, searchFiles(context, root, pattern).take(1).toList().size)
        }
        FileIndexes.resetForTests(context)
    }

    @Test fun aliasSearchVerifiesTheLogicalParent() = runBlocking {
        searchFiles(context, root, "条目").toList()
        val saved = FileIndexes.candidate(context, root)!!
        val repo = FileIndexes.runtime(context).repository(saved.source)
        fun dir(path: String) = IndexEntry(path, path, path.substringAfterLast('/'), IndexKind.DIRECTORY)
        repo.begin(dir("/"), "alias-search")!!.use { writer ->
            writer.listing("/", listOf(dir("/actual"), dir("/view").copy(targetPath = "/actual")), coveredMs = 100)
            writer.listing("/actual", listOf(IndexEntry("/actual/item.txt", "/actual/item.txt", "item.txt", IndexKind.FILE, 7)), coveredMs = 100)
            assertTrue(writer.finish())
        }
        val fs = FakeFileSystem(scheme, mapOf("/" to listOf("actual", "view"), "/view" to listOf("item.txt")),
            mapOf("/view/item.txt" to "externally changed"))
        registry.register(fs)
        val view = XFile(scheme, "/view", true)
        for (pattern in listOf("*", "item", "txt em")) {
            fs.listed.clear()
            val events = searchFiles(context, view, pattern, filter = IndexFilter(maxBytes = 7)).toList()
            assertNotNull(source(events))
            assertEquals(setOf("/view/item.txt"), hits(events))
            assertEquals(listOf("/view", "/view"), fs.listed)
        }
        assertTrue(hits(searchFiles(context, view, "*", filter = IndexFilter(minBytes = 8)).toList()).isEmpty())
    }

    @Test fun indexedSearchRetractsOnlyHitsMissingFromSuccessfulListings() = runBlocking {
        searchFiles(context, root, "条目", forceLive = true).toList()
        val fs = FakeFileSystem(scheme, mapOf("/" to listOf("目录"), "/目录" to emptyList()),
            failing = setOf("/目录"))
        registry.register(fs)

        val events = searchFiles(context, root, "条目").toList()

        assertNotNull(source(events))
        assertEquals(setOf("/条目.TXT", "/目录/条目2.txt"), hits(events))
        val missing = FileSearchEvent.Missing(setOf("/条目.TXT"))
        assertEquals(listOf(missing), events.filterIsInstance<FileSearchEvent.Missing>())
        assertTrue(events.takeWhile { it != missing }.any { it is FileSearchEvent.Hit && it.file.path == "/条目.TXT" })
        assertEquals(listOf("/", "/", "/目录"), fs.listed)
        assertEquals(FileSearchEvent.Finished(false), events.last())
    }

    @Test fun wildcardIndexSearchStopsAtTheMatchingResultLimitAndReleasesItsReader() = runBlocking {
        searchFiles(context, root, "条目").toList()
        val saved = FileIndexes.candidate(context, root)!!
        val repo = FileIndexes.runtime(context).repository(saved.source)
        val entries = (0 until 5100).map { IndexEntry("/item-$it", "/item-$it", "item-$it", IndexKind.FILE, 1) }
        val directory = IndexEntry("/", "/", "/", IndexKind.DIRECTORY)
        repo.begin(directory, "limit-search")!!.use { writer ->
            writer.listing("/", entries, coveredMs = 100)
            assertTrue(writer.finish())
        }
        val events = searchFiles(context, root, "*").toList()
        assertNotNull(source(events))
        assertEquals(5000, hits(events).size)
        assertEquals(FileSearchEvent.Finished(true), events.last())
        repo.begin(directory, "after-search")!!.use { writer ->
            writer.listing("/", emptyList(), coveredMs = 200)
            assertTrue(writer.finish())
        }
    }

    @Test fun aLockedAppCannotReturnCachedOrLiveNames() = runBlocking {
        searchFiles(context, root, "条目").toList()
        Secrets.wrapper = object : Secrets.Wrapper {
            override fun wrap(dek: ByteArray) = "test"
            override fun unwrap(blob: String): ByteArray? = null
            override fun available() = true
        }
        try {
            Secrets.enableMasterPassword(context, "password".toCharArray())
            Secrets.lock()
            assertEquals(listOf(FileSearchEvent.Failed), searchFiles(context, root, "条目").toList())
        } finally {
            Secrets.reset(context)
            Secrets.wrapper = Secrets.AndroidKeystore
        }
    }
}
