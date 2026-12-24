package com.twig.app.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.twig.app.index.FileIndexes
import com.twig.core.FileSystem
import com.twig.core.FsRegistry
import com.twig.core.XFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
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
import com.twig.app.ui.pane.PaneViewModel

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LargePhotoSearchTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var app: Application
    private var previous: FileSystem? = null

    @Before fun setup() {
        app = ApplicationProvider.getApplicationContext()
        Dispatchers.setMain(dispatcher)
        previous = FsRegistry.unregister("file")
    }

    @After fun cleanup() {
        FileIndexes.resetForTests(app)
        FsRegistry.unregister("file")
        previous?.let(FsRegistry::register)
        Dispatchers.resetMain()
    }

    @Test fun photoResultsUnderAndroidDataReachTheLimitAndCanBeCollapsed() = runTest(dispatcher) {
        val root = XFile("file", "/storage/emulated/0/Android/data/com.example/files/cache", true)
        val names = (0 until 5020).map { "photo$it.jpg" }
        val fs = FakeFileSystem("file", mapOf(root.path to names), names.associate { "${root.path}/$it" to "x" })
        FsRegistry.register(fs)
        val vm = PaneViewModel(app).apply { io = dispatcher; lockRoot = root }
        vm.refreshTree()
        vm.startSearch(root, "jpg", forceLive = true)
        val complete = vm.state.first { state ->
            state.rows.filterIsInstance<PaneViewModel.SearchNode>().singleOrNull()?.scanning == false
        }
        val search = complete.rows.filterIsInstance<PaneViewModel.SearchNode>().single()
        assertEquals(5000, search.matchedFiles)
        assertTrue(search.truncated)
        assertFalse(search.failed)
        assertEquals(5000, complete.rows.filterIsInstance<PaneViewModel.FileNode>().count { !it.file.isDir })
        assertFalse(complete.rows.any { it is PaneViewModel.ActionNode && it.id.startsWith("grant_android_data:") })
        vm.toggle(search)
        assertFalse(vm.state.value.rows.any { it is PaneViewModel.SearchNode })
    }
}
