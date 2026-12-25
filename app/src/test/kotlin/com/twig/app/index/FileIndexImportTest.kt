package com.twig.app.index

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.SavedConnection
import com.twig.app.secure.Secrets
import com.twig.app.ui.FakeFileSystem
import com.twig.app.ui.index.directoryStats
import com.twig.app.ui.index.searchFiles
import com.twig.app.ui.index.FileSearchEvent
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.first
import java.util.zip.GZIPInputStream
import com.twig.core.FileSystem
import com.twig.app.FsRegistryRule
import com.twig.core.XFile
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CancellationException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class FileIndexImportTest {
    @get:org.junit.Rule val registry = FsRegistryRule()
    private lateinit var context: Context
    private lateinit var repo: FileIndexRepository
    private lateinit var directory: File
    private lateinit var portable: File
    private var clock = 1000L
    private fun dir(path: String) = IndexEntry(path,path,path.substringAfterLast('/').ifEmpty { "/" },IndexKind.DIRECTORY)
    private fun file(path: String, size: Long) = IndexEntry(path,path,path.substringAfterLast('/'),IndexKind.FILE,size,55L)

    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        Secrets.reset(context)
        FileIndexes.resetForTests(context)
        File(context.noBackupFilesDir,"file-index").deleteRecursively()
        context.getSharedPreferences("twig_prefs",0).edit().clear().commit()
        context.getSharedPreferences(ConnectionStore.FILE,0).edit().clear().commit()
        directory = File(context.cacheDir,"import-test").apply { deleteRecursively(); mkdirs() }
        repo = FileIndexRepository(context,File(directory,"destination.db"),64L*1024*1024) { clock++ }
        portable = File(directory,"portable.db")
        FileIndexRepository(context,portable,64L*1024*1024) { 100L }.use { source ->
            source.begin(dir("/"),"server")!!.use { w ->
                assertTrue(w.listing("/",listOf(dir("/Series"),file("/fresh",7)),coveredMs=123))
                assertTrue(w.listing("/Series",listOf(file("/Series/电影_%'a.mkv",11)),coveredMs=124))
                assertTrue(w.finish())
            }
        }
        editPortable {
            it.execSQL("PRAGMA application_id=$PORTABLE_INDEX_APPLICATION_ID")
            it.execSQL("ALTER TABLE index_directories ADD COLUMN portable_signature TEXT")
        }
    }
    @After fun cleanup() {
        FileIndexes.resetForTests(context)
        repo.close(); directory.deleteRecursively(); Secrets.reset(context)
    }
    private fun editPortable(action: (SQLiteDatabase) -> Unit) = SQLiteDatabase.openDatabase(portable.path,null,SQLiteDatabase.OPEN_READWRITE).use(action)
    private fun count(sql: String) = repo.db.rawQuery(sql,null).use { it.moveToFirst(); it.getLong(0) }
    private fun totals(path: String) = repo.acquire(repo.candidate(path)!!)!!.use { it.totals() }
    private fun seed() {
        repo.begin(dir("/"),"test")!!.use { w ->
            assertTrue(w.listing("/",listOf(dir("/media"),dir("/media-other"),file("/outside",3)),coveredMs=90))
            assertTrue(w.listing("/media",listOf(dir("/media/old"),file("/media/stale",5)),coveredMs=90))
            assertTrue(w.listing("/media/old",listOf(file("/media/old/gone",8)),coveredMs=90))
            assertTrue(w.listing("/media-other",listOf(file("/media-other/keep",9)),coveredMs=90))
            assertTrue(w.finish())
        }
    }
    private fun remote(onOpen: () -> Unit = {}, journal: Boolean = false, rootPath: String = "/remote"): Pair<XFile,XFile> {
        val conn = SavedConnection("ftp","portable-import-test",user="alice")
        ConnectionStore.save(context,conn)
        val scheme = Connections.schemeOf(conn)
        val base = FakeFileSystem(scheme,mapOf("/" to listOf("remote", ".twigindex.db"),"/remote" to
            (listOf(".twigindex.db","Series") + if (journal) listOf(".twigindex.db-journal") else emptyList()),
            "/remote/Series" to listOf("live-only")),
            mapOf("/.twigindex.db" to "placeholder", "/remote/.twigindex.db" to "placeholder","/remote/.twigindex.db-journal" to "journal",
                "/remote/Series/live-only" to "live"))
        val fs = object : FileSystem by base {
            override fun list(dir: XFile) = base.list(dir).map {
                if (it.path.endsWith(".twigindex.db")) it.copy(size=portable.length(),lastModified=123) else it
            }
            override fun openInput(file: XFile): java.io.InputStream { onOpen(); return portable.inputStream() }
        }
        registry.register(fs); Connections.ensure(context,conn)
        val root = XFile(scheme,rootPath,true)
        return root to fs.list(root).first { it.path.endsWith(".twigindex.db") }
    }
    @Test fun downloadedNetworkIndexIsReusableAndTemporaryFileIsRemoved() {
        val (root,input) = remote()
        FileIndexRuntime(context,locked={false}).use { runtime ->
            assertFalse(runtime.hasImportOverlap(root))
            runtime.importIndex(root,input,false) {}
            runtime.openRead(root)!!.use { read -> assertEquals(18L,read.totals().knownBytes) }
            assertTrue(runtime.hasImportOverlap(root))
        }
        assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("twig-index-import-") })
    }
    @Test fun importedIndexFeedsPropertiesAndSearchAtRootAndChildAfterReopening() = runBlocking {
        val (root,input) = remote()
        FileIndexes.runtime(context).importIndex(root,input,false) {}
        suspend fun verify() {
            val stat = directoryStats(context,root).toList().last()
            assertEquals(18L,stat.bytes)
            assertTrue(stat.indexes.isNotEmpty())
            val child = XFile(root.scheme,"/remote/Series",true)
            val childStat = directoryStats(context,child).toList().last()
            assertEquals(11L,childStat.bytes)
            assertTrue(childStat.indexes.isNotEmpty())
            for (scope in listOf(root,child)) {
                val events = searchFiles(context,scope,"*").toList()
                assertFalse(events.contains(FileSearchEvent.Failed))
                assertTrue(events.filterIsInstance<FileSearchEvent.Source>().any { it.selection != null })
                val paths = events.filterIsInstance<FileSearchEvent.Hit>().map { it.file.path }
                assertTrue("$paths",paths.contains("/remote/Series/电影_%'a.mkv"))
                assertFalse(paths.any { it.endsWith("live-only") })
            }
        }
        verify()
        FileIndexes.resetForTests(context)
        verify()
    }

    @Test fun portableEnumOrdinalsMatchTheWireFormat() {
        assertEquals("FILE DIRECTORY SYMLINK SPECIAL UNSUPPORTED DIRECTORY_SYMLINK", IndexKind.entries.joinToString(" ") { it.name })
        assertEquals("UNVISITED COMPLETE PARTIAL UNREADABLE", IndexListing.entries.joinToString(" ") { it.name })
        assertEquals("UNVISITED COMPLETE INTERRUPTED FAILED", IndexScanState.entries.joinToString(" ") { it.name })
        assertEquals("RUNNING COMPLETE CANCELLED FAILED LIMITED INTERRUPTED STORAGE_LIMIT", IndexAttempt.entries.joinToString(" ") { it.name })
    }

    @Test fun realPortableDatabaseIsUsableByPropertiesAndSearch() = runBlocking {
        val inputPath = System.getenv("TWIG_PORTABLE_IMPORT_FIXTURE")
        if (inputPath == null) {
            val data = checkNotNull(javaClass.getResourceAsStream("/twig-index.db.gz"))
            GZIPInputStream(data).use { source ->
                portable.outputStream().use { source.copyTo(it) }
            }
        } else {
            File(inputPath).copyTo(portable, overwrite = true)
        }
        val expectedBytes = SQLiteDatabase.openDatabase(portable.path,null,SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT total_bytes FROM index_directories WHERE path='/' AND scan_state=1",null).use {
                check(it.moveToFirst()); it.getLong(0)
            }
        }
        if (inputPath == null) assertEquals(18L, expectedBytes)
        val (root,input) = remote(rootPath="/")
        FileIndexes.runtime(context).importIndex(root,input,false) {}
        val initial = FileIndexes.candidate(context,root)!!.candidate
        assertEquals(IndexAttempt.COMPLETE, initial.lastAttempt)
        assertEquals(IndexScanState.COMPLETE, initial.scanState)
        repeat(2) { pass ->
            if (pass == 1) FileIndexes.resetForTests(context)
            val stats = directoryStats(context,root).toList().last()
            assertEquals(expectedBytes,stats.bytes)
            assertTrue(stats.indexes.isNotEmpty())
            assertTrue(FileIndexes.hasCompleteCoverage(context,root))
            val source = searchFiles(context,root,"*").first { it is FileSearchEvent.Source } as FileSearchEvent.Source
            assertNotNull(source.selection)
            if (inputPath == null) {
                val hits = searchFiles(context, root, "*电影*").toList().filterIsInstance<FileSearchEvent.Hit>()
                assertEquals(listOf("/Series/电影_%'a.mkv"), hits.map { it.file.path })
                assertEquals(11L, hits.single().file.size)
            }
        }
    }

    @Test fun accessRevocationDuringDownloadPreventsPublication() {
        var locked = false
        val (root,input) = remote(onOpen={ locked = true })
        val runtime = FileIndexRuntime(context,locked={locked})
        runtime.use {
            assertThrows(IndexAccessException::class.java) { runtime.importIndex(root,input,false) {} }
            locked = false
            assertFalse(runtime.hasImportOverlap(root))
        }
    }
    @Test fun serverRollbackJournalPreventsDownloadAndImport() {
        var opened = false
        val (root,input) = remote(onOpen={opened=true},journal=true)
        FileIndexRuntime(context,locked={false}).use { runtime ->
            assertThrows(IndexImportException::class.java) { runtime.importIndex(root,input,false) {} }
            assertFalse(opened)
            assertFalse(runtime.hasImportOverlap(root))
        }
    }

    @Test fun subtreeReplacementMapsPathsKeepsStableIdsAndRecountsAncestors() {
        seed()
        val id = count("SELECT id FROM index_directories WHERE path='/media'")
        assertTrue(repo.hasIndexWithin("/media"))
        repo.importPortable(portable,"/media",true)
        assertEquals(id,count("SELECT id FROM index_directories WHERE path='/media'"))
        assertEquals(2L,totals("/media").files)
        assertEquals(18L,totals("/media").knownBytes)
        assertEquals(30L,totals("/").knownBytes)
        assertEquals(0L,count("SELECT COUNT(*) FROM index_entries WHERE name IN ('stale','gone')"))
        assertEquals(1L,count("SELECT COUNT(*) FROM index_entries e JOIN index_directories d ON d.id=e.directory_id WHERE d.path='/media/Series' AND e.size_bytes=11"))
        assertEquals(123L,repo.candidate("/media")!!.coveredMs)
        assertTrue(repo.hasCompletedTaskCovering("/media/Series"))
        assertEquals(IndexScanState.COMPLETE,repo.candidate("/")!!.scanState)
    }
    @Test fun rootReplacementRemovesAllOldContentsAndInvalidatesReaders() {
        seed()
        val reader = repo.acquire(repo.candidate("/")!!)!!
        try {
            repo.importPortable(portable,"/",true)
            assertEquals(18L,totals("/").knownBytes)
            assertEquals(0L,count("SELECT COUNT(*) FROM index_entries WHERE name IN ('outside','keep')"))
            assertThrows(IndexChangedException::class.java) { reader.totals() }
        } finally { reader.close() }
        repo.importPortable(portable,"/",true)
        assertEquals(2L,totals("/").files)
    }
    @Test fun existingDescendantRequiresConfirmationEvenWhenRootHasNoIndex() {
        repo.begin(dir("/media/child"),"test")!!.use { w ->
            assertTrue(w.listing("/media/child",listOf(file("/media/child/keep",5)),coveredMs=90))
            assertTrue(w.finish())
        }
        assertTrue(repo.hasIndexWithin("/media"))
        assertFalse(repo.hasIndexWithin("/medi"))
        assertThrows(IndexImportExistsException::class.java) { repo.importPortable(portable,"/media",false) }
        assertEquals(5L,totals("/media/child").knownBytes)
    }
    @Test fun cancellationAfterBulkInsertRollsBackDeletionAndPublication() {
        seed()
        val before = repo.candidate("/")!!.revision
        assertThrows(CancellationException::class.java) {
            repo.importPortable(portable,"/media",true) {
                if (count("SELECT COUNT(*) FROM index_entries WHERE name='fresh'")>0) throw CancellationException()
            }
        }
        assertEquals(25L,totals("/").knownBytes)
        assertEquals(before,repo.candidate("/")!!.revision)
        assertEquals(0L,count("SELECT COUNT(*) FROM index_directories WHERE path='/media/Series'"))
        repo.importPortable(portable,"/media",true)
        assertEquals(30L,totals("/").knownBytes)
    }
    @Test fun malformedPathsAndUnsupportedFormatsPreserveOldIndex() {
        seed()
        editPortable { it.execSQL("UPDATE index_directories SET path='/../Series' WHERE path='/Series'") }
        assertThrows(IndexImportException::class.java) { repo.importPortable(portable,"/media",true) }
        assertEquals(25L,totals("/").knownBytes)
        editPortable { it.execSQL("PRAGMA user_version=8") }
        assertThrows(IndexImportException::class.java) { repo.importPortable(portable,"/media",true) }
        assertEquals(25L,totals("/").knownBytes)
    }
    @Test fun mappedScopeTreatsSqlWildcardsAndQuotesAsLiteralPathCharacters() {
        repo.importPortable(portable,"/media_%'x",false)
        assertEquals(18L,totals("/media_%'x").knownBytes)
        assertTrue(repo.hasCompletedTaskCovering("/media_%'x/Series"))
        assertFalse(repo.hasIndexWithin("/media"))
    }
    @Test fun incompleteServerCoverageRemainsUnavailableForReuse() {
        editPortable {
            it.execSQL("UPDATE index_directories SET scan_state=2,interrupted=1 WHERE path IN ('/','/Series')")
            it.execSQL("UPDATE index_records SET state=4")
        }
        assertEquals(IndexAttempt.LIMITED,repo.importPortable(portable,"/media",false))
        assertEquals(IndexScanState.INTERRUPTED,repo.candidate("/media")!!.scanState)
        assertFalse(repo.hasCompletedTaskCovering("/media/Series"))
    }
    @Test fun completedRecordDoesNotHideAnInterruptedImportedRoot() {
        editPortable {
            it.execSQL("UPDATE index_directories SET scan_state=2,interrupted=1 WHERE path IN ('/','/Series')")
            it.execSQL("UPDATE index_records SET state=1")
        }
        assertEquals(IndexAttempt.LIMITED,repo.importPortable(portable,"/media",false))
        assertEquals(IndexScanState.INTERRUPTED,repo.candidate("/media")!!.scanState)
        assertFalse(repo.hasCompletedTaskCovering("/media/Series"))
    }

    @Test fun storageLimitRollsBackAnOversizedReplacement() {
        editPortable { db ->
            db.transaction {
                val rootId = db.rawQuery("SELECT id FROM index_directories WHERE path='/'",null).use { it.moveToFirst(); it.getLong(0) }
                db.compileStatement("INSERT INTO index_entries(directory_id,name,kind,size_bytes,seen_run) VALUES (?,?,0,1,1)").use { insert ->
                    repeat(4000) {
                        insert.bindLong(1,rootId); insert.bindString(2,"entry-$it-"+"x".repeat(200)); insert.executeInsert()
                    }
                }
            }
        }
        FileIndexRepository(context,File(directory,"limited.db"),256L*1024) { clock++ }.use { limited ->
            limited.begin(dir("/"),"test")!!.use { w ->
                assertTrue(w.listing("/",listOf(file("/keep",9)),coveredMs=90)); assertTrue(w.finish())
            }
            assertThrows(IndexImportException::class.java) { limited.importPortable(portable,"/",true) }
            limited.acquire(limited.candidate("/")!!)!!.use { assertEquals(9L,it.totals().knownBytes) }
        }
    }

    @Test fun overlappingWritersBlockImportWhileUnrelatedWriterCanFinish() {
        val child = repo.begin(dir("/media/child"),"test")!!
        try { assertThrows(IndexImportException::class.java) { repo.importPortable(portable,"/media",true) } }
        finally { child.finish(IndexAttempt.CANCELLED) }
        repo.begin(dir("/other"),"test")!!.use { writer ->
            repo.importPortable(portable,"/media",true)
            assertTrue(writer.listing("/other",listOf(file("/other/keep",9)),coveredMs=90))
            assertTrue(writer.finish())
        }
        assertEquals(18L,totals("/media").knownBytes)
        assertEquals(9L,totals("/other").knownBytes)
    }
}
