package com.twig.app.ui

import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.twig.app.FileInfo.UnixField
import com.twig.app.R
import com.twig.app.UnixFiles
import com.twig.core.UnixPermissions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal object UnixPropertyEditor {
    fun title(context: Context, field: UnixField): String = if (field == UnixField.PERMISSIONS) {
        context.getString(R.string.info_edit_permissions)
    } else {
        context.getString(R.string.info_edit_unix_id, context.getString(field.label))
    }

    fun show(context: Context, owner: LifecycleOwner, field: UnixField, current: Long, save: suspend (Long) -> Boolean) {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density + 0.5f).toInt()
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(24), dp(12), dp(24), dp(8))
        }
        val error = TextView(context).apply {
            setText(R.string.viewer_save_failed_title)
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        if (field == UnixField.PERMISSIONS) {
            showPermissions(context, owner, current.toInt(), content, error, ::dp, save)
        } else {
            val input = EditText(context).apply {
                setSingleLine()
                setRawInputType(InputType.TYPE_CLASS_NUMBER)
                setText(current.toString())
                setSelectAllOnFocus(true)
            }
            content.addView(input)
            showDialog(context, owner, title(context, field), content, error, listOf(input), save) {
                parseId(input.text.toString()).also {
                    if (it == null) input.error = context.getString(R.string.info_invalid_unix_id, UnixFiles.MAX_OWNERSHIP_ID.toString())
                }
            }
        }
    }

    internal fun parseId(value: String): Long? =
        value.trim().takeIf { it.all(Char::isDigit) }?.toLongOrNull()?.takeIf { it in 0..UnixFiles.MAX_OWNERSHIP_ID }

    private fun showPermissions(
        context: Context, owner: LifecycleOwner, mode: Int, content: LinearLayout, error: TextView,
        dp: (Int) -> Int, save: suspend (Long) -> Boolean,
    ) {
        val preview = TextView(context).apply {
            gravity = Gravity.CENTER
            text = UnixPermissions.octal(mode)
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
        showDialog(context, owner, title(context, UnixField.PERMISSIONS), content, error, checkboxes, save) { draft.toLong() }
    }

    private fun showDialog(
        context: Context, owner: LifecycleOwner, title: String, content: LinearLayout, error: TextView,
        inputs: List<View>, save: suspend (Long) -> Boolean, readValue: () -> Long?,
    ) {
        content.addView(error)
        val dialog = AlertDialog.Builder(context)
            .setTitle(title)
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
        (inputs.singleOrNull() as? EditText)?.let { input ->
            input.requestFocus()
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        }
        val saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val cancelButton = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        saveButton.setOnClickListener {
            val value = readValue() ?: return@setOnClickListener
            saveButton.isEnabled = false
            cancelButton.isEnabled = false
            dialog.setCancelable(false)
            inputs.forEach { it.isEnabled = false }
            error.visibility = View.GONE
            owner.lifecycleScope.launch {
                val saved = try {
                    save(value)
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
                    inputs.forEach { it.isEnabled = true }
                }
            }
        }
    }
}
