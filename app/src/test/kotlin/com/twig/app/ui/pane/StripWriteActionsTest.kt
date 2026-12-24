package com.twig.app.ui.pane

import android.Manifest
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.HistoryStore
import com.twig.app.MainActivity
import com.twig.app.Playlist
import com.twig.app.PlaylistStore
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.SavedConnection
import com.twig.app.index.FileIndexSource
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexEntry
import com.twig.app.index.IndexKind
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.core.isMutable
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.withLock
import com.twig.app.ui.CompressConfirmDialog
import com.twig.app.ui.CopyConfirmDialog
import com.twig.app.ui.DestinationState
import com.twig.app.ui.MenuAct
import com.twig.app.ui.Thumbs
import com.twig.app.ui.Transfers
import com.twig.app.ui.WebSearchActivity
import com.twig.app.ui.compare.CompareActivity
import com.twig.app.ui.compare.DiffActivity
import com.twig.app.ui.compare.ImageCompareActivity
import com.twig.app.ui.index.InstantIndexHit
import com.twig.app.ui.player.MusicPlayerActivity
import com.twig.app.ui.pane.SqliteDataNode
import com.twig.app.ui.pane.SqliteNode
import com.twig.app.ui.pane.SqliteQueryNode
import com.twig.app.ui.pane.SqliteSearchNode
import com.twig.app.ui.pane.SqliteTableNode
import com.twig.app.ui.pane.SqliteTableState
import com.twig.app.ui.pane.SqliteTree
import com.twig.app.ui.FakeFileSystem
import com.twig.app.ui.index.indexLibraryLabels

