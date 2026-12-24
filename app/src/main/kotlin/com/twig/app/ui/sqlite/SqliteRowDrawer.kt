package com.twig.app.ui.sqlite

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.ViewCompat
import androidx.core.view.doOnLayout
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.LifecycleOwner
import com.twig.app.Format
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.sqlite.SqliteTable
import com.twig.core.FsRegistry
import com.twig.core.XFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Objects
import com.twig.app.ui.StatusBarFullscreen

internal enum class SqliteRowAction { UPDATE, INSERT, CLONE, DELETE }

internal class SqliteRowDraft(
    val values: List<Any?>,
    val manualKey: List<Int>,
    val inserting: Boolean,
    private val write: suspend (SqliteRowAction, Map<Int, Any?>) -> Unit,
) {
    fun canClone(changes: Map<Int, Any?>): Boolean = !inserting &&
        (manualKey.isEmpty() || manualKey.any { changes.containsKey(it) && !Objects.deepEquals(values[it], changes[it]) })

    suspend fun save(action: SqliteRowAction, changes: Map<Int, Any?>) {
        check(action != SqliteRowAction.CLONE || canClone(changes))
        write(action, changes)
    }
}

internal class SqliteRowDrawer(
    private val activity: FragmentActivity,
    lifecycleOwner: LifecycleOwner,
    private val scope: CoroutineScope,
    private val table: SqliteTable,
    private val column: Int,
    private val draft: SqliteRowDraft,
    private val pickFile: ((XFile) -> Unit) -> Unit,
    private val openBlob: (String, ByteArray) -> Unit,
) {
    private class Field(val input: EditText, val original: Any?, val initialText: String) {
        fun changed() = input.text.toString() != initialText

        fun value(): Any? {
            val text = input.text.toString()
            return when (original) {
                is Long -> text.trim().toLong()
                is Double -> text.trim().toDouble().also { require(!it.isNaN()) }
                else -> text
            }
        }
    }

    private val root = activity.findViewById<FrameLayout>(android.R.id.content)
    private val overlay = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(0x66000000)
    }
    private val panel = LinearLayout(activity)
    private val fullscreen = Prefs.fullscreen(activity)
    private var saving = false
    private var importing: Job? = null
    private var deleteConfirmation: AlertDialog? = null
    private val back = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() { if (!saving) dismiss() }
    }

    init {
        val context = activity
        val density = context.resources.displayMetrics.density
        val padding = (density * 16).toInt()
        val surface = context.getColor(R.color.surface)
        val scrim = View(context).apply { setOnClickListener { if (!saving) dismiss() } }
        overlay.addView(scrim, LinearLayout.LayoutParams(-1, 0, 1f))
        panel.apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                val radius = density * 7
                cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
                setColor(surface)
            }
            isClickable = true
            isFocusableInTouchMode = true
            setPadding(padding, padding / 2, padding, padding / 2)
        }
        overlay.addView(panel, LinearLayout.LayoutParams(-1, 0, 3f))
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        if (fullscreen) {
            ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
                val safe = StatusBarFullscreen.contentInsets(insets, fullscreen = true, includeKeyboard = true)
                overlay.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                insets
            }
            ViewCompat.requestApplyInsets(root)
        }
        activity.onBackPressedDispatcher.addCallback(lifecycleOwner, back)
        render(draft.inserting, animate = true)
    }

    private fun render(inserting: Boolean, animate: Boolean) {
        val context = activity
        val density = context.resources.displayMetrics.density
        val padding = (density * 16).toInt()
        val gutter = padding / 2
        val primary = context.getColor(R.color.text_primary)
        val divider = context.getColor(R.color.divider)
        val keyColor = context.getColor(R.color.action_text)
        fun separator() = View(context).apply { setBackgroundColor(divider) }
        panel.removeAllViews()
        val add = iconButton(context, R.drawable.ic_add, R.string.sqlite_add_row)
        val delete = iconButton(context, R.drawable.ic_delete, R.string.action_delete)
        val title = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply {
                text = if (inserting) context.getString(R.string.sqlite_add_row) else table.name
                textSize = 18f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primary)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, gutter, 0, gutter)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            if (!inserting) {
                val tapSize = (density * 48).toInt()
                addView(add, LinearLayout.LayoutParams(tapSize, tapSize))
                addView(delete, LinearLayout.LayoutParams(tapSize, tapSize))
            }
        }
        panel.addView(title)
        panel.addView(separator(), LinearLayout.LayoutParams(-1, 1))
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, gutter / 2, 0, gutter / 2)
        }
        val scroll = ScrollView(context).apply { addView(content) }
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val error = TextView(context).apply { visibility = View.GONE }
        val actions = LinearLayout(context).apply { gravity = Gravity.END }
        val cancel = actionButton(context, R.string.dialog_cancel).apply { setOnClickListener { dismiss() } }
        val save = actionButton(context, R.string.viewer_save)
        val clone = actionButton(context, R.string.strip_duplicate)
        add.imageTintList = save.textColors
        delete.imageTintList = ColorStateList.valueOf(context.getColor(R.color.menu_icon_danger))
        if (!inserting) actions.addView(clone)
        actions.addView(cancel)
        actions.addView(save)
        val fields = LinkedHashMap<Int, Field>()
        val replacements = LinkedHashMap<Int, ByteArray>()
        var writesEnabled = true
        fun updateClone() {
            val keyChanges = buildMap<Int, Any?> {
                for (index in draft.manualKey) {
                    val replacement = replacements[index]
                    if (replacement != null) {
                        put(index, replacement)
                    } else {
                        val field = fields[index] ?: continue
                        if (field.input.isEnabled && field.changed()) {
                            runCatching { field.value() }.onSuccess { put(index, it) }
                        }
                    }
                }
            }
            clone.isEnabled = writesEnabled && !inserting && draft.canClone(keyChanges)
        }
        fun enableWrites(enabled: Boolean) {
            writesEnabled = enabled
            add.isEnabled = enabled
            delete.isEnabled = enabled
            save.isEnabled = enabled
            updateClone()
        }
        val rows = table.visibleColumns.mapIndexed { index, metadata ->
            val previous = draft.values[index]
            val original = if (inserting) null else previous
            val row = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, gutter / 2, 0, gutter / 2)
            }
            val label = TextView(context).apply {
                text = metadata.name
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(keyColor)
                setPaddingRelative(0, 0, padding, 0)
            }
            row.addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(label)
                if (metadata.primaryKey > 0) addView(TextView(context).apply {
                    text = if (table.identity.primaryKey.size > 1) "PK ${metadata.primaryKey}" else "PK"
                    textSize = 10f
                    setTextColor(context.getColor(R.color.text_secondary))
                    setTypeface(typeface, Typeface.BOLD)
                })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            val value = if (previous is ByteArray || (original == null && metadata.type.contains("BLOB", true))) {
                val status = TextView(context).apply {
                    text = if (original is ByteArray) blobLabel(context, original) else "NULL"
                    textSize = 13f
                    setTextColor(context.getColor(R.color.text_secondary))
                    setPadding(gutter, gutter, gutter, 0)
                }
                val hex = actionButton(context, R.string.open_type_hex).apply {
                    isEnabled = original is ByteArray
                    setOnClickListener {
                        val bytes = replacements[index] ?: original as? ByteArray
                        if (!saving && bytes != null) openBlob(metadata.name, bytes)
                    }
                }
                val select = actionButton(context, R.string.sqlite_blob_select_file).apply {
                    isEnabled = metadata.hidden == 0
                    setOnClickListener {
                        if (saving || importing?.isActive == true) return@setOnClickListener
                        try {
                            pickFile { file ->
                                if (this@SqliteRowDrawer.overlay.parent != null) {
                                    enableWrites(false)
                                    error.visibility = View.GONE
                                    importing = scope.launch {
                                        try {
                                            val bytes = readBlob(context, file)
                                            replacements[index] = bytes
                                            status.text = blobLabel(context, bytes)
                                            hex.isEnabled = true
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            showError(error, e.message ?: context.getString(R.string.sqlite_read_failed))
                                        } finally {
                                            enableWrites(true)
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            showError(error, e.message ?: context.getString(R.string.sqlite_read_failed))
                        }
                    }
                }
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(status)
                    addView(LinearLayout(context).apply {
                        addView(select, LinearLayout.LayoutParams(0, -2, 2f))
                        addView(hex, LinearLayout.LayoutParams(0, -2, 1f))
                    }, LinearLayout.LayoutParams(-1, -2))
                }
            } else {
                val initial = original?.toString().orEmpty()
                EditText(context).apply {
                    id = View.generateViewId()
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    setText(initial)
                    textSize = 13f
                    maxLines = 5
                    isEnabled = metadata.hidden == 0
                    if (original == null) hint = if (inserting) metadata.defaultValue ?: "NULL" else "NULL"
                    label.labelFor = id
                    fields[index] = Field(this, original, initial)
                    if (!inserting && index in draft.manualKey) doAfterTextChanged { updateClone() }
                }
            }
            row.addView(value, LinearLayout.LayoutParams(0, -2, 2f))
            content.addView(row, LinearLayout.LayoutParams(-1, -2))
            row
        }
        panel.addView(error)
        panel.addView(separator(), LinearLayout.LayoutParams(-1, 1))
        panel.addView(actions, LinearLayout.LayoutParams(-1, -2))

        updateClone()
        val targetColumn = if (inserting && !animate) 0 else column
        val target = fields[targetColumn]?.input
        panel.requestFocus()
        scroll.doOnLayout {
            if (animate) {
                panel.translationY = panel.height.toFloat()
                panel.animate().translationY(0f).setDuration(200).start()
            }
            if (target?.isEnabled == true) {
                target.requestFocus()
                target.setSelection(target.length())
            }
            scroll.scrollTo(0, rows[targetColumn].top)
        }
        fun changes(): Map<Int, Any?>? {
            val values = LinkedHashMap<Int, Any?>()
            values.putAll(replacements)
            for ((index, field) in fields) {
                if (!field.input.isEnabled || !field.changed()) continue
                try {
                    values[index] = field.value()
                } catch (_: IllegalArgumentException) {
                    field.input.error = context.getString(R.string.sqlite_invalid_value)
                    field.input.requestFocus()
                    return null
                }
            }
            return values
        }

        fun submit(action: SqliteRowAction, values: Map<Int, Any?>) {
            if (saving || importing?.isActive == true) return
            enableWrites(false)
            cancel.isEnabled = false
            saving = true
            error.visibility = View.GONE
            scope.launch {
                try {
                    draft.save(action, values)
                    dismiss()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val message = if (action == SqliteRowAction.DELETE) R.string.err_delete_failed else R.string.viewer_save_failed
                    showError(error, context.getString(message, e.message.orEmpty()))
                } finally {
                    saving = false
                    enableWrites(true)
                    cancel.isEnabled = true
                }
            }
        }

        save.setOnClickListener {
            val action = if (inserting) SqliteRowAction.INSERT else SqliteRowAction.UPDATE
            changes()?.let { submit(action, it) }
        }
        clone.setOnClickListener { changes()?.let { submit(SqliteRowAction.CLONE, it) } }
        add.setOnClickListener { render(inserting = true, animate = false) }
        delete.setOnClickListener {
            deleteConfirmation = AlertDialog.Builder(context)
                .setMessage(R.string.sqlite_delete_row_confirm)
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.action_delete) { _, _ -> submit(SqliteRowAction.DELETE, emptyMap()) }
                .show()
        }
    }

    private fun iconButton(context: Context, icon: Int, label: Int) =
        ImageButton(context, null, android.R.attr.borderlessButtonStyle).apply {
            setImageResource(icon)
            contentDescription = context.getString(label)
            TooltipCompat.setTooltipText(this, contentDescription)
        }

    private fun actionButton(context: Context, label: Int) =
        Button(context, null, android.R.attr.buttonBarButtonStyle).apply { setText(label) }

    private fun blobLabel(context: Context, bytes: ByteArray) =
        context.getString(R.string.sqlite_blob, Format.size(bytes.size.toLong()))

    private fun showError(view: TextView, message: String) {
        view.text = message
        view.visibility = View.VISIBLE
    }

    private suspend fun readBlob(context: Context, file: XFile): ByteArray = withContext(Dispatchers.IO) {
        val limit = 1024 * 1024
        FsRegistry.of(file).openInput(file).use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                check(count <= limit - output.size()) {
                    context.getString(R.string.sqlite_blob_import_limit, Format.size(limit.toLong()))
                }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }

    fun dismiss() {
        if (overlay.parent == null) return
        importing?.cancel()
        deleteConfirmation?.dismiss()
        deleteConfirmation = null
        back.remove()
        if (fullscreen) ViewCompat.setOnApplyWindowInsetsListener(root, null)
        overlay.findFocus()?.let { focused ->
            val keyboard = focused.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            keyboard.hideSoftInputFromWindow(focused.windowToken, 0)
        }
        root.removeView(overlay)
    }
}
