package com.twig.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.twig.app.StripItems
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.databinding.DialogStripItemsBinding
import com.twig.app.databinding.ItemStripVisibilityBinding

object StripItemsDialog {
    fun show(activity: AppCompatActivity, onSaved: () -> Unit): AlertDialog {
        val items = Prefs.stripItemOrder(activity).toMutableList()
        // Key choices by identity: dragging and recycling must never swap checkboxes.
        val checked = items.associate { it.id to Prefs.stripItemVisible(activity, it.id) }.toMutableMap()
        val toolbar = Prefs.toolbarItems(activity).toMutableSet()
        val inflater = LayoutInflater.from(activity)
        val content = DialogStripItemsBinding.inflate(inflater)
        content.items.layoutDialogItems()
        class Holder(val row: ItemStripVisibilityBinding) : RecyclerView.ViewHolder(row.root)
        lateinit var drag: ItemTouchHelper
        val adapter = object : RecyclerView.Adapter<Holder>() {
            override fun getItemCount() = items.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
                Holder(ItemStripVisibilityBinding.inflate(inflater, parent, false))

            override fun onBindViewHolder(holder: Holder, position: Int) {
                val item = items[position]
                val row = holder.row
                row.root.tag = item.id
                row.icon.setImageResource(item.icon)
                row.label.setText(item.label)
                row.dragHandle.bindDragHandle(drag, holder)
                row.visible.setOnCheckedChangeListener(null)
                row.visible.isChecked = checked[item.id] == true
                row.visible.isEnabled = item.canHide
                row.visible.contentDescription = "${activity.getString(item.label)} · ${activity.getString(R.string.strip_column_visible)}"
                row.toolbar.setOnCheckedChangeListener(null)
                row.toolbar.isChecked = item.id in toolbar
                row.toolbar.isEnabled = item.id != "up"
                row.toolbar.contentDescription = "${activity.getString(item.label)} · ${activity.getString(R.string.strip_column_toolbar)}"
                row.toolbar.setOnCheckedChangeListener { _, on ->
                    if (on) toolbar.add(item.id) else toolbar.remove(item.id)
                }
                row.visible.setOnCheckedChangeListener { _, on -> checked[item.id] = on }
                row.root.setOnClickListener(if (item.canHide) View.OnClickListener { row.visible.performClick() } else null)
            }
        }
        content.items.adapter = adapter
        drag = content.items.attachItemOrder(items)
        return AlertDialog.Builder(activity)
            .setTitle(R.string.settings_action_strip)
            .setView(content.root)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                Prefs.setStripItems(activity, items.map { it.id }, checked.filterValues { it }.keys, toolbar)
                onSaved()
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .setNeutralButton(R.string.dialog_reset, null)
            .show().apply {
                getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    items.clear()
                    items.addAll(StripItems.all)
                    toolbar.clear()
                    toolbar.addAll(StripItems.toolbarDefaults)
                    checked.clear()
                    items.forEach { checked[it.id] = it.visibleByDefault }
                    adapter.notifyDataSetChanged()
                }
            }
    }
}
