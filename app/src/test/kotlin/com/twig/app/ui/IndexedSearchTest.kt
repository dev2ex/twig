package com.twig.app.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.SavedConnection
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexCoverage
import com.twig.app.secure.Secrets
import com.twig.core.FsRegistry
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class IndexedSearchTest {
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
        val fs = FakeFileSystem(scheme, mapOf("/" to listOf("目录", "条目.TXT"), "/目录" to listOf("条目2.txt")),
            mapOf("/条目.TXT" to "a", "/目录/条目2.txt" to "bb"))
        FsRegistry.register(fs)
        Connections.ensure(context, conn)
        root = fs.root()
    }

    @After fun cleanup() {
        FileIndexes.resetForTests(context)
        FsRegistry.unregister(scheme)
        Secrets.reset(context)
    }

    private fun hits(events: List<FileSearchEvent>) = events.filterIsInstance<FileSearchEvent.Hit>().map { it.file.path }.toSet()
    private fun source(events: List<FileSearchEvent>) = events.filterIsInstance<FileSearchEvent.Source>().single().selection

    @Test fun firstSearchRecordsAndSecondSearchReusesTheSameGenerationAndMatcher() = runBlocking {
        val live = searchFiles(context, root, "条目").toList()
        assertNull(source(live))
        assertEquals(setOf("/条目.TXT", "/目录/条目2.txt"), hits(live))
        val saved = FileIndexes.candidates(context, root).single()
        val indexed = searchFiles(context, root, "*条目*.t?t").toList()
        assertEquals(hits(live), hits(indexed))
        assertEquals(saved, source(indexed))
        assertEquals(saved, FileIndexes.candidates(context, root).single())
        assertEquals(FileSearchEvent.Finished(false), indexed.last())
    }

    @Test fun forcedUpdateScansTheRequestedChildInsteadOfItsSupplyingAncestor() = runBlocking {
        searchFiles(context, root, "条目").toList()
        val child = XFile(scheme, "/目录", true)
        val before = FileIndexes.candidates(context, child).single()
        assertEquals("/", before.candidate.rootPath)
        assertNotNull(source(searchFiles(context, child, "条目").toList()))
        val refreshed = searchFiles(context, child, "条目", forceLive = true).toList()
        assertNull(source(refreshed))
        val choices = FileIndexes.candidates(context, child)
        assertEquals(setOf("/", "/目录"), choices.map { it.candidate.rootPath }.toSet())
        assertTrue(choices.all { it.candidate.coverage == IndexCoverage.COMPLETE })
    }

    @Test fun mutationsDisableAutomaticReuseButExplicitRecordedDataStaysAvailable() = runBlocking {
        searchFiles(context, root, "条目").toList()
        FileIndexes.mutated(context)
        val changed = FileIndexes.candidates(context, root).single()
        assertTrue(changed.candidate.knownChanged)
        assertEquals(changed, source(searchFiles(context, root, "条目", selection = changed).toList()))
        assertNull(source(searchFiles(context, root, "条目").toList()))
    }

    @Test fun liveAndIndexedFiltersAgreeWithoutMakingTheRecordedScopePartial() = runBlocking {
        val filter = com.twig.app.index.IndexFilter(maxBytes = 1)
        val live = searchFiles(context, root, "条目", filter = filter).toList()
        assertEquals(setOf("/条目.TXT"), hits(live))
        val indexed = searchFiles(context, root, "条目", filter = filter).toList()
        assertEquals(hits(live), hits(indexed))
        assertEquals(IndexCoverage.COMPLETE, source(indexed)!!.candidate.coverage)
    }

    @Test fun cancellingAnIndexedRequestReleasesItsGenerationLease() = runBlocking {
        searchFiles(context, root, "条目").toList()
        assertEquals(1, searchFiles(context, root, "条目").take(1).toList().size)
        FileIndexes.resetForTests(context)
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
