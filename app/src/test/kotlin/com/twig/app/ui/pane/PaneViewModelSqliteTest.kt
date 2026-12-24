package com.twig.app.ui.pane

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.os.Environment
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.twig.core.FsRegistry
import com.twig.fs.local.LocalFileSystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.util.UUID
import com.twig.app.ui.OpenType
import com.twig.app.ui.pane.SqliteDataNode
import com.twig.app.ui.pane.SqliteNode
import com.twig.app.ui.pane.SqliteQueryNode
import com.twig.app.ui.pane.SqliteSearchNode
import com.twig.app.ui.pane.SqliteTableNode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PaneViewModelSqliteTest {
    @Test fun `SQLite shortcut opens a renamed database in a temporary tree row`() = runTest {
        val app: Application = ApplicationProvider.getApplicationContext()
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val file = File(app.cacheDir, "shortcut-${UUID.randomUUID()}.dat")
        val vm = PaneViewModel(app).apply { io = dispatcher }
        store.put("shortcut", vm)
        try {
            FsRegistry.register(LocalFileSystem())
            SQLiteDatabase.openOrCreateDatabase(file, null).use { it.execSQL("CREATE TABLE entries(id INTEGER)") }
            vm.mountTypedFile(com.twig.core.XFile("file", file.path, isDir = false), OpenType.SQLITE, parent = null)
            advanceUntilIdle()
            assertTrue(vm.state.value.rows.any { it is SqliteTableNode && it.state.table.name == "entries" })
            assertEquals(file.path, vm.sqlitePathTarget()?.file?.path)
            assertEquals(listOf(file.name), vm.pathSegments().map { it.label })
            assertNull(vm.state.value.openAsFallback)
        } finally {
            store.clear()
            advanceUntilIdle()
            Dispatchers.resetMain()
            file.delete()
        }
    }

    @Test fun `SQL opens a collapsed database and never becomes a filesystem selection or auto-runs on reopen`() = runTest {
        val app: Application = ApplicationProvider.getApplicationContext()
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val root = Environment.getExternalStorageDirectory()
        val file = File(root, "query-${UUID.randomUUID()}.db")
        val vm = PaneViewModel(app).apply { io = dispatcher }
        store.put("query", vm)
        try {
            FsRegistry.register(LocalFileSystem())
            SQLiteDatabase.openOrCreateDatabase(file, null).use { it.execSQL("CREATE TABLE entries(id INTEGER)") }
            vm.bootstrap(listOf("file\t${root.path}"))
            advanceUntilIdle()
            fun database() = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().single { it.file.path == file.path }
            assertFalse(database().expanded)
            val directory = vm.state.value.currentDir
            vm.startSqliteSql(database(), "SELECT 42 AS value")
            advanceUntilIdle()
            val query = vm.state.value.rows.filterIsInstance<SqliteQueryNode>().single()
            assertFalse(query.running)
            assertNull(query.error)
            assertEquals(1L, query.state!!.count)
            assertEquals(database().key, vm.sqliteSearchTarget()!!.key)
            assertEquals(database().file, vm.sqlitePathTarget()?.file)
            assertEquals(database().file, vm.pathSegments().last().file)
            assertEquals(directory, vm.state.value.currentDir)
            assertNull(vm.currentSelection())
            vm.selectPathSegment(database().key)
            assertEquals(database().key, vm.state.value.currentKey)
            assertEquals(directory, vm.state.value.currentDir)
            assertEquals("42", vm.sqliteCell(vm.state.value.rows.filterIsInstance<SqliteDataNode>().single(), 0, 0)!!.text)
            vm.toggle(query)
            advanceUntilIdle()
            assertTrue(vm.state.value.rows.none { it is SqliteDataNode })
            vm.toggle(database())
            advanceUntilIdle()
            vm.toggle(database())
            advanceUntilIdle()
            assertTrue(vm.state.value.rows.none { it is SqliteQueryNode })
            assertTrue(vm.expandedDescriptors().none { "sqlite-query" in it || "query_result" in it })
            val rootKey = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>()
                .first { it.file.path == root.path && it.expanded }.key
            val table = vm.state.value.rows.filterIsInstance<SqliteTableNode>().single { it.state.table.name == "entries" }
            vm.currentDir = com.twig.core.XFile("file", "/different-branch", isDir = true)
            vm.toggle(table)
            advanceUntilIdle()
            vm.up()
            assertEquals(database().key, vm.state.value.currentKey)
            assertTrue(database().expanded)
            vm.up()
            assertEquals(rootKey, vm.state.value.currentKey)
            assertEquals(root.path, vm.state.value.currentDir?.path)
            assertFalse(database().expanded)
        } finally {
            store.clear()
            advanceUntilIdle()
            Dispatchers.resetMain()
            file.delete()
        }
    }

    @Test fun `database expands in place and table contents never become file selections`() = runTest {
        val app: Application = ApplicationProvider.getApplicationContext()
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val root = Environment.getExternalStorageDirectory()
        val file = File(root, "twig-${UUID.randomUUID()}.db")
        val vm = PaneViewModel(app).apply { io = dispatcher }
        store.put("test", vm)
        try {
            FsRegistry.register(LocalFileSystem())
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.execSQL("CREATE TABLE entries(id INTEGER PRIMARY KEY)")
                db.execSQL("INSERT INTO entries VALUES (1)")
            }
            vm.bootstrap(listOf("file\t${root.path}"))
            advanceUntilIdle()
            fun database() = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().single { it.file.path == file.path }
            assertTrue(database().expandable)
            assertNull(vm.sqliteSearchTarget())
            vm.toggle(database())
            assertNull(vm.sqliteSearchTarget()) // Opening is still pending.
            advanceUntilIdle()
            assertEquals(database().key, vm.sqliteSearchTarget()?.key)
            fun table() = vm.state.value.rows.filterIsInstance<SqliteTableNode>()
                .single { it.state.table.name == "entries" && it.state.query == null }
            assertEquals(1L, table().state.count)
            vm.toggle(table())
            advanceUntilIdle()
            assertNull(vm.currentSelection())
            assertEquals(database().key, vm.sqliteSearchTarget()?.key)
            assertTrue(vm.state.value.rows.any { it is SqliteDataNode })
            assertFalse(vm.expandedDescriptors().any { it.contains(file.name) })
            SQLiteDatabase.openOrCreateDatabase(file, null).use { it.execSQL("INSERT INTO entries VALUES (2)") }
            vm.refresh()
            advanceUntilIdle()
            assertEquals(2L, table().state.count)
            assertTrue(table().state.expanded)
            vm.startSqliteSearch(database(), "2", "entries")
            advanceUntilIdle()
            val search = vm.state.value.rows.filterIsInstance<SqliteSearchNode>().single()
            assertEquals(database().key, vm.sqliteSearchTarget()?.key)
            assertEquals(1L, search.matches)
            assertEquals("entries", search.table)
            assertTrue(vm.state.value.rows.filterIsInstance<SqliteTableNode>().none { it.state.query != null })
            val data = vm.state.value.rows.filterIsInstance<SqliteDataNode>().single()
            assertEquals(database().key, vm.sqliteSearchTarget()?.key)
            assertNull(vm.currentSelection())
            assertEquals("2", vm.sqliteCell(data, 0, 0)!!.text)
            assertEquals(1L, data.state.count)
            assertTrue(table().state.expanded)
            vm.toggle(search)
            advanceUntilIdle()
            assertTrue(vm.state.value.rows.none { it is SqliteSearchNode })
            vm.toggle(database())
            advanceUntilIdle()
            assertFalse(vm.state.value.rows.any { it is SqliteNode })
            assertEquals(database().key, vm.sqliteSearchTarget()?.key)
            // A previously valid database must lose confirmation after a failed reopen.
            file.writeText("not a SQLite database")
            vm.toggle(database())
            assertNull(vm.sqliteSearchTarget())
            advanceUntilIdle()
            assertNull(vm.sqliteSearchTarget())
            vm.toggle(database())
            advanceUntilIdle()
            assertNull(vm.sqliteSearchTarget())
            file.delete()
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.execSQL("CREATE TABLE entries(id INTEGER PRIMARY KEY)")
                db.execSQL("INSERT INTO entries VALUES (1)")
            }
            vm.startSqliteSearch(database(), "1")
            advanceUntilIdle()
            assertEquals(1L, vm.state.value.rows.filterIsInstance<SqliteSearchNode>().single().matches)
            vm.collapseAll()
            advanceUntilIdle()
            assertTrue(vm.state.value.rows.none { it is SqliteSearchNode || it is SqliteNode })
            assertNull(vm.sqliteSearchTarget())
        } finally {
            store.clear()
            advanceUntilIdle()
            file.delete()
            Dispatchers.resetMain()
        }
    }
}
