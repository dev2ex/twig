package com.twig.app.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.twig.app.R
import com.twig.core.UnixPermissions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal object PermissionEditor {
    fun show(context: Context, owner: LifecycleOwner, mode: Int, save: suspend (Int) -> Boolean) {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density + 0.5f).toInt()
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(24), dp(12), dp(24), dp(8))
        }
        val preview = TextView(context).apply {
            gravity = Gravity.CENTER
            text = UnixPermissions.octal(mode)
        }
        val error = TextView(context).apply {
            setText(R.string.viewer_save_failed_title)
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        var draft = mode and 0xFFF
        val labels = listOf(R.string.info_permission_owner, R.string.info_permission_group, R.string.info_permission_others)
        val columns = listOf("r", "w", "x")
        val checkboxes = mutableListOf<CheckBox>()
        fun row(label: String) = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply { text = label }, LinearLayout.LayoutParams(0, -2, 1f))
            content.addView(this)
        }
        val header = row("")
        columns.forEach { symbol ->
            header.addView(TextView(context).apply {
                text = symbol
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(48), -2))
        }
        labels.forEachIndexed { group, labelId ->
            val label = context.getString(labelId)
            val groupRow = row(label)
            columns.forEachIndexed { column, symbol ->
                val bit = 1 shl (8 - group * 3 - column)
                val checkbox = CheckBox(context).apply {
                    contentDescription = "$label, $symbol"
                    isChecked = draft and bit != 0
                    setOnCheckedChangeListener { _, checked ->
                        draft = if (checked) draft or bit else draft and bit.inv()
                        preview.text = UnixPermissions.octal(draft)
                        error.visibility = View.GONE
                    }
                }
                checkboxes.add(checkbox)
                groupRow.addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER
                    addView(checkbox, LinearLayout.LayoutParams(-2, -1))
                }, LinearLayout.LayoutParams(dp(48), dp(48)))
            }
        }
        content.addView(preview)
        content.addView(error)
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.info_edit_permissions)
            .setView(ScrollView(context).apply { addView(content) })
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.viewer_save, null)
            .create()
        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) = dialog.dismiss()
        }
        owner.lifecycle.addObserver(observer)
        dialog.setOnDismissListener { owner.lifecycle.removeObserver(observer) }
        dialog.show()
        val saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val cancelButton = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        saveButton.setOnClickListener {
            saveButton.isEnabled = false
            cancelButton.isEnabled = false
            dialog.setCancelable(false)
            checkboxes.forEach { it.isEnabled = false }
            error.visibility = View.GONE
            owner.lifecycleScope.launch {
                val saved = try {
                    save(draft)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (saved) {
                    dialog.dismiss()
                } else {
                    error.visibility = View.VISIBLE
                    saveButton.isEnabled = true
                    cancelButton.isEnabled = true
                    dialog.setCancelable(true)
                    checkboxes.forEach { it.isEnabled = true }
                }
            }
        }
    }
}
