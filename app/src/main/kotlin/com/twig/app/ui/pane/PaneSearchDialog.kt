package com.twig.app.ui.pane

import android.app.DatePickerDialog
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.twig.app.Format
import com.twig.app.R
import com.twig.core.XFile
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Date
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class PaneSearchDialog(private val pane: PaneFragment) {
    var lastSearchPattern = ""
        private set

    fun show(
        title: Int,
        dir: XFile?,
        initialPattern: String,
        initialFilter: com.twig.app.index.IndexFilter,
        initialSizeInput: Pair<String, String>?,
        onSearch: (String, com.twig.app.index.IndexFilter, Pair<String, String>, Boolean) -> Unit,
    ) {
        val ctx = pane.requireContext()
        fun dp(value: Int) = (value * ctx.resources.displayMetrics.density + .5f).toInt()
        val input = EditText(ctx).apply {
            hint = pane.getString(R.string.search_hint)
            setText(initialPattern)
            setSelection(text.length)
        }
        val dateFormat = searchDateFormat(pane.requireContext())
        val dateParser = (dateFormat.clone() as java.text.DateFormat).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val zone = ZoneId.systemDefault()
        fun formatDay(day: LocalDate): String =
            dateParser.format(Date(day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()))
        val dateHint = formatDay(LocalDate.of(LocalDate.now(zone).year, 6, 24))
        fun bound(example: String, value: String?) = EditText(ctx).apply {
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            hint = example
            setText(value)
        }
        val minSize = bound("0", initialSizeInput?.first ?: initialFilter.minBytes?.toString())
        val maxSize = bound("10m", initialSizeInput?.second ?: initialFilter.maxBytes?.toString())
        val from = bound(dateHint, initialFilter.minMtimeMs?.let { dateFormat.format(Date(it)) })
        val to = bound(dateHint, initialFilter.maxMtimeMs?.let { dateFormat.format(Date(it)) })
        var picker: DatePickerDialog? = null
        fun dateField(field: EditText) = LinearLayout(ctx).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            field.textSize = 14f
            addView(field, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(ImageButton(ctx, null, android.R.attr.borderlessButtonStyle).apply {
                setImageResource(R.drawable.ic_calendar)
                setColorFilter(field.currentTextColor)
                contentDescription = pane.getString(R.string.sort_date)
                scaleType = ImageView.ScaleType.CENTER
                setPadding(0, 0, 0, 0)
                setOnClickListener {
                    val current = runCatching { parseSearchDate(field.text.toString(), dateParser) }.getOrNull()
                    val day = current ?: LocalDate.now(zone)
                    picker = DatePickerDialog(ctx, { _, year, month, dayOfMonth ->
                        field.setText(formatDay(LocalDate.of(year, month + 1, dayOfMonth)))
                        field.error = null
                    }, day.year, day.monthValue - 1, day.dayOfMonth).also { it.show() }
                }
            }, LinearLayout.LayoutParams(dp(40), dp(48)))
        }

        fun LinearLayout.addRange(label: String, lower: View, upper: View) {
            addView(TextView(ctx).apply {
                text = label
                textSize = 12f
                setPaddingRelative(dp(4), dp(10), dp(4), 0)
            })
            addView(LinearLayout(ctx).apply {
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(lower, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(TextView(ctx).apply {
                    setText(R.string.index_range_to)
                    setPaddingRelative(dp(4), 0, dp(4), 0)
                })
                addView(upper, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            })
        }
        val source = android.widget.CheckBox(ctx).apply {
            setText(R.string.index_use)
            isChecked = true
            visibility = View.GONE
        }
        val fields = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPaddingRelative(dp(20), dp(4), dp(20), dp(8))
            addView(input)
            addRange(pane.getString(R.string.common_size) + " (B/K/M/G)", minSize, maxSize)
            addRange(pane.getString(R.string.info_modified), dateField(from), dateField(to))
            addView(source)
        }
        fun <T> readBound(field: EditText, parse: (String) -> T): T {
            try {
                return parse(field.text.toString())
            } catch (e: IllegalArgumentException) {
                field.error = pane.getString(R.string.index_filter_invalid)
                field.requestFocus()
                throw e
            }
        }
        fun start(live: Boolean): Boolean {
            val filter = try {
                val min = readBound(minSize, ::parseSearchSize)
                val max = readBound(maxSize, ::parseSearchSize)
                val start = readBound(from) { parseSearchDate(it, dateParser) }
                val end = readBound(to) { parseSearchDate(it, dateParser) }
                searchFilters(min, max, start, end, zone)
            } catch (_: IllegalArgumentException) {
                if (listOf(minSize, maxSize, from, to).none { it.error != null }) {
                    pane.toast(pane.getString(R.string.index_filter_invalid))
                }
                return false
            }
            val pattern = input.text.toString().trim()
            if (pattern.isNotEmpty()) {
                lastSearchPattern = pattern
                val sizeInput = minSize.text.toString().trim() to maxSize.text.toString().trim()
                onSearch(pattern, filter, sizeInput, live)
                return true
            }
            input.error = pane.getString(R.string.search_hint)
            return false
        }
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(title)
            .setView(android.widget.ScrollView(ctx).apply { addView(fields) })
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { if (start(source.visibility != View.VISIBLE || !source.isChecked)) dialog.dismiss() }
        val load = dir?.let { liveDir ->
            pane.viewLifecycleOwner.lifecycleScope.launch {
                val coverage = withContext(Dispatchers.IO) {
                    try { com.twig.app.index.FileIndexes.runtime(ctx).openRead(liveDir)?.use { it.selection } }
                    catch (e: java.util.concurrent.CancellationException) { throw e }
                    catch (_: Exception) { null }
                }
                if (dialog.isShowing && coverage != null) {
                    coverage.candidate.coveredMs?.let { source.append(" · ${Format.dateTime(it, ctx)}") }
                    source.visibility = View.VISIBLE
                }
            }
        }
        dialog.setOnDismissListener {
            picker?.dismiss()
            load?.cancel()
        }
    }
}
