package com.twig.app.ui

import android.graphics.Typeface
import android.os.CancellationSignal
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager.LayoutParams
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialog
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.twig.app.HistoryEntry
import com.twig.app.MainActivity
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.TwigApp
import com.twig.app.index.FileIndexSource
import com.twig.app.index.FileIndexes
import com.twig.app.secure.Secrets
import com.twig.core.XFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

private const val MATCH_BACKGROUND = 0x66FFC107
@OptIn(ExperimentalCoroutinesApi::class)
private val indexSearchDispatcher = Dispatchers.IO.limitedParallelism(4)

private class InstantIndexResultRow(
    val view: LinearLayout,
    val icon: ImageView,
    val title: TextView,
    val source: TextView,
    val path: TextView,
) : RecyclerView.ViewHolder(view)

private val resultDiff = object : DiffUtil.ItemCallback<InstantIndexHit>() {
    override fun areItemsTheSame(old: InstantIndexHit, new: InstantIndexHit): Boolean =
        old.library?.source == new.library?.source && old.file.path == new.file.path

    override fun areContentsTheSame(old: InstantIndexHit, new: InstantIndexHit): Boolean = old == new
}

internal class InstantIndexSearchState {
    // Null includes all libraries, even ones added between searches.
    var selectedSources: Set<FileIndexSource>? = null
    var includeDirectories = true
    var includeFiles = true
}

