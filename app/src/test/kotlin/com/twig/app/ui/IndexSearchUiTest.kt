package com.twig.app.ui

import android.Manifest
import android.app.Application
import android.app.DatePickerDialog
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.descendants
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ApplicationProvider
import com.twig.app.MainActivity
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.index.IndexFilter
import com.twig.core.XFile
import com.twig.core.FsRegistry
import com.twig.core.isWritableDir
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers
import java.time.LocalDate
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IndexSearchUiTest {
    private val controller = Robolectric.buildActivity(MainActivity::class.java)
    private lateinit var activity: MainActivity
    private lateinit var pane: PaneFragment

    @Before fun setup() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences("twig_prefs", 0).edit().clear().putBoolean("remember_location", false).commit()
        shadowOf(app).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        activity = controller.create().start().get()
        shadowOf(Looper.getMainLooper()).idle()
        pane = activity.supportFragmentManager.findFragmentByTag("pane0") as PaneFragment
    }

    @After fun cleanup() {
        ShadowDialog.getLatestDialog()?.dismiss()
        controller.stop().destroy()
    }

    @Test fun openingFeedbackIsVisibleBeforeLoadAndCancelPreventsDispatch() {
        val pending = CompletableDeferred<XFile>()
        val file = XFile("file", "/documents/example.txt", isDir = false)
        var opened: XFile? = null
        val opening = activity.lifecycleScope.launch {
            opened = withFileOpeningFeedback(activity, file) { pending.await() }
        }
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(dialog.isShowing)
        assertEquals(activity.getString(R.string.info_loading),
            dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.text)
        assertNull(opened)

        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        pending.complete(file)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(opening.isCancelled)
        assertFalse(dialog.isShowing)
        assertNull(opened)
    }

    @Test fun longPressOnTheIndexRowOpensTheAllLibrariesSearchMenu() {
        val adapter = ReflectionHelpers.getField<FileAdapter>(pane, "adapter")
        val position = adapter.currentList.indexOfFirst { it.key == "g:index" }
        assertTrue(position >= 0)
        val holder = adapter.onCreateViewHolder(FrameLayout(activity), adapter.getItemViewType(position))
        adapter.onBindViewHolder(holder, position)
        assertTrue(holder.itemView.performLongClick())
        val menu = ShadowDialog.getLatestDialog() as AlertDialog
        val actions = (0 until menu.listView.adapter.count).map { menu.listView.adapter.getItem(it) as MenuAct }
        assertTrue(actions.any { it.label == activity.getString(R.string.file_info) })
        val search = actions.single { it.label == activity.getString(R.string.index_search_all) }
        menu.dismiss()
        search.run()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(activity.getString(R.string.index_search_all),
            dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
        val views = (dialog.window!!.decorView as ViewGroup).descendants.toList()
        assertEquals(5, views.filterIsInstance<EditText>().size)
        assertEquals(2, views.filterIsInstance<ImageButton>()
            .count { it.contentDescription == activity.getString(R.string.sort_date) })
        assertFalse(views.filterIsInstance<android.widget.CheckBox>().any { it.visibility != android.view.View.GONE })
    }

    @Test fun readonlyIndexDirectoryDisablesCreationAndDirectActionsOpenNoDialogs() {
        val fs=FakeFileSystem("index-ui-writable",mapOf("/" to listOf("a"),"/a" to emptyList()),writable=true)
        FsRegistry.register(fs)
        try {
            val dir=XFile(fs.scheme,"/a",true,canWrite=false)
            assertTrue(dir.copy(canWrite=true).isWritableDir())
            ReflectionHelpers.setField(pane.viewModel,"currentDir",dir)
            assertFalse(pane.canCreateHere())
            assertFalse(pane.stripActions().create)
            val before=ShadowDialog.getLatestDialog()
            pane.actionNewFolder()
            pane.actionNewTextFile()
            assertSame(before,ShadowDialog.getLatestDialog())
        } finally { FsRegistry.unregister(fs.scheme) }
    }

    @Test fun actionStripPropertiesOpensACardOnTheCollapsedIndexHeading() {
        val root = pane.viewModel.state.value.rows.single { it.key == "g:index" }
        pane.viewModel.highlightNode(root)
        assertTrue(pane.stripActions().info)
        pane.actionInfo(secondTab=true)
        val card = pane.viewModel.state.value.rows.filterIsInstance<PaneViewModel.InfoNode>().single()
        assertEquals("index", card.file.scheme)
        assertEquals(0, card.tab)
        assertFalse(card.scanning)
        pane.viewModel.toggle(card)
        assertTrue(pane.viewModel.state.value.rows.none { it is PaneViewModel.InfoNode })
    }

    @Test fun viewerScrollRemainsPendingUntilTheReloadedImageRowIsCommitted() {
        val adapter = ReflectionHelpers.getField<FileAdapter>(pane,"adapter")
        val list = pane.requireView().findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.list)
        val positions = ArrayList<Int>()
        list.layoutManager = object : androidx.recyclerview.widget.LinearLayoutManager(activity) {
            override fun scrollToPositionWithOffset(position: Int, offset: Int) {
                positions.add(position)
                super.scrollToPositionWithOffset(position,offset)
            }
        }
        val owner = PaneViewModel.FileNode(XFile("file","/pictures",true,canWrite=false),1,true,true,
            keyPrefix="index:test:",indexBrowse=true)
        val images = (0 until 80).map { index -> PaneViewModel.FileNode(
            XFile("file","/pictures/$index.jpg",false,canWrite=false),2,false,false,
            keyPrefix="index:test:",indexBrowse=true) }
        val target = images.last().key
        ReflectionHelpers.setField(pane,"pendingScrollToCurrent",true)
        fun render(rows: List<PaneViewModel.Node>, restoring: Boolean) {
            // Empty-list commits run immediately so this test controls each UI generation.
            adapter.submitList(null)
            ReflectionHelpers.callInstanceMethod<Unit>(pane,"render",ReflectionHelpers.ClassParameter.from(
                PaneViewModel.State::class.java,PaneViewModel.State(rows=rows,currentKey=owner.key,
                    scrollKey=target,restoring=restoring)))
        }
        render(listOf(owner),true)
        assertTrue(ReflectionHelpers.getField<Boolean>(pane,"pendingScrollToCurrent"))
        render(listOf(owner)+images,false)
        assertEquals(80,positions.last())
        assertFalse(ReflectionHelpers.getField<Boolean>(pane,"pendingScrollToCurrent"))
    }

    @Test fun ordinarySearchReturnLocatesTheSearchOccurrenceOfADuplicateFile() {
        val adapter = ReflectionHelpers.getField<FileAdapter>(pane,"adapter")
        val list = pane.requireView().findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.list)
        var position = -1
        list.layoutManager = object : androidx.recyclerview.widget.LinearLayoutManager(activity) {
            override fun scrollToPositionWithOffset(target: Int, offset: Int) { position = target }
        }
        val file = XFile("file","/pictures/last.jpg",false,canWrite=false)
        val directory = PaneViewModel.FileNode(XFile("file","/pictures",true,canWrite=false),0,true,true)
        val search = PaneViewModel.SearchNode(directory.file,1,"*.jpg",false,1,0)
        val rows = listOf(directory,PaneViewModel.FileNode(file,1,false,false),directory.copy(keyPrefix="pinned:"),
            search,PaneViewModel.FileNode(file,2,false,false))
        adapter.submitList(null)
        ReflectionHelpers.setField(pane,"pendingScrollToCurrent",true)
        ReflectionHelpers.callInstanceMethod<Unit>(pane,"render",ReflectionHelpers.ClassParameter.from(
            PaneViewModel.State::class.java,PaneViewModel.State(rows=rows,currentKey=search.key,
                scrollKey=PaneViewModel.fileKey(file))))
        assertEquals(4,position)
        assertFalse(ReflectionHelpers.getField<Boolean>(pane,"pendingScrollToCurrent"))
    }

    @Test fun actionStripSearchIsEnabledOnTheIndexHeadingAndOpensTheIndexDialog() {
        val root = pane.viewModel.state.value.rows.single { it.key == "g:index" }
        pane.viewModel.highlightNode(root)
        shadowOf(Looper.getMainLooper()).idle()
        val strip = listOf(R.id.strip_left, R.id.strip_mid, R.id.strip_right)
            .map { activity.findViewById<View>(it) }
            .single { it.visibility == View.VISIBLE }
        val search = strip.findViewById<SearchStripItem>(R.id.as_search)
        assertTrue(search.isEnabled)
        assertTrue(search.performClick())
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(activity.getString(R.string.index_search_all),
            dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
    }

    @Test fun searchRangeFieldsRestoreIndependentEditableBounds() {
        Prefs.setDateFormat(activity, 2)
        val filter = searchFilters(minBytes = 1024, to = LocalDate.of(2026, 10, 12))
        ReflectionHelpers.callInstanceMethod<Unit>(
            pane, "promptSearch",
            ReflectionHelpers.ClassParameter.from(XFile::class.java, XFile("file", "/", true)),
            ReflectionHelpers.ClassParameter.from(String::class.java, "*.jpg"),
            ReflectionHelpers.ClassParameter.from(IndexFilter::class.java, filter),
            ReflectionHelpers.ClassParameter.from(Pair::class.java, "1.00K" to ""),
        )
        val search = ShadowDialog.getLatestDialog() as AlertDialog
        try {
            val views = (search.window!!.decorView as ViewGroup).descendants.toList()
            val fields = views.filterIsInstance<EditText>()
            val originalEnd = searchDateFormat().format(Date(filter.maxMtimeMs!!))
            assertEquals(listOf("*.jpg", "1.00K", "", "", originalEnd), fields.map { it.text.toString() })

            fields[2].setText("1.5g")
            fields[3].setText("invalid")
            search.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertTrue(search.isShowing)
            assertNotNull(fields[3].error)
            assertNull(fields[2].error)

            val calendars = views.filterIsInstance<ImageButton>()
                .filter { it.contentDescription == activity.getString(R.string.sort_date) }
            assertEquals(2, calendars.size)
            val (startCalendar, endCalendar) = calendars
            startCalendar.performClick()
            val picker = ShadowDialog.getLatestDialog() as DatePickerDialog
            picker.datePicker.updateDate(2026, 9, 4)
            picker.getButton(DatePickerDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val selected = searchFilters(from = LocalDate.of(2026, 10, 4)).minMtimeMs!!
            assertEquals(searchDateFormat().format(Date(selected)), fields[3].text.toString())
            assertEquals(originalEnd, fields[4].text.toString())
            assertNull(fields[3].error)

            endCalendar.performClick()
            val endPicker = ShadowDialog.getLatestDialog() as DatePickerDialog
            assertEquals(12, endPicker.datePicker.dayOfMonth)
            endPicker.datePicker.updateDate(2026, 9, 17)
            endPicker.dismiss()
            assertEquals(originalEnd, fields[4].text.toString())
        } finally {
            search.dismiss()
        }
    }
}
