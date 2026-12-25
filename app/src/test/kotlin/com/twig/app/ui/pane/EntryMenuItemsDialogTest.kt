package com.twig.app.ui.pane

import android.app.Application
import android.os.Looper
import android.view.View
import android.widget.CheckBox
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.twig.app.EntryMenuItem
import com.twig.app.Prefs
import com.twig.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import com.twig.app.ui.EntryMenuItemsDialog
import com.twig.app.ui.MenuAct
import com.twig.app.ui.entryMenuActions

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class EntryMenuItemsDialogTest {
    @Test fun `drag sets a shared menu order while visibility stays with its action and column`() {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.Theme_Twig)
        controller.setup()
        try {
            val dialog = EntryMenuItemsDialog.show(activity)
            val list = dialog.findViewById<RecyclerView>(R.id.items)!!
            list.measure(
                View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1400, View.MeasureSpec.EXACTLY),
            )
            list.layout(0, 0, 900, 1400)
            val select = list.findViewHolderForAdapterPosition(0)!!
            val refresh = list.findViewHolderForAdapterPosition(EntryMenuItem.REFRESH.ordinal)!!
            assertFalse(select.itemView.findViewById<CheckBox>(R.id.toolbar).isChecked)
            val folderSelect = select.itemView.findViewById<CheckBox>(R.id.visible)
            assertFalse(folderSelect.isChecked)
            folderSelect.performClick()
            val folderOnly = list.findViewHolderForAdapterPosition(EntryMenuItem.SELECT_ALL.ordinal)!!
            assertEquals(View.INVISIBLE, folderOnly.itemView.findViewById<CheckBox>(R.id.toolbar).visibility)
            assertFalse(folderOnly.itemView.findViewById<CheckBox>(R.id.visible).isChecked)
            assertTrue(EntryMenuItem.SELECTION.name in Prefs.hiddenEntryMenuItems(activity, folder = true))
            assertTrue(EntryMenuItem.SELECTION.name in Prefs.hiddenEntryMenuItems(activity, folder = false))
            val drag = (0 until list.itemDecorationCount).map(list::getItemDecorationAt)
                .filterIsInstance<ItemTouchHelper>().single()
            val callback = ItemTouchHelper::class.java.getDeclaredField("mCallback")
                .apply { isAccessible = true }.get(drag) as ItemTouchHelper.Callback
            assertTrue(callback.onMove(list, refresh, select))
            assertTrue(Prefs.entryMenuItemOrder(activity).isEmpty())
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            val original = listOf(EntryMenuItem.SELECT, EntryMenuItem.INFO, EntryMenuItem.REFRESH)
            val actions = original.map { MenuAct(activity.getString(it.label), it.icon, entryItem = it) {} }.toMutableList()
            val sql = MenuAct(activity.getString(R.string.sqlite_sql_query), R.drawable.ic_terminal) {}
            actions.add(1, sql)
            assertEquals(
                listOf(EntryMenuItem.REFRESH, null, EntryMenuItem.INFO),
                entryMenuActions(activity, folder = false, actions).map { it.entryItem },
            )
            assertEquals(
                listOf(EntryMenuItem.REFRESH, EntryMenuItem.SELECT, EntryMenuItem.INFO),
                entryMenuActions(activity, folder = true, actions.filter { it !== sql }).map { it.entryItem },
            )

            val reset = EntryMenuItemsDialog.show(activity)
            reset.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
            reset.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val defaultActions = actions.filter { it.entryItem != EntryMenuItem.SELECT }
            assertEquals(defaultActions, entryMenuActions(activity, folder = false, actions))
            assertEquals(defaultActions, entryMenuActions(activity, folder = true, actions))
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
