package com.twig.app.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.twig.core.XFile
import com.twig.app.Prefs
import com.twig.app.DirectoryView
import com.twig.app.DirectoryViewStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TreeUsageTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var dir: File
    private lateinit var vm: PaneViewModel
    private lateinit var scan: TreemapEntry
    private lateinit var analysis: UsageAnalysis

    @Before fun setup() {
        Dispatchers.setMain(dispatcher)
        val app = ApplicationProvider.getApplicationContext<Application>()
        dir = File(app.cacheDir, "tree-usage").apply { mkdirs() }
        File(dir, "small").mkdirs()
        File(dir, "small/a.txt").writeText("12")
        File(dir, "large").mkdirs()
        File(dir, "large/z.txt").writeText("12345678")
        File(dir, "middle.txt").writeText("1234")
        vm = PaneViewModel(app).apply {
            io = dispatcher
            lockRoot = XFile("file", dir.path, isDir = true)
        }
        // Build the snapshot explicitly to keep these lifecycle tests independent of local walkers.
        fun entry(file: File, parent: TreemapEntry?): TreemapEntry {
            val node = TreemapEntry(XFile("file", file.path, isDir = file.isDirectory, size = file.length()),
                file.isDirectory, if (file.isFile) file.length() else 0, if (file.isDirectory) arrayListOf() else null, parent)
            file.listFiles()?.forEach { child -> node.children!!.add(entry(child, node)) }
            if (file.isDirectory) node.size = node.children!!.sumOf { it.size }
            return node
        }
        scan = entry(dir, null)
        analysis = UsageAnalysis(scan.file,scan.size)
    }

    @After fun cleanup() {
        Dispatchers.resetMain()
        dir.deleteRecursively()
    }

    private fun rows() = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>()
    private fun row(path: String) = rows().first { it.file.path == path }
    private fun TestScope.open() {
        vm.bootstrap()
        vm.toggle(row(dir.path))
        advanceUntilIdle()
        vm.toggle(row(File(dir, "large").path))
        advanceUntilIdle()
    }

    @Test fun `scan preserves expansion and sorts mixed siblings by recursive bytes`() = runTest(dispatcher) {
        open()
        val expanded = rows().filter { it.expanded }.map { it.key }.toSet()
        vm.retainUsage(analysis, scan)
        assertEquals(expanded, rows().filter { it.expanded }.map { it.key }.toSet())
        assertEquals(listOf("large", "middle.txt", "small"), rows().filter { it.depth == 1 }.map { it.file.name })
        assertEquals(14L, row(dir.path).usage!!.bytes)
        assertEquals(0f, row(dir.path).usage!!.fraction, 0f)
        assertEquals(8L, row(File(dir, "large").path).usage!!.bytes)
        assertEquals(8f / 14f, row(File(dir, "large").path).usage!!.fraction, 0.0001f)
        assertEquals(8f / 14f, row(File(dir, "large/z.txt").path).usage!!.fraction, 0.0001f)
        vm.resortAll()
        assertEquals(listOf("large", "middle.txt", "small"), rows().filter { it.depth == 1 }.map { it.file.name })
    }

    @Test fun `mounted archive analysis retains its original visible target`() = runTest(dispatcher) {
        val archive = File(dir,"archive.zip").apply { writeText("archive") }
        open()
        val target = row(archive.path)
        val mounted = TreemapEntry(XFile("archive-test","/",true),true,8,ArrayList(),null)
        vm.retainUsage(UsageAnalysis(target.file,8),mounted,anchorKey=target.key)
        assertEquals(8L,row(archive.path).usage!!.bytes)
        assertEquals(0f,row(archive.path).usage!!.fraction,0f)
    }

    @Test fun `loaded treemap layers merge into tree totals using the original denominator`() = runTest(dispatcher) {
        open()
        val large = scan.children!!.single { it.name == "large" }
        val leaf = large.children!!.single()
        large.children!!.clear()
        vm.retainUsage(analysis, scan)
        assertNull(row(leaf.file.path).usage)
        // Navigation releases the previous visible layer before publishing the next one.
        scan.children!!.clear()
        large.children!!.add(leaf)
        vm.retainUsage(analysis, scan, large)
        assertEquals(8L, row(leaf.file.path).usage!!.bytes)
        assertEquals(8f / 14f, row(leaf.file.path).usage!!.fraction, 0.0001f)
        assertEquals(2L, row(File(dir, "small").path).usage!!.bytes)
        assertEquals(4L, row(File(dir, "middle.txt").path).usage!!.bytes)
        assertEquals(0f, row(dir.path).usage!!.fraction, 0f)
        // Returning to the analysis root is another loaded page, not a new analysis.
        vm.retainUsage(analysis, scan, scan)
        assertEquals(8f / 14f, row(leaf.file.path).usage!!.fraction, 0.0001f)
        assertEquals(2L, row(File(dir, "small").path).usage!!.bytes)
        vm.toggle(row(large.file.path)); advanceUntilIdle()
        vm.toggle(row(large.file.path)); advanceUntilIdle()
        assertEquals(8f / 14f, row(leaf.file.path).usage!!.fraction, 0.0001f)
        vm.collapseAll()
        assertTrue(rows().all { it.usage == null })
    }

    @Test fun `folding child preserves scan until the scan target folds`() = runTest(dispatcher) {
        open()
        vm.retainUsage(analysis, scan)
        val large = File(dir, "large").path
        vm.toggle(row(large))
        advanceUntilIdle()
        assertEquals(8L, row(large).usage!!.bytes)
        vm.toggle(row(large))
        advanceUntilIdle()
        assertEquals(8L, row(File(dir, "large/z.txt").path).usage!!.bytes)
        assertEquals(8f / 14f, row(File(dir, "large/z.txt").path).usage!!.fraction, 0.0001f)
        vm.toggle(row(dir.path))
        advanceUntilIdle()
        vm.toggle(row(dir.path))
        advanceUntilIdle()
        assertTrue(rows().all { it.usage == null })
    }

    @Test fun `accordion folding a child preserves the target scan`() = runTest(dispatcher) {
        open()
        vm.retainUsage(analysis, scan)
        vm.toggle(row(File(dir, "small").path))
        advanceUntilIdle()
        assertEquals(2f / 14f, row(File(dir, "small/a.txt").path).usage!!.fraction, 0.0001f)
        vm.toggle(row(File(dir, "large").path))
        advanceUntilIdle()
        assertEquals(8L, row(File(dir, "large/z.txt").path).usage!!.bytes)
        assertEquals(8f / 14f, row(File(dir, "large/z.txt").path).usage!!.fraction, 0.0001f)
        vm.collapseAll()
        assertTrue(rows().all { it.usage == null })
    }

    @Test fun `usage temporarily overrides global and directory grids and restores them after folding target`() = runTest(dispatcher) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val previousGrid = Prefs.thumbsGrid(app)
        val large = XFile("file", File(dir, "large").path, isDir = true)
        val previousView = DirectoryViewStore.get(DirectoryViewStore.load(app), large)
        try {
            Prefs.setThumbsGrid(app, 2)
            DirectoryViewStore.save(app, large, DirectoryView(gridMode = 1))
            vm.refreshSortAndView()
            open()
            assertEquals(2, row(File(dir, "middle.txt").path).gridMode)
            assertEquals(1, row(File(dir, "large/z.txt").path).gridMode)
            vm.retainUsage(analysis, scan)
            assertTrue(rows().all { it.gridMode == 0 })
            vm.toggle(row(large.path))
            advanceUntilIdle()
            vm.toggle(row(large.path))
            advanceUntilIdle()
            assertTrue(rows().all { it.gridMode == 0 })
            vm.toggle(row(dir.path))
            advanceUntilIdle()
            vm.toggle(row(dir.path))
            advanceUntilIdle()
            vm.toggle(row(large.path))
            advanceUntilIdle()
            assertEquals(2, row(File(dir, "middle.txt").path).gridMode)
            assertEquals(1, row(File(dir, "large/z.txt").path).gridMode)
            assertEquals(2, Prefs.thumbsGrid(app))
            assertEquals(1, DirectoryViewStore.get(DirectoryViewStore.load(app), large)!!.gridMode)
        } finally {
            Prefs.setThumbsGrid(app, previousGrid)
            DirectoryViewStore.save(app, large, previousView ?: DirectoryView())
        }
    }

    @Test fun `accordion collapse clears analysis of the abandoned branch`() = runTest(dispatcher) {
        open()
        val large = File(dir, "large").path
        val subtree = scan.children!!.first { it.file.path == large }
        vm.retainUsage(UsageAnalysis(row(large).file,subtree.size),subtree)
        vm.toggle(row(File(dir, "small").path))
        advanceUntilIdle()
        vm.toggle(row(large))
        advanceUntilIdle()
        assertNull(row(File(dir, "large/z.txt").path).usage)
        vm.collapseAll()
        assertTrue(rows().all { it.usage == null })
    }
}
