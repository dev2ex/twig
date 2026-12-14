package com.twig.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.twig.app.EntryMenuItem
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.databinding.DialogStripItemsBinding
import com.twig.app.databinding.ItemStripVisibilityBinding

internal object EntryMenuItemsDialog {
    fun show(activity: AppCompatActivity): AlertDialog {
        val savedOrder = Prefs.entryMenuItemOrder(activity)
        val items = EntryMenuItem.ordered(savedOrder).toMutableList()
        var customOrder = savedOrder.isNotEmpty()
        val hiddenFiles = Prefs.hiddenEntryMenuItems(activity, folder = false).toMutableSet()
        val hiddenFolders = Prefs.hiddenEntryMenuItems(activity, folder = true).toMutableSet()
        val inflater = LayoutInflater.from(activity)
        val content = DialogStripItemsBinding.inflate(inflater)
        content.firstColumn.setText(R.string.pattern_files)
        content.secondColumn.setText(R.string.media_folders)
        // Give both translated headings room to wrap while centering them over their controls.
        content.secondColumn.layoutParams.width = content.firstColumn.layoutParams.width
        content.items.layoutDialogItems()

        class Holder(val row: ItemStripVisibilityBinding) : RecyclerView.ViewHolder(row.root)
        lateinit var drag: ItemTouchHelper
        val adapter = object : RecyclerView.Adapter<Holder>() {
            override fun getItemCount() = items.size

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
                val row = ItemStripVisibilityBinding.inflate(inflater, parent, false)
                val firstColumn = row.toolbar.layoutParams as ViewGroup.MarginLayoutParams
                val secondColumn = row.visible.layoutParams as ViewGroup.MarginLayoutParams
                secondColumn.marginStart = firstColumn.marginStart
                secondColumn.marginEnd = firstColumn.marginEnd
                return Holder(row)
            }

            override fun onBindViewHolder(holder: Holder, position: Int) {
                val item = items[position]
                val row = holder.row
                row.icon.setImageResource(item.icon)
                row.label.setText(item.label)
                row.dragHandle.bindDragHandle(drag, holder)
                bindCheckbox(row.toolbar, item, item.inFileMenu, hiddenFiles, R.string.pattern_files)
                bindCheckbox(row.visible, item, item.inFolderMenu, hiddenFolders, R.string.media_folders)
            }

            private fun bindCheckbox(
                checkbox: CheckBox,
                item: EntryMenuItem,
                applies: Boolean,
                hidden: MutableSet<String>,
                column: Int,
            ) {
                checkbox.setOnCheckedChangeListener(null)
                checkbox.visibility = if (applies) View.VISIBLE else View.INVISIBLE
                checkbox.isChecked = item.name !in hidden
                checkbox.contentDescription = "${activity.getString(item.label)} · ${activity.getString(column)}"
                if (applies) {
                    checkbox.setOnCheckedChangeListener { _, visible ->
                        if (visible) hidden.remove(item.name) else hidden.add(item.name)
                    }
                }
            }
        }
        content.items.adapter = adapter
        drag = content.items.attachItemOrder(items) { customOrder = true }

        return AlertDialog.Builder(activity)
            .setTitle(R.string.settings_entry_menu)
            .setView(content.root)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val order = if (customOrder) items.map { it.name } else emptyList()
                Prefs.setEntryMenuItems(activity, order, hiddenFiles.toSet(), hiddenFolders.toSet())
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .setNeutralButton(R.string.dialog_reset, null)
            .show().apply {
                getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    items.clear()
                    items.addAll(EntryMenuItem.entries)
                    customOrder = false
                    hiddenFiles.clear()
                    hiddenFiles.addAll(EntryMenuItem.hiddenByDefault(folder = false))
                    hiddenFolders.clear()
                    hiddenFolders.addAll(EntryMenuItem.hiddenByDefault(folder = true))
                    adapter.notifyDataSetChanged()
                }
            }
    }
}