/**
 * ★ Checking a file has to re-evaluate the action strip's write entries.
 *
 * The strip's Move / Rename / Delete follow **what the selection points at**
 * (`PaneFragment.stripActions` → `selectionOrCurrent`), but checking a row changes no tree
 * state at all — no `render`, so no `onClipTargetChanged` either. The callback the adapter
 * fires for exactly this event was an empty placeholder, so the strip kept the answer it
 * had computed at the last navigation and nothing recomputed it:
 *
 * 1. left pane on a local directory, switch to the right pane (empty → greyed out),
 * 2. right pane: open an SFTP favorite, check `dosbox-0.74-3.conf`,
 * 3. Move / Rename / Delete **still greyed out** on a perfectly writable SFTP directory,
 * 4. switch to the left pane and back → `setActiveIndex` recomputes as a side effect and
 *    suddenly they work.
 *
 * The strip was showing the state of the *previous* directory, not of the selection.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class StripWriteActionsTest {

    private lateinit var controller: ActivityController<MainActivity>
    private val activity: MainActivity get() = controller.get()

    @Before
    fun setUp() {
        // Without storage permission MainActivity only puts up the permission dialog and never
        // builds the panes -- sdk 28 is what keeps that on the grantable legacy check.
        shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>())
            .grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        controller = Robolectric.buildActivity(MainActivity::class.java).create().start()
        idle()
    }

    @Test fun `column menu offers filter modes and custom editor validates without dismissing`() {
        val column = com.twig.app.sqlite.SqliteColumn("value", "TEXT", false, null, 0)
        val table = com.twig.app.sqlite.SqliteTable("entries", "", listOf(column),
            com.twig.app.sqlite.SqliteIdentity(null, emptyList()))
        val state = SqliteTableState(table, filters = listOf(com.twig.app.sqlite.SqliteFilter("value",
            condition = com.twig.app.sqlite.SqliteCondition.parse("= 'abc'"))))
        fun latest() = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        fun menu(state: SqliteTableState): List<MenuAct> {
            pane0().sqlite.showSqliteFilter(SqliteDataNode("db", 1, state), 0)
            val dialog = latest()
            return (0 until dialog.listView.adapter.count).map { dialog.listView.adapter.getItem(it) as MenuAct }
                .also { dialog.dismiss() }
        }
        fun input(view: View): android.widget.EditText? = when (view) {
            is android.widget.EditText -> view
            is android.view.ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { input(view.getChildAt(it)) }
            else -> null
        }
        val actions = menu(state)
        assertEquals(listOf(R.string.sqlite_filter_values, R.string.sqlite_filter_keyword,
            R.string.sqlite_filter_custom, R.string.sqlite_filter_clear).map(activity::getString), actions.map { it.label })
        actions[2].run()
        idle()
        val editor = latest()
        val field = input(editor.window!!.decorView)!!
        assertEquals("= 'abc'", field.text.toString())
        editor.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL).performClick()
        val operators = latest()
        operators.listView.performItemClick(null, 2, 2)
        assertEquals("> 'abc'", field.text.toString())
        field.setText(">")
        editor.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
        assertTrue(editor.isShowing)
        assertTrue(field.error != null)
        field.setText(">= 18")
        editor.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
        assertFalse(editor.isShowing)
        menu(state.copy(filters = listOf(com.twig.app.sqlite.SqliteFilter("value",
            condition = com.twig.app.sqlite.SqliteCondition.keyword("prefix%")))))[1].run()
        val keyword = latest()
        assertEquals("prefix%", input(keyword.window!!.decorView)!!.text.toString())
        keyword.dismiss()
        assertEquals(3, menu(state.copy(filters = emptyList())).size)
    }

    @Test fun `CSV column chooser defaults to all and disallows an empty selection`() {
        val columns = listOf("id", "value").map { com.twig.app.sqlite.SqliteColumn(it, "TEXT", false, null, 0) }
        val table = com.twig.app.sqlite.SqliteTable("entries", "", columns,
            com.twig.app.sqlite.SqliteIdentity(null, emptyList()))
        val node: SqliteNode = SqliteTableNode("db", 1, SqliteTableState(table))
        pane0().sqlite.exportSqliteCsv(node)
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        idle()
        dialog.listView.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.AT_MOST))
        dialog.listView.layout(0, 0, 1080, 1600)
        val positive = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
        val toggle = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)
        assertTrue(dialog.listView.isItemChecked(0))
        assertTrue(dialog.listView.isItemChecked(1))
        toggle.performClick()
        assertFalse(positive.isEnabled)
        assertFalse(dialog.listView.isItemChecked(0))
        dialog.listView.performItemClick(dialog.listView.getChildAt(0), 0, 0)
        assertTrue(positive.isEnabled)
        toggle.performClick()
        assertTrue(dialog.listView.isItemChecked(0))
        assertTrue(dialog.listView.isItemChecked(1))
        dialog.dismiss()
    }

    @Test fun `SQL menus prefill quoted table names and reject writes without executing history`() {
        val pane = pane0()
        val database = PaneViewModel.FileNode(XFile("file", "/source/example.db", false), 1, true, false)
        val schema = com.twig.app.sqlite.SqliteTable("quoted\" table", "", emptyList(),
            com.twig.app.sqlite.SqliteIdentity(null, emptyList()))
        val table = SqliteTableNode(database.key, 2, SqliteTableState(schema))
        val adapter = adapterOf(pane)
        adapter.submitList(listOf(database, table))
        awaitList(adapter, 2)
        fun menu(node: PaneViewModel.Node): androidx.appcompat.app.AlertDialog {
            ReflectionHelpers.callInstanceMethod<Unit>(pane, "onLongClick",
                ReflectionHelpers.ClassParameter.from(PaneViewModel.Node::class.java, node))
            return org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        }
        val tableMenu = menu(table)
        val sql = (0 until tableMenu.listView.adapter.count).map { tableMenu.listView.adapter.getItem(it) as MenuAct }
            .single { it.label == activity.getString(R.string.sqlite_sql_query) }
        tableMenu.dismiss()
        sql.run()
        val editor = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val input = editor.findViewById<android.widget.EditText>(android.R.id.edit) ?: run {
            fun find(view: View): android.widget.EditText? = when (view) {
                is android.widget.EditText -> view
                is android.view.ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { find(view.getChildAt(it)) }
                else -> null
            }
            find(editor.window!!.decorView)!!
        }
        assertEquals("SELECT * FROM \"quoted\"\" table\" LIMIT 100", input.text.toString())
        assertTrue(input.maxLines > 1)
        for (invalid in listOf("DELETE FROM entries", "SELECT 1; SELECT 2", "")) {
            input.setText(invalid)
            editor.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
            assertTrue(editor.isShowing)
            assertTrue(input.error != null)
        }
        assertTrue(pane.viewModel.state.value.rows.none { it is SqliteQueryNode })
        editor.dismiss()
        val databaseMenu = menu(database)
        assertTrue((0 until databaseMenu.listView.adapter.count).any {
            (databaseMenu.listView.adapter.getItem(it) as MenuAct).label == activity.getString(R.string.sqlite_sql_query)
        })
        databaseMenu.dismiss()
        val history = com.twig.app.sqlite.SqliteQueryHistory(activity)
        history.remember(database.file, "SELECT 42")
        pane.sqlite.promptSqliteSql(database)
        val recentEditor = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        fun findInput(view: View): android.widget.EditText? = when (view) {
            is android.widget.EditText -> view
            is android.view.ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findInput(view.getChildAt(it)) }
            else -> null
        }
        assertEquals("SELECT 42", findInput(recentEditor.window!!.decorView)!!.text.toString())
        assertTrue(pane.viewModel.state.value.rows.none { it is SqliteQueryNode })
        recentEditor.dismiss()
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun awaitSearchResult(condition: () -> Boolean) {
        repeat(200) {
            idle()
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue(condition())
    }

    private fun layoutSearchResults(dialog: android.app.Dialog): RecyclerView {
        val list = dialog.findViewById<RecyclerView>(R.id.index_search_results)
        val density = list.resources.displayMetrics.density
        list.measure(View.MeasureSpec.makeMeasureSpec((400 * density).toInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((360 * density).toInt(), View.MeasureSpec.AT_MOST))
        list.layout(0, 0, list.measuredWidth, list.measuredHeight)
        return list
    }

    /** Every strip instance (landscape middle + portrait left/right) has to agree — they all show the same state. */
    private fun writeActions(): List<Pair<String, Boolean>> {
        val out = ArrayList<Pair<String, Boolean>>()
        for (strip in listOf(R.id.strip_left, R.id.strip_mid, R.id.strip_right)) {
            val root = activity.findViewById<View>(strip) ?: continue
            for ((name, id) in listOf("move" to R.id.as_move, "rename" to R.id.as_rename, "delete" to R.id.as_delete)) {
                out += "$name@$strip" to root.findViewById<View>(id).isEnabled
            }
        }
        return out
    }

    private fun assertAllWriteActions(enabled: Boolean, why: String) {
        val states = writeActions()
        assertEquals(9, states.size)
        val wrong = states.filter { it.second != enabled }
        assertTrue(why, wrong.isEmpty())
    }

    private fun pane0(): PaneFragment =
        activity.supportFragmentManager.findFragmentByTag("pane0") as PaneFragment

    private fun pane1(): PaneFragment =
        activity.supportFragmentManager.findFragmentByTag("pane1") as PaneFragment

    @Test
    fun `holding any Up icon collapses expanded groups when no frame is offscreen`() {
        // The toolbar posts listener binding when its views attach to the window.
        controller.visible()
        idle()
        val toolbar = activity.findViewById<androidx.appcompat.widget.Toolbar>(R.id.toolbar)
        val navigation = (0 until toolbar.childCount).map { toolbar.getChildAt(it) }
            .first { it is android.widget.ImageButton && it.drawable === toolbar.navigationIcon }
        val controls = listOf(navigation) + listOf(R.id.strip_left, R.id.strip_mid, R.id.strip_right).map {
            activity.findViewById<View>(it).findViewById<View>(R.id.as_up)
        }
        ReflectionHelpers.setField(activity, "activeIndex", 0)
        val pane = pane0()
        val vm = pane.viewModel
        for (control in controls) {
            ReflectionHelpers.setField(vm, "currentKey", null)
            vm.expandGroup("fav")
            idle()
            assertTrue(vm.state.value.rows.filterIsInstance<PaneViewModel.GroupNode>()
                .any { it.id == "fav" && it.expanded })
            assertTrue(control.performLongClick())
            idle()
            assertTrue(vm.state.value.rows.filterIsInstance<PaneViewModel.GroupNode>()
                .none { it.expanded })
        }
    }

    private fun assertStrip(id: Int, enabled: Boolean) {
        for (strip in listOf(R.id.strip_left, R.id.strip_mid, R.id.strip_right)) {
            val button = activity.findViewById<View>(strip).findViewById<View>(id)
            assertEquals("enabled state for $id in $strip", enabled, button.isEnabled)
            assertEquals(if (enabled) 1f else 0.35f, button.alpha, 0.01f)
        }
    }

    @Test
    fun `compare strip uses two checked files from either pane and can reverse them`() {
        val leftAdapter = adapterOf(pane0())
        val rightAdapter = adapterOf(pane1())
        val first = XFile("file", "/source/test", isDir = false)
        val second = XFile("saf", "content://provider/document/42", isDir = false, displayName = "test-1")
        val third = XFile("file", "/source/test-2", isDir = false)
        val directory = XFile("file", "/source", isDir = true)
        val originalImage = XFile("file", "/source/original.png", isDir = false)
        val editedImage = XFile("file", "/source/edited.jpg", isDir = false)
        val files = listOf(first, second, third, directory, originalImage, editedImage)
        for (adapter in listOf(leftAdapter, rightAdapter)) {
            adapter.submitList(files.map { PaneViewModel.FileNode(it, 1, it.isDir, false) })
            awaitList(adapter, files.size)
        }
        pane0().viewModel.currentDir = null
        pane1().viewModel.currentDir = null
        val button = activity.findViewById<View>(R.id.strip_mid).findViewById<View>(R.id.as_compare)

        leftAdapter.setSelection(listOf(first))
        rightAdapter.setSelection(listOf(second))
        assertStrip(R.id.as_compare, true)
        button.performClick()
        val across = shadowOf(activity).nextStartedActivity
        assertEquals(DiffActivity::class.java.name, across.component?.className)
        assertEquals(first.path, across.getStringExtra("path"))
        assertEquals(second.path, across.getStringExtra("r_path"))
        assertEquals(second.displayName, across.getStringExtra("r_name"))

        leftAdapter.clearSelection()
        rightAdapter.setSelection(listOf(first, second))
        assertStrip(R.id.as_compare, true)
        button.performLongClick()
        val reversed = shadowOf(activity).nextStartedActivity
        assertEquals(second.path, reversed.getStringExtra("path"))
        assertEquals(first.path, reversed.getStringExtra("r_path"))

        rightAdapter.setSelection(listOf(originalImage, editedImage))
        button.performClick()
        assertEquals(ImageCompareActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)

        rightAdapter.setSelection(listOf(first, second, third))
        assertStrip(R.id.as_compare, false)
        rightAdapter.setSelection(listOf(first, directory))
        assertStrip(R.id.as_compare, false)
        leftAdapter.setSelection(listOf(first))
        rightAdapter.setSelection(listOf(first))
        assertStrip(R.id.as_compare, false)

        pane0().viewModel.currentDir = directory
        pane1().viewModel.currentDir = directory.copy(path = "/destination")
        activity.onClipTargetChanged()
        assertStrip(R.id.as_compare, true)
        button.performClick()
        assertEquals(CompareActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
    }

    private fun adapterOf(pane: PaneFragment): FileAdapter =
        ReflectionHelpers.getField<FileAdapter>(pane, "adapter")

    /** A checked row has to be in the adapter's current list — that is what `selectedItems()` filters. */
    private fun awaitList(adapter: FileAdapter, size: Int) {
        repeat(200) {
            idle()
            if (adapter.currentList.size == size) return
            Thread.sleep(10)
        }
        assertEquals("the rows never landed, so a selection over them could not be asserted", size, adapter.currentList.size)
    }

    @Test fun `SQLite virtual selection disables file actions without using the containing directory`() {
        val pane = pane0()
        val vm = pane.viewModel
        val directory = XFile("file", "/source", true)
        val database = PaneViewModel.FileNode(XFile("file", "/source/example.db", false), 1, true, true)
        val schema = com.twig.app.sqlite.SqliteTable("entries", "", emptyList(),
            com.twig.app.sqlite.SqliteIdentity(null, emptyList()))
        val table = SqliteTableNode(database.key, 2, SqliteTableState(schema))
        val data = SqliteDataNode(database.key, 3, table.state)
        val query = SqliteQueryNode(database.key, 2, "run", "SELECT 1", true, false, 0L, null, null)
        val state = ReflectionHelpers.getField<kotlinx.coroutines.flow.MutableStateFlow<PaneViewModel.State>>(vm, "_state")
        ReflectionHelpers.setField(activity, "activeIndex", 0)
        ReflectionHelpers.getField<MutableMap<String, XFile>>(vm, "keyFile")[database.key] = database.file
        vm.currentDir = directory

        fun select(node: PaneViewModel.Node) {
            ReflectionHelpers.setField(vm, "currentKey", node.key)
            state.value = state.value.copy(rows = listOf(database, table, data, query),
                currentKey = node.key, currentDir = directory)
            idle()
            activity.onClipTargetChanged()
        }

        select(database)
        assertStrip(R.id.as_copy, true)
        for (node in listOf(table, data, query)) {
            select(node)
            for (button in listOf(R.id.as_copy, R.id.as_compress, R.id.as_move, R.id.as_delete,
                R.id.as_rename, R.id.as_duplicate, R.id.as_new_folder, R.id.as_compare, R.id.as_pattern,
                R.id.as_map, R.id.as_info)) {
                assertStrip(button, false)
            }
            assertEquals(null, pane.clipTarget())
            assertEquals(directory, vm.currentDir)
            pane.actionCopy(move = false)
            assertEquals(null, pane.destinationState.draft)
        }
        select(database)
        assertStrip(R.id.as_copy, true)
        assertEquals(directory, pane.clipTarget())
    }

    @Test fun `search strip follows the framed database before and after collapse and opens LIKE search`() {
        val pane = pane0()
        val vm = pane.viewModel
        val database = PaneViewModel.FileNode(XFile("file", "/source/example.db", false), 1, true, true)
        val schema = com.twig.app.sqlite.SqliteTable("entries", "", emptyList(),
            com.twig.app.sqlite.SqliteIdentity(null, emptyList()))
        ReflectionHelpers.getField<MutableMap<String, XFile>>(vm, "keyFile")[database.key] = database.file
        val table = SqliteTableNode(database.key, 2, SqliteTableState(schema))
        val result = SqliteSearchNode(database.key, 2, "needle", 1, false, 0)
        val state = ReflectionHelpers.getField<kotlinx.coroutines.flow.MutableStateFlow<PaneViewModel.State>>(vm, "_state")
        vm.currentDir = XFile("file", "/source", true)
        ReflectionHelpers.setField(activity, "activeIndex", 0)
        ReflectionHelpers.setField(vm, "currentKey", database.key)
        state.value = state.value.copy(rows = listOf(database), currentKey = database.key)
        activity.onClipTargetChanged()
        assertStrip(R.id.as_search, true) // A suffix alone is not evidence that SQLite can read it.
        val tree = ReflectionHelpers.getField<Lazy<SqliteTree>>(vm, "sqliteTreeState").value
        ReflectionHelpers.getField<MutableSet<String>>(tree, "verified").add(database.key)
        for (selected in listOf(database, database.copy(expanded = false), table, result)) {
            val rows = if (selected is PaneViewModel.FileNode) listOf(selected) else listOf(database, selected)
            ReflectionHelpers.setField(vm, "currentKey", selected.key)
            state.value = state.value.copy(rows = rows, currentKey = selected.key)
            idle()
            activity.onClipTargetChanged()
            assertStrip(R.id.as_search, true)
            for (strip in listOf(R.id.strip_left, R.id.strip_mid, R.id.strip_right)) {
                activity.findViewById<View>(strip).findViewById<View>(R.id.as_search).performClick()
                idle()
                val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                val input = editInputs(dialog.window!!.decorView).single()
                assertEquals(activity.getString(R.string.sqlite_search_hint), input.hint.toString())
                assertEquals(if (selected == result) "needle" else "", input.text.toString())
                dialog.dismiss()
            }
        }
        // A database elsewhere in the tree must not redirect an ordinary directory search.
        ReflectionHelpers.setField(vm, "currentKey", null)
        state.value = state.value.copy(currentKey = null)
        activity.onClipTargetChanged()
        activity.findViewById<View>(R.id.strip_right).findViewById<View>(R.id.as_search).performClick()
        idle()
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertEquals(activity.getString(R.string.search_hint), editInputs(dialog.window!!.decorView)
            .single { it.hint == activity.getString(R.string.search_hint) }.hint.toString())
        dialog.dismiss()
        vm.currentDir = null
        activity.onClipTargetChanged()
        assertStrip(R.id.as_search, true)
    }

    @Test
    fun `checking a writable file enables the write actions without switching panes`() {
        val pane = pane0()
        assertTrue("the pane's view is not built, nothing to assert", pane.isReady())
        val adapter = adapterOf(pane)

        // Nothing checked, and the freshly bootstrapped tree has no green-highlighted file to
        // fall back on: this is the state the user was looking at when the buttons were dead.
        adapter.submitList(emptyList())
        idle()
        assertAllWriteActions(false, "no selection at all → nothing to modify")

        val writable = XFile("file", "/storage/emulated/0/Download/dosbox-0.74-3.conf", isDir = false)
        val readOnly = XFile("zip", "/a.zip/b.conf", isDir = false, canWrite = false)
        assertTrue("sanity: the local source must count as mutable", writable.isMutable())
        assertFalse("sanity: an archive entry must not", readOnly.isMutable())

        val nodes = listOf(
            PaneViewModel.FileNode(writable, depth = 1, expandable = false, expanded = false),
            PaneViewModel.FileNode(readOnly, depth = 1, expandable = false, expanded = false),
        )
        adapter.submitList(nodes)
        awaitList(adapter, nodes.size)

        // What a long-press "Select" does.
        adapter.setSelection(listOf(writable))
        assertAllWriteActions(true, "a checked writable file makes Move / Rename / Delete usable, no pane switch needed")

        adapter.setSelection(listOf(readOnly))
        assertAllWriteActions(false, "checking a read-only entry greys them out again")

        adapter.clearSelection()
        assertAllWriteActions(false, "and unchecking greys them out again")
    }
    @Test
    fun `virtual groups disable directory actions while transfers depend only on sources`() {
        val pane = pane0()
        val adapter = adapterOf(pane)
        val dir = XFile("file", "/destination", isDir = true)
        pane1().viewModel.currentDir = dir
        pane.viewModel.toggle(PaneViewModel.GroupNode("fav", "Favorites", expanded = false))
        idle()
        activity.onClipTargetChanged()
        for (id in listOf(R.id.as_copy, R.id.as_compress, R.id.as_compare, R.id.as_map)) {
            assertStrip(id, false)
        }

        ReflectionHelpers.setField(pane.treemap, "mapMode", true)
        activity.onClipTargetChanged()
        assertStrip(R.id.as_map, true) // The same button exits the map, even without a directory target.
        ReflectionHelpers.setField(pane.treemap, "mapMode", false)
        activity.onClipTargetChanged()
        assertStrip(R.id.as_map, false)

        val files = listOf("a.txt", "b.txt").map { XFile("file", "/source/$it", isDir = false) }
        adapter.submitList(files.map { PaneViewModel.FileNode(it, 1, false, false) })
        awaitList(adapter, 2)
        adapter.setSelection(files)
        assertStrip(R.id.as_copy, true)
        assertStrip(R.id.as_compress, true)
        assertStrip(R.id.as_move, true)
        assertStrip(R.id.as_delete, true)
        assertStrip(R.id.as_rename, true) // Multiple writable sources support batch rename.
        assertStrip(R.id.as_search, true)

        pane1().viewModel.currentDir = dir.copy(canWrite = false)
        activity.onClipTargetChanged()
        assertStrip(R.id.as_copy, true)
        assertStrip(R.id.as_compress, true)
        assertStrip(R.id.as_move, true)
        assertStrip(R.id.as_delete, true)

        pane.viewModel.currentDir = XFile("file", "/source", isDir = true)
        activity.onClipTargetChanged()
        assertStrip(R.id.as_compare, true)
        assertStrip(R.id.as_map, true)
        assertStrip(R.id.as_search, true)
        adapter.setSelection(files.take(1))
        pane1().viewModel.currentDir = null
        activity.onClipTargetChanged()
        assertStrip(R.id.as_compare, true)
        activity.findViewById<View>(R.id.strip_left).findViewById<View>(R.id.as_compare).performClick()
        assertEquals(activity.getString(R.string.compare_need_two),
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        assertStrip(R.id.as_copy, true)
        assertStrip(R.id.as_compress, true)
        assertStrip(R.id.as_move, true)
    }

    @Test fun `all search strips offer instant index and configured web search when scoped search is disabled`() {
        pane0().viewModel.toggle(PaneViewModel.GroupNode("fav", "Favorites", expanded = false))
        idle()
        activity.onClipTargetChanged()
        assertStrip(R.id.as_search, true)
        for (id in listOf(R.id.strip_left, R.id.strip_mid, R.id.strip_right)) {
            val search = activity.findViewById<View>(id).findViewById<View>(R.id.as_search)
            assertTrue(search.performClick())
            val instant = ShadowDialog.getLatestDialog()
            assertTrue(instant.isShowing)
            assertNotNull(instant.findViewById<View>(R.id.index_library_filter))
            instant.dismiss()
            idle()
            assertTrue(search.performLongClick())
            val dialog = ShadowDialog.getLatestDialog()
            val input = dialog.currentFocus as android.widget.EditText
            input.setText("  项目 & budget  ")
            assertTrue(dialog.findViewById<View>(R.id.web_search).performClick())
            val intent = shadowOf(activity).nextStartedActivity
            assertEquals(WebSearchActivity::class.java.name, intent.component!!.className)
            assertEquals(android.content.Intent.ACTION_WEB_SEARCH, intent.action)
            assertEquals("项目 & budget", intent.getStringExtra(android.app.SearchManager.QUERY))
            dialog.dismiss()
        }
    }

    @Test
    fun `instant index library filter starts with all libraries and searches only checked libraries`() {
        val runtime = FileIndexes.runtime(activity)
        val names = listOf("Budget-项目-budget-alpha.txt", "budget-项目-beta.jpg")
        val folders = names.associateWith { it.substringBeforeLast('.') + "-folder" }
        val remote = SavedConnection(type = "ftp", host = "preview.example.invalid", port = 21)
        ConnectionStore.save(activity, remote)
        val remoteSource = FileIndexSource.connection(remote.label())
        val sources = mapOf(FileIndexSource.of("file", names.first(), "/", "filter-fixture") to names.first(),
            remoteSource to names.last())
        val cached = XFile(Connections.schemeOf(remote), "/${names.last()}", false, size = 4096, lastModified = 42)
        val uncachedName = "budget-项目-uncached.jpg"
        Prefs.setThumbs(activity, true)
        val cacheKey = ReflectionHelpers.callInstanceMethod<String>(Thumbs, "keyOf",
            ReflectionHelpers.ClassParameter.from(XFile::class.java, cached))
        val cache = ReflectionHelpers.getStaticField<LruCache<String, Bitmap>>(Thumbs::class.java, "mem")
        cache.put(cacheKey, Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888))
        sources.forEach { (source, name) ->
            runtime.repository(source).begin(IndexEntry("/", "/", "/", IndexKind.DIRECTORY), "fixture")!!.use { writer ->
                val entry = IndexEntry("/$name", "/$name", name, IndexKind.FILE, cached.size, cached.lastModified)
                val entries = if (source == remoteSource) listOf(entry,
                    IndexEntry("/$uncachedName", "/$uncachedName", uncachedName, IndexKind.FILE, 2048, 42))
                else listOf(entry)
                val prefix = if (source == remoteSource) "batch-a" else "batch-z"
                val batch = (1..60).map {
                    val path = "/$prefix-$it.txt"
                    IndexEntry(path, path, "$prefix-$it.txt", IndexKind.FILE)
                }
                val folder = "/${folders.getValue(name)}"
                assertTrue(writer.listing("/", entries + batch +
                    IndexEntry(folder, folder, folders.getValue(name), IndexKind.DIRECTORY), coveredMs = 100))
                assertTrue(writer.listing(folder, emptyList(), coveredMs = 100))
                assertTrue(writer.finish())
            }
        }
        val strip = activity.findViewById<View>(R.id.strip_left)
        strip.findViewById<View>(R.id.as_search).performLongClick()
        var search = ShadowDialog.getLatestDialog()
        val field = search.currentFocus as android.widget.EditText
        assertEquals(null, field.background)
        val filter = search.findViewById<View>(R.id.index_library_filter)
        awaitSearchResult { filter.isEnabled }

        fun resultPosition(name: String): Int {
            val list = search.findViewById<RecyclerView>(R.id.index_search_results)
            val items = (list.adapter as ListAdapter<*, *>).currentList
            return items.indexOfFirst { (it as InstantIndexHit).file.name == name }
        }
        fun result(name: String): TextView? {
            val position = resultPosition(name)
            if (position < 0) return null
            val list = search.findViewById<RecyclerView>(R.id.index_search_results)
            @Suppress("UNCHECKED_CAST")
            val adapter = list.adapter as RecyclerView.Adapter<RecyclerView.ViewHolder>
            val holder = adapter.createViewHolder(list, adapter.getItemViewType(position))
            adapter.bindViewHolder(holder, position)
            val matches = ArrayList<View>()
            holder.itemView.findViewsWithText(matches, name, View.FIND_VIEWS_WITH_TEXT)
            return matches.filterIsInstance<TextView>().firstOrNull { it.text.toString() == name }
        }
        fun hasResult(name: String) = resultPosition(name) >= 0
        val results = search.findViewById<RecyclerView>(R.id.index_search_results)
        val layout = results.layoutManager as LinearLayoutManager
        runtime.repository(remoteSource).lock.withLock {
            field.setText("batch")
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            awaitSearchResult { results.adapter?.itemCount == 50 }
            layoutSearchResults(search)
            assertEquals(0, layout.findFirstVisibleItemPosition())
        }
        awaitSearchResult { results.adapter?.itemCount == 100 }
        layoutSearchResults(search)
        assertEquals(0, layout.findFirstVisibleItemPosition())
        val topHit = (results.adapter as ListAdapter<*, *>).currentList.first() as InstantIndexHit
        assertTrue(topHit.file.name.startsWith("batch-a"))
        val content = results.parent as View
        val metrics = activity.resources.displayMetrics
        content.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.AT_MOST))
        val halfScreen = (activity.resources.configuration.screenHeightDp / 2 * metrics.density).toInt()
        assertTrue(content.measuredHeight in 1..halfScreen)
        field.setText("bUdGeT 项目")
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        @Suppress("UNCHECKED_CAST")
        val resultAdapter = results.adapter as ListAdapter<InstantIndexHit, *>
        awaitSearchResult { resultAdapter.itemCount == 5 }
        assertEquals((names + uncachedName + folders.values).toSet(),
            resultAdapter.currentList.map { it.file.name }.toSet())
        awaitSearchResult { (names + uncachedName).all(::hasResult) }
        fun icon(name: String): ImageView {
            val row = result(name)!!.parent.parent as ViewGroup
            return row.getChildAt(0) as ImageView
        }
        assertEquals(R.drawable.ic_file_doc, shadowOf(icon(names.first()).drawable).createdFromResId)
        assertTrue(icon(names.last()).drawable is BitmapDrawable)
        assertEquals(R.drawable.ic_file_image, shadowOf(icon(uncachedName).drawable).createdFromResId)
        assertTrue(FsRegistry.all().none { it.scheme == cached.scheme })
        val title = result(names.first())!!.text as Spanned
        val highlights = title.getSpans(0, title.length, BackgroundColorSpan::class.java)
            .sortedBy(title::getSpanStart)
            .map { title.subSequence(title.getSpanStart(it), title.getSpanEnd(it)).toString() }
        assertEquals(listOf("Budget", "项目", "budget"), highlights)

        filter.performClick()
        val picker = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val folderCheck = picker.findViewById<CheckBox>(R.id.index_filter_folders)!!
        val fileCheck = picker.findViewById<CheckBox>(R.id.index_filter_files)!!
        val selectAll = picker.findViewById<CheckBox>(R.id.index_filter_all)!!
        val list = picker.listView
        val firstIndex = list.adapter.getView(0, null, list) as CheckBox
        assertTrue(selectAll.compoundDrawablesRelative[2] != null)
        for (checkBox in listOf(folderCheck, fileCheck, firstIndex)) {
            assertTrue(checkBox.buttonDrawable != null)
            assertEquals(folderCheck.compoundPaddingStart, checkBox.compoundPaddingStart)
        }
        val sections = folderCheck.parent.parent as View
        assertEquals(sections.paddingStart, list.paddingStart + firstIndex.paddingStart)
        fun click(index: Int) {
            list.performItemClick(null, index, list.adapter.getItemId(index))
        }
        assertEquals(2, list.count)
        assertTrue(selectAll.isChecked)
        assertTrue((0..1).all(list::isItemChecked))
        click(1)
        assertFalse(selectAll.isChecked)
        selectAll.performClick()
        assertTrue((0..1).all(list::isItemChecked))
        selectAll.performClick()
        assertTrue((0..1).none(list::isItemChecked))
        assertTrue(folderCheck.isChecked)
        assertTrue(fileCheck.isChecked)
        click(0)
        folderCheck.performClick()
        picker.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        val included = runtime.libraries().first().source.let(sources::getValue)
        val excluded = names.single { it != included }
        awaitSearchResult { hasResult(included) }
        assertFalse(hasResult(excluded))
        assertTrue(resultAdapter.currentList.none { it.file.isDir })
        search.dismiss()

        assertTrue(strip.findViewById<View>(R.id.as_search).performLongClick())
        search = ShadowDialog.getLatestDialog()
        val restoredInput = search.currentFocus as android.widget.EditText
        assertEquals("bUdGeT 项目", restoredInput.text.toString())
        assertEquals(0, restoredInput.selectionStart)
        assertEquals(restoredInput.length(), restoredInput.selectionEnd)
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        awaitSearchResult { hasResult(included) }
        assertFalse(hasResult(excluded))
        assertTrue(search.findViewById<View>(R.id.index_library_filter).performClick())
        val restoredPicker = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val restoredList = restoredPicker.listView
        assertFalse(restoredPicker.findViewById<CheckBox>(R.id.index_filter_folders)!!.isChecked)
        assertTrue(restoredPicker.findViewById<CheckBox>(R.id.index_filter_files)!!.isChecked)
        assertTrue(restoredList.isItemChecked(0))
        assertFalse(restoredList.isItemChecked(1))
        assertFalse(restoredPicker.findViewById<CheckBox>(R.id.index_filter_all)!!.isChecked)
        search.dismiss()
        cache.remove(cacheKey)
        Prefs.setThumbs(activity, false)
    }

    @Test
    fun `instant search retains results from readable libraries when another library fails`() {
        val runtime = FileIndexes.runtime(activity)
        val root = IndexEntry("/", "/", "/", IndexKind.DIRECTORY)
        val good = FileIndexSource.of("file", "good-search-library", "/", "fixture")
        val broken = FileIndexSource.of("file", "broken-search-library", "/", "fixture")
        val entry = IndexEntry("/match.txt", "/match.txt", "match.txt", IndexKind.FILE)
        runtime.repository(good).begin(root, "fixture")!!.use { writer ->
            assertTrue(writer.listing("/", listOf(entry), coveredMs = 100))
            assertTrue(writer.finish())
        }
        runtime.repository(broken).close()
        val libraries = runtime.libraries()
        val failedLabel = indexLibraryLabels(activity, libraries)[libraries.indexOfFirst { it.source == broken }]

        val strip = activity.findViewById<View>(R.id.strip_left)
        assertTrue(strip.findViewById<View>(R.id.as_search).performLongClick())
        val dialog = ShadowDialog.getLatestDialog()
        (dialog.currentFocus as android.widget.EditText).setText("match")
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        val results = dialog.findViewById<RecyclerView>(R.id.index_search_results)
        val status = activity.getString(R.string.err_read_failed, failedLabel)
        awaitSearchResult {
            val views = ArrayList<View>()
            dialog.window!!.decorView.findViewsWithText(views, status, View.FIND_VIEWS_WITH_TEXT)
            views.isNotEmpty() && results.adapter?.itemCount == 1
        }
        dialog.dismiss()
    }

    @Test
    fun `instant search opens a visible archive in its existing tree row`() {
        val pane = pane0()
        val vm = pane.viewModel
        val directory = File(activity.cacheDir, "instant-archive").apply { mkdirs() }
        val zip = File(directory, "visible.zip")
        ZipOutputStream(zip.outputStream()).use {
            it.putNextEntry(ZipEntry("contents.txt"))
            it.write("contents".toByteArray())
            it.closeEntry()
        }
        try {
            vm.mountPinnedDirectory(XFile("file", directory.path, isDir = true), "Archive fixture")
            fun archiveRows() = vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>()
                .filter { it.file.path == zip.path }
            awaitSearchResult { archiveRows().isNotEmpty() }
            val original = archiveRows().single()
            pane.openInstantIndexFile(original.file)
            awaitSearchResult {
                archiveRows().any { it.expanded } &&
                    vm.state.value.rows.filterIsInstance<PaneViewModel.FileNode>().any { it.file.name == "contents.txt" }
            }
            assertEquals(listOf(original.key), archiveRows().map { it.key })
            assertEquals(original.key, vm.state.value.currentKey)
        } finally {
            zip.delete()
            directory.delete()
        }
    }

    @Test
    fun `instant search sends sniffed audio on a cold saved connection to the music queue`() {
        val pane = pane0()
        val vm = pane.viewModel
        val app = vm.getApplication<android.app.Application>()
        val connection = SavedConnection(type = "ftp", host = "instant-audio.example.invalid", port = 21)
        val scheme = Connections.schemeOf(connection)
        val path = "/songs/match-audio"
        ConnectionStore.save(app, connection)
        ConnectionStore.save(activity, connection)
        Prefs.setSniffTypes(activity, true)
        Prefs.setSniffTypes(pane.requireContext(), true)
        FsRegistry.register(FakeFileSystem(scheme,
            mapOf("/" to listOf("songs"), "/songs" to listOf("match-audio")), mapOf(path to "ID3fixture")))
        try {
            val root = IndexEntry("/", "/", "/", IndexKind.DIRECTORY)
            val directory = IndexEntry("/songs", "/songs", "songs", IndexKind.DIRECTORY)
            val entry = IndexEntry(path, path, "match-audio", IndexKind.FILE)
            val runtime = FileIndexes.runtime(activity)
            runtime.repository(FileIndexSource.connection(connection.label())).begin(root, "fixture")!!.use { writer ->
                assertTrue(writer.listing("/", listOf(directory), coveredMs = 100))
                assertTrue(writer.listing(directory.path, listOf(entry), coveredMs = 100))
                assertTrue(writer.finish())
            }
            activity.focusPane(pane)
            assertFalse(vm.isConnScheme(scheme))
            val strip = activity.findViewById<View>(R.id.strip_left)
            assertTrue(strip.findViewById<View>(R.id.as_search).performLongClick())
            val dialog = ShadowDialog.getLatestDialog()
            (dialog.currentFocus as android.widget.EditText).setText("match-audio")
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            val list = dialog.findViewById<RecyclerView>(R.id.index_search_results)
            var row: View? = null
            awaitSearchResult {
                if (list.adapter?.itemCount == 1) row = layoutSearchResults(dialog).getChildAt(0)
                row != null
            }
            assertTrue(row!!.performClick())
            awaitSearchResult { PlaylistStore.get(pane.requireContext(), Playlist.NOW)?.tracks?.any { it.path == path } == true }
            val track = PlaylistStore.get(pane.requireContext(), Playlist.NOW)!!.tracks.single()
            assertEquals(connection.label(), track.connLabel)
            assertEquals("match-audio", track.name)
            assertEquals(MusicPlayerActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
            assertTrue(HistoryStore.all(app).any { it.path == "/songs" && it.connLabel == connection.label() })
        } finally {
            FsRegistry.unregister(scheme)
        }
    }

    @Test
    fun `instant search directory gestures dismiss the popup and show history navigation progress`() {
        val pane = pane0()
        val vm = pane.viewModel
        val app = vm.getApplication<android.app.Application>()
        val connection = SavedConnection(type = "ftp", host = "instant-locate.example.invalid", port = 21)
        val scheme = Connections.schemeOf(connection)
        val source = FileIndexSource.connection(connection.label())
        val folder = "/match-directory"
        val parent = "/container"
        val file = "$parent/match-file.txt"
        val fake = FakeFileSystem(scheme,
            mapOf("/" to listOf("match-directory", "container"), folder to emptyList(),
                parent to listOf("match-file.txt")), mapOf(file to "test"))
        ConnectionStore.save(app, connection)
        ConnectionStore.save(activity, connection)
        Prefs.setRootItemVisible(app, 0, "ftp", true)
        Prefs.setRootItemVisible(activity, 0, "ftp", true)
        FsRegistry.register(fake)
        try {
            fun dir(path: String) = IndexEntry(path, path, path.substringAfterLast('/'), IndexKind.DIRECTORY)
            val runtime = FileIndexes.runtime(activity)
            val repository = runtime.repository(source)
            repository.begin(dir("/"), "fixture")!!.use { writer ->
                assertTrue(writer.listing("/", listOf(dir(folder), dir(parent)), coveredMs = 100))
                assertTrue(writer.listing(folder, emptyList(), coveredMs = 100))
                assertTrue(writer.listing(parent,
                    listOf(IndexEntry(file, file, "match-file.txt", IndexKind.FILE)), coveredMs = 100))
                assertTrue(writer.finish())
            }
            assertEquals(connection.label(), runtime.libraries().single { it.source == source }.connection?.label())

            activity.focusPane(pane)
            idle()
            val listingDispatcher = StandardTestDispatcher()
            vm.io = listingDispatcher
            val search = activity.findViewById<View>(R.id.strip_left).findViewById<View>(R.id.as_search)
            fun choose(name: String, destination: String, longPress: Boolean) {
                assertTrue(search.performLongClick())
                val dialog = ShadowDialog.getLatestDialog()
                (dialog.currentFocus as android.widget.EditText).setText("match")
                shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
                val matches = ArrayList<View>()
                awaitSearchResult {
                    matches.clear()
                    layoutSearchResults(dialog).findViewsWithText(matches, name, View.FIND_VIEWS_WITH_TEXT)
                    matches.isNotEmpty()
                }
                val row = matches.single().parent.parent as View
                assertTrue(ConnectionStore.all(app).any { it.label() == connection.label() })
                assertTrue(if (longPress) row.performLongClick() else row.performClick())
                assertFalse(dialog.isShowing)
                idle()
                assertTrue("Expected loading in the originating pane for $destination. " +
                    "Current row: ${vm.state.value.currentKey}. " +
                    "Toast: ${org.robolectric.shadows.ShadowToast.getTextOfLatestToast()}", vm.state.value.restoring)
                val loadingKey = vm.state.value.scrollKey
                assertTrue(vm.state.value.rows.any {
                    it.key == loadingKey && (it is PaneViewModel.ServerNode && it.connecting ||
                        it is PaneViewModel.FileNode && it.loading)
                })
                listingDispatcher.scheduler.advanceUntilIdle()
                idle()
                assertEquals(destination, vm.state.value.currentDir?.path)
                assertEquals(scheme, vm.state.value.currentDir?.scheme)
                assertFalse(vm.state.value.restoring)
            }
            choose("match-directory", folder, longPress = false)
            choose("match-file.txt", parent, longPress = true)
            assertTrue(fake.opened.isEmpty())
        } finally {
            FsRegistry.unregister(scheme)
        }
    }

    @Test
    fun `favorite and storage roots can be read without enabling mutation`() {
        val pane = pane0()
        val adapter = adapterOf(pane)
        adapter.submitList(emptyList())
        awaitList(adapter, 0)
        pane1().viewModel.currentDir = null
        val targets = listOf(
            "fav:test" to XFile("file", "/favorite", isDir = true),
            "file:/" to XFile("file", "/", isDir = true),
            "file:internal" to XFile("file", android.os.Environment.getExternalStorageDirectory().absolutePath, isDir = true),
        )
        for ((key, dir) in targets) {
            ReflectionHelpers.setField(pane.viewModel, "currentKey", key)
            pane.viewModel.currentDir = dir
            activity.onClipTargetChanged()
            assertStrip(R.id.as_copy, true)
            assertStrip(R.id.as_compress, true)
            assertAllWriteActions(false, "a read source must not enable mutation of $key")
            // Copy picks a destination first when the other pane has none.
            pane.actionCopy(move = false)
            pane.childFragmentManager.executePendingTransactions()
            assertTrue(pane.childFragmentManager.findFragmentByTag(CopyConfirmDialog.TAG) == null)
            assertTrue(activity.isPaneActive(pane1()))
            activity.findViewById<View>(R.id.btn_copy_destination_cancel).performClick()
            idle()
            pane.actionCompress()
            pane.childFragmentManager.executePendingTransactions()
            val compression = pane.childFragmentManager.findFragmentByTag(DestinationState.CONFIRMATION_TAG) as CompressConfirmDialog
            (compression.requireDialog() as androidx.appcompat.app.AlertDialog)
                .getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).performClick()
            idle()
        }
        pane.viewModel.toggle(PaneViewModel.GroupNode("fav", "Favorites", expanded = false))
        activity.onClipTargetChanged()
        assertStrip(R.id.as_copy, false)
        assertStrip(R.id.as_compress, false)
    }

    @Test
    fun `long copy and move start cancellable progress immediately even for huge files`() {
        val pane = pane0()
        val adapter = adapterOf(pane)
        val source = XFile("file", "/source/huge.bin", isDir = false, size = 10L * 1024 * 1024 * 1024)
        adapter.submitList(listOf(PaneViewModel.FileNode(source, 1, false, false)))
        awaitList(adapter, 1)
        adapter.setSelection(listOf(source))
        pane1().viewModel.currentDir = XFile("file", activity.cacheDir.path, isDir = true)
        for ((button, move) in listOf(R.id.as_copy to false, R.id.as_move to true)) {
            assertTrue(activity.findViewById<View>(R.id.strip_right).findViewById<View>(button).performLongClick())
            val session = requireNotNull(Transfers.active)
            val work = session.work as Transfers.Work.Copy
            assertEquals(move, work.move)
            assertEquals(listOf(source), work.items)
            val progress = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            assertTrue(progress.isShowing)
            assertTrue(progress.findViewById<View>(R.id.bar_file) != null)
            progress.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).performClick()
            idle()
            assertTrue(session.cancelled.get())
            val worker = Thread { Transfers.execute(activity, session) {} }
            worker.start(); worker.join(5000)
            idle()
            assertFalse(worker.isAlive)
            assertTrue(Transfers.active == null)
            Transfers.consumeFinished()
            adapter.submitList(listOf(PaneViewModel.FileNode(source, 1, false, false)))
            awaitList(adapter, 1)
            adapter.setSelection(listOf(source))
        }
    }

    @Test
    fun `rename tap keeps the normal dialog and stem selection`() {
        val pane = pane0()
        val adapter = adapterOf(pane)
        val source = XFile("file", "/source/photo.backup.jpg", isDir = false)
        adapter.submitList(listOf(PaneViewModel.FileNode(source, 1, false, false)))
        awaitList(adapter, 1)
        adapter.setSelection(listOf(source))
        activity.findViewById<View>(R.id.strip_right).findViewById<View>(R.id.as_rename).performClick()
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        fun inputs(view: View): List<android.widget.EditText> = when (view) {
            is android.widget.EditText -> listOf(view)
            is android.view.ViewGroup -> (0 until view.childCount).flatMap { inputs(view.getChildAt(it)) }
            else -> emptyList()
        }
        val input = inputs(dialog.window!!.decorView).single()
        assertEquals("photo.backup", input.text.substring(input.selectionStart, input.selectionEnd))
        dialog.dismiss()
    }

    @Test
    fun `duplicate is hidden by default and follows writable selection`() {
        assertFalse(com.twig.app.Prefs.stripItemVisible(activity, "duplicate"))
        for (strip in listOf(R.id.strip_left, R.id.strip_mid, R.id.strip_right)) {
            assertEquals(View.GONE, activity.findViewById<View>(strip).findViewById<View>(R.id.as_duplicate).visibility)
        }
        val adapter = adapterOf(pane0())
        val file = XFile("file", "/source/a.txt", isDir = false)
        adapter.submitList(listOf(PaneViewModel.FileNode(file, 1, false, false)))
        awaitList(adapter, 1)
        adapter.setSelection(listOf(file))
        assertStrip(R.id.as_duplicate, true)
        adapter.clearSelection()
        assertStrip(R.id.as_duplicate, false)
    }

    private fun awaitCondition(condition: () -> Boolean) {
        repeat(300) {
            idle()
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("background operation did not finish", condition())
    }

    @Test
    fun `pattern inversion on a search header only toggles its results`() {
        val pane = pane0()
        val adapter = adapterOf(pane)
        val button = activity.findViewById<View>(R.id.strip_right).findViewById<View>(R.id.as_pattern)
        val dir = java.io.File(activity.cacheDir, "pattern-search").apply { mkdirs() }
        val hit = dir.resolve("hit.txt").apply { writeText("a") }
        val nested = dir.resolve("sub").apply { mkdirs() }.resolve("hit.txt").apply { writeText("b") }
        dir.resolve("other.txt").writeText("c")
        val root = XFile("file", dir.path, true)
        pane.mountPinnedDirectory(root, "Pattern search")
        awaitCondition {
            adapter.currentList.filterIsInstance<PaneViewModel.FileNode>().any { it.file.path == hit.path }
        }
        pane.viewModel.startSearch(root, "hit.txt", forceLive = true)
        awaitCondition {
            adapter.currentList.any { it is PaneViewModel.SearchNode && !it.scanning && it.matchedFiles == 2 }
        }

        button.performClick()
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL).performClick()
        idle()
        assertEquals(setOf(hit.path, nested.path), adapter.selectedItems().map { it.path }.toSet())
        button.performLongClick()
        assertTrue(adapter.selectedItems().isEmpty())
    }

    @Test
    fun `pattern strip selects deselects and inverts direct files with reusable history`() {
        val pane = pane0()
        val adapter = adapterOf(pane)
        val button = activity.findViewById<View>(R.id.strip_right).findViewById<View>(R.id.as_pattern)
        pane.viewModel.collapseAll()
        idle()
        assertStrip(R.id.as_pattern, false)
        val dir = java.io.File(activity.cacheDir, "pattern-test").apply { mkdirs() }
        val matching = java.io.File(dir, "photo1.JPG").apply { writeText("image") }
        val other = java.io.File(dir, "notes.txt").apply { writeText("text") }
        val folder = java.io.File(dir, "photo2.jpg").apply { mkdirs() }
        pane.mountPinnedDirectory(XFile("file", dir.path, true), "Pattern test")
        awaitCondition {
            button.isEnabled && adapter.currentList.filterIsInstance<PaneViewModel.FileNode>()
                .any { it.file.path == matching.path }
        }

        fun open() = (org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog)
        fun selectedPaths() = adapter.selectedItems().map { it.path }
        button.performClick()
        val selectDialog = open()
        val select = selectDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
        assertFalse(select.isEnabled)
        editInputs(selectDialog.window!!.decorView).single().setText("photo?.jpg")
        assertTrue(select.isEnabled)
        select.performClick()
        idle()
        assertEquals(listOf(matching.path), selectedPaths())

        button.performClick()
        val deselectDialog = open()
        val history = arrayListOf<View>()
        deselectDialog.window!!.decorView.findViewsWithText(
            history, activity.getString(R.string.pattern_history), View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION,
        )
        history.single().performClick()
        open().listView.performItemClick(null, 0, 0)
        idle()
        assertEquals("photo?.jpg", editInputs(deselectDialog.window!!.decorView).single().text.toString())
        deselectDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertTrue(selectedPaths().isEmpty())
        assertEquals(listOf("photo?.jpg"), com.twig.app.Prefs.selectionPatterns(activity))

        button.performLongClick()
        assertEquals(setOf(matching.path, other.path), selectedPaths().toSet())
        button.performLongClick()
        assertTrue(selectedPaths().isEmpty())

        button.performClick()
        val folderDialog = open()
        fun control(dialog: androidx.appcompat.app.AlertDialog, label: Int): View {
            val views = arrayListOf<View>()
            val text = activity.getString(label)
            dialog.window!!.decorView.findViewsWithText(views, text, View.FIND_VIEWS_WITH_TEXT)
            return views.filterIsInstance<android.widget.Button>().single { it.text.toString() == text }
        }
        fun files(dialog: androidx.appcompat.app.AlertDialog) =
            control(dialog, R.string.pattern_files) as android.widget.CheckBox
        fun folders(dialog: androidx.appcompat.app.AlertDialog) =
            control(dialog, R.string.media_folders) as android.widget.CheckBox
        assertTrue(files(folderDialog).isChecked)
        assertFalse(folders(folderDialog).isChecked)
        files(folderDialog).performClick()
        assertFalse(folderDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL).isEnabled)
        folders(folderDialog).performClick()
        editInputs(folderDialog.window!!.decorView).single().setText("photo?.jpg")
        folderDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(listOf(folder.path), selectedPaths())

        button.performLongClick()
        assertTrue(selectedPaths().isEmpty())
        button.performClick()
        val invertDialog = open()
        assertFalse(files(invertDialog).isChecked)
        assertTrue(folders(invertDialog).isChecked)
        assertTrue(editInputs(invertDialog.window!!.decorView).single().text.isEmpty())
        val invertButton = invertDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)
        assertEquals(activity.getString(R.string.pattern_invert), invertButton.text.toString())
        invertButton.performClick()
        idle()
        assertEquals(listOf(folder.path), selectedPaths())
        assertEquals(listOf("photo?.jpg"), com.twig.app.Prefs.selectionPatterns(activity))

        button.performClick()
        val cancelDialog = open()
        files(cancelDialog).performClick()
        val close = arrayListOf<View>()
        cancelDialog.window!!.decorView.findViewsWithText(
            close, activity.getString(R.string.dialog_close), View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION,
        )
        close.single().performClick()
        idle()
        assertFalse(cancelDialog.isShowing)
        assertEquals(listOf(folder.path), selectedPaths())
        assertFalse(com.twig.app.Prefs.patternSelectionTypes(activity).files)

        button.performClick()
        val keywordDialog = open()
        editInputs(keywordDialog.window!!.decorView).single().setText(" JPG   TO2 ")
        keywordDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertTrue(selectedPaths().isEmpty())
        assertEquals(listOf("JPG   TO2", "photo?.jpg"), com.twig.app.Prefs.selectionPatterns(activity))

        repeat(21) { com.twig.app.Prefs.rememberSelectionPattern(activity, "pattern$it") }
        com.twig.app.Prefs.rememberSelectionPattern(activity, "pattern5")
        val recent = com.twig.app.Prefs.selectionPatterns(activity)
        assertEquals(20, recent.size)
        assertEquals("pattern5", recent.first())
        assertEquals(20, recent.distinct().size)
        assertFalse("pattern0" in recent)
    }

    @Test
    fun `duplicate confirms edited names while holds copy and rename with numbering`() {
        val dir = java.io.File(activity.cacheDir, "duplicate-test").apply { mkdirs() }
        val original = java.io.File(dir, "photo.jpg").apply { writeText("image") }
        java.io.File(dir, "PHOTO_1.jpg").writeText("keep")
        val source = XFile("file", original.path, false, original.length())
        val adapter = adapterOf(pane0())
        fun select() {
            adapter.submitList(listOf(PaneViewModel.FileNode(source, 1, false, false)))
            awaitList(adapter, 1)
            adapter.setSelection(listOf(source))
        }
        select()
        FileClipboard.put(listOf(source))
        val button = activity.findViewById<View>(R.id.strip_right).findViewById<View>(R.id.as_duplicate)
        val previousDialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()
        button.performClick()
        awaitCondition { org.robolectric.shadows.ShadowDialog.getLatestDialog() !== previousDialog }
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val input = editInputs(dialog.window!!.decorView).single()
        assertEquals("photo_2.jpg", input.text.toString())
        assertEquals("_2", input.text.substring(input.selectionStart, input.selectionEnd))
        assertTrue(Transfers.active == null)
        assertEquals("image", original.readText())
        input.setText("vacation.jpg")
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
        awaitCondition { Transfers.active != null }
        val session = requireNotNull(Transfers.active)
        assertTrue((session.work as Transfers.Work.Sync).duplicate)
        val worker = Thread { Transfers.execute(activity, session) {} }
        worker.start(); worker.join(5000)
        idle()
        assertFalse(worker.isAlive)
        assertTrue(session.finished?.isSuccess == true)
        assertEquals("image", java.io.File(dir, "vacation.jpg").readText())
        assertEquals("image", original.readText())
        assertEquals("keep", java.io.File(dir, "PHOTO_1.jpg").readText())
        assertEquals(listOf(source), FileClipboard.items)
        Transfers.consumeFinished()
        select()
        assertTrue(button.performLongClick())
        awaitCondition { Transfers.active != null }
        val immediate = requireNotNull(Transfers.active)
        val copyWorker = Thread { Transfers.execute(activity, immediate) {} }
        copyWorker.start(); copyWorker.join(5000)
        idle()
        assertTrue(immediate.finished?.isSuccess == true)
        assertEquals("image", java.io.File(dir, "photo_2.jpg").readText())
        assertEquals("image", original.readText())
        Transfers.consumeFinished()
        select()
        assertTrue(activity.findViewById<View>(R.id.strip_right).findViewById<View>(R.id.as_rename).performLongClick())
        awaitCondition { !original.exists() }
        assertEquals("image", java.io.File(dir, "photo_3.jpg").readText())
        assertEquals("image", java.io.File(dir, "photo_2.jpg").readText())
        FileClipboard.clear()
    }

    private fun editInputs(view: View): List<android.widget.EditText> = when (view) {
        is android.widget.EditText -> listOf(view)
        is android.view.ViewGroup -> (0 until view.childCount).flatMap { editInputs(view.getChildAt(it)) }
        else -> emptyList()
    }

    @Test fun `duplicate invalid or existing names keep the dialog open and cancel writes nothing`() {
        val dir = java.io.File(activity.cacheDir, "duplicate-cancel").apply { mkdirs() }
        val original = java.io.File(dir, "original.txt").apply { writeText("keep") }
        val source = XFile("file", original.path, false, original.length())
        val adapter = adapterOf(pane0())
        adapter.submitList(listOf(PaneViewModel.FileNode(source, 1, false, false)))
        awaitList(adapter, 1)
        adapter.setSelection(listOf(source))
        val previous = org.robolectric.shadows.ShadowDialog.getLatestDialog()
        activity.findViewById<View>(R.id.strip_right).findViewById<View>(R.id.as_duplicate).performClick()
        awaitCondition { org.robolectric.shadows.ShadowDialog.getLatestDialog() !== previous }
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val input = editInputs(dialog.window!!.decorView).single()
        val confirm = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
        for (name in listOf("original.txt", "../escape.txt", "")) {
            input.setText(name)
            confirm.performClick()
            awaitCondition { confirm.isEnabled }
            assertTrue(dialog.isShowing)
            assertTrue(Transfers.active == null)
            assertEquals("keep", original.readText())
        }
        input.setText("changed.txt")
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertTrue(Transfers.active == null)
        assertEquals(listOf("original.txt"), dir.list()!!.toList())
    }

    @Test fun `multiple duplicates confirm individual names and preserve both originals`() {
        val dir = java.io.File(activity.cacheDir, "duplicate-multiple").apply { mkdirs() }
        val originals = listOf("one.txt", "two.txt").map { name ->
            java.io.File(dir, name).apply { writeText(name) }
        }
        val sources = originals.map { XFile("file", it.path, false, it.length()) }
        val adapter = adapterOf(pane0())
        adapter.submitList(sources.map { PaneViewModel.FileNode(it, 1, false, false) })
        awaitList(adapter, 2)
        adapter.setSelection(sources)
        val previous = org.robolectric.shadows.ShadowDialog.getLatestDialog()
        activity.findViewById<View>(R.id.strip_right).findViewById<View>(R.id.as_duplicate).performClick()
        awaitCondition { org.robolectric.shadows.ShadowDialog.getLatestDialog() !== previous }
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        fun views(view: View): List<View> = listOf(view) + if (view is android.view.ViewGroup)
            (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
        val list = views(dialog.window!!.decorView).filterIsInstance<androidx.recyclerview.widget.RecyclerView>().single()
        list.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.AT_MOST))
        list.layout(0, 0, list.measuredWidth, list.measuredHeight)
        for (index in sources.indices) {
            val input = editInputs(list.findViewHolderForAdapterPosition(index)!!.itemView).single()
            assertEquals(if (index == 0) "one_1.txt" else "two_1.txt", input.text.toString())
            assertEquals("_1", input.text.substring(input.selectionStart, input.selectionEnd))
            input.setText("copy-$index.txt")
        }
        assertTrue(Transfers.active == null)
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
        awaitCondition { Transfers.active != null }
        val session = requireNotNull(Transfers.active)
        val work = session.work as Transfers.Work.Sync
        assertEquals(sources.mapIndexed { index, source -> source.toUri() to "copy-$index.txt" }.toMap(), work.targetNames)
        val worker = Thread { Transfers.execute(activity, session) {} }
        worker.start(); worker.join(5000)
        idle()
        assertTrue(session.finished?.isSuccess == true)
        for (index in originals.indices) {
            assertEquals(originals[index].name, originals[index].readText())
            assertEquals(originals[index].name, java.io.File(dir, "copy-$index.txt").readText())
        }
        Transfers.consumeFinished()
    }

}
