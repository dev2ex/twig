package com.twig.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.twig.app.Format
import com.twig.app.R
import com.twig.app.index.ScanExclusionConfig
import com.twig.app.index.ScanExclusionSettings
import com.twig.core.DirectoryIgnore
import com.twig.core.XFile
import com.twig.app.ui.share.PickerActivity

private fun inheritedRulesForDirectory(scope: String, directory: String, rules: String): String =
    rules.removePrefix("\uFEFF").lineSequence().filter { line ->
        val literal = DirectoryIgnore.anchoredLiteralPath(line) ?: return@filter true
        val target = scope.trimEnd('/') + "/" + literal
        target != directory && ScanExclusionSettings.contains(directory, target)
    }.joinToString("\n").trim('\n')

/** All edits stay in Twig settings; inherited rules are displayed without editing controls. */
internal fun showScanExclusions(ctx: Context, owner: LifecycleOwner, roots: List<XFile>,
    onSaved: (() -> Unit)? = null, commonOnly: Boolean = false,
) {
    if (owner.lifecycle.currentState == Lifecycle.State.DESTROYED) return
    val root = roots.firstOrNull() ?: XFile("file", "/", true)
    val saved = ScanExclusionSettings.load(ctx, root)
    val path = ScanExclusionSettings.normalize(root.path)
    fun dp(value: Int) = (value * ctx.resources.displayMetrics.density).toInt()
    fun color(res: Int) = ContextCompat.getColor(ctx, res)
    fun scopePath(scope: String) = Format.pathLabel(root.copy(path = scope, displayName = null))
    val fields = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPaddingRelative(dp(24), dp(12), dp(24), dp(8))
        isFocusableInTouchMode = true
    }
    fun caption(text: Int) {
        fields.addView(TextView(ctx).apply {
            setText(text)
            textSize = 13f
            setTextColor(color(R.color.text_secondary))
            setPadding(0, dp(6), 0, dp(6))
        })
    }
    fun heading(label: CharSequence) = TextView(ctx).apply {
        text = label
        textSize = 14f
        setTypeface(null, Typeface.BOLD)
        setTextColor(color(R.color.text_primary))
        ViewCompat.setAccessibilityHeading(this, true)
    }
    fun divider() {
        fields.addView(View(ctx).apply { setBackgroundColor(color(R.color.divider)) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(12)
                bottomMargin = dp(8)
            })
    }
    fun row(label: CharSequence, icon: Int = 0) = Button(ctx, null, android.R.attr.borderlessButtonStyle).apply {
        text = label
        isAllCaps = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPaddingRelative(0, dp(8), dp(4), dp(8))
        minimumHeight = dp(48)
        setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, icon, 0)
        compoundDrawablePadding = dp(8)
    }
    fun check(label: Int, checked: Boolean) = CheckBox(ctx).apply { setText(label); isChecked=checked; fields.addView(this) }
    fun editor(value: String) = EditText(ctx).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        typeface = Typeface.MONOSPACE
        gravity = Gravity.TOP or Gravity.START
        minLines = 3
        maxLines = 8
        setText(value)
        fields.addView(this)
    }
    if (!commonOnly) {
        fields.addView(heading(scopePath(path)).apply {
            textSize = 16f
            setTextIsSelectable(true)
        })
        divider()
        fields.addView(heading(ctx.getString(R.string.index_rules_current)))
    }
    val common = if (commonOnly) check(R.string.scan_exclusions_common, saved.commonEnabled) else null
    val commonText = if (commonOnly) editor(saved.commonRules) else null
    val current = if (!commonOnly) editor(saved.directories[path].orEmpty()) else null
    var activity: Context = ctx
    while (activity is ContextWrapper && activity !is ComponentActivity) activity = activity.baseContext
    val registry = (activity as? ComponentActivity)?.activityResultRegistry
    var picker: androidx.activity.result.ActivityResultLauncher<android.content.Intent>? = null
    if (current != null && registry != null) {
        picker = registry.register("index-rule-" + java.util.UUID.randomUUID(), ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != Activity.RESULT_OK) return@register
            val data = result.data ?: return@register
            val selected = data.getStringExtra(PickerActivity.EXTRA_PICKED_PATH) ?: return@register
            val scheme = data.getStringExtra(PickerActivity.EXTRA_PICKED_SCHEME) ?: return@register
            val pattern = ScanExclusionSettings.exclusionPattern(root, XFile(scheme, selected, true))
            if (pattern == null) { Toast.makeText(ctx, R.string.index_rule_pick_scope, Toast.LENGTH_LONG).show(); return@register }
            current.append((if (current.text.isEmpty() || current.text.endsWith('\n')) "" else "\n") + pattern + "\n")
        }
        fields.addView(row(ctx.getString(R.string.index_rules_add)).apply {
            setOnClickListener { picker.launch(PickerActivity.dirIntent(ctx, ctx.getString(R.string.index_rules_add), false)) }
        })
    }
    caption(R.string.scan_exclusions_help)
    if (!commonOnly) {
        if (root.scheme == "file" && path == "/") caption(R.string.scan_exclusions_mounts)
        val inherited = buildList {
            fun addLayer(scope: String, label: String, rules: String) {
                val visible = if (path.startsWith('/')) inheritedRulesForDirectory(scope, path, rules) else rules
                if (visible.lineSequence().any { it.isNotBlank() && !it.startsWith('#') }) add(label to visible)
            }
            if (saved.commonEnabled) addLayer("/", ctx.getString(R.string.scan_exclusions_common), saved.commonRules)
            saved.directories.entries
                .filter { it.key != path && it.value.isNotBlank() && ScanExclusionSettings.contains(it.key, path) }
                .sortedBy { it.key.length }
                .forEach { (ancestor, rules) -> addLayer(ancestor, scopePath(ancestor), rules) }
        }
        divider()
        val layers = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        for ((label, rules) in inherited) {
            layers.addView(heading(label).apply { setPadding(0, dp(8), 0, dp(4)) })
            layers.addView(TextView(ctx).apply {
                text = rules
                textSize = 13f
                typeface = Typeface.MONOSPACE
                setTextColor(color(R.color.text_primary))
                setBackgroundColor(color(R.color.bar))
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setTextIsSelectable(true)
            })
        }
        if (inherited.isNotEmpty()) {
            fields.addView(row(ctx.getString(R.string.index_rules_inherited), R.drawable.ic_chevron_right).apply {
                setOnClickListener {
                    val expand = layers.visibility != View.VISIBLE
                    layers.visibility = if (expand) View.VISIBLE else View.GONE
                    setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0,
                        if (expand) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right, 0)
                }
            })
            fields.addView(layers)
        }
        caption(R.string.scan_exclusions_files)
        val descendants = saved.directories.keys.filter { it != path && ScanExclusionSettings.contains(path, it) }.sorted()
        if (descendants.isNotEmpty()) {
            divider()
            fields.addView(heading(ctx.getString(R.string.index_rules_descendants)))
            descendants.forEach { child ->
                fields.addView(row(scopePath(child), R.drawable.ic_chevron_right).apply {
                    setOnClickListener { showScanExclusions(ctx, owner, listOf(root.copy(path = child, displayName = null))) }
                })
            }
        }
    }
    val dialog = AlertDialog.Builder(ctx).setTitle(R.string.scan_exclusions)
        .setView(ScrollView(ctx).apply { addView(fields) })
        .setNegativeButton(R.string.dialog_cancel, null).setNeutralButton(R.string.dialog_reset, null)
        .setPositiveButton(R.string.dialog_ok) { _, _ ->
            if (commonOnly) ScanExclusionSettings.saveGlobalRules(ctx, common!!.isChecked, commonText!!.text.toString())
            else ScanExclusionSettings.saveDirectory(ctx, root, path, current!!.text.toString())
            onSaved?.invoke()
        }.create()
    val observer = object : DefaultLifecycleObserver { override fun onDestroy(owner: LifecycleOwner) { dialog.dismiss() } }
    owner.lifecycle.addObserver(observer)
    dialog.setOnDismissListener { picker?.unregister(); owner.lifecycle.removeObserver(observer) }
    fields.requestFocus()
    dialog.show()
    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
        if (commonOnly) {
            common!!.isChecked=true; commonText!!.setText(ScanExclusionConfig.DEFAULT_COMMON)
        } else current!!.setText(ScanExclusionSettings.defaultDirectoryRules(root))
    }
}
