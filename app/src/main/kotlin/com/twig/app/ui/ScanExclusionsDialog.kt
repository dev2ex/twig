package com.twig.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.text.InputType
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
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.twig.app.R
import com.twig.app.index.ScanExclusionConfig
import com.twig.app.index.ScanExclusionSettings
import com.twig.core.XFile

/** All edits stay in Twig settings; inherited rules are displayed without editing controls. */
internal fun showScanExclusions(ctx: Context, owner: LifecycleOwner, roots: List<XFile>,
    onSaved: (() -> Unit)? = null, commonOnly: Boolean = false,
) {
    if (owner.lifecycle.currentState == Lifecycle.State.DESTROYED) return
    val root = roots.firstOrNull() ?: XFile("file", "/", true)
    val saved = ScanExclusionSettings.load(ctx, root)
    val path = ScanExclusionSettings.normalize(root.path)
    val fields = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val p = (20 * resources.displayMetrics.density).toInt(); setPadding(p, 0, p, 0)
    }
    fun note(text: CharSequence) { fields.addView(TextView(ctx).apply { this.text = text; setTextIsSelectable(true) }) }
    fun button(label: CharSequence, action: () -> Unit) { fields.addView(Button(ctx).apply { text=label; setOnClickListener { action() } }) }
    fun check(label: Int, checked: Boolean) = CheckBox(ctx).apply { setText(label); isChecked=checked; fields.addView(this) }
    fun editor(value: String) = EditText(ctx).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        typeface=android.graphics.Typeface.MONOSPACE; minLines=3; maxLines=8; setText(value); fields.addView(this)
    }
    note(root.scheme + ": " + path)
    note(ctx.getString(R.string.scan_exclusions_help))
    val common = if (commonOnly) check(R.string.scan_exclusions_common, saved.commonEnabled) else null
    val commonText = if (commonOnly) editor(saved.commonRules) else null
    val system = if (commonOnly) check(R.string.scan_exclusions_root, saved.rootEnabled) else null
    val systemText = if (commonOnly) editor(saved.rootRules) else null
    val git = if (commonOnly) check(R.string.scan_gitignore, saved.gitignore) else null
    if (commonOnly) note(ctx.getString(R.string.scan_exclusions_mounts))
    else {
        note(ctx.getString(R.string.index_rules_inherited))
        if (saved.commonEnabled) note(ctx.getString(R.string.scan_exclusions_common) + "\n" + saved.commonRules)
        saved.directories.entries.filter { it.key != path && ScanExclusionSettings.contains(it.key, path) }
            .sortedBy { it.key.length }.forEach { note(it.key + "\n" + it.value) }
        if (root.scheme == "file" && path == "/" && saved.rootEnabled) {
            note(ctx.getString(R.string.scan_exclusions_root) + "\n" + saved.rootRules)
            note(ctx.getString(R.string.scan_exclusions_mounts))
        }
        note(ctx.getString(R.string.index_rules_current))
    }
    val excluded=if(!commonOnly && saved.excluded.isNotEmpty()) {
        note(ctx.getString(R.string.index_excluded_paths))
        editor(saved.excluded.sorted().joinToString("\n"))
    } else null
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
        button(ctx.getString(R.string.index_rules_add)) { picker.launch(PickerActivity.dirIntent(ctx, ctx.getString(R.string.index_rules_add), false)) }
    }
    if (!commonOnly) {
        note(ctx.getString(R.string.scan_exclusions_files))
        val descendants = saved.directories.keys.filter { it != path && ScanExclusionSettings.contains(path, it) }.sorted()
        if (descendants.isNotEmpty()) {
            note(ctx.getString(R.string.index_rules_descendants))
            descendants.forEach { child -> button(child) {
                showScanExclusions(ctx, owner, listOf(root.copy(path=child)))
            } }
        }
    }
    val dialog = AlertDialog.Builder(ctx).setTitle(R.string.scan_exclusions)
        .setView(ScrollView(ctx).apply { addView(fields) })
        .setNegativeButton(R.string.dialog_cancel, null).setNeutralButton(R.string.dialog_reset, null)
        .setPositiveButton(R.string.dialog_ok) { _, _ ->
            // Reload to retain independently edited descendant rules.
            val latest = ScanExclusionSettings.load(ctx, root)
            if (commonOnly) ScanExclusionSettings.save(ctx, root, latest.copy(commonEnabled=common!!.isChecked,
                commonRules=commonText!!.text.toString(), rootEnabled=system!!.isChecked,
                rootRules=systemText!!.text.toString(), gitignore=git!!.isChecked))
            else {
                ScanExclusionSettings.save(ctx,root,latest.copy(excluded=excluded?.text?.lineSequence()
                    ?.filter { it.startsWith('/') }?.map { ScanExclusionSettings.normalize(it) }?.toSet() ?: latest.excluded,
                    directories=latest.directories + (path to current!!.text.toString())))
            }
            onSaved?.invoke()
        }.create()
    val observer = object : DefaultLifecycleObserver { override fun onDestroy(owner: LifecycleOwner) { dialog.dismiss() } }
    owner.lifecycle.addObserver(observer)
    dialog.setOnDismissListener { picker?.unregister(); owner.lifecycle.removeObserver(observer) }
    dialog.show()
    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
        if (commonOnly) {
            common!!.isChecked=true; commonText!!.setText(ScanExclusionConfig.DEFAULT_COMMON)
            system!!.isChecked=true; systemText!!.setText(ScanExclusionConfig.DEFAULT_ROOT); git!!.isChecked=false
        } else { current!!.setText(""); excluded?.setText("") }
    }
}
