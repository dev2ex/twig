package com.twig.app.ui.index

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.SavedConnection
import com.twig.app.secure.Secrets
import com.twig.core.FsRegistry
import com.twig.core.XFile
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
import com.twig.app.ui.pane.PaneViewModel
import com.twig.app.ui.FakeFileSystem

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class PortableIndexMenuTest {
    private lateinit var app: Application
    private lateinit var vm: PaneViewModel
    private lateinit var fs: FakeFileSystem
    private lateinit var conn: SavedConnection
    private val dispatcher = StandardTestDispatcher()
    @Before fun setup() {
        app = ApplicationProvider.getApplicationContext()
        Secrets.reset(app)
        app.getSharedPreferences(ConnectionStore.FILE,0).edit().clear().commit()
        Dispatchers.setMain(dispatcher)
        conn = SavedConnection("ftp","portable-menu-test",user="alice")
        ConnectionStore.save(app,conn)
        fs = FakeFileSystem(Connections.schemeOf(conn),mapOf("/" to listOf(".twigindex.db","child"),
            "/child" to listOf(".twigindex.db")),mapOf("/.twigindex.db" to "root","/child/.twigindex.db" to "child"),
            times=mapOf("/.twigindex.db" to 123L))
        FsRegistry.register(fs)
        vm = PaneViewModel(app).apply { io=dispatcher }
    }
    @After fun cleanup() {
        FsRegistry.unregister(fs.scheme)
        Dispatchers.resetMain()
        Secrets.reset(app)
    }
    @Test fun cachedServerAndDirectoryListingsFindHiddenIndexWithoutExtraRequests() = runTest(dispatcher) {
        vm.revealUnder("s:${conn.label()}",null,"/child")
        advanceUntilIdle()
        val before = fs.listed.toList()
        assertEquals(123L,vm.portableIndexFile(fs.root())!!.lastModified)
        assertEquals("/child/.twigindex.db",vm.portableIndexFile(XFile(fs.scheme,"/child",true))!!.path)
        assertNull(vm.portableIndexFile(XFile(fs.scheme,"/unopened",true)))
        assertNull(vm.portableIndexFile(XFile(fs.scheme,"/child",true,isSymbolicLink=true)))
        assertNull(vm.portableIndexFile(XFile("file","/",true)))
        assertEquals(before,fs.listed)
    }
}
