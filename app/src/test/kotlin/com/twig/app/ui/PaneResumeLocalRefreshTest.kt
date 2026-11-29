package com.twig.app.ui

import android.app.Application
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import com.twig.core.FileSystem
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The resume path: coming back from a file view must not re-read the whole tree.
 *
 * Every expanded local directory has a file watcher, so a resume only has to re-read the
 * current directory — unless a watcher event was missed while the app was in the background,
 * which is what [PaneViewModel.refreshOnResume]'s flag is for.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PaneResumeLocalRefreshTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var app: Application
    private lateinit var vm: PaneViewModel
    private val listed = mutableListOf<String>()
    private lateinit var delegate: LocalFileSystem

    @Before fun setup() {
        app = ApplicationProvider.getApplicationContext()
        Dispatchers.setMain(dispatcher)
        delegate = LocalFileSystem()
        FsRegistry.register(object : FileSystem by delegate {
            override fun list(dir: XFile): List<XFile> {
                listed += dir.path
                return delegate.list(dir)
            }
        })
        vm = PaneViewModel(app).apply { io = dispatcher }
    }

    @After fun tearDown() {
        FsRegistry.unregister("file")
        Dispatchers.resetMain()
    }

    @Test fun `resume re-reads the current directory only, and the expanded ones on a missed event`() = runTest {
        val ext = Environment.getExternalStorageDirectory()
        val mid = File(ext, "resume-mid").apply { mkdirs() }
        val deep = File(mid, "leaf").apply { mkdirs() }
        File(deep, "one.txt").writeText("x")

        vm.revealPath(XFile("file", deep.path, isDir = true))
        advanceUntilIdle()
        assertTrue("the leaf should be in the tree", vm.state.value.rows.any { it.key == "f:file:${deep.path}" })

        listed.clear()
        vm.refreshOnResume()
        advanceUntilIdle()
        assertEquals(
            "only the current directory is re-read on a plain resume",
            listOf(deep.path),
            listed.filter { it.startsWith(ext.path) },
        )

        listed.clear()
        vm.refreshOnResume(reReadExpanded = true)
        advanceUntilIdle()
        val reread = listed.filter { it.startsWith(ext.path) }
        assertTrue("the missed event must re-read the expanded directories", reread.contains(mid.path))
        assertTrue("the missed event must re-read the expanded directories", reread.contains(deep.path))
    }
}
