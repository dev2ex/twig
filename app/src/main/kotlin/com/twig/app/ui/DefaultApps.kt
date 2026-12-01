package com.twig.app.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.twig.app.AppsFileSystem
import com.twig.app.OpenFiles
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.core.XFile
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun View.dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

internal object DefaultApps {
    enum class BuiltIn(val label: Int) {
        PDF(R.string.default_app_pdf),
        TEXT(R.string.settings_section_text),
        IMAGE(R.string.info_section_image),
        BUNDLE(R.string.install_title),
        AUDIO(R.string.info_track_audio),
        PLAYLIST(R.string.music_playlists),
        VIDEO(R.string.info_track_video),
        ARCHIVE(R.string.open_type_archive),
        SQLITE(R.string.open_type_sqlite),
    }

    class Choice(
        val label: CharSequence,
        val target: OpenFiles.AppTarget? = null,
        loadIcon: () -> Drawable? = { null },
    ) {
        val icon by lazy(loadIcon)
    }

    private fun supportsType(file: XFile): Boolean =
        !file.isDir && file.extension.isNotEmpty() &&
            file.scheme != AppsFileSystem.SCHEME && !file.scheme.startsWith("git")

    fun supports(file: XFile): Boolean = supportsType(file) && file.isReadable

    fun builtIn(file: XFile): BuiltIn? = when {
        OpenFiles.canViewPdf(file) -> BuiltIn.PDF
        OpenFiles.isText(file) -> BuiltIn.TEXT
        OpenFiles.isImage(file) -> BuiltIn.IMAGE
        OpenFiles.isApkBundle(file) -> BuiltIn.BUNDLE
        OpenFiles.isAudio(file) -> BuiltIn.AUDIO
        OpenFiles.isPlaylist(file) -> BuiltIn.PLAYLIST
        OpenFiles.isVideo(file) -> BuiltIn.VIDEO
        else -> null
    }

    fun displayedBuiltIn(node: PaneViewModel.InfoNode): BuiltIn? = when {
        node.sqlite -> BuiltIn.SQLITE
        node.expandableFile -> BuiltIn.ARCHIVE
        else -> builtIn(node.file)
    }

    fun key(file: XFile): String? =
        file.extension.takeIf { it.isNotEmpty() }?.let { Prefs.DEFAULT_APP_PREFIX + it }

    fun configured(context: Context, file: XFile): OpenFiles.AppTarget? {
        if (!supportsType(file)) return null
        val key = key(file) ?: return null
        val value = Prefs.defaultAppPreferences(context).getString(key, null) ?: return null
        val component = ComponentName.unflattenFromString(value.substringAfter('|')) ?: return null
        return OpenFiles.AppTarget(component, value.startsWith("*|"))
    }

    fun saved(context: Context, file: XFile): OpenFiles.AppTarget? =
        configured(context, file)?.takeIf { file.isReadable }

    private fun save(context: Context, file: XFile, target: OpenFiles.AppTarget?) {
        val key = key(file) ?: return
        val value = target?.let { (if (it.wildcard) "*|" else "") + it.component.flattenToString() }
        Prefs.defaultAppPreferences(context).edit().putString(key, value).apply()
    }

    private fun launch(context: Context, file: XFile, target: OpenFiles.AppTarget): Boolean =
        OpenFiles.launchDefaultApp(context, OpenFiles.defaultAppIntent(context, file, target.wildcard), target.component)

    fun launchSaved(context: Context, file: XFile): Boolean =
        saved(context, file)?.let { launch(context, file, it) } == true

    fun resolveSaved(context: Context, file: XFile, target: OpenFiles.AppTarget) =
        OpenFiles.resolveViewers(context, OpenFiles.defaultAppIntent(context, file, target.wildcard))
            .firstOrNull { OpenFiles.componentOf(it) == target.component }

    private fun builtInChoice(context: Context, kind: BuiltIn) =
        Choice(context.getString(R.string.default_app_twig, context.getString(kind.label))) {
            ContextCompat.getDrawable(context, R.drawable.ic_launcher)
        }

    fun current(context: Context, file: XFile, kind: BuiltIn?): Choice {
        val pm = context.packageManager
        val saved = saved(context, file)
        if (saved != null) resolveSaved(context, file, saved)
            ?.let { return Choice(it.loadLabel(pm)) { it.loadIcon(pm) } }
        if (kind != null) return builtInChoice(context, kind)
        val intent = OpenFiles.externalIntent(context, file)
        val system = OpenFiles.resolveSystemViewer(context, intent)
        if (system != null) return Choice(system.loadLabel(pm)) { system.loadIcon(pm) }
        return Choice(context.getString(R.string.action_select))
    }

