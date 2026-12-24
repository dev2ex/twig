package com.twig.app.ui.index

import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager.LayoutParams
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import com.twig.app.MainActivity
import com.twig.app.R
import com.twig.app.index.FileIndexSource

internal fun showInstantIndexFilter(
    activity: MainActivity,
    labels: Map<FileIndexSource, String>,
    state: InstantIndexSearchState,
    onChanged: () -> Unit,
    onDismiss: () -> Unit,
): AlertDialog {
    fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
    val options = labels.entries.toList()
    val inset = dp(24)
    fun filterCheckBox() = CheckBox(activity).apply {
        setPaddingRelative(0, 0, 0, 0)
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        minHeight = dp(48)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    val folders = filterCheckBox().apply {
        id = R.id.index_filter_folders
        setText(R.string.media_folders)
        isChecked = state.includeDirectories
    }
    val files = filterCheckBox().apply {
        id = R.id.index_filter_files
        setText(R.string.pattern_files)
        isChecked = state.includeFiles
    }
    val checked = BooleanArray(options.size) { index ->
        state.selectedSources?.contains(options[index].key) != false
    }
    val selectAll = filterCheckBox().apply {
        val mark = buttonDrawable
        buttonDrawable = null
        setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, mark, null)
        compoundDrawablePadding = dp(8)
        id = R.id.index_filter_all
        setText(R.string.compare_select_all)
        isChecked = checked.all { it }
    }
    fun heading(label: Int) = TextView(activity).apply {
        setText(label)
        setTypeface(typeface, Typeface.BOLD)
        // The platform draws an 18 dp checkbox inside a 32 dp drawable.
        setPaddingRelative(dp(7), 0, 0, 0)
        ViewCompat.setAccessibilityHeading(this, true)
    }
    val sections = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPaddingRelative(inset, dp(16), inset, 0)
        addView(heading(R.string.info_type))
        addView(LinearLayout(activity).apply {
            addView(folders)
            addView(files, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(16) })
        })
        addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(heading(R.string.index_title))
            addView(selectAll, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(8) })
        }, LinearLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(8) })
    }
    val indexOptions = object : ArrayAdapter<String>(activity, 0, options.map { it.value }) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView as? CheckBox ?: filterCheckBox().apply {
                layoutParams = AbsListView.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                isClickable = false
                isFocusable = false
            }
            row.text = getItem(position)
            row.isChecked = checked[position]
            return row
        }
    }
    return AlertDialog.Builder(activity)
        .setTitle(R.string.index_title)
        .setCustomTitle(sections)
        .setAdapter(indexOptions, null)
        .setNegativeButton(R.string.dialog_cancel, null)
        .setPositiveButton(R.string.dialog_ok) { _, _ ->
            val selection = if (selectAll.isChecked) null
            else options.filterIndexed { index, _ -> checked[index] }.map { it.key }.toSet()
            if (state.selectedSources != selection || state.includeDirectories != folders.isChecked ||
                state.includeFiles != files.isChecked) {
                state.selectedSources = selection
                state.includeDirectories = folders.isChecked
                state.includeFiles = files.isChecked
                onChanged()
            }
        }
        .setOnDismissListener { onDismiss() }
        .show().also { picker ->
            val list = picker.listView
            list.choiceMode = ListView.CHOICE_MODE_MULTIPLE
            list.setPaddingRelative(inset, list.paddingTop, inset, list.paddingBottom)
            checked.forEachIndexed { index, enabled -> list.setItemChecked(index, enabled) }
            list.setOnItemClickListener { _, _, index, _ ->
                checked[index] = list.isItemChecked(index)
                selectAll.isChecked = checked.all { it }
            }
            selectAll.setOnClickListener {
                val enabled = selectAll.isChecked
                for (index in checked.indices) {
                    checked[index] = enabled
                    list.setItemChecked(index, enabled)
                }
            }
        }
}
