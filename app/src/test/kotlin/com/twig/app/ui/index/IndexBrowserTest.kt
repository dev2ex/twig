package com.twig.app.ui.index

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.SavedConnection
import com.twig.app.Prefs
import com.twig.app.SortSpec
import com.twig.app.FileSortKey
import com.twig.app.FolderSortKey
import com.twig.app.DirectoryView
import com.twig.app.DirectoryViewStore
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexAttempt
import com.twig.app.index.ScanExclusionSettings
import com.twig.app.secure.Secrets
import com.twig.app.FsRegistryRule
import com.twig.core.FsRegistry
import com.twig.core.ListingState
import com.twig.core.XFile
import com.twig.core.isWritableDir
import com.twig.core.isMutable
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import com.twig.app.ui.FileIcons
import com.twig.app.ui.pane.PaneViewModel
import com.twig.app.ui.pane.TreemapScanner
import com.twig.app.ui.FakeFileSystem
import com.twig.app.ui.pane.scanSearch

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class IndexBrowserTest {
    @get:org.junit.Rule val registry = FsRegistryRule()
    private lateinit var app: Application
    private lateinit var vm: PaneViewModel
    private lateinit var fs: FakeFileSystem
    private lateinit var conn: SavedConnection
    private val dispatcher = StandardTestDispatcher()

    @Before fun setup() {
        app=ApplicationProvider.getApplicationContext()
        Secrets.reset(app)
        FileIndexes.resetForTests(app)
        File(app.noBackupFilesDir,"file-index").deleteRecursively()
        app.getSharedPreferences(ConnectionStore.FILE,0).edit().clear().commit()
        app.getSharedPreferences("twig_prefs",0).edit().clear().commit()
        app.getSharedPreferences("twig_sort",0).edit().clear().commit()
        app.getSharedPreferences(DirectoryViewStore.FILE,0).edit().clear().commit()
        app.getSharedPreferences("twig_prefs",0).edit().putBoolean("remember_location",false).commit()
        Dispatchers.setMain(dispatcher)
        conn=SavedConnection("ftp","index-browser",user="alice")
        ConnectionStore.save(app,conn)
        fs=FakeFileSystem(Connections.schemeOf(conn),mapOf("/" to listOf("a","b"),"/a" to listOf("song.mp3","large.bin"),"/b" to listOf("other.mp3")),
            mapOf("/a/song.mp3" to "abc","/a/large.bin" to "123456789","/b/other.mp3" to "12345"),writable=true)
        registry.register(fs)
        Connections.ensure(app,conn)
        for(path in listOf("/a","/b")) {
            val root=XFile(fs.scheme,path,true)
            val observation=FileIndexes.runtime(app).observe(root,"generate")!!
            fs.list(root).forEach { observation.entry(root,it) }
            observation.listed(root,ListingState.COMPLETE,100)
            observation.finished(IndexAttempt.COMPLETE)
        }
        vm=PaneViewModel(app).apply { io=dispatcher; bootstrap() }
    }

    @After fun cleanup() {
        vm.collapseAll()
        FileIndexes.resetForTests(app)
        Dispatchers.resetMain()
        Secrets.reset(app)
    }

    private fun group()=vm.state.value.rows.filterIsInstance<PaneViewModel.GroupNode>().single { it.id=="index" }
    private fun source()=vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().singleOrNull { it.indexRecords }
        ?: error("Missing index sources: ${vm.state.value}")

    @Test fun indexedFilesAndLinksUseLiveListingWhenStandaloneStatCannotReadThem() {
        val indexed = XFile(fs.scheme, "/a/link", isDir = false, size = -1, isSymbolicLink = true)
        val live = indexed.copy(isDir = true, size = 0)
        registry.register(object : com.twig.core.FileSystem by fs {
            override fun stat(path: String): XFile? = null
            override fun list(dir: XFile): List<XFile> =
                if (dir.path == "/a") listOf(live.copy(path = "/a/other"), live) else fs.list(dir)
        })
        assertEquals(live, resolveIndexedEntry(indexed))
        assertEquals(live, resolveIndexedEntry(indexed.copy(isSymbolicLink = false)))
        assertNull(resolveIndexedEntry(indexed.copy(path = "/a/missing")))
    }

    @Test fun indexPropertiesStayBasicAndNeverAccessDisconnectedSource()=runTest(dispatcher) {
        vm.toggle(group()); advanceUntilIdle()
        vm.toggle(source()); advanceUntilIdle()
        val directory=vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().first { it.file.path=="/a" }
        vm.toggle(directory); advanceUntilIdle()
        val file=vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().first { it.file.path=="/a/song.mp3" }
        fs.listed.clear(); fs.opened.clear()
        FsRegistry.unregister(fs.scheme)
        for (node in listOf(null, source(), directory, file)) {
            vm.toggleIndexInfo(node); advanceUntilIdle()
            val card=vm.state.value.rows.filterIsInstance<PaneViewModel.InfoNode>().single()
            assertEquals("index",card.file.scheme)
            assertEquals(listOf(app.getString(com.twig.app.R.string.info_section_basic)),
                com.twig.app.FileInfo.tabs(app,card.file,card.details).map { it.title })
            assertFalse(card.scanning)
            vm.selectInfoTab(card,0)
            vm.updateInfoStats(card,true)
            advanceUntilIdle()
            assertTrue(fs.listed.isEmpty())
            assertTrue(fs.opened.isEmpty())
            vm.toggle(card); advanceUntilIdle()
        }
        val root=vm.indexInfo(null).sections.single().rows
        assertTrue(root.any { it.second==app.getString(com.twig.app.R.string.info_contains_value,2L,3L) })
        assertTrue(root.any { it.second==app.getString(com.twig.app.R.string.info_size_value,com.twig.app.Format.size(17),"17") })
    }

    @Test fun storedPropertiesShowModificationTimeAndDirectChildrenSeparatelyFromTotals()=runTest(dispatcher) {
        val modified = 1_700_000_000_000L
        val root = XFile(fs.scheme,"/a",true,lastModified=modified)
        val child = XFile(fs.scheme,"/a/nested",true,lastModified=modified+1000)
        val song = fs.resolve("/a/song.mp3").copy(lastModified=modified+2000)
        val observation = FileIndexes.runtime(app).observe(root,"generate")!!
        observation.entry(root,child)
        observation.entry(root,song)
        observation.entry(root,fs.resolve("/a/large.bin"))
        observation.entry(child,XFile(fs.scheme,"/a/nested/deep.txt",false,size=4))
        observation.listed(child,ListingState.COMPLETE,200)
        observation.listed(root,ListingState.COMPLETE,200)
        observation.finished(IndexAttempt.COMPLETE)
        vm.toggle(group()); advanceUntilIdle()
        vm.toggle(source()); advanceUntilIdle()
        val directory = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().first { it.file.path=="/a" }
        vm.toggle(directory); advanceUntilIdle()
        val file = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().first { it.file.path==song.path }
        fs.listed.clear(); fs.opened.clear()
        FsRegistry.unregister(fs.scheme)
        val rows = vm.indexInfo(directory).sections.single().rows.toMap()
        assertEquals(com.twig.app.Format.time(modified,app),rows[app.getString(com.twig.app.R.string.info_modified)])
        assertEquals(app.getString(com.twig.app.R.string.info_contains_value,1L,2L),rows[app.getString(com.twig.app.R.string.info_contains)])
        assertEquals(app.getString(com.twig.app.R.string.info_contains_value,1L,3L),rows[app.getString(com.twig.app.R.string.info_contains_all)])
        val fileRows = vm.indexInfo(file).sections.single().rows.toMap()
        assertEquals(com.twig.app.Format.time(song.lastModified,app),fileRows[app.getString(com.twig.app.R.string.info_modified)])
        assertFalse(fileRows.containsKey(app.getString(com.twig.app.R.string.info_contains)))
        val sourceRows = vm.indexInfo(source()).sections.single().rows.toMap()
        assertEquals(app.getString(com.twig.app.R.string.info_unavailable),sourceRows[app.getString(com.twig.app.R.string.info_contains)])
        assertEquals(app.getString(com.twig.app.R.string.info_unavailable),sourceRows[app.getString(com.twig.app.R.string.info_modified)])
        assertTrue(fs.listed.isEmpty())
        assertTrue(fs.opened.isEmpty())
    }

    private fun seedPictures() {
        for ((path, names) in listOf("/a" to listOf("first.jpg", "second.jpg"), "/b" to listOf("third.jpg"))) {
            val root = XFile(fs.scheme,path,true)
            val observation = FileIndexes.runtime(app).observe(root,"generate")!!
            names.forEach { observation.entry(root,XFile(fs.scheme,"$path/$it",false,size=4)) }
            observation.listed(root,ListingState.COMPLETE,200)
            observation.finished(IndexAttempt.COMPLETE)
        }
    }

    @Test fun indexImagePagingAndReturnStayWithinTheOriginalDirectoryOccurrence()=runTest(dispatcher) {
        seedPictures()
        vm.toggle(group()); advanceUntilIdle()
        vm.toggle(source()); advanceUntilIdle()
        val directory = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().first { it.file.path=="/a" }
        vm.toggle(directory); advanceUntilIdle()
        val node = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().first { it.file.name=="second.jpg" }
        fs.listed.clear(); fs.opened.clear(); FsRegistry.unregister(fs.scheme)
        val origin = vm.treeImages(node)
        assertEquals(listOf("first.jpg", "second.jpg"),origin.images.map { it.name })
        assertEquals(1,origin.startIndex)
        val before = vm.state.value.rows.map { it.key }
        assertTrue(vm.revealTreeImage(origin.images.first(),origin))
        advanceUntilIdle()
        assertEquals(directory.key,vm.state.value.currentKey)
        assertEquals(origin.rowKeys[PaneViewModel.fileKey(origin.images.first())],vm.state.value.scrollKey)
        assertEquals(before,vm.state.value.rows.map { it.key })
        assertTrue(fs.listed.isEmpty()); assertTrue(fs.opened.isEmpty())
    }

    @Test fun imageReturnWaitsForForegroundIndexReloadBeforeConsumingItsScrollTarget()=runTest(dispatcher) {
        seedPictures()
        vm.toggle(group()); advanceUntilIdle()
        vm.toggle(source()); advanceUntilIdle()
        val directory = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().first { it.file.path=="/a" }
        vm.toggle(directory); advanceUntilIdle()
        val node = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().first { it.file.name=="first.jpg" }
        val origin = vm.treeImages(node)
        val viewed = origin.images.last()
        val target = origin.rowKeys.getValue(PaneViewModel.fileKey(viewed))
        fs.listed.clear(); fs.opened.clear(); FsRegistry.unregister(fs.scheme)
        vm.refreshOnResume()
        assertTrue(vm.state.value.restoring)
        assertTrue(vm.state.value.rows.none { it.key==target })
        assertTrue(vm.revealTreeImage(viewed,origin))
        assertEquals(target,vm.state.value.scrollKey)
        assertTrue(vm.state.value.restoring)
        advanceUntilIdle()
        assertFalse(vm.state.value.restoring)
        assertTrue(vm.state.value.rows.any { it.key==target })
        assertEquals(target,vm.state.value.scrollKey)
        assertEquals(directory.key,vm.state.value.currentKey)
        assertTrue(fs.listed.isEmpty()); assertTrue(fs.opened.isEmpty())
    }

    @Test fun scopedSearchAndItsLastViewedImageSurviveForegroundReauthorization()=runTest(dispatcher) {
        seedPictures()
        vm.toggle(group()); advanceUntilIdle()
        vm.toggle(source()); advanceUntilIdle()
        val directory = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().first { it.file.path=="/a" }
        vm.startIndexSearch(directory,"*.jpg"); advanceUntilIdle()
        val search = vm.state.value.rows.filterIsInstance<PaneViewModel.SearchNode>().single()
        val node = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().first { it.file.name=="first.jpg" }
        val origin = vm.treeImages(node)
        val viewed = origin.images.last()
        val target = origin.rowKeys.getValue(PaneViewModel.fileKey(viewed))
        fs.listed.clear(); fs.opened.clear(); FsRegistry.unregister(fs.scheme)
        vm.refreshOnResume()
        assertTrue(vm.state.value.restoring)
        assertTrue(vm.state.value.rows.none { it.key==search.key })
        assertTrue(vm.revealTreeImage(viewed,origin))
        advanceUntilIdle()
        assertFalse(vm.state.value.restoring)
        assertTrue(vm.state.value.rows.any { it.key==search.key })
        assertTrue(vm.state.value.rows.any { it.key==target })
        assertEquals(search.key,vm.state.value.currentKey)
        assertEquals(target,vm.state.value.scrollKey)
        assertTrue(fs.listed.isEmpty()); assertTrue(fs.opened.isEmpty())
    }

    @Test fun indexSearchImagesPageAcrossResultsAndNeverRevealALivePathOnReturn()=runTest(dispatcher) {
        seedPictures()
        vm.toggle(group()); advanceUntilIdle()
        vm.startIndexSearch(null,"*.jpg"); advanceUntilIdle()
        val search = vm.state.value.rows.filterIsInstance<PaneViewModel.SearchNode>().single()
        val node = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().first { it.file.name=="first.jpg" }
        fs.listed.clear(); fs.opened.clear(); FsRegistry.unregister(fs.scheme)
        val origin = vm.treeImages(node)
        assertEquals(setOf("first.jpg", "second.jpg", "third.jpg"),origin.images.map { it.name }.toSet())
        val last = origin.images.last()
        assertTrue(vm.revealTreeImage(last,origin))
        advanceUntilIdle()
        assertEquals(search.key,vm.state.value.currentKey)
        assertEquals(origin.rowKeys[PaneViewModel.fileKey(last)],vm.state.value.scrollKey)
        vm.toggle(search)
        val remaining = vm.state.value.rows.map { it.key }
        assertFalse(vm.revealTreeImage(last,origin))
        advanceUntilIdle()
        assertTrue(fs.listed.isEmpty()); assertTrue(fs.opened.isEmpty())
        assertEquals(remaining,vm.state.value.rows.map { it.key })
    }

    @Test fun indexedUsageKeepsTheTreeOrderAndLeavesRowsUncolored() = runTest(dispatcher) {
        vm.toggle(group()); advanceUntilIdle()
        vm.toggle(source()); advanceUntilIdle()
        val directory = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().first { it.file.path == "/a" }
        vm.toggle(directory); advanceUntilIdle()
        DirectoryViewStore.save(app, directory.file, DirectoryView(sort = SortSpec(by = FileSortKey.NAME, reversed = true)))
        vm.resortAll()
        fs.listed.clear(); fs.opened.clear(); FsRegistry.unregister(fs.scheme)

        val result = readUsage(app, directory.file, TreemapScanner(app.cacheDir), library = directory.indexLibrary)
        try {
            assertEquals(listOf("large.bin", "song.mp3"), result.root.children!!.map { it.name })
            assertEquals(listOf(9L, 3L), result.root.children!!.map { it.size })
            vm.retainUsage(result.analysis, result.root)

            fun checkTree() {
                val rows = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>()
                    .filter { it.depth == directory.depth + 1 && it.file.parentPath == directory.file.path }
                assertEquals(listOf("song.mp3", "large.bin"), rows.map { it.file.name })
                assertTrue(rows.all { it.usage == null })
            }
            checkTree()
            vm.refreshOnResume()
            advanceUntilIdle()
            checkTree()
        } finally {
            result.indexed?.close()
        }
        assertTrue(fs.listed.isEmpty()); assertTrue(fs.opened.isEmpty())
    }

    @Test fun fragmentedSourceUsageKeepsItsAnalysisAcrossLayers()=runTest(dispatcher) {
        vm.toggle(group()); advanceUntilIdle()
        val source = source()
        vm.toggle(source); advanceUntilIdle()
        fs.listed.clear(); fs.opened.clear(); FsRegistry.unregister(fs.scheme)
        val result = readUsage(app,source.file,TreemapScanner(app.cacheDir),library=source.indexLibrary)
        assertTrue(result.root.incomplete)
        assertEquals(17L, result.root.size)
        UsageNavigation(app, false, result).use { navigation ->
            val entry = result.root.children!!.first { it.file.path == "/a" }
            assertEquals(12L, entry.size)
            val page = navigation.prepare(entry) {}
            assertSame(result.analysis, page.analysis)
            assertEquals(17L, page.analysis.totalBytes)
            navigation.show(entry, page)
            assertEquals(9L, entry.children!!.first { it.name == "large.bin" }.size)
        }
        assertTrue(fs.listed.isEmpty()); assertTrue(fs.opened.isEmpty())
    }

    @Test fun sourcesUseConnectionPresentationAndBrowseOnlyRecordedChildren()=runTest(dispatcher) {
        vm.toggle(group()); advanceUntilIdle()
        assertEquals(conn.displayLabel(),source().label)
        assertEquals(FileIcons.sourceIconOfType(conn.type),source().sourceIcon)
        fs.listed.clear()
        vm.toggle(source()); advanceUntilIdle()
        val records=vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().filter { it.indexEntry!=null }
        assertEquals(listOf("/a","/b"),records.map { it.file.path })
        assertTrue(records.all { it.indexEntry!!.indexedMs!=null })
        assertTrue(fs.listed.isEmpty())
        fs.listed.clear()
        vm.toggle(records.first()); advanceUntilIdle()
        assertTrue(fs.listed.isEmpty())
        assertTrue(vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().any { it.file.path=="/a/song.mp3" })
        assertEquals(vm.state.value.rows.size,vm.state.value.rows.map { it.key }.distinct().size)
        vm.up()
        assertEquals(source().key,vm.state.value.currentKey)
        assertFalse(vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().any { it.file.path=="/a/song.mp3" })
    }

    @Test fun searchAllWorksBeforeOpeningTheIndexAndAttachesResultsToItsOwnBranch()=runTest(dispatcher) {
        assertFalse(group().expanded)
        vm.startIndexSearch(null,"*.mp3"); advanceUntilIdle()
        val result=vm.state.value.rows.filterIsInstance<PaneViewModel.SearchNode>().single()
        assertEquals("index",result.root.scheme)
        assertEquals(2,result.matchedFiles)
        assertFalse(result.scanning)
        assertTrue(group().expanded)
        assertFalse(vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().any { it.indexRecords })
        assertEquals(2,vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().count { !it.file.isDir })

        vm.toggle(group())
        advanceUntilIdle()
        assertFalse(group().expanded)
        assertFalse(vm.state.value.rows.any { it is PaneViewModel.SearchNode || it is PaneViewModel.FileNode && it.indexBrowse })
    }

    @Test fun openingAnUnrelatedBranchFoldsTheIndexSearchOnlyInAccordionMode() = runTest(dispatcher) {
        for (multiple in listOf(false, true)) {
            Prefs.setAllowMultipleExpandedNodes(app, multiple)
            vm.collapseAll()
            vm.startIndexSearch(null, "*.mp3")
            advanceUntilIdle()

            val ftp = vm.state.value.rows.filterIsInstance<PaneViewModel.GroupNode>().single { it.id == "ftp" }
            vm.toggle(ftp)
            advanceUntilIdle()

            assertEquals(multiple, group().expanded)
            assertEquals(multiple, vm.state.value.rows.any { it is PaneViewModel.SearchNode })
        }
    }

    @Test fun locatingAFileFromOutsideIndexSearchReopensItsLiveDirectory() = runTest(dispatcher) {
        val target = XFile(fs.scheme, "/a", isDir = true)
        val file = fs.resolve("/a/song.mp3")
        vm.revealPath(target, focus = file)
        advanceUntilIdle()
        vm.toggle(group())
        advanceUntilIdle()
        vm.startIndexSearch(null, "*.mp3")
        advanceUntilIdle()
        assertTrue(vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>()
            .single { it.file.path == file.path }.indexBrowse)

        assertTrue(vm.revealViewedFile(file))
        assertTrue(vm.state.value.restoring)
        advanceUntilIdle()

        val state = vm.state.value
        val row = state.rows.filterIsInstance<PaneViewModel.FileNode>().single { it.file.path == file.path }
        assertFalse(row.indexBrowse)
        assertEquals(row.key, state.scrollKey)
        assertEquals(PaneViewModel.fileKey(target), state.currentKey)
        assertFalse(state.restoring)
        assertFalse(group().expanded)
    }

    @Test fun tappingAnIndexedDirectoryClosesItsSearchWithOrWithoutAnOpenListing() = runTest(dispatcher) {
        vm.toggle(group())
        advanceUntilIdle()
        vm.toggle(source())
        advanceUntilIdle()
        fun directory() = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>()
            .single { it.indexEntry?.entry?.path == "/a" }

        vm.toggle(directory())
        advanceUntilIdle()
        for (expanded in listOf(true, false)) {
            assertEquals(expanded, directory().expanded)
            vm.startIndexSearch(directory(), "*.mp3")
            advanceUntilIdle()
            assertEquals(1, vm.state.value.rows.filterIsInstance<PaneViewModel.SearchNode>().single().matchedFiles)
            assertTrue(directory().expanded)
            assertEquals(expanded, vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>()
                .any { it.indexEntry?.entry?.path == "/a/large.bin" })

            vm.toggle(directory())
            advanceUntilIdle()
            assertFalse(directory().expanded)
            assertFalse(vm.state.value.rows.any { it is PaneViewModel.SearchNode })
            assertFalse(vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().any { it.file.path == "/a/song.mp3" })
        }

        vm.toggle(directory())
        advanceUntilIdle()
        assertTrue(directory().expanded)
    }

    @Test fun storedSearchAppliesSizeBoundsAndRetainsTheEnteredFilter() = runTest(dispatcher) {
        val filter = com.twig.app.index.IndexFilter(minBytes = 4, maxBytes = 5)
        val sizeInput = "4" to "5"
        vm.startIndexSearch(null, "*.mp3", filter, sizeInput)
        advanceUntilIdle()

        val search = vm.state.value.rows.filterIsInstance<PaneViewModel.SearchNode>().single()
        assertEquals(filter, search.filter)
        assertEquals(sizeInput, search.sizeInput)
        assertEquals(1, search.matchedFiles)
        val hit = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().single { it.indexBrowse }
        assertEquals("/b/other.mp3", hit.file.path)
        assertNull(hit.indexEntry?.indexedMs)
    }

    @Test fun disconnectedSourceCanBrowseSearchExcludeAndAnalyzeOnlyItsDatabase()=runTest(dispatcher) {
        val sourceId=FileIndexes.connectionSource(conn.label())
        val runtime=FileIndexes.runtime(app)
        val repository=runtime.repository(sourceId)
        fun dir(path: String)=com.twig.app.index.IndexEntry(path,path,path.substringAfterLast('/'),com.twig.app.index.IndexKind.DIRECTORY)
        fun leaf(path: String,size: Long)=com.twig.app.index.IndexEntry(path,path,path.substringAfterLast('/'),com.twig.app.index.IndexKind.FILE,size)
        repository.begin(dir("/usage"),"generate")!!.use { writer ->
            writer.listing("/usage",listOf(dir("/usage/deep"),leaf("/usage/item",3)),coveredMs=100)
            writer.listing("/usage/deep",listOf(leaf("/usage/deep/child",7)),coveredMs=100)
            writer.finish(IndexAttempt.LIMITED)
        }
        FsRegistry.unregister(fs.scheme)
        fs.listed.clear(); fs.opened.clear()
        vm.toggle(group()); advanceUntilIdle()
        vm.toggle(source()); advanceUntilIdle()
        val directory=vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().single { it.indexEntry?.entry?.path=="/a" }
        vm.toggle(directory); advanceUntilIdle()
        vm.startIndexSearch(directory,"*.mp3"); advanceUntilIdle()
        assertEquals(1,vm.state.value.rows.filterIsInstance<PaneViewModel.SearchNode>().single().matchedFiles)
        assertFalse(FsRegistry.all().any { it.scheme==fs.scheme })
        ScanExclusionSettings.setUsageUseIndex(app,false)
        val forest=readUsage(app,fs.root(),TreemapScanner(app.cacheDir),library=sourceId)
        assertEquals(27L,forest.root.size)
        assertEquals(setOf("/a","/b","/usage"),forest.root.children!!.map { it.file.path }.toSet())
        UsageNavigation(app,false,forest).use { navigation ->
            val branch=forest.root.children!!.single { it.file.path=="/a" }
            val page=navigation.prepare(branch) {}
            assertEquals(12L,page.root.size)
            page.indexed?.close()
        }
        val target=XFile(fs.scheme,"/usage",true,canWrite=false)
        val result=readUsage(app,target,TreemapScanner(app.cacheDir),forceLive=true,library=sourceId)
        assertEquals(10L,result.root.size)
        assertTrue(result.indexed!!.metadataOnly)
        assertTrue(result.root.incomplete)
        UsageNavigation(app,true,result).use { navigation ->
            val deep=result.root.children!!.single { it.file.path=="/usage/deep" }
            val page=navigation.prepare(deep) {}
            assertEquals(7L,page.root.size)
            assertEquals(listOf("/usage/deep/child"),page.root.children!!.map { it.file.path })
        }
        try {
            readUsage(app,XFile(fs.scheme,"/missing",true),TreemapScanner(app.cacheDir),library=sourceId)
            fail("Missing metadata must not start a live scan")
        } catch (_: com.twig.app.index.IndexAccessException) { }
        runtime.deleteStored(directory.file, exclude = true, source = sourceId)
        assertTrue(runtime.browseLibrary(sourceId,directory.file,false).isEmpty())
        assertTrue(fs.listed.isEmpty()); assertTrue(fs.opened.isEmpty())
    }

    @Test fun indexListingsFollowGlobalAndDirectorySortWithoutBackendReads()=runTest(dispatcher) {
        Prefs.setThumbs(app,false)
        vm.toggle(group()); advanceUntilIdle()
        vm.toggle(source()); advanceUntilIdle()
        fs.listed.clear()
        fun records()=vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().filter { it.indexEntry!=null }
        vm.setSort(SortSpec(folderBy = FolderSortKey.NAME, folderReversed = true))
        assertEquals(listOf("/b","/a"),records().map { it.file.path })
        assertTrue(fs.listed.isEmpty())
        vm.setSort(SortSpec())
        assertEquals(listOf("/a","/b"),records().map { it.file.path })
        val directory=records().first()
        vm.toggle(directory); advanceUntilIdle()
        fs.listed.clear()
        val scope=directory.file
        DirectoryViewStore.save(app,scope,DirectoryView(sort=SortSpec(by=FileSortKey.SIZE,reversed=true)))
        vm.resortAll()
        fun leaves()=records().filter { !it.file.isDir }.map { it.file.name }
        assertEquals(listOf("large.bin","song.mp3"),leaves())
        assertTrue(fs.listed.isEmpty())
        vm.reloadIndexBrowser(); advanceUntilIdle()
        assertEquals(listOf("large.bin","song.mp3"),leaves())
        DirectoryViewStore.save(app,scope,DirectoryView(sort=SortSpec(by=FileSortKey.NAME,reversed=true)))
        vm.resortAll()
        assertEquals(listOf("song.mp3","large.bin"),leaves())
    }

    @Test fun indexedRowsAndSearchResultsCannotBecomeWritableDestinations()=runTest(dispatcher) {
        assertTrue(fs.root().isWritableDir())
        vm.toggle(group()); advanceUntilIdle()
        vm.toggle(source()); advanceUntilIdle()
        assertFalse(vm.currentDir!!.isWritableDir())
        val directory=vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().first { it.indexEntry!=null }
        assertFalse(directory.file.isMutable())
        vm.toggle(directory); advanceUntilIdle()
        assertFalse(vm.currentDir!!.isWritableDir())
        assertTrue(vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().filter { it.indexBrowse }.all { !it.file.canWrite })
        vm.startIndexSearch(directory,"*.mp3"); advanceUntilIdle()
        val result=vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().single { !it.file.isDir && it.keyPrefix.startsWith("index:search:") }
        assertTrue(result.indexBrowse)
        assertFalse(result.file.isMutable())
        assertEquals("/a/song.mp3",result.file.path)
    }

    @Test fun foregroundReloadDiscardsPendingListingAndAllowsRetry() = runTest(dispatcher) {
        vm.toggle(group())
        advanceUntilIdle()
        fs.listed.clear()
        vm.toggle(source())
        assertTrue(source().loading)
        vm.reloadIndexBrowser(clearBeforeRead = true)
        advanceUntilIdle()
        assertFalse(source().loading)
        assertFalse(source().expanded)
        assertFalse(vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().any { it.indexEntry != null })

        vm.toggle(source())
        advanceUntilIdle()
        assertTrue(source().expanded)
        assertEquals(listOf("/a", "/b"), vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>()
            .filter { it.indexEntry != null }.map { it.file.path })
        assertTrue(fs.listed.isEmpty())
    }

    @Test fun collapsingDuringReloadDoesNotReopenTheBranch() = runTest(dispatcher) {
        vm.toggle(group())
        advanceUntilIdle()
        vm.toggle(source())
        advanceUntilIdle()
        vm.reloadIndexBrowser()
        vm.collapseAll()
        vm.reloadIndexBrowser(clearBeforeRead = true)
        advanceUntilIdle()
        assertFalse(group().expanded)
        assertFalse(vm.state.value.restoring)
        assertFalse(vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().any { it.indexBrowse })
    }

    @Test fun refreshingIndexKeepsVisibleRowsSelectionAndSearchWhileWorkersRun()=runTest(dispatcher) {
        vm.toggle(group()); advanceUntilIdle()
        vm.toggle(source()); advanceUntilIdle()
        val directory=vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().first { it.indexEntry!=null }
        vm.toggle(directory); advanceUntilIdle()
        vm.startIndexSearch(directory,"*.mp3"); advanceUntilIdle()
        val before=vm.state.value
        vm.reloadIndexBrowser()
        assertEquals(before.rows,vm.state.value.rows)
        assertEquals(before.currentKey,vm.state.value.currentKey)
        vm.reloadIndexBrowser()
        advanceUntilIdle()
        assertEquals(before.rows.map { it.key },vm.state.value.rows.map { it.key })
        assertEquals(before.currentKey,vm.state.value.currentKey)
        assertEquals(1,vm.state.value.rows.filterIsInstance<PaneViewModel.SearchNode>().single().matchedFiles)
    }

    @Test fun actionSearchTracksTheSelectedIndexScopeAndItsResults()=runTest(dispatcher) {
        vm.toggle(group()); advanceUntilIdle()
        assertEquals(group(),vm.indexSearchTarget())
        val source=source()
        vm.toggle(source); advanceUntilIdle()
        assertEquals(source.key,vm.indexSearchTarget()!!.key)
        val directory=vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().first { it.indexEntry!=null }
        vm.toggle(directory); advanceUntilIdle()
        assertEquals(directory.key,vm.indexSearchTarget()!!.key)
        vm.startIndexSearch(directory,"*.mp3"); advanceUntilIdle()
        assertEquals(directory.key,vm.indexSearchTarget()!!.key)
        assertEquals(1,vm.state.value.rows.filterIsInstance<PaneViewModel.SearchNode>().single().matchedFiles)
    }

    @Test fun parentGenerationKeepsExplicitExclusionsOutOfCoverageAndTheBrowser()=runTest(dispatcher) {
        val excluded=XFile(fs.scheme,"/a",true)
        FileIndexes.runtime(app).deleteStored(excluded, exclude = true)
        scanSearch(fs.root(),"no-match",FileIndexes.observations(app,"generate")).toList()
        val runtime=FileIndexes.runtime(app)
        val rows=runtime.browse(fs.root(),false)
        assertEquals(listOf("/b"),rows.map { it.entry.path })
        assertEquals(1L,runtime.browse(fs.root(),true).single().totals!!.files)
        assertTrue(runtime.hasCompleteCoverage(fs.root()))
    }

    @Test fun exclusionRemovesFactsAndPersistsTheScope()=runTest(dispatcher) {
        vm.toggle(group()); advanceUntilIdle()
        vm.toggle(source()); advanceUntilIdle()
        val target=vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().single { it.indexEntry?.entry?.path=="/a" }
        vm.deleteIndex(target, exclude = true); advanceUntilIdle()
        assertEquals(mapOf("/" to "/a/\n"), ScanExclusionSettings.load(app,target.file).directories)
        assertFalse(vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().any { it.indexEntry?.entry?.path=="/a" })
        assertTrue(FileIndexes.runtime(app).browse(XFile(fs.scheme,"/a",true),false).isEmpty())
        assertEquals(1,FileIndexes.runtime(app).browse(fs.root(),true).size)
    }

    @Test fun deletingLibraryKeepsConnectionFilesAndScanRules() = runTest(dispatcher) {
        vm.toggle(group()); advanceUntilIdle()
        vm.toggle(source()); advanceUntilIdle()
        val runtime = FileIndexes.runtime(app)
        assertEquals(2, runtime.browse(fs.root(), true).size)
        val directory = XFile(fs.scheme, "/a", true)
        ScanExclusionSettings.excludeFromParent(app, directory)

        vm.deleteIndex(source()); advanceUntilIdle()

        assertTrue(runtime.browse(fs.root(), true).isEmpty())
        assertFalse(vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().any { it.indexRecords })
        assertTrue(ConnectionStore.all(app).any { it.label() == conn.label() })
        assertEquals(setOf("song.mp3", "large.bin"), fs.list(directory).map { it.name }.toSet())
        assertEquals(mapOf("/" to "/a/\n"), ScanExclusionSettings.load(app, directory).directories)
    }

    @Test fun deletingDirectoryIndexKeepsSiblingAndAllowsRegeneration() = runTest(dispatcher) {
        vm.toggle(group()); advanceUntilIdle()
        vm.toggle(source()); advanceUntilIdle()
        val runtime = FileIndexes.runtime(app)
        val target = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>()
            .single { it.indexEntry?.entry?.path == "/a" }

        vm.deleteIndex(target); advanceUntilIdle()
        assertTrue(ScanExclusionSettings.load(app, target.file).directories.isEmpty())
        assertEquals(listOf("/b"), runtime.browse(fs.root(), true).map { it.entry.path })

        scanSearch(fs.root(), "no-match", FileIndexes.observations(app, "generate")).toList()
        assertEquals(listOf("/a", "/b"), runtime.browse(fs.root(), false).map { it.entry.path }.sorted())
    }
}