internal fun showInstantIndexSearch(
    activity: MainActivity,
    pane: PaneFragment,
    onDismiss: (AppCompatDialog) -> Unit,
): AppCompatDialog? {
    if (Secrets.locked(activity)) return null
    val state = (activity.application as TwigApp).instantIndexSearchState
    fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
    fun selectable(view: View) {
        val attrs = activity.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
        view.setBackgroundResource(attrs.getResourceId(0, 0))
        attrs.recycle()
    }
    val dialog = AppCompatDialog(activity)
    val maxHeight = dp(activity.resources.configuration.screenHeightDp / 2)
    val root = object : LinearLayout(activity) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) maxHeight
                else minOf(maxHeight, MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(8))
    }
    val toolbar = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    val filter = ImageButton(activity).apply {
        id = R.id.index_library_filter
        setImageResource(R.drawable.ic_filter)
        setColorFilter(ContextCompat.getColor(activity, R.color.primary))
        contentDescription = activity.getString(R.string.index_title)
        TooltipCompat.setTooltipText(this, contentDescription)
        selectable(this)
        isEnabled = false
        alpha = 0.45f
    }
    toolbar.addView(filter, LinearLayout.LayoutParams(dp(48), dp(48)))
    val input = EditText(activity).apply {
        setSingleLine()
        setHint(R.string.action_search)
        background = null
        minHeight = dp(48)
        setPaddingRelative(dp(4), 0, dp(4), 0)
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }
    toolbar.addView(input, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
    toolbar.addView(ImageButton(activity).apply {
        id = R.id.web_search
        setImageResource(R.drawable.ic_website)
        contentDescription = activity.getString(R.string.web_search)
        TooltipCompat.setTooltipText(this, contentDescription)
        selectable(this)
        setOnClickListener {
            if (!Secrets.locked(activity)) WebSearch.openConfigured(activity, input.text.toString())
        }
    }, LinearLayout.LayoutParams(dp(48), dp(48)))
    root.addView(toolbar)

    val status = TextView(activity).apply { setPadding(dp(8), dp(8), dp(8), dp(8)) }
    root.addView(status)
    val resultLayout = LinearLayoutManager(activity)
    var followTop = true
    val results = RecyclerView(activity).apply {
        id = R.id.index_search_results
        layoutManager = resultLayout
        itemAnimator = null
        addItemDecoration(RowDivider(activity, allRowsPlain = true, emphasized = true))
        addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy != 0) followTop = !recyclerView.canScrollVertically(-1)
            }
        })
    }
    root.addView(results, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 1f))
    val thumbnailsEnabled = Prefs.thumbs(activity)

    var hits = emptyList<InstantIndexHit>()
    var labels = emptyMap<FileIndexSource, String>()
    var libraryPicker: AlertDialog? = null
    var searching = false
    var opening: Job? = null
    var search: Job? = null
    var failed = false
    val failedSources = mutableSetOf<FileIndexSource>()

    fun openLocation(hit: InstantIndexHit) {
        if (Secrets.locked(activity)) return
        val file = hit.file
        val path = if (file.isDir) file.path else file.parentPath
        dialog.dismiss()
        if (file.isDir) {
            pane.jumpToHistory(HistoryEntry("dir", path, hit.library?.connection?.label().orEmpty()))
        } else {
            pane.reveal(XFile(file.scheme, path, isDir = true), focus = file)
        }
    }

    fun openFile(hit: InstantIndexHit) {
        if (opening?.isActive == true || Secrets.locked(activity)) return
        val viewModel = pane.viewModel
        opening = activity.lifecycleScope.launch {
            try {
                val target = withContext(Dispatchers.IO) {
                    // A media-library row has no library; its path is local by definition.
                    val scheme = hit.library?.let { library ->
                        val current = FileIndexes.runtime(activity).libraries()
                            .firstOrNull { it.source == library.source } ?: return@withContext null
                        current.connection?.let { viewModel.schemeForConn(it, recheck = true) } ?: "file"
                    } ?: "file"
                    if (scheme != hit.file.scheme) return@withContext null
                    viewModel.resolveIndexedEntry(hit.file)
                }
                if (!dialog.isShowing || Secrets.locked(activity)) return@launch
                if (target == null) {
                    pane.toast(activity.getString(R.string.err_read_failed, hit.file.path))
                } else {
                    dialog.dismiss()
                    pane.openInstantIndexFile(target)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (dialog.isShowing && !Secrets.locked(activity)) {
                    pane.toast(e.message ?: activity.getString(R.string.err_read_failed, hit.file.path))
                }
            }
        }
    }

    val adapter = object : ListAdapter<InstantIndexHit, InstantIndexResultRow>(resultDiff) {
        var matcher: InstantIndexMatcher? = null

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): InstantIndexResultRow {
            val row = LinearLayout(activity).apply {
                layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                selectable(this)
            }
            val icon = ImageView(activity)
            row.addView(icon, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) })
            val text = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val title = TextView(activity).apply {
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
            holder.title.text = SpannableString(file.name).apply {
                matcher?.forEachMatch(file.name) { start, end ->
                    setSpan(BackgroundColorSpan(MATCH_BACKGROUND), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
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
    results.adapter = adapter

    fun render(matcher: InstantIndexMatcher? = null) {
        adapter.matcher = matcher
        adapter.submitList(hits.takeIf { it.isNotEmpty() }) {
            if (followTop && results.scrollState == RecyclerView.SCROLL_STATE_IDLE && adapter.itemCount > 0) {
                resultLayout.scrollToPositionWithOffset(0, 0)
            }
        }
        val message = when {
            failed -> activity.getString(R.string.index_search_failed)
            searching -> activity.getString(R.string.info_loading)
            failedSources.isNotEmpty() -> activity.getString(R.string.err_read_failed,
                failedSources.mapNotNull(labels::get).joinToString(" · "))
            labels.isEmpty() && hits.isEmpty() -> activity.getString(R.string.index_instant_empty)
            hits.isEmpty() && ((!state.includeDirectories && !state.includeFiles) ||
                (!state.includeFiles && state.selectedSources?.none { it in labels } == true)) ->
                activity.getString(R.string.msg_no_selection)
            hits.isEmpty() && input.text.isNotBlank() -> activity.getString(R.string.pattern_no_matches)
            else -> null
        }
        status.visibility = if (message == null) View.GONE else View.VISIBLE
        status.text = message
        results.visibility = if (hits.isEmpty()) View.GONE else View.VISIBLE
    }

    fun query() {
        search?.cancel()
        opening?.cancel()
        results.stopScroll()
        followTop = true
        val text = input.text.toString().trim()
        hits = emptyList()
        failed = false
        failedSources.clear()
        searching = text.isNotEmpty() || state.includeFiles || labels.isEmpty()
        render()
        search = activity.lifecycleScope.launch {
            var matcher: InstantIndexMatcher? = null
            try {
                if (text.isNotEmpty()) delay(180)
                val includeDirectories = state.includeDirectories
                val includeFiles = state.includeFiles
                val selectedSources = state.selectedSources
                val queryMatcher = text.takeIf { it.isNotEmpty() }?.let {
                    withContext(Dispatchers.Default) { InstantIndexMatcher(it) }
                }
                matcher = queryMatcher
                coroutineScope {
                    // The system media library knows files the index has not recorded yet.
                    // Only file matches from the media library are included.
                    if (includeFiles) launch mediaSearch@{
                        val matches: List<InstantIndexHit> = try {
                            withContext(Dispatchers.IO) {
                                val queryContext = coroutineContext
                                MediaStoreSearch.search(activity, queryMatcher) { queryContext.ensureActive() }
                                    .map { file ->
                                        val relevance = queryMatcher?.relevance(file.name)
                                            ?: InstantIndexRelevance(true, 0, 0)
                                        InstantIndexHit(null, file, relevance)
                                    }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            return@mediaSearch // A supplement never fails the whole search.
                        }
                        if (!dialog.isShowing || Secrets.locked(activity)) {
                            dialog.dismiss()
                            return@mediaSearch
                        }
                        if (matches.isNotEmpty()) {
                            hits = if (queryMatcher == null) matches else mergeInstantIndexHits(hits, matches)
                            render(matcher = queryMatcher)
                        }
                    }
                    val (runtime, libraries) = try {
                        withContext(Dispatchers.IO) {
                            val runtime = FileIndexes.runtime(activity)
                            runtime to runtime.libraries()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed = true
                        return@coroutineScope
                    }
                    labels = libraries.zip(indexLibraryLabels(activity, libraries))
                        .associate { (library, label) -> library.source to label }
                    filter.isEnabled = labels.isNotEmpty()
                    filter.alpha = if (filter.isEnabled) 1f else 0.45f
                    val selectedLibraries = libraries.filter { selectedSources?.contains(it.source) != false }
                    if (queryMatcher != null && selectedLibraries.isNotEmpty() && (includeDirectories || includeFiles)) {
                        for (library in selectedLibraries) launch librarySearch@{
                            val matches: List<InstantIndexHit> = try {
                                withContext(indexSearchDispatcher) {
                                    val queryContext = coroutineContext
                                    suspendCancellableCoroutine { continuation ->
                                        val signal = CancellationSignal()
                                        continuation.invokeOnCancellation { signal.cancel() }
                                        continuation.resumeWith(runCatching {
                                            searchInstantIndexLibrary(runtime, library, queryMatcher, signal,
                                                includeDirectories = includeDirectories, includeFiles = includeFiles,
                                            ) { queryContext.ensureActive() }
                                        })
                                    }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                failedSources.add(library.source)
                                return@librarySearch
                            }
                            if (!dialog.isShowing || Secrets.locked(activity)) {
                                dialog.dismiss()
                                return@librarySearch
                            }
                            if (matches.isNotEmpty()) {
                                hits = mergeInstantIndexHits(hits, matches)
                                render(matcher = queryMatcher)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            }
            if (!dialog.isShowing || Secrets.locked(activity)) {
                dialog.dismiss()
                return@launch
            }
            searching = false
            render(matcher = matcher)
        }
    }

    filter.setOnClickListener {
        if (labels.isEmpty() || libraryPicker != null || Secrets.locked(activity)) return@setOnClickListener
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
        libraryPicker = AlertDialog.Builder(activity)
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
                    query()
                }
            }
            .setOnDismissListener { libraryPicker = null }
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

    val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) = dialog.dismiss()
    }
    dialog.supportRequestWindowFeature(Window.FEATURE_NO_TITLE)
    dialog.setContentView(root, ViewGroup.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    dialog.setOnDismissListener {
        libraryPicker?.dismiss()
        search?.cancel()
        opening?.cancel()
        results.adapter = null
        activity.lifecycle.removeObserver(lifecycleObserver)
        onDismiss(dialog)
    }
    activity.lifecycle.addObserver(lifecycleObserver)
    input.doAfterTextChanged {
        query()
    }
    dialog.window?.apply {
        setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        setSoftInputMode(LayoutParams.SOFT_INPUT_ADJUST_RESIZE or LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }
    input.requestFocus()
    dialog.show()
    dialog.window?.setLayout(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
    query()
    return dialog
}
