package com.twig.app.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.DirectoryView
import com.twig.app.DirectoryViewStore
import com.twig.app.FileSortKey
import com.twig.app.Prefs
import com.twig.app.SavedConnection
import com.twig.app.SortSpec
import com.twig.core.FsRegistry
import com.twig.core.XFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.twig.app.ui.pane.PaneViewModel

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SearchSortTest {

    private lateinit var app: Application
    private lateinit var vm: PaneViewModel
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setup() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("twig_sort", 0).edit().clear().commit()
        app.getSharedPreferences(DirectoryViewStore.FILE, 0).edit().clear().commit()
        Prefs.setThumbs(app, false)
        Dispatchers.setMain(dispatcher)
        vm = PaneViewModel(app).apply { io = dispatcher }
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun server(host: String): XFile {
        val conn = SavedConnection(type = "sftp", host = host, user = "u")
        ConnectionStore.save(app, conn)
        val scheme = Connections.schemeOf(conn)
        FsRegistry.register(
            FakeFileSystem(
                scheme,
                dirs = mapOf("/" to listOf("small.txt", "big.txt", "mid.txt")),
                files = mapOf("/small.txt" to "1", "/big.txt" to "12345", "/mid.txt" to "123"),
            ),
        )
        return XFile(scheme, "/", isDir = true)
    }

    private fun resultNames() = vm.state.value.rows
        .filterIsInstance<PaneViewModel.FileNode>()
        .filter { it.searchGroupKey != null }
        .map { it.file.name }

    @Test
    fun `search results follow the global sort and the searched directory override`() = runTest(dispatcher) {
        val root = server("search-sort.test")
        vm.revealPath(root)
        advanceUntilIdle()
        vm.setSort(SortSpec(by = FileSortKey.SIZE, reversed = true))

        vm.startSearch(root, "*.txt", forceLive = true)
        vm.state.first { state ->
            state.rows.filterIsInstance<PaneViewModel.SearchNode>().singleOrNull()?.scanning == false
        }
        assertEquals(listOf("big.txt", "mid.txt", "small.txt"), resultNames())

        DirectoryViewStore.save(app, root, DirectoryView(sort = SortSpec(by = FileSortKey.NAME, reversed = true)))
        vm.resortAll()
        assertEquals(listOf("small.txt", "mid.txt", "big.txt"), resultNames())
    }
}