    private fun candidates(context: Context, intent: Intent, wildcard: Boolean): List<Choice> {
        val pm = context.packageManager
        return OpenFiles.resolveViewers(context, intent).map {
            Choice(it.loadLabel(pm), OpenFiles.AppTarget(OpenFiles.componentOf(it), wildcard)) { it.loadIcon(pm) }
        }
    }

    suspend fun show(
        context: Context,
        file: XFile,
        kind: BuiltIn?,
    ) {
        if (!supports(file)) return
        showPicker(context, file, kind, R.string.default_app_choose,
            onAutomatic = { save(context, file, null) },
            onSelect = { save(context, file, it) },
        )
    }

    suspend fun pickExternal(
        context: Context,
        file: XFile,
        onSelect: (OpenFiles.AppTarget) -> Unit,
    ) {
        showPicker(context, file, kind = null, title = R.string.shortcut_open_other_app,
            onSelect = { target -> target?.let(onSelect) },
        )
    }

    private suspend fun showPicker(
        context: Context,
        file: XFile,
        kind: BuiltIn?,
        title: Int,
        onAutomatic: (() -> Unit)? = null,
        onSelect: (OpenFiles.AppTarget?) -> Unit,
    ) {
        val internal = kind?.let { builtInChoice(context, it) }
        val (matching, all) = withContext(Dispatchers.IO) {
            val intent = OpenFiles.externalIntent(context, file)
            val matching = candidates(context, intent, wildcard = false)
            val byComponent = matching.associateBy { it.target?.component }
            val all = candidates(context, OpenFiles.withWildcardMime(intent), wildcard = true).map { byComponent[it.target?.component] ?: it }
            matching to all
        }

        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val horizontalPadding = body.dp(24)
        val iconSize = body.dp(24)
        val iconGap = body.dp(12)
        val subtitle = TextView(context).apply {
            text = OpenFiles.openMimeOf(file.name)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPaddingRelative(horizontalPadding, dp(8), horizontalPadding, dp(4))
        }
        body.addView(subtitle)
        val bar = LinearLayout(context)
        val matchingTab = Button(context, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            setText(R.string.default_app_matching)
            isAllCaps = false
        }
        val allTab = Button(context, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            setText(R.string.default_app_all)
            isAllCaps = false
        }
        bar.addView(matchingTab, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(allTab, LinearLayout.LayoutParams(0, -2, 1f))
        body.addView(bar)
        val list = ListView(context).apply {
            val line = divider ?: return@apply
            val height = dividerHeight
            val textStart = horizontalPadding + iconSize + iconGap
            val rtl = resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val left = if (rtl) horizontalPadding else textStart
            val right = if (rtl) textStart else horizontalPadding
            divider = InsetDrawable(line, left, 0, right, 0)
            dividerHeight = height
        }
        val empty = TextView(context).apply {
            setText(R.string.open_no_app)
            gravity = Gravity.CENTER
        }
        val results = FrameLayout(context).apply {
            addView(list, FrameLayout.LayoutParams(-1, -1))
            addView(empty, FrameLayout.LayoutParams(-1, -1))
        }
        list.emptyView = empty
        body.addView(results, LinearLayout.LayoutParams(-1, minOf(
            list.dp(280), (context.resources.displayMetrics.heightPixels * 0.34f).toInt(),
        )))
        val dialog = AlertDialog.Builder(context)
            .setTitle(title)
            .setView(body)
            .setNegativeButton(R.string.dialog_cancel, null)
            .apply {
                onAutomatic?.let { reset -> setNeutralButton(R.string.default_app_automatic) { _, _ -> reset() } }
            }
            .create()

        fun render(wildcard: Boolean) {
            matchingTab.isSelected = !wildcard
            allTab.isSelected = wildcard
            matchingTab.setTypeface(null, if (wildcard) Typeface.NORMAL else Typeface.BOLD)
            allTab.setTypeface(null, if (wildcard) Typeface.BOLD else Typeface.NORMAL)
            val choices = if (wildcard) all else listOfNotNull(internal) + matching
            list.adapter = object : ArrayAdapter<Choice>(context, android.R.layout.simple_list_item_1, choices) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val row = super.getView(position, convertView, parent) as TextView
                    val choice = getItem(position) ?: return row
                    row.text = choice.label
                    row.setPaddingRelative(horizontalPadding, row.paddingTop, horizontalPadding, row.paddingBottom)
                    row.compoundDrawablePadding = iconGap
                    val icon = choice.icon ?: ContextCompat.getDrawable(context, R.drawable.ic_open_with)
                    icon?.setBounds(0, 0, iconSize, iconSize)
                    row.setCompoundDrawablesRelative(icon, null, null, null)
                    return row
                }
            }
            list.setOnItemClickListener { _, _, position, _ ->
                dialog.dismiss()
                onSelect(choices[position].target)
            }
        }

        matchingTab.setOnClickListener { render(false) }
        allTab.setOnClickListener { render(true) }
        render(false)
        dialog.show()
    }
}
