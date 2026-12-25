package com.twig.app.ui.index

import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager.LayoutParams
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.twig.app.MainActivity
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.index.FileIndexSource
import com.twig.app.ui.FileIcons
import com.twig.app.ui.Thumbs
import com.twig.app.ui.pane.SearchFilenameView

internal class InstantIndexResultRow(
    val view: LinearLayout,
    val icon: ImageView,
    val title: SearchFilenameView,
    val source: TextView,
    val path: TextView,
) : RecyclerView.ViewHolder(view)

private val resultDiff = object : DiffUtil.ItemCallback<InstantIndexHit>() {
    override fun areItemsTheSame(old: InstantIndexHit, new: InstantIndexHit): Boolean =
        old.library?.source == new.library?.source && old.file.path == new.file.path

    override fun areContentsTheSame(old: InstantIndexHit, new: InstantIndexHit): Boolean = old == new
}

internal class InstantIndexSearchAdapter(
    private val activity: MainActivity,
    private val openLocation: (InstantIndexHit) -> Unit,
    private val openFile: (InstantIndexHit) -> Unit,
) : ListAdapter<InstantIndexHit, InstantIndexResultRow>(resultDiff) {
    private val thumbnailsEnabled = Prefs.thumbs(activity)
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
    var labels = emptyMap<FileIndexSource, String>()
    var matcher: InstantIndexMatcher? = null

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): InstantIndexResultRow {
        val row = LinearLayout(activity).apply {
            layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            applySearchItemBackground()
        }
        val icon = ImageView(activity)
        row.addView(icon, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) })
        val text = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val title = SearchFilenameView(activity).apply {
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val detailColor = ContextCompat.getColor(activity, R.color.text_secondary)
        val source = TextView(activity).apply {
            setTextColor(detailColor)
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            compoundDrawablePadding = dp(4)
        }
        val path = TextView(activity).apply {
            setTextColor(detailColor)
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
        }
        val detail = LinearLayout(activity)
        detail.addView(source, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        detail.addView(path, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(6)
        })
        text.addView(title)
        text.addView(detail)
        row.addView(text, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        return InstantIndexResultRow(row, icon, title, source, path)
    }

    override fun onBindViewHolder(holder: InstantIndexResultRow, position: Int) {
        val hit = getItem(position)
        val file = hit.file
        holder.view.apply {
            setOnClickListener { if (file.isDir) openLocation(hit) else openFile(hit) }
            if (file.isDir) {
                setOnLongClickListener(null)
                isLongClickable = false
                ViewCompat.removeAccessibilityAction(this, AccessibilityActionCompat.ACTION_LONG_CLICK.id)
            } else {
                setOnLongClickListener { openLocation(hit); true }
                ViewCompat.replaceAccessibilityAction(this, AccessibilityActionCompat.ACTION_LONG_CLICK,
                    activity.getString(R.string.index_go_to_directory)) { _, _ -> performLongClick() }
            }
        }
        Thumbs.unbind(holder.icon)
        holder.icon.apply {
            setPadding(dp(7), dp(7), dp(7), dp(7))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageResource(if (file.isDir) FileIcons.directoryIconRes(file) ?: R.drawable.ic_folder
                else FileIcons.baseIconRes(file))
        }
        holder.title.bindName(file.name, matcher?.nameQuery?.keywords.orEmpty())
        holder.source.text = hit.library?.source?.let(labels::get)
            ?: activity.getString(R.string.index_media_store)
        val sourceIcon = ContextCompat.getDrawable(activity, FileIcons.sourceIconRes(file.scheme))?.apply {
            setBounds(0, 0, dp(14), dp(14))
        }
        holder.source.setCompoundDrawablesRelative(sourceIcon, null, null, null)
        holder.path.text = file.parentPath
        // Indexed rows reuse cached previews only; a media-library row is an ordinary local file.
        if (thumbnailsEnabled) Thumbs.bind(holder.icon, file, fixedSize = true, indexed = hit.library != null)
    }

    override fun onViewRecycled(holder: InstantIndexResultRow) {
        Thumbs.unbind(holder.icon)
        holder.icon.setImageDrawable(null)
    }
}
