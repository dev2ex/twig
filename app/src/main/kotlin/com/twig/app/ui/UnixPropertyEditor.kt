package com.twig.app.ui

import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.NumberPicker
import java.util.Calendar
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
    } else if (field == UnixField.MODIFIED) {
        context.getString(field.label)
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
        if (field == UnixField.MODIFIED) {
            val calendar = Calendar.getInstance().apply { timeInMillis = current }
            content.setPaddingRelative(0, 0, 0, dp(8))
            val pickerContext = android.view.ContextThemeWrapper(context, R.style.TwigTimePickerOverlay)
            val date = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            fun spinner(fieldId: Int, min: Int, max: Int) = NumberPicker(pickerContext).apply {
                minValue = min
                maxValue = max
                value = calendar.get(fieldId)
            }
            val year = spinner(Calendar.YEAR, 1970, 2100)
            val month = spinner(Calendar.MONTH, 0, 11).apply {
                displayedValues = java.text.DateFormatSymbols(context.resources.configuration.locales[0])
                    .shortMonths.copyOfRange(0, 12)
            }
            val day = spinner(Calendar.DAY_OF_MONTH, 1, calendar.getActualMaximum(Calendar.DAY_OF_MONTH))
            fun updateDays() {
                calendar.set(year.value, month.value, 1)
                day.maxValue = calendar.getActualMaximum(Calendar.DAY_OF_MONTH)
            }
            year.setOnValueChangedListener { _, _, _ -> updateDays() }
            month.setOnValueChangedListener { _, _, _ -> updateDays() }
            for (part in android.text.format.DateFormat.getDateFormatOrder(context)) {
                val picker = when (part) {
                    'y' -> year
                    'M' -> month
                    else -> day
                }
                date.addView(picker, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            val time = android.widget.TimePicker(pickerContext).apply {
                setIs24HourView(android.text.format.DateFormat.is24HourFormat(context))
                hour = calendar.get(Calendar.HOUR_OF_DAY)
                minute = calendar.get(Calendar.MINUTE)
            }
            content.addView(date, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            content.addView(time, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            showDialog(context, owner, title(context, field), content, error, listOf(year, month, day, time), save) {
                content.clearFocus()
                calendar.set(year.value, month.value, day.value, time.hour, time.minute, 0)
                calendar.set(Calendar.MILLISECOND, 0)
                calendar.timeInMillis.takeIf { it > 0 } ?: run {
                    error.visibility = View.VISIBLE
                    null
                }
            }
        } else if (field == UnixField.PERMISSIONS) {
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
