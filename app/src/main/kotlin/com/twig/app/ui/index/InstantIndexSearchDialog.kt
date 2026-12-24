package com.twig.app.ui.index

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager.LayoutParams
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialog
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.twig.app.HistoryEntry
import com.twig.app.MainActivity
import com.twig.app.R
import com.twig.app.TwigApp
import com.twig.app.secure.Secrets
import com.twig.core.XFile
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import com.twig.app.ui.WebSearch
import com.twig.app.ui.pane.PaneFragment
import com.twig.app.ui.pane.RowDivider

internal fun showInstantIndexSearch(
    activity: MainActivity,
    pane: PaneFragment,
    onDismiss: (AppCompatDialog) -> Unit,
): AppCompatDialog? {
    if (Secrets.locked(activity)) return null
    val state = (activity.application as TwigApp).instantIndexSearchState
    fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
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
        applySearchItemBackground()
        isEnabled = false
        alpha = 0.45f
    }
    toolbar.addView(filter, LinearLayout.LayoutParams(dp(48), dp(48)))
    val input = EditText(activity).apply {
        setSingleLine()
        setHint(R.string.action_search)
        setText(state.lastQuery)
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
        applySearchItemBackground()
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

    var libraryPicker: AlertDialog? = null
    var opening: Job? = null
    var search: Job? = null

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
        if (pane.tryOpenIndexedVideo(hit.file, hit.library?.source)) {
            dialog.dismiss()
            return
        }
        val viewModel = pane.viewModel
        opening = activity.lifecycleScope.launch {
            val result = withFileOpeningFeedback(activity, hit.file) {
                loadOpenTarget {
                    resolveIndexedTarget(activity, hit.file, hit.library?.source?.id) {
                        viewModel.schemeForConn(it, recheck = true)
                    }
                }
            }
            if (!dialog.isShowing || Secrets.locked(activity)) return@launch
            result.onSuccess {
                dialog.dismiss()
                pane.openInstantIndexFile(it)
            }.onFailure {
                pane.toast(it.message ?: activity.getString(R.string.err_read_failed, hit.file.path))
            }
        }
    }

    val adapter = InstantIndexSearchAdapter(activity, ::openLocation, ::openFile)
    results.adapter = adapter

    fun render(page: InstantSearchPage) {
        val labels = adapter.labels
        val hits = page.hits
        adapter.matcher = page.matcher
        adapter.submitList(hits.takeIf { it.isNotEmpty() }) {
            if (followTop && results.scrollState == RecyclerView.SCROLL_STATE_IDLE && adapter.itemCount > 0) {
                resultLayout.scrollToPositionWithOffset(0, 0)
            }
        }
        val message = when {
            page.failed -> activity.getString(R.string.index_search_failed)
            page.searching -> activity.getString(R.string.info_loading)
            page.failedSources.isNotEmpty() -> activity.getString(R.string.err_read_failed,
                page.failedSources.mapNotNull(labels::get).joinToString(" · "))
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
        render(InstantSearchPage(searching = text.isNotEmpty() || state.includeFiles || adapter.labels.isEmpty()))
        search = activity.lifecycleScope.launch {
            runInstantSearch(activity, text, state.copy(), onLibraries = { available ->
                adapter.labels = available
                filter.isEnabled = available.isNotEmpty()
                filter.alpha = if (filter.isEnabled) 1f else 0.45f
            }) { page ->
                if (!dialog.isShowing || Secrets.locked(activity)) dialog.dismiss()
                else render(page)
            }
        }
    }

    filter.setOnClickListener {
        val labels = adapter.labels
        if (labels.isEmpty() || libraryPicker != null || Secrets.locked(activity)) return@setOnClickListener
        libraryPicker = showInstantIndexFilter(activity, labels, state, ::query) { libraryPicker = null }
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
    input.doAfterTextChanged { text ->
        state.lastQuery = text.toString()
        query()
    }
    dialog.window?.apply {
        setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        setSoftInputMode(LayoutParams.SOFT_INPUT_ADJUST_RESIZE or LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }
    input.requestFocus()
    dialog.show()
    dialog.window?.setLayout(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
    input.selectAll()
    query()
    return dialog
}

internal fun View.applySearchItemBackground() {
    val attrs = context.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
    setBackgroundResource(attrs.getResourceId(0, 0))
    attrs.recycle()
}
