package com.twig.app.ui.largeeditor

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import androidx.core.graphics.ColorUtils
import com.twig.app.ui.CodeColorTheme
import com.twig.app.ui.NavBarTint
import android.os.Bundle
import com.twig.app.ui.SlidingToolbar
import android.view.KeyEvent
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import android.view.View
import android.view.Gravity
import android.view.MenuItem
import androidx.core.widget.doAfterTextChanged
import com.twig.app.ui.FastScrollBar
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.Toolbar
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.twig.app.Format
import com.twig.app.Prefs
import com.twig.app.Prefs.ViewerLineNumbers
import com.twig.app.R
import com.twig.app.TextEncodingStore
import com.twig.app.TextCodec
import com.twig.app.ui.CodeHighlighter
import com.twig.app.ui.EditorFileActions
import com.twig.app.ui.SaveAsDialog
import com.twig.app.ui.TextPreview
import com.twig.app.TwigActivity
import com.twig.core.XFile
import com.twig.core.edit.ReplaceMode
import com.twig.core.edit.ReplaceRequest
import com.twig.core.edit.JavaRegexRunner
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import com.twig.core.edit.SaveKind
import com.twig.core.edit.TextWindow
import com.twig.core.edit.LineIndex.Jump
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.yield
import kotlinx.coroutines.CancellationException
import java.nio.charset.Charset
import com.twig.app.ui.TextViewerActivity
import com.twig.app.ui.WebSearch
import com.twig.app.ui.terminal.TermKeyFit

/** Search toggles kept for the lifetime of the app process, not across restarts. */
internal data class EditorSearchState(
    var matchCase: Boolean = false,
    var regex: Boolean = false,
)

/** Shared native text host; TextViewerActivity retains the public viewer entry contract. */
open class LargeEditorActivity : TwigActivity() {
    companion object {
        private const val SEARCH_COUNT_LIMIT = 2000

        fun start(context: android.content.Context, file: XFile, charset: String? = null) {
            context.startActivity(Intent(context, LargeEditorActivity::class.java)
                .putExtra("scheme", file.scheme).putExtra("path", file.path).putExtra("name", file.name)
                .putExtra("charset", charset))
        }
    }
    private lateinit var session: LargeEditorSession
    internal lateinit var editor: LargeTextView
    private lateinit var toolbar: Toolbar
    internal lateinit var horizontalScroll: FastScrollBar
    internal lateinit var fastScroll: FastScrollBar
    internal lateinit var findField: EditText
    internal lateinit var replaceField: EditText
    private lateinit var searchPanel: LinearLayout
    private lateinit var replaceToggle: ImageButton
    private lateinit var replacementRow: LinearLayout
    private var replacementExpanded = false
    private lateinit var modeButton: CheckBox
    private val searchMode: ReplaceMode
        get() = if (modeButton.isChecked) ReplaceMode.forRegex(findField.text.toString()) else ReplaceMode.LITERAL
    private enum class SearchScope { FILE, SELECTION }
    private var searchScope = SearchScope.FILE
    private lateinit var scopeButton: CheckBox
    private lateinit var caseButton: CheckBox
    private var searchMatchCase = false
    private var found: LargeEditorSession.FoundMatch? = null
    private var searchActive: AtomicBoolean? = null
    private var searchProcess: RegexProcess? = null
    private var searchHighlightJob: Job? = null
    private var searchHighlightActive: AtomicBoolean? = null
    private var searchHighlightProcess: RegexProcess? = null
    private var searchHighlightWindows = emptyList<TextWindow>()

    private lateinit var searchCount: TextView
    private var searchIndex: LargeEditorSession.SearchIndex? = null
    private var searchCountJob: Job? = null
    private var searchCountActive: AtomicBoolean? = null
    private var searchCountProcess: RegexProcess? = null

    private fun clearSearchCount() {
        searchCountActive?.set(false)
        searchCountProcess?.cancel()
        searchCountJob?.cancel()
        searchCountJob = null
        searchIndex = null
        searchCount.text = ""
    }

    private fun updateSearchCount(request: ReplaceRequest) {
        if (searchCountJob != null) return
        searchCount.text = "…"
        val active = AtomicBoolean(true)
        searchCountActive = active
        searchCountJob = lifecycleScope.launch {
            var process: RegexProcess? = null
            try {
                delay(250)
                val runner = if (request.mode == ReplaceMode.LITERAL) JavaRegexRunner else
                    RegexProcess(applicationContext, active).also { process = it; searchCountProcess = it }.apply { connect(waitForWorker = true) }
                val index = session.work {
                    buildSearchIndex(request, SEARCH_COUNT_LIMIT + 1, runner, active::get)
                }.await()
                if (active.get()) {
                    searchIndex = index
                    renderSearchCount()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (active.get()) {
                    android.util.Log.d("LargeEditor", "Search count unavailable", e)
                    searchCount.text = ""
                    searchCountJob = null
                }
            } finally {
                process?.close()
                if (searchCountProcess === process) searchCountProcess = null
            }
        }
    }

    private fun renderSearchCount() {
        val offsets = searchIndex?.matches ?: return
        val overflow = offsets.size > SEARCH_COUNT_LIMIT
        val total = if (overflow) "$SEARCH_COUNT_LIMIT+" else offsets.size.toString()
        val current = found?.match?.start
        val index = current?.let { offsets.binarySearchBy(it) { match -> match.start } } ?: -1
        searchCount.text = when {
            index >= 0 -> "${index + 1}/$total"
            overflow && current != null && current > offsets.last().start -> "$SEARCH_COUNT_LIMIT+/$total"
            else -> total
        }
    }

    private fun cancelSearchHighlights() {
        searchHighlightActive?.set(false)
        searchHighlightProcess?.cancel(); searchHighlightProcess?.close(); searchHighlightProcess = null
        searchHighlightJob?.cancel(); searchHighlightJob = null
        searchHighlightWindows = emptyList()
    }
    private fun updateSearchHighlights() {
        if (busy || rolling || seekJob?.isActive == true || pending > 0 || !session.initialized || readOnlyVisible || previewMode ||
            searchPanel.visibility != View.VISIBLE || findField.text.isEmpty()) return
        val windows = editor.searchWindows
        val version = searchVersion
        val generation = editor.generation
        val scope = activeSearchRange()
        if (!validateSearchScope()) return
        val request = ReplaceRequest(findField.text.toString(), "", searchMode,
            scope?.first ?: session.documentBom.toLong(), scope?.second ?: Long.MAX_VALUE, matchCase = searchMatchCase)
        updateSearchCount(request)
        if (windows == searchHighlightWindows) return
        cancelSearchHighlights()
        searchHighlightWindows = windows
        val missing = windows.filterNot(editor::hasSearchHighlights)
        if (missing.isEmpty()) return
        val active = AtomicBoolean(true); searchHighlightActive = active
        searchHighlightJob = lifecycleScope.launch {
            var process: RegexProcess? = null
            try {
                delay(100)
                val runner = if (request.mode == ReplaceMode.LITERAL) JavaRegexRunner else
                    RegexProcess(applicationContext, active).also { process = it; searchHighlightProcess = it }.apply { connect(waitForWorker = true) }
                for (window in missing) {
                    val hits = session.work { searchHighlights(request, window.start, window.end, runner, active::get) }.await()
                    if (!active.get() || version != searchVersion || generation != editor.generation) return@launch
                    editor.applySearchHighlights(window, hits)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                // Highlighting is optional; explicit Find reports invalid or oversized regex units.
                if (active.get()) android.util.Log.d("LargeEditor", "Search highlighting unavailable", e)
            } finally {
                process?.close()
                if (searchHighlightProcess === process) searchHighlightProcess = null
            }
        }
    }
    private var searchVersion = 0L
    private var searchRange: Pair<Long, Long>? = null
    private var seekJob: Job? = null
    private data class SeekRequest(val fraction: Float, val horizontal: Boolean, val anchor: Long = 0)
    private var seekPending: SeekRequest? = null
    private var horizontalSeekAnchor: Long? = null
    private lateinit var progress: ProgressBar
    private val showProgress = Runnable { progress.visibility = View.VISIBLE }
    private var readOnlyVisible = false
    private lateinit var readOnlyPanel: LinearLayout
    internal lateinit var readOnlyText: TextView
    internal lateinit var readOnlyInfo: TextView
    internal lateinit var readOnlyNext: Button
    private lateinit var readOnlyConvert: Button
    private var encodingDialog: AlertDialog? = null
    private var encodingPreviewJob: Job? = null
    private var selectedCharset: Charset? = null
    private var busy = false
        set(value) {
            field = value
            updateHistoryActions()
        }
    private var pending = 0
    private var documentReplacementPending = false
    private var uiDirty = false
    private var editMode = false
    private lateinit var editItem: MenuItem
    private var previewMode = false
    private var previewHome = false
    private val previewFormat: String? get() = intent.getStringExtra("previewFormat")
    private var preview: TextPreview? = null
    private val isHtmlPreview: Boolean
        get() = (previewFormat ?: currentFile().extension) in listOf("html", "htm", "xhtml")
    private var previewQuery = ""
    private var previewMatchCase = false
    private var convertingSaveAs = false

    private var windowOffset = 0L
    private var fileSize = 0L
    private var rolling = false
    private var navigationVersion = 0L
    private var highlightJob: Job? = null
    private var followingJob: Job? = null
    private var followingGeneration = -1L
    private var followingFailure = -1L
    private var lineJob: Job? = null
    private var lineGeneration = -1L
    private var lineRefresh = false
    private var replacementActive: AtomicBoolean? = null
    private var regexProcess: RegexProcess? = null
    private var replacementDialog: AlertDialog? = null
    private val processText = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
        val request = session.pendingTextAction
        session.pendingTextAction = null
        val text = result.data?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
        if (request != null && result.resultCode == android.app.Activity.RESULT_OK && text != null) lifecycleScope.launch {
            while (busy) delay(16)
            if (!editMode || !session.writable || request.revision != session.document.revision)
                Toast.makeText(this@LargeEditorActivity, R.string.editor_selection_changed, Toast.LENGTH_LONG).show()
            else replaceRange(request.range, text, request.revision)
        }
    }
    private val saveAs by lazy { SaveAsDialog(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        registerBackHandler { close() }
        session = ViewModelProvider(this)[LargeEditorSession::class.java]
        val restoreDocument = savedInstanceState?.getString("document_session") == session.identity
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        toolbar = Toolbar(this).apply {
            id = R.id.toolbar
            setTitleTextAppearance(this@LargeEditorActivity, R.style.CompactToolbarTitle)
            setSubtitleTextAppearance(this@LargeEditorActivity, R.style.CompactToolbarSubtitle)
            title = intent.getStringExtra("name") ?: getString(R.string.editor_title)
            val color = android.util.TypedValue()
            theme.resolveAttribute(R.attr.twigToolbar, color, true)
            setBackgroundColor(color.data)
            setTitleTextColor(android.graphics.Color.WHITE)
            setSubtitleTextColor(android.graphics.Color.WHITE)
            overflowIcon = androidx.appcompat.content.res.AppCompatResources
                .getDrawable(this@LargeEditorActivity, R.drawable.ic_more_vert)?.mutate()?.apply {
                    setTint(android.graphics.Color.WHITE)
                }
            setNavigationIcon(com.twig.app.R.drawable.ic_up)
            setNavigationOnClickListener { close() }
        }
        root.addView(toolbar, LinearLayout.LayoutParams(-1, (56 * resources.displayMetrics.density).toInt()))
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true; visibility = View.GONE
        }
        editor = LargeTextView(this).apply {
            id = R.id.content; globalSelectionEnabled = true
            wrap = com.twig.app.Prefs.viewerWrap(this@LargeEditorActivity)
            lineNumberPosition = Prefs.viewerLineNumbers(this@LargeEditorActivity)
        }
        editMode = savedInstanceState?.getBoolean("editing") ?: intent.getBooleanExtra("edit", false)
        fastScroll = FastScrollBar(this).apply { contentDescription = getString(R.string.editor_scroll) }
        horizontalScroll = FastScrollBar(this).apply {
            horizontal = true; isEnabled = false; contentDescription = getString(R.string.editor_scroll)
            onDrag = { fraction, _ -> seekTo(fraction, horizontal = true) }
        }
        val body = FrameLayout(this)
        body.addView(editor, FrameLayout.LayoutParams(-1, -1))
        createReadOnlyPanel(body)
        body.addView(horizontalScroll, FrameLayout.LayoutParams(-1, dp(24), Gravity.BOTTOM).apply { rightMargin = dp(24) })
        body.addView(fastScroll, FrameLayout.LayoutParams(dp(24), -1, Gravity.RIGHT))
        val initialFile = XFile(intent.getStringExtra("scheme") ?: "file", intent.getStringExtra("path").orEmpty(), false,
            size = intent.getLongExtra("size", 0), lastModified = intent.getLongExtra("modified", 0),
            displayName = intent.getStringExtra("name"))
        val previewable = previewFormat != null || com.twig.app.OpenFiles.isPreviewable(initialFile)
        previewHome = intent.getBooleanExtra("preview", false) && previewable
        if (previewable) {
            preview = TextPreview(this, ::currentFile, saveAs, onReload = {
                clearPreviewSearch()
                updateSearchOptions()
            }) { active, count ->
                if (previewMode && !previewMatchCase && previewQuery.isNotEmpty()) searchCount.text = if (count == 0) "0" else "${active + 1}/$count"
            }.also {
                it.web.id = R.id.webview
                it.web.visibility = View.GONE
                it.web.slidingToolbar = slidingToolbar
                body.addView(it.web, FrameLayout.LayoutParams(-1, -1))
            }
        }
        body.addView(progress, FrameLayout.LayoutParams(-1, dp(2), Gravity.TOP))
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        actionsOpen = savedInstanceState?.getBoolean("actionsOpen", true) ?: true
        createActions(root, body)
        createSearchPanel(root)
        setContentView(root)
        // Register the picker before STARTED, including after Activity recreation.
        saveAs
        editItem = toolbar.menu.add(0, R.id.viewer_edit, 0, R.string.viewer_edit).apply {
            setIcon(R.drawable.ic_edit); setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener {
                if (previewMode && isHtmlPreview && !session.initialized) {
                    openSource(openEditor = true)
                } else if (session.writable) {
                    enterEdit()
                } else if (previewMode && isHtmlPreview) {
                    showSource()
                    updateEncodingActions()
                }
                true
            }
        }
        toolbar.menu.add(0, R.id.viewer_encoding, 0, R.string.settings_text_charsets).setOnMenuItemClickListener { pickEncoding(); true }
        toolbar.menu.add(R.string.editor_convert_utf8).setOnMenuItemClickListener { convertUtf8(); true }
        undoAction = toolbar.menu.add(R.string.editor_undo).apply {
            setIcon(R.drawable.ic_undo)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { history(false); true }
        }
        redoAction = toolbar.menu.add(R.string.editor_redo).apply {
            setIcon(R.drawable.ic_redo)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { history(true); true }
        }
        saveAction = toolbar.menu.add(0, R.id.viewer_save, 0, R.string.viewer_save).apply {
            setIcon(R.drawable.ic_save); setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { save(false); true }
        }
        updateHistoryActions()
        editor.onPendingTextChanged = ::updateSaveAction
        toolbar.menu.add(R.string.editor_search).apply {
            setIcon(R.drawable.ic_search); setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { toggleSearch(); true }
        }
        editor.onGoToLine = { promptLine(it) }
        toolbar.menu.add(R.string.editor_go_line).setOnMenuItemClickListener {
            promptLine(editor.quickModifiers and KeyEvent.META_SHIFT_ON != 0)
            true
        }
        toolbar.menu.add(R.string.editor_start).setOnMenuItemClickListener { load(0); true }
        toolbar.menu.add(R.string.editor_end).setOnMenuItemClickListener { loadEnd(); true }
        toolbar.menu.add(0, R.id.viewer_save_as, 0, R.string.save_as).setOnMenuItemClickListener {
            offerSaveAs(); true
        }
        toolbar.menu.add(R.string.editor_backup).setOnMenuItemClickListener { offerBackup(); true }
        toolbar.menu.add(R.string.editor_replace).setOnMenuItemClickListener { save(true); true }
        val indexLines = toolbar.menu.add(R.string.editor_index_lines).setOnMenuItemClickListener {
            if (session.initialized) {
                if (session.lineScanRunning.value) session.stopLineScan()
                else if (session.remote) AlertDialog.Builder(this).setTitle(R.string.editor_index_lines)
                    .setMessage(getString(R.string.editor_index_remote, Format.size(fileSize)))
                    .setPositiveButton(android.R.string.ok) { _, _ -> session.startLineScan() }
                    .setNegativeButton(android.R.string.cancel, null).show()
                else session.startLineScan()
            }
            true
        }
        lifecycleScope.launch {
            session.lineScanRunning.collect { running ->
                indexLines.setTitle(if (running) R.string.editor_index_cancel else R.string.editor_index_lines)
            }
        }
        lifecycleScope.launch {
            session.lineIndexChanges.collect {
                // Cache fills during a whole-file save must not enqueue one lookup per page.
                delay(80)
                if (session.initialized && editor.firstLineNumber == null) updateLineNumbers()
            }
        }
        toolbar.menu.add(R.string.viewer_wrap).apply {
            isCheckable = true; isChecked = editor.wrap
            setOnMenuItemClickListener {
                isChecked = !isChecked; editor.wrap = isChecked
                com.twig.app.Prefs.setViewerWrap(this@LargeEditorActivity, isChecked); true
            }
        }
        toolbar.menu.add(R.string.viewer_line_numbers).setOnMenuItemClickListener {
            val labels = arrayOf(
                getString(R.string.compare_side_left),
                getString(R.string.compare_side_right),
                getString(R.string.common_off),
            )
            AlertDialog.Builder(this)
                .setTitle(R.string.viewer_line_numbers)
                .setSingleChoiceItems(labels, editor.lineNumberPosition.ordinal) { dialog, which ->
                    val position = ViewerLineNumbers.entries[which]
                    Prefs.setViewerLineNumbers(this, position)
                    editor.lineNumberPosition = position
                    syncScrollBar()
                    dialog.dismiss()
                }
                .show()
            true
        }
        toolbar.menu.add(R.string.viewer_theme).setOnMenuItemClickListener {
            CodeColorTheme.pick(this) {
                editor.applyTheme(); applyActionTheme(); highlight()
            }
            true
        }
        for ((label, delta) in listOf(R.string.viewer_text_bigger to 1f, R.string.viewer_text_smaller to -1f)) {
            toolbar.menu.add(label).setOnMenuItemClickListener {
                editor.changeTextSize(com.twig.app.Prefs.viewerTextSize(this) + delta); true
            }
        }
        preview?.addActions(toolbar.menu)
        fastScroll.onDrag = { fraction, _ -> seekTo(fraction) }
        editor.onViewportChanged = { updateSelectionSize(); syncScrollBar(); updateFollowingRows(); updateSearchHighlights(); updateScopeButton() }
        editor.onDelta = { start, end, text ->
            adjustSearchRange(start, end, TextCodec.encode(text, session.documentCharset)!!.size.toLong())
            invalidateSearch()
            pending++; uiDirty = true
            updateHistoryActions()
            lifecycleScope.launch {
                val result = try { Result.success(session.work { edit(start, end, text); document.size }.await()) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { Result.failure(e) }
                pending--
                result.fold(onSuccess = { fileSize = it; if (pending == 0) editor.documentSize = it
                    if (pending == 0) editor.textBudget = if (session.fullText) (com.twig.core.edit.EditorLimits.FULL_TEXT_BYTES - it) / 2 else Long.MAX_VALUE
                    updateStatus(); updateSearchHighlights() }, onFailure = {
                    editor.editable = false; updateHistoryActions(); error(it)
                })
            }
        }
        editor.onSelectionMenu = { menu, finish -> populateSelectionActions(menu, finish) }
        editor.onDocumentAction = { action, range, value -> documentAction(action, range, value) }
        editor.onProblem = { error(it) }
        editor.onTextReady = { highlighted ->
            highlight(highlighted); updateLineNumbers(); updateFollowingRows(); updateSearchHighlights()
        }
        editor.onHighlightPolicyChanged = { highlight(); updateSearchHighlights() }
        editor.onRevealCaret = { caret -> load((caret - TextWindow.WINDOW_BYTES / 2).coerceAtLeast(0), caret) }
        editor.onWindowRequest = { at, generation ->
            if (!busy && !rolling && seekJob?.isActive != true) {
                if (searchCountJob?.isActive == true) clearSearchCount()
                rolling = true
                val navigation = navigationVersion
                lifecycleScope.launch {
                    try {
                        val window = session.work { window(at) }.await()
                        if (!busy && navigation == navigationVersion && editor.roll(window, session.documentCharset, generation)) {
                            windowOffset = window.start; updateStatus()
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error(e) }
                    finally { rolling = false; updateSearchHighlights() }
                }
            }
        }
        val path = intent.getStringExtra("path") ?: return finish()
        val scheme = intent.getStringExtra("scheme") ?: "file"
        val preferred = intent.getStringExtra("charset")?.let { runCatching { Charset.forName(it) }.getOrNull() }
            ?: if (intent.getBooleanExtra("encoding_manual", false)) null else TextEncodingStore.get(this, XFile(scheme, path, false))
        selectedCharset = preferred
        if (previewHome && isHtmlPreview && !editMode && !session.sourceConflict &&
            (savedInstanceState?.getBoolean("rendered_preview", true) != false)
        ) {
            if (intent.getBooleanExtra("encoding_manual", false)) {
                TextEncodingStore.put(this, initialFile, selectedCharset)
            }
            showPreview()
            restoreSearch(savedInstanceState, restoreDocument)
        } else {
            openSource(savedInstanceState, restoreDocument)
        }
    }

    private fun openSource(savedInstanceState: Bundle? = null, restoreDocument: Boolean = false, openEditor: Boolean = false) {
        val file = intentFile()
        val preferred = selectedCharset
        run({
            openUnified(file, preferred)
            val pendingInput = restoreDocument && savedInstanceState!!.getBoolean("pending_document_input")
            val caret = if (restoreDocument && !pendingInput) savedInstanceState!!.getLong("caret").coerceIn(documentBom.toLong(), document.size) else cursor
            val at = if (intent.hasExtra("reload_offset") && !restoreDocument) intent.getLongExtra("reload_offset", 0).coerceIn(documentBom.toLong(), document.size)
                else if (restoreDocument && !pendingInput) savedInstanceState!!.getLong("offset")
                else (caret - TextWindow.WINDOW_BYTES / 2).coerceAtLeast(documentBom.toLong())
            Triple(if (sourceConflict && conflictWindow != null) conflictWindow!! else window(at), document.size, caret)
        }) { (window, size, caret) ->
            fileSize = size; uiDirty = session.document.dirty
            if (openEditor) {
                showSource()
                editMode = session.writable
            } else if (!session.writable) {
                editMode = false
            }
            editor.editable = editMode && session.writable && !session.sourceConflict
            rememberEncoding()
            updateEncodingActions()
            show(window, caret)
            if (restoreDocument && !savedInstanceState!!.getBoolean("pending_document_input") && savedInstanceState.containsKey("selection_start"))
                editor.selectRange(savedInstanceState.getLong("selection_start").coerceIn(session.documentBom.toLong(), size),
                    savedInstanceState.getLong("selection_end").coerceIn(session.documentBom.toLong(), size))
            if (session.sourceConflict) sourceConflictDialog()
            else if (!openEditor && previewHome && !editMode && savedInstanceState?.getBoolean("rendered_preview", true) != false) {
                showPreview()
            }
            restoreSearch(savedInstanceState, restoreDocument)
            if (openEditor && editor.editable) focusEditorForInput()
        }
    }

    private fun restoreSearch(savedInstanceState: Bundle?, restoreDocument: Boolean) {
        if (savedInstanceState != null) {
            findField.setText(savedInstanceState.getString("find", "")); replaceField.setText(savedInstanceState.getString("replacement", ""))
            previewMatchCase = savedInstanceState.getBoolean("previewMatchCase")
            replacementExpanded = savedInstanceState.getBoolean("replacementExpanded")
            updateSearchOptions()
            searchScope = SearchScope.entries.firstOrNull { it.name == savedInstanceState.getString("searchScope") } ?: SearchScope.FILE
            if (restoreDocument && savedInstanceState.containsKey("searchStart")) searchRange = savedInstanceState.getLong("searchStart") to savedInstanceState.getLong("searchEnd")
            else if (searchScope == SearchScope.SELECTION) searchScope = SearchScope.FILE
            updateScopeButton()
            if (savedInstanceState.getBoolean("searchOpen")) searchPanel.visibility = View.VISIBLE
        }
    }

    private fun populateSelectionActions(menu: android.view.Menu, finish: () -> Unit) {
        menu.add(0, R.id.editor_share_text, 20, R.string.action_share).setOnMenuItemClickListener {
            selectionAction(Intent(Intent.ACTION_SEND).setType("text/plain"), finish); true
        }
        val request = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
        packageManager.queryIntentActivities(request, 0).filter {
            it.activityInfo.exported && (it.activityInfo.permission.isNullOrEmpty() ||
                checkSelfPermission(it.activityInfo.permission) == android.content.pm.PackageManager.PERMISSION_GRANTED)
        }.distinctBy { it.activityInfo.packageName to it.activityInfo.name }.forEachIndexed { index, info ->
            menu.add(R.id.editor_process_text, View.generateViewId(), 30 + index, info.loadLabel(packageManager))
                .setOnMenuItemClickListener {
                    selectionAction(Intent(request).setComponent(android.content.ComponentName(info.activityInfo.packageName, info.activityInfo.name)), finish)
                    true
                }
        }
    }
    private fun selectionAction(intent: Intent, finish: () -> Unit) {
        if (busy || !editor.finishComposition()) return
        if (intent.action == Intent.ACTION_PROCESS_TEXT && session.pendingTextAction != null) return
        val range = editor.selectedBytes ?: return
        run({ selectedText(range.first, range.second) to document.revision }) { (text, revision) ->
            finish()
            try {
                if (intent.action == Intent.ACTION_SEND) startActivity(Intent.createChooser(intent.putExtra(Intent.EXTRA_TEXT, text), getString(R.string.action_share)))
                else {
                    val readOnly = !editor.editable
                    if (!readOnly) session.pendingTextAction = LargeEditorSession.PendingTextAction(range, revision)
                    processText.launch(intent.putExtra(Intent.EXTRA_PROCESS_TEXT, text).putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, readOnly))
                }
            } catch (e: Exception) { session.pendingTextAction = null; error(e) }
        }
    }

    private val slidingToolbar by lazy { SlidingToolbar(toolbar) }

    private fun showSource() {
        clearPreviewSearch()
        slidingToolbar.reset()
        previewMode = false
        preview?.hide()
        editor.visibility = if (readOnlyVisible) View.GONE else View.VISIBLE
        readOnlyPanel.visibility = if (readOnlyVisible) View.VISIBLE else View.GONE
        fastScroll.visibility = if (readOnlyVisible) View.GONE else View.VISIBLE
        syncScrollBar()
        updateSearchHighlights()
    }

    private fun enterEdit() {
        if (session.sourceConflict) { sourceConflictDialog(); return }
        showSource()
        editMode = true; editor.editable = true; updateEncodingActions()
        focusEditorForInput()
    }

    private fun focusEditorForInput() {
        if (!editor.requestFocus()) return
        val ime = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        // The editor may already have focus from previewing the file.
        ime.restartInput(editor)
        ime.showSoftInput(editor, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
    }

    private fun showPreview() {
        val viewer = preview ?: return
        fun show() {
            clearSearchCount()
            previewMode = true
            previewQuery = ""
            editor.visibility = View.GONE
            fastScroll.visibility = View.GONE
            horizontalScroll.isEnabled = false
            readOnlyPanel.visibility = View.GONE
            viewer.web.visibility = View.VISIBLE
            viewer.web.onResume()
        }
        if (isHtmlPreview) {
            show()
            viewer.renderHtml(selectedCharset)
            updateEncodingActions()
        } else if (!session.fullText || session.document.size > com.twig.core.edit.EditorLimits.SMALL_FILE_BYTES * 2) {
            Toast.makeText(this, R.string.editor_large_preview, Toast.LENGTH_LONG).show()
        } else {
            run({ displayText() }) { text ->
                show()
                viewer.renderMarkdown(text)
                updateEncodingActions()
            }
        }
    }
    private fun offerSaveAs(encoding: Charset? = null) {
        if (busy || !session.sourceReady || !editor.finishComposition()) return
        convertingSaveAs = true
        run({ exportSnapshot(encoding) to document.snapshot() }) { (snapshot, content) ->
            convertingSaveAs = false
            EditorFileActions.offerSnapshot(saveAs, session, currentFile().name, snapshot) { saved ->
                while (busy) delay(16)
                if (!editor.finishComposition()) return@offerSnapshot
                while (busy) delay(16)
                val caret = editor.caretByte; val selection = editor.selectedBytes
                run({
                    adoptSaved(saved.file, saved.directory, snapshot, encoding, content)
                    window(windowOffset.coerceAtMost(document.size)) to document.size
                }) { (window, size) ->
                    intent.putExtra("scheme", saved.file.scheme).putExtra("path", saved.file.path).putExtra("name", saved.file.name)
                        .putExtra("save_parent", saved.directory.path)
                    toolbar.title = saved.file.name; uiDirty = session.document.dirty; fileSize = size
                    if (encoding != null) selectedCharset = encoding
                    TextEncodingStore.put(this@LargeEditorActivity, saved.file, selectedCharset)
                    editor.editable = editMode && session.writable
                    show(window, caret); selection?.let { editor.selectRange(it.first, it.second) }
                }
            }
        }
    }

    private fun documentAction(action: Int, range: Pair<Long, Long>, value: String?) {
        if (busy || !session.initialized) return
        if (action == android.R.id.copy || action == android.R.id.cut || action == R.id.web_search) {
            val wholeLine = range.first == range.second && action != R.id.web_search
            run({
                if (wholeLine) {
                    clipboardLine(range.first, cut = action == android.R.id.cut)
                } else range to selectedText(range.first, range.second)
            }) { (clipboardRange, text) ->
                if (action == R.id.web_search) com.twig.app.ui.WebSearch.open(this, text)
                else {
                    try {
                        val clip = android.content.ClipData.newPlainText(null, text)
                        if (wholeLine) clip.description.extras = android.os.PersistableBundle().apply {
                            putBoolean(LargeTextView.CLIPBOARD_LINE, true)
                        }
                        (getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                            .setPrimaryClip(clip)
                    } catch (e: Exception) {
                        restoreEditorFocus()
                        error(e)
                        return@run
                    }
                    if (action == android.R.id.cut && clipboardRange.first < clipboardRange.second) {
                        replaceRange(clipboardRange, "", keepEditPosition = true)
                    } else restoreEditorFocus()
                }
            }
        } else if (action == android.R.id.paste || action == LargeTextView.PASTE_LINE || action == LargeTextView.REPLACE_SELECTION) {
            replaceRange(range, value.orEmpty(), keepEditPosition = action != LargeTextView.REPLACE_SELECTION,
                pasteLineAbove = action == LargeTextView.PASTE_LINE)
        }
    }
    private data class RangeEditOutcome(val window: TextWindow, val size: Long, val caret: Long,
        val range: Pair<Long, Long>, val insertedBytes: Long)

    private fun replaceRange(range: Pair<Long, Long>, value: String, expectedRevision: Long? = null,
        keepEditPosition: Boolean = false, pasteLineAbove: Boolean = false, paired: Boolean = false) {
        if (busy || !editMode || !session.writable) return
        if (keepEditPosition) editor.stopScrolling()
        val start = editor.windowStart.takeIf { keepEditPosition }
        documentReplacementPending = true
        run({
            require(expectedRevision == null || document.revision == expectedRevision) { getString(R.string.editor_selection_changed) }
            val editRange = if (pasteLineAbove) {
                val lineStart = horizontalLine(range.first).start
                lineStart to lineStart
            } else range
            val insertion = if (pasteLineAbove && !value.endsWith('\n')) value + lineEnding else value
            edit(editRange.first, editRange.second, insertion)
            val insertedBytes = cursor - editRange.first
            if (paired) cursor = editRange.first + insertedBytes / 2
            else if (pasteLineAbove) cursor = range.first + insertedBytes
            else if (keepEditPosition && '\n' in insertion) cursor = editRange.first
            RangeEditOutcome(windowAfterEdit(cursor, start), document.size, cursor, editRange, insertedBytes)
        }) { (window, size, caret, editRange, insertedBytes) ->
            documentReplacementPending = false
            adjustSearchRange(editRange.first, editRange.second, insertedBytes)
            invalidateSearch()
            fileSize = size; uiDirty = session.document.dirty
            if (keepEditPosition) restoreEditorFocus()
            show(window, caret, preserveViewport = window.start == start, revealCaret = true)
        }
    }

    private fun LargeEditorSession.windowAfterEdit(caret: Long, start: Long?): TextWindow {
        val retained = if (start != null && caret >= start && caret - start < TextWindow.WINDOW_BYTES) window(start) else null
        return retained?.takeIf { caret < it.end || caret == document.size }
            ?: window((caret - TextWindow.WINDOW_BYTES / 2).coerceAtLeast(documentBom.toLong()))
    }

    private fun restoreEditorFocus() {
        if (editor.editable && searchPanel.visibility != View.VISIBLE) editor.requestFocus()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private lateinit var actions: ViewPager2
    private lateinit var actionsToggle: ImageButton
    private lateinit var undoAction: MenuItem
    private lateinit var redoAction: MenuItem
    private lateinit var saveAction: MenuItem
    private var actionsOpen = true

    private val actionKeys = mutableListOf<View>()
    private val toggleRing = GradientDrawable()
    private var actionBarColor = 0
    private var editorBackground = 0

    private fun applyActionTheme() {
        val colors = CodeColorTheme.resolve(this)
        editorBackground = colors.bg
        actionBarColor = ColorUtils.blendARGB(colors.bg, colors.fg, 0.10f)
        actions.setBackgroundColor(actionBarColor)
        actionsToggle.setColorFilter(colors.fg)
        toggleRing.setStroke(dp(1).coerceAtLeast(1), ColorUtils.setAlphaComponent(colors.fg, 150))
        val active = ColorUtils.blendARGB(colors.bg, colors.fg, 0.32f)
        val fill = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()),
            intArrayOf(active, android.graphics.Color.TRANSPARENT)
        )
        val ripple = ColorStateList.valueOf(ColorUtils.setAlphaComponent(colors.fg, 45))
        for (key in actionKeys) {
            when (key) {
                is ImageButton -> key.setColorFilter(colors.fg)
                is Button -> key.setTextColor(colors.fg)
            }
            key.background = RippleDrawable(ripple, GradientDrawable().apply { color = fill },
                android.graphics.drawable.ColorDrawable(android.graphics.Color.WHITE))
        }
        updateNavigationColor()
    }

    private fun updateNavigationColor() {
        when {
            actions.visibility == View.VISIBLE -> NavBarTint.apply(this, actionBarColor)
            previewMode || readOnlyVisible -> NavBarTint.surface(this)
            else -> NavBarTint.apply(this, editorBackground)
        }
    }

    private fun updateActions() {
        val available = editMode && editor.editable && !previewMode && !readOnlyVisible &&
            searchPanel.visibility != View.VISIBLE
        actionsToggle.visibility = if (available) View.VISIBLE else View.GONE
        actions.visibility = if (available && actionsOpen) View.VISIBLE else View.GONE
        updateNavigationColor()
        actionsToggle.rotation = if (actionsOpen) 0f else 180f
        actionsToggle.isSelected = actionsOpen
        updateHistoryActions()
    }

    private fun updateHistoryActions() {
        if (!::redoAction.isInitialized) return
        val (canUndo, canRedo) = session.historyAvailability
        val visible = editMode && editor.editable && !previewMode && !readOnlyVisible
        val available = visible && !busy
        fun update(item: MenuItem, enabled: Boolean) {
            item.icon?.mutate()?.alpha = if (enabled) 255 else 102
            item.isEnabled = enabled
            item.isVisible = visible
        }
        update(undoAction, available && (canUndo || pending > 0))
        update(redoAction, available && canRedo && pending == 0)
        updateSaveAction()
    }

    private fun updateSaveAction() {
        if (!::saveAction.isInitialized) return
        val visible = editMode && !previewMode
        val enabled = visible && editor.editable && session.writable && !busy && !saveAs.isSaving &&
            (uiDirty || pending > 0 || editor.hasPendingText)
        saveAction.icon?.mutate()?.alpha = if (enabled) 255 else 102
        saveAction.isEnabled = enabled
        saveAction.isVisible = visible
    }

    private fun createActions(root: LinearLayout, body: FrameLayout) {
        actions = ViewPager2(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            visibility = View.GONE
        }
        root.addView(actions, LinearLayout.LayoutParams(-1, dp(80)))
        actionsToggle = ImageButton(this).apply {
            visibility = View.GONE
            background = android.graphics.drawable.InsetDrawable(
                toggleRing.apply {
                    shape = GradientDrawable.OVAL
                    setColor(android.graphics.Color.TRANSPARENT)
                },
                dp(8)
            )
            setPadding(0, 0, 0, 0)
            setImageResource(R.drawable.ic_chevron_down)
            alpha = 0.55f
            contentDescription = getString(R.string.editor_actions)
            androidx.appcompat.widget.TooltipCompat.setTooltipText(this, contentDescription)
            setOnClickListener {
                actionsOpen = !actionsOpen
                updateActions()
            }
        }
        body.addView(actionsToggle, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.BOTTOM or Gravity.RIGHT).apply {
            rightMargin = dp(24)
            bottomMargin = dp(24)
        })
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val symbols = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun row(parent: LinearLayout) = LinearLayout(this).also {
            parent.addView(it, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        var current = row(page)
        fun ready() = !busy && editor.editable && seekJob?.isActive != true && editor.finishComposition()
        fun add(button: View, click: () -> Unit) {
            actionKeys += button
            button.setPadding(0, 0, 0, 0)
            button.minimumWidth = 0
            button.minimumHeight = 0
            button.isFocusable = false
            button.setOnClickListener { if (ready()) click() }
            current.addView(button, LinearLayout.LayoutParams(0, -1, 1f))
        }
        fun key(icon: Int, label: Int, flip: Boolean = false, click: () -> Unit) {
            val button = ImageButton(this).apply {
                val iconDrawable = checkNotNull(androidx.appcompat.content.res.AppCompatResources.getDrawable(context, icon))
                setImageDrawable(android.graphics.drawable.LayerDrawable(arrayOf(iconDrawable)).apply {
                    setLayerSize(0, dp(16), dp(16))
                    setLayerGravity(0, Gravity.CENTER)
                })
                scaleType = ImageView.ScaleType.CENTER
                if (flip) scaleY = -1f
                contentDescription = getString(label)
                androidx.appcompat.widget.TooltipCompat.setTooltipText(this, contentDescription)
            }
            add(button, click)
        }
        val navigationLabels = mutableListOf<Button>()
        fun label(value: String, click: () -> Unit) = Button(this).apply {
            text = value
            isAllCaps = false
            maxLines = 1
            minWidth = 0
            minHeight = 0
            if (current.parent === page) {
                textSize = 12f
                navigationLabels += this
            } else textSize = 17f
            add(this, click)
        }
        page.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val first = navigationLabels.first()
            val probe = android.text.TextPaint(first.paint).apply {
                typeface = android.graphics.Typeface.create(first.typeface, android.graphics.Typeface.BOLD)
            }
            val size = com.twig.app.ui.terminal.TermKeyFit.textSize(
                first.width, navigationLabels.map { it.text }, probe,
                android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics),
                dp(8).toFloat(), dp(2).toFloat()
            )
            for (button in navigationLabels) {
                if (kotlin.math.abs(button.textSize - size) > 0.5f)
                    button.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, size)
            }
        }
        val modifiers = mutableMapOf<Int, Button>()
        fun toggle(mask: Int) {
            editor.quickModifiers = editor.quickModifiers xor mask
        }
        class SymbolButton(val primary: String, val alternate: String) : Button(this@LargeEditorActivity) {
            private val hintPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                textAlign = android.graphics.Paint.Align.RIGHT
            }
            private var corner = ""

            init {
                isAllCaps = false
                maxLines = 1
                minWidth = 0
                minHeight = 0
                textSize = 17f
            }

            fun update(shift: Boolean) {
                text = if (shift) alternate else primary
                corner = if (shift) primary else alternate
                invalidate()
            }

            override fun onDraw(canvas: android.graphics.Canvas) {
                super.onDraw(canvas)
                hintPaint.color = currentTextColor
                hintPaint.alpha = 115
                hintPaint.textSize = minOf(textSize * 0.65f, height * 0.32f, width * 0.28f)
                canvas.drawText(corner, width - dp(8).toFloat(), dp(5) - hintPaint.ascent(), hintPaint)
            }
        }
        val symbolButtons = mutableListOf<SymbolButton>()
        fun shifted() = editor.quickModifiers and KeyEvent.META_SHIFT_ON != 0
        editor.onModifiersChanged = { flags ->
            symbolButtons.forEach { it.update(shifted()) }
            modifiers.forEach { (mask, button) ->
                val active = flags and mask != 0
                button.isSelected = active
                button.setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            }
        }
        fun command(code: Int) = editor.quickKey(code)
        key(R.drawable.ic_copy, android.R.string.copy) { editor.action(android.R.id.copy) }
        key(R.drawable.ic_cut, android.R.string.cut) { editor.action(android.R.id.cut) }
        key(R.drawable.ic_clipboard, android.R.string.paste) { editor.action(android.R.id.paste) }
        key(R.drawable.ic_editor_copy, R.string.editor_copy_up) { lineAction(true, false) }
        label("HOME") { moveToEdge(false) }
        label("▲") { command(KeyEvent.KEYCODE_DPAD_UP) }
        label("END") { moveToEdge(true) }
        key(R.drawable.ic_editor_move, R.string.editor_move_up) { lineAction(false, false) }
        current = row(page)
        key(R.drawable.ic_editor_tab, R.string.editor_tab) { command(KeyEvent.KEYCODE_TAB) }
        modifiers[KeyEvent.META_CTRL_ON] = label("CTRL") { toggle(KeyEvent.META_CTRL_ON) }
        modifiers[KeyEvent.META_SHIFT_ON] = label("SHIFT") { toggle(KeyEvent.META_SHIFT_ON) }
        key(R.drawable.ic_editor_copy, R.string.editor_copy_down, flip = true) { lineAction(true, true) }
        label("◀") { command(KeyEvent.KEYCODE_DPAD_LEFT) }
        label("▼") { command(KeyEvent.KEYCODE_DPAD_DOWN) }
        label("▶") { command(KeyEvent.KEYCODE_DPAD_RIGHT) }
        key(R.drawable.ic_editor_move, R.string.editor_move_down, flip = true) { lineAction(false, true) }

        for (keys in listOf("(){}[]<>", "'/|-;=!*")) {
            current = row(symbols)
            for (ch in keys) {
                val close = when (ch) {
                    '(' -> ')'
                    '{' -> '}'
                    '[' -> ']'
                    '\'' -> ch
                    else -> null
                }
                val alternate = when (ch) {
                    ')' -> '@'
                    '}' -> '#'
                    ']' -> '^'
                    '|' -> '&'
                    '<' -> ','
                    '>' -> '.'
                    '\'' -> '"'
                    '-' -> '_'
                    '/' -> '\\'
                    ';' -> ':'
                    '=' -> '+'
                    '!' -> '?'
                    '*' -> '%'
                    else -> ch
                }
                fun insert(value: String, pair: Boolean = false) {
                    if (editor.insertSymbol(value)) return
                    val at = editor.caretByte
                    replaceRange(editor.selectedBytes ?: (at to at), value, keepEditPosition = true, paired = pair)
                }
                val value = if (close == null) ch.toString() else "$ch$close"
                val caption = if (ch == '\'') ch.toString() else value
                val button = SymbolButton(caption, alternate.toString())
                symbolButtons += button
                button.update(shifted())
                fun typeSymbol(useAlternate: Boolean) {
                    if (useAlternate) insert(button.alternate)
                    else insert(value, pair = close != null)
                }
                add(button) { typeSymbol(shifted()) }
                button.setOnLongClickListener {
                    if (ready()) typeSymbol(!shifted())
                    true
                }
            }
        }
        applyActionTheme()
        val pages = listOf(page, symbols)
        actions.offscreenPageLimit = 1
        actions.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = pages.size
            override fun getItemViewType(position: Int) = position
            override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val view = pages[viewType]
                view.layoutParams = RecyclerView.LayoutParams(-1, -1)
                return object : RecyclerView.ViewHolder(view) {}
            }
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && ::editor.isInitialized && session.initialized &&
            !previewMode && !readOnlyVisible && !busy && searchPanel.visibility != View.VISIBLE) {
            val flags = event.metaState or editor.quickModifiers
            if (flags and KeyEvent.META_CTRL_ON != 0) when (event.keyCode) {
                KeyEvent.KEYCODE_G -> { promptLine(flags and KeyEvent.META_SHIFT_ON != 0); return true }
                KeyEvent.KEYCODE_A -> return editor.action(android.R.id.selectAll)
                KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END -> {
                    if (editor.finishComposition()) moveToEdge(event.keyCode == KeyEvent.KEYCODE_MOVE_END, flags)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun promptLine(extend: Boolean) {
        if (busy || previewMode || readOnlyVisible || !session.initialized || seekJob?.isActive == true ||
            !editor.finishComposition()) return
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setSingleLine()
            hint = session.totalLineCount?.let { "1–$it" } ?: "1…"
        }
        val dialog = AlertDialog.Builder(this).setTitle(R.string.editor_go_line).setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null).show()
        val ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        ok.isEnabled = false
        input.doAfterTextChanged { ok.isEnabled = (it.toString().toLongOrNull() ?: 0) > 0 }
        input.setOnEditorActionListener { _, _, _ -> if (ok.isEnabled) ok.performClick(); true }
        ok.setOnClickListener {
            dialog.dismiss()
            jump(input.text.toString().toLong(), if (extend) editor.selectionAnchor else null,
                !session.remote || session.fullText || session.lineScanRunning.value)
        }
        input.requestFocus()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }

    private fun jump(line: Long, anchor: Long?, allowScan: Boolean) {
        if (busy) return
        editor.stopScrolling()
        navigationVersion++
        val active = AtomicBoolean(true)
        val reached = AtomicLong(1)
        val dialog = AlertDialog.Builder(this).setTitle(R.string.editor_go_line).setMessage("")
            .setNegativeButton(android.R.string.cancel) { _, _ -> active.set(false) }
            .setOnCancelListener { active.set(false) }.create()
        val monitor = lifecycleScope.launch {
            try {
                delay(250)
                if (active.get()) dialog.show()
                while (active.get()) {
                    dialog.setMessage("${reached.get()} / $line")
                    delay(150)
                }
            } finally {
                dialog.dismiss()
            }
        }
        run({
            val result = jumpToLine(line, allowScan) { reached.set(it); active.get() && monitor.isActive }
            result to if (result is Jump.Found && active.get()) windowAfterEdit(result.offset, null) else null
        }, cleanup = { monitor.cancel() }) { (result, page) ->
            if (!active.get()) return@run
            if (page != null && result is Jump.Found) {
                restoreEditorFocus()
                show(page, result.offset)
                if (anchor != null) editor.selectRange(anchor, result.offset)
                editor.markJump()
            } else when (result) {
                Jump.NeedsScan -> AlertDialog.Builder(this).setTitle(R.string.editor_go_line)
                    .setMessage(R.string.editor_jump_remote)
                    .setPositiveButton(android.R.string.ok) { _, _ -> jump(line, anchor, true) }
                    .setNegativeButton(android.R.string.cancel, null).show()
                is Jump.PastEnd -> Toast.makeText(this, getString(R.string.editor_last_line, result.total), Toast.LENGTH_LONG).show()
                else -> Unit
            }
        }
    }

    private fun moveToEdge(end: Boolean, flags: Int = editor.quickModifiers) {
        if (editor.moveToLocalEdge(end, flags)) return
        val anchor = editor.selectionAnchor
        val at = editor.caretByte
        val start = editor.windowStart
        editor.stopScrolling()
        run({
            val target = if (flags and KeyEvent.META_CTRL_ON != 0) {
                if (end) document.size else documentBom.toLong()
            } else horizontalLine(at).let { if (end) it.end else it.start }
            windowAfterEdit(target, start) to target
        }) { (window, target) ->
            restoreEditorFocus()
            show(window, target, preserveViewport = window.start == start, revealCaret = true)
            if (flags and KeyEvent.META_SHIFT_ON != 0) editor.selectRange(anchor, target)
        }
    }

    private data class LineActionOutcome(val window: TextWindow, val size: Long, val caret: Long,
        val tokens: List<CodeHighlighter.Token>?)

    private fun lineAction(duplicate: Boolean, down: Boolean) {
        if (busy || !editor.finishComposition()) return
        editor.stopScrolling()
        val at = editor.caretByte
        val start = editor.windowStart
        val name = intent.getStringExtra("name") ?: ""
        run({
            val revision = document.revision
            val caret = editLine(at, duplicate, down)
            if (revision == document.revision) return@run null
            val window = windowAfterEdit(caret, start)
            // Publish text and colors together when lexical state is available within one worker turn.
            val tokens = try { highlight(window.start, window.text, name) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    android.util.Log.w("LargeEditor", "Line action highlighting failed", e)
                    null
                }
            LineActionOutcome(window, document.size, caret, tokens)
        }) { outcome ->
            restoreEditorFocus()
            if (outcome == null) return@run
            invalidateSearch()
            searchRange = null
            searchScope = SearchScope.FILE
            fileSize = outcome.size
            uiDirty = session.document.dirty
            show(outcome.window, outcome.caret, preserveViewport = outcome.window.start == start,
                initialHighlight = outcome.tokens, revealCaret = true)
        }
    }

    private fun createSearchPanel(root: LinearLayout) {
        val searchState = (application as com.twig.app.TwigApp).editorSearchState
        searchMatchCase = searchState.matchCase
        searchPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            val bar = android.util.TypedValue()
            theme.resolveAttribute(R.attr.twigBar, bar, true)
            setBackgroundColor(bar.data)
        }
        fun field(hint: Int) = EditText(this).apply {
            setHint(hint); setSingleLine(true); textSize = 14f
            setPaddingRelative(dp(8), paddingTop, dp(8), paddingBottom)
            setTextColor(getColor(R.color.text_primary))
            setHintTextColor(getColor(R.color.text_secondary))
            filters = arrayOf(android.text.InputFilter.LengthFilter(com.twig.core.edit.BatchReplace.MAX_QUERY_UNITS))
        }
        fun row() = LinearLayout(this).apply {
            searchPanel.addView(this, LinearLayout.LayoutParams(-1, dp(48)))
        }
        val searchActionWidth = dp(48)
        fun button(
            row: LinearLayout,
            label: String,
            description: Int,
            flat: Boolean = false,
            width: Int = dp(44),
            action: () -> Unit,
        ): Button =
            Button(this).apply {
                text = label; contentDescription = getString(description); textSize = 14f
                minWidth = 0; minimumWidth = 0; setPadding(0, 0, 0, 0)
                if (flat) {
                    val selectable = android.util.TypedValue()
                    theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, selectable, true)
                    backgroundTintList = null
                    setBackgroundResource(selectable.resourceId)
                    setTextColor(getColor(R.color.text_primary))
                }
                androidx.appcompat.widget.TooltipCompat.setTooltipText(this, contentDescription)
                setOnClickListener { action() }; row.addView(this, LinearLayout.LayoutParams(width, -1))
            }
        val top = row()
        val disclosureWidth = dp(36)
        replaceToggle = ImageButton(this).apply {
            val selectable = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, selectable, true)
            setBackgroundResource(selectable.resourceId)
            setPadding(0, 0, 0, 0)
            contentDescription = getString(R.string.editor_replacement)
            androidx.appcompat.widget.TooltipCompat.setTooltipText(this, contentDescription)
            setOnClickListener {
                replacementExpanded = !replacementExpanded
                if (!replacementExpanded && replaceField.hasFocus()) findField.requestFocus()
                updateReplacementVisibility()
            }
        }
        top.addView(replaceToggle, LinearLayout.LayoutParams(disclosureWidth, -1))
        findField = field(R.string.editor_find)
        findField.background = null
        val findInput = LinearLayout(this, null, 0, R.style.TwigSearchField)
        top.addView(findInput, LinearLayout.LayoutParams(0, -1, 1f))
        findInput.addView(findField, LinearLayout.LayoutParams(0, -1, 1f))
        val findOptionWidth = dp(36)
        searchCount = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
        }
        searchCount.setPaddingRelative(0, 0, dp(4), 0)
        findInput.addView(searchCount, LinearLayout.LayoutParams(-2, -1))
        val bottom = row()
        replacementRow = bottom
        bottom.setPaddingRelative(disclosureWidth, 0, 0, 0)
        replaceField = field(R.string.editor_replacement)
        bottom.addView(replaceField, LinearLayout.LayoutParams(0, -1, 1f))
        button(top, "▲", R.string.editor_find_previous, flat = true, width = searchActionWidth) { search(true) }
        button(top, "▼", R.string.editor_find_next, flat = true, width = searchActionWidth) { search(false) }
        fun replaceButton(icon: Int, description: Int, action: () -> Unit) {
            val background = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, background, true)
            val button = ImageButton(this).apply {
                setBackgroundResource(background.resourceId)
                setImageResource(icon)
                setColorFilter(getColor(R.color.text_primary))
                contentDescription = getString(description)
                androidx.appcompat.widget.TooltipCompat.setTooltipText(this, contentDescription)
                setOnClickListener { action() }
            }
            bottom.addView(button, LinearLayout.LayoutParams(searchActionWidth, -1))
        }
        replaceButton(R.drawable.ic_replace, R.string.editor_replace_one) {
            search(false, replaceCurrent = true)
        }
        replaceButton(R.drawable.ic_replace_all, R.string.editor_replace_all) {
            if (readOnlyVisible || busy || seekJob?.isActive == true || !session.initialized ||
                !editMode || !session.writable || previewMode || !editor.finishComposition()) return@replaceButton
            if (searchMode == ReplaceMode.LITERAL && findField.text.isEmpty()) {
                findField.error = getString(R.string.editor_search_empty)
                return@replaceButton
            }
            if (!validateSearchScope()) return@replaceButton
            val scope = activeSearchRange()
            prepareReplacement(ReplaceRequest(findField.text.toString(), replaceField.text.toString(), searchMode,
                scope?.first ?: session.documentBom.toLong(), scope?.second ?: Long.MAX_VALUE, matchCase = searchMatchCase))
        }
        scopeButton = CheckBox(this).apply {
            buttonDrawable = null
            minWidth = 0; minimumWidth = 0
            setPadding(0, 0, 0, 0)
            contentDescription = getString(R.string.editor_find_in_selection)
            androidx.appcompat.widget.TooltipCompat.setTooltipText(this, contentDescription)
            val icon = getDrawable(R.drawable.ic_find_in_selection)!!.mutate()
            val accent = android.util.TypedValue().also {
                theme.resolveAttribute(android.R.attr.colorAccent, it, true)
            }.data
            androidx.core.graphics.drawable.DrawableCompat.setTintList(icon, android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(accent, getColor(R.color.text_primary))))
            foreground = icon
            foregroundGravity = Gravity.CENTER
            setBackgroundResource(R.drawable.search_selection_toggle_bg)
            setOnClickListener {
                if (busy || !session.initialized || !editor.finishComposition() || pending > 0) {
                    updateScopeButton(); return@setOnClickListener
                }
                if (isChecked) {
                    val range = editor.selectedBytes ?: searchRange
                    if (range == null) {
                        updateScopeButton(); return@setOnClickListener
                    }
                    searchScope = SearchScope.SELECTION; searchRange = range
                } else {
                    searchScope = SearchScope.FILE; searchRange = null
                }
                updateScopeButton(); invalidateSearch()
            }
        }
        findInput.addView(scopeButton, LinearLayout.LayoutParams(findOptionWidth, -1))
        fun option(label: String, description: Int) = CheckBox(this).apply {
            buttonDrawable = null
            minWidth = 0; minimumWidth = 0
            setPadding(0, 0, 0, 0)
            gravity = Gravity.CENTER
            text = label; textSize = 14f; setTypeface(typeface, android.graphics.Typeface.BOLD)
            contentDescription = getString(description)
            androidx.appcompat.widget.TooltipCompat.setTooltipText(this, contentDescription)
            val accent = android.util.TypedValue().also {
                theme.resolveAttribute(android.R.attr.colorAccent, it, true)
            }.data
            setTextColor(android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(accent, getColor(R.color.text_primary))))
            setBackgroundResource(R.drawable.search_selection_toggle_bg)
        }
        modeButton = option(".*", R.string.editor_regex).apply {
            isChecked = searchState.regex
            setOnClickListener {
                if (busy || !session.initialized || !editor.finishComposition() || pending > 0) {
                    isChecked = !isChecked
                    return@setOnClickListener
                }
                searchState.regex = isChecked
                invalidateSearch()
            }
        }
        findInput.addView(modeButton, LinearLayout.LayoutParams(findOptionWidth, -1))
        caseButton = option("Aa", R.string.editor_match_case).apply {
            isChecked = searchMatchCase
            setOnClickListener {
                if (previewMode) {
                    clearPreviewSearch()
                    previewMatchCase = isChecked
                    if (findField.text.isNotEmpty()) search(false)
                    return@setOnClickListener
                }
                if (busy || !session.initialized || !editor.finishComposition() || pending > 0) {
                    isChecked = searchMatchCase; return@setOnClickListener
                }
                searchMatchCase = isChecked
                searchState.matchCase = searchMatchCase
                invalidateSearch()
            }
        }
        findInput.addView(caseButton, findInput.indexOfChild(modeButton), LinearLayout.LayoutParams(findOptionWidth, -1))
        updateScopeButton()
        updateReplacementVisibility()
        root.addView(searchPanel, LinearLayout.LayoutParams(-1, -2))
        findField.doAfterTextChanged {
            invalidateSearch()
            if (previewMode && searchPanel.visibility == View.VISIBLE) search(false)
        }
        findField.setOnEditorActionListener { _, _, _ -> search(false); true }
        replaceField.doAfterTextChanged {
            searchActive?.set(false); searchProcess?.cancel()
        }
    }
    private fun updateReplacementVisibility() {
        val available = editMode && !previewMode
        replaceToggle.visibility = if (available) View.VISIBLE else View.GONE
        replaceToggle.setImageResource(
            if (replacementExpanded) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right,
        )
        replacementRow.visibility = if (available && replacementExpanded) View.VISIBLE else View.GONE
    }

    private fun updateSearchOptions() {
        updateReplacementVisibility()
        val sourceVisibility = if (previewMode) View.GONE else View.VISIBLE
        modeButton.visibility = sourceVisibility
        scopeButton.visibility = sourceVisibility
        val canMatchCase = !previewMode || preview?.supportsMatchCase == true
        if (!canMatchCase) previewMatchCase = false
        caseButton.visibility = if (canMatchCase) View.VISIBLE else View.GONE
        caseButton.isChecked = if (previewMode) previewMatchCase else searchMatchCase
    }

    private fun clearPreviewSearch() {
        if (previewQuery.isEmpty()) return
        previewQuery = ""
        preview?.clearSearch(previewMatchCase)
        searchCount.text = ""
    }

    private fun updateScopeButton() {
        scopeButton.isChecked = searchScope == SearchScope.SELECTION
        val enabled = scopeButton.isChecked || (::editor.isInitialized && editor.selectedBytes != null)
        scopeButton.isEnabled = enabled
        scopeButton.alpha = if (enabled) 1f else 0.4f
    }
    private fun activeSearchRange(): Pair<Long, Long>? = when (searchScope) {
        SearchScope.FILE -> null
        SearchScope.SELECTION -> checkNotNull(searchRange) { "Selection search requires a captured range" }
    }
    private fun regexRangeFits(range: Pair<Long, Long>?): Boolean {
        val start = maxOf(session.documentBom.toLong(), range?.first ?: session.documentBom.toLong())
        val end = minOf(fileSize, range?.second ?: fileSize)
        return end - start <= com.twig.core.edit.BatchReplace.MAX_REGEX_RANGE_BYTES
    }
    private fun validateSearchScope(): Boolean {
        if (searchMode != ReplaceMode.REGEX_RANGE || regexRangeFits(activeSearchRange())) return true
        findField.error = getString(R.string.editor_regex_range_limit)
        return false
    }
    private fun adjustSearchRange(start: Long, end: Long, inserted: Long) {
        val delta = inserted - (end - start)
        searchRange = searchRange?.let { (a, b) ->
            val first = if (a <= start) a else if (a >= end) a + delta else start
            val last = if (b < start) b else if (b >= end) b + delta else start + inserted
            first to last
        }
    }
    private fun invalidateSearch() {
        if (previewMode) clearPreviewSearch()
        findField.error = null
        searchVersion++; found = null
        clearSearchCount()
        cancelSearchHighlights(); editor.clearSearchHighlights()
        editor.post { updateSearchHighlights() }
        searchActive?.set(false); searchProcess?.cancel()
    }
    private fun toggleSearch() {
        if (searchPanel.visibility == View.VISIBLE) {
            invalidateSearch(); searchPanel.visibility = View.GONE
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(findField.windowToken, 0)
            editor.requestFocus()
        } else if (!busy && (previewMode || session.initialized && editor.finishComposition())) {
            editor.selectedBytes?.let {
                searchScope = SearchScope.SELECTION; searchRange = it
            }
            updateScopeButton()
            searchPanel.visibility = View.VISIBLE; findField.requestFocus()
            if (previewMode) search(false) else updateSearchHighlights()
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .showSoftInput(findField, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
        updateActions()
    }
    private fun search(backwards: Boolean, replaceCurrent: Boolean = false) {
        if (replaceCurrent && (!editMode || !session.writable || previewMode)) return
        if (previewMode) {
            val query = findField.text.toString()
            if (query.isEmpty()) return
            val fresh = previewQuery != query
            previewQuery = query
            if (previewMatchCase) {
                preview?.findExact(query, backwards) { matched ->
                    searchCount.text = if (matched) "" else "0"
                }
            } else if (fresh) preview?.web?.findAllAsync(query)
            else preview?.web?.findNext(!backwards)
            return
        }
        if (readOnlyVisible || busy || seekJob?.isActive == true || !session.initialized || !editor.finishComposition()) return
        if (searchMode == ReplaceMode.LITERAL && findField.text.isEmpty()) return
        val old = found
        if (!validateSearchScope()) return
        if (replaceCurrent || searchCountJob?.isActive == true) clearSearchCount()
        if (replaceCurrent && old == null) { search(false); return }
        val scope = activeSearchRange()
        val request = ReplaceRequest(findField.text.toString(), replaceField.text.toString(), searchMode,
            scope?.first ?: session.documentBom.toLong(), scope?.second ?: Long.MAX_VALUE, matchCase = searchMatchCase)
        cancelSearchHighlights()
        val active = AtomicBoolean(true); searchActive = active
        val version = searchVersion
        val caret = editor.caretByte
        val index = searchIndex?.takeUnless { replaceCurrent || request.mode == ReplaceMode.LITERAL }
        val cached = index?.navigate(caret, old?.match, backwards, SEARCH_COUNT_LIMIT)
        val windowStart = editor.windowStart
        val windowEnd = editor.windowEnd
        busy = true; editor.isEnabled = false; fastScroll.isEnabled = false; horizontalScroll.isEnabled = false; progress.visibility = View.VISIBLE
        highlightJob?.cancel()
        lifecycleScope.launch {
            try {
                val runner = if (cached != null || request.mode == ReplaceMode.LITERAL) JavaRegexRunner else
                    RegexProcess(applicationContext, active).also { searchProcess = it }.apply { connect() }
                val outcome = session.work {
                    val valid = old?.takeIf { it.revision == document.revision }
                    val originalSize = document.size
                    if (replaceCurrent) {
                        check(valid != null) { getString(R.string.editor_search_stale) }
                        val refreshed = find(request, valid.match.start, false, runner, active::get)
                        check(refreshed?.match?.start == valid.match.start && refreshed.match.end == valid.match.end) {
                            getString(R.string.editor_search_stale)
                        }
                        check(active.get()) { "Search cancelled" }
                        replaceFound(refreshed)
                    }
                    val delta = document.size - originalSize
                    val nextRequest = if (replaceCurrent && scope != null)
                        request.copy(end = (request.end + delta).coerceAtMost(document.size)) else request
                    val zero = valid?.match?.takeIf { it.start == it.end }?.start
                    val from = if (replaceCurrent) cursor else if (valid == null) caret else if (zero != null) zero
                        else if (backwards) valid.match.start else valid.match.end
                    var hit: LargeEditorSession.FoundMatch? = null
                    var wrapped = false
                    var navigationError: Exception? = null
                    if (cached != null) {
                        validateSearchIndex(checkNotNull(index))
                        hit = cached.first?.let { LargeEditorSession.FoundMatch(document.revision, it) }
                        wrapped = cached.second
                    } else try {
                        hit = find(nextRequest, from, backwards, runner, active::get,
                            excludeZeroAt = zero?.takeIf { !replaceCurrent || it == from })
                        if (hit == null) {
                            wrapped = true
                            hit = find(nextRequest, if (backwards) minOf(nextRequest.end, document.size)
                                else maxOf(nextRequest.start, documentBom.toLong()), backwards, runner, active::get)
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        if (!replaceCurrent) throw e
                        // A cancelled/failed next search must still publish the accepted edit.
                        navigationError = e
                    }
                    // Keep an overlapping window whenever possible. Replacement and navigation
                    // publish together, without showing a temporary caret/window between them.
                    val target = hit?.match?.start ?: if (replaceCurrent) cursor else caret
                    val retainedWindow = target >= windowStart &&
                        (target < minOf(windowEnd + delta, document.size) || target == document.size && target == windowEnd + delta)
                    val nextWindow = when {
                        replaceCurrent && retainedWindow -> window(windowStart).let { retained ->
                            if (target in retained.start..retained.end) retained
                            else window((target - 256).coerceAtLeast(documentBom.toLong()))
                        }
                        !retainedWindow && hit != null -> window((target - 256).coerceAtLeast(documentBom.toLong()))
                        replaceCurrent -> window((target - TextWindow.WINDOW_BYTES / 2).coerceAtLeast(documentBom.toLong()))
                        else -> null
                    }
                    SearchOutcome(hit, nextWindow, document.size, document.dirty, wrapped, delta, navigationError)
                }.await()
                if (replaceCurrent || (active.get() && version == searchVersion)) {
                    if (replaceCurrent) editor.clearSearchHighlights()
                    fileSize = outcome.size; uiDirty = outcome.dirty; found = outcome.hit
                    renderSearchCount()
                    outcome.window?.let { show(it, outcome.hit?.match?.start ?: session.cursor, preserveViewport = it.start == windowStart) }
                    val hit = outcome.hit
                    if (hit != null) editor.revealSearchMatch(hit.match.start, hit.match.end)
                    else editor.clearCurrentSearchMatch()
                    if (replaceCurrent) {
                        searchRange = searchRange?.let { it.first to (it.second + outcome.delta).coerceAtMost(fileSize) }
                    }
                    if (outcome.navigationError != null) {
                        if (active.get()) error(outcome.navigationError)
                    } else if (outcome.hit == null) Toast.makeText(this@LargeEditorActivity, R.string.editor_not_found, Toast.LENGTH_SHORT).show()
                    else if (outcome.wrapped) Toast.makeText(this@LargeEditorActivity, R.string.editor_search_wrapped, Toast.LENGTH_SHORT).show()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (active.get()) error(e) }
            finally {
                searchProcess?.close(); searchProcess = null; searchActive = null
                busy = false; editor.isEnabled = true; progress.visibility = View.GONE; syncScrollBar(); updateSearchHighlights()
            }
        }
    }
    private data class SearchOutcome(val hit: LargeEditorSession.FoundMatch?, val window: TextWindow?, val size: Long,
        val dirty: Boolean, val wrapped: Boolean, val delta: Long, val navigationError: Exception?)

    private fun <T> run(block: LargeEditorSession.() -> T, cleanup: () -> Unit = {}, done: (T) -> Unit) {
        if (busy) return
        if (searchCountJob?.isActive == true) clearSearchCount()
        cancelSearchHighlights()
        busy = true; editor.isEnabled = false; fastScroll.isEnabled = false; horizontalScroll.isEnabled = false
        progress.postDelayed(showProgress, 150)
        lifecycleScope.launch {
            val result = try { Result.success(session.work(block).await()) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { Result.failure(e) }
            busy = false; editor.isEnabled = true; syncScrollBar()
            progress.removeCallbacks(showProgress)
            progress.visibility = View.GONE
            cleanup()
            result.fold(onSuccess = done, onFailure = { documentReplacementPending = false; seekPending = null; error(it) })
            updateEncodingActions()
            resumeSeek()
        }
    }

    private fun show(window: TextWindow, cursor: Long = window.start, preserveViewport: Boolean = false,
        initialHighlight: List<CodeHighlighter.Token>? = null, revealCaret: Boolean = !preserveViewport) {
        windowOffset = window.start
        editor.documentSize = fileSize; editor.bom = session.documentBom
        editor.lineEnding = session.lineEnding
        editor.reserveLineNumberWidth(session.lineNumberWidthHint)
        editor.textBudget = if (session.fullText) (com.twig.core.edit.EditorLimits.FULL_TEXT_BYTES - fileSize) / 2 else Long.MAX_VALUE
        editor.show(window, session.documentCharset, cursor, preserveViewport = preserveViewport,
            initialHighlight = initialHighlight, revealCaret = revealCaret)
        updateStatus(); syncScrollBar()
    }
    private fun highlight(alreadyHighlighted: TextWindow? = null) {
        highlightJob?.cancel()
        if (!session.initialized || readOnlyVisible) return
        val generation = editor.generation
        val windows = editor.highlightWindows.toMutableList()
        if (windows.isEmpty()) { editor.applyHighlight(generation, emptyList()); return }
        windows.removeAll { it === alreadyHighlighted }
        if (windows.isEmpty()) return
        val name = intent.getStringExtra("name") ?: ""
        highlightJob = lifecycleScope.launch {
            yield()
            try {
                while (isActive && editor.generation == generation && windows.isNotEmpty()) {
                    val iterator = windows.iterator()
                    while (isActive && editor.generation == generation && iterator.hasNext()) {
                        val window = iterator.next()
                        val tokens = session.work { highlight(window.start, window.text, name) }.await()
                        if (tokens != null) { editor.applyHighlight(generation, tokens, window); iterator.remove() }
                    }
                    yield()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { android.util.Log.w("LargeEditor", "Window highlighting failed", e) }
        }
    }

    private fun updateFollowingRows() {
        if (!session.initialized || busy || readOnlyVisible || previewMode) return
        if (!editor.needsFollowingRows) {
            followingJob?.cancel(); followingJob = null
            return
        }
        val generation = editor.generation
        if (followingFailure == generation || followingJob?.isActive == true && followingGeneration == generation) return
        followingJob?.cancel()
        followingGeneration = generation
        val start = editor.windowStart
        val count = editor.followingRowCount
        followingJob = lifecycleScope.launch {
            try {
                val job = coroutineContext[Job]!!
                val rows = session.work { followingRows(start, count) { job.isActive } }.await()
                if (!busy) editor.applyFollowingRows(generation, rows)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                followingFailure = generation
                android.util.Log.w("LargeEditor", "Following-row lookup failed", e)
            } finally {
                if (followingGeneration == generation) followingJob = null
            }
        }
    }

    private fun updateLineNumbers() {
        if (lineJob?.isActive == true && lineGeneration == editor.generation) { lineRefresh = true; return }
        lineJob?.cancel()
        if (!session.initialized || readOnlyVisible) return
        val generation = editor.generation; val start = editor.windowStart; val end = editor.windowEnd
        lineGeneration = generation; lineRefresh = false
        lineJob = lifecycleScope.launch {
            try {
                do {
                    lineRefresh = false
                    val (location, widthHint, totalLines) = session.work { Triple(lineLocation(start, end), lineNumberWidthHint, totalLineCount) }.await()
                    if (editor.generation != generation) break
                    editor.reserveLineNumberWidth(widthHint)
                    editor.applyLineNumbers(generation, location.number, location.startsLine, totalLines)
                    if (editor.generation != generation || (!location.pending && !lineRefresh)) break
                    delay(16)
                } while (isActive)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { android.util.Log.w("LargeEditor", "Line lookup failed", e) }
        }
    }

    private fun updateStatus() {
        if (!session.initialized) return
        updateHistoryActions()
        val dirty = uiDirty || pending > 0
        val title = (if (dirty) "* " else "") + (intent.getStringExtra("name") ?: getString(R.string.editor_title))
        if (toolbar.title != title) toolbar.title = title
        updateSelectionSize(force = true)
    }

    private var selectionLength = 0L
    private fun updateSelectionSize(force: Boolean = false) {
        if (!session.initialized) return
        val length = editor.selectedBytes?.let { (a, b) -> b - a } ?: 0L
        if (!force && length == selectionLength) return
        selectionLength = length
        val label = session.charset.name() + (length.takeIf { it > 0 }?.let {
            " · " + if (session.fullText) "${it / 2} UTF-16" else Format.size(it)
        } ?: "")
        if (toolbar.subtitle != label) toolbar.subtitle = label
    }
    private fun syncScrollBar() {
        val enabled = !busy && !readOnlyVisible && !editor.hasSelection && editor.canScrollDocument
        if (fastScroll.isEnabled != enabled) {
            fastScroll.isEnabled = enabled
            if (enabled) fastScroll.poke()
        }
        fastScroll.viewportFraction = editor.verticalViewportFraction
        if (!fastScroll.dragging && seekJob?.isActive != true) fastScroll.fraction = editor.scrollFraction
        val horizontalEnabled = !busy && !readOnlyVisible && !previewMode && !editor.hasSelection && editor.canScrollHorizontally
        val params = horizontalScroll.layoutParams as FrameLayout.LayoutParams
        val rightMargin = maxOf(dp(24), editor.horizontalScrollRightInset)
        if (params.leftMargin != editor.horizontalScrollLeft || params.rightMargin != rightMargin) {
            params.leftMargin = editor.horizontalScrollLeft
            params.rightMargin = rightMargin
            horizontalScroll.layoutParams = params
        }
        if (horizontalScroll.isEnabled != horizontalEnabled) {
            horizontalScroll.isEnabled = horizontalEnabled
            if (horizontalEnabled) horizontalScroll.poke()
        }
        if (!horizontalScroll.dragging && seekJob?.isActive != true) horizontalScroll.fraction = editor.horizontalScrollFraction
        updateStatus()
    }
    private fun resumeSeek() {
        if (!busy && seekJob?.isActive != true) {
            val value = seekPending ?: return
            seekPending = null; seekTo(value.fraction, value.horizontal, value.anchor)
        }
    }
    private fun seekTo(fraction: Float, horizontal: Boolean = false, anchor: Long? = null) {
        if (readOnlyVisible || !session.initialized || (horizontal && editor.wrap)) return
        val request = SeekRequest(fraction.coerceIn(0f, 1f), horizontal,
            if (horizontal) anchor ?: horizontalSeekAnchor ?: editor.horizontalAnchorByte else 0)
        if (busy) { seekPending = request; return }
        if (!editor.finishComposition()) return
        if (busy) { seekPending = request; return }
        navigationVersion++
        editor.stopScrolling()
        if (seekJob?.isActive != true) {
            if (horizontal && editor.horizontalLineIsLoaded) { editor.scrollHorizontally(fraction); return }
            if (!horizontal && editor.scrollWithinDocument(fraction)) return
        }
        if (horizontal) horizontalSeekAnchor = request.anchor
        seekPending = request
        if (seekJob?.isActive == true) return
        if (searchCountJob?.isActive == true) clearSearchCount()
        seekJob = lifecycleScope.launch {
            try {
                while (seekPending != null && !busy) {
                    val value = seekPending!!; seekPending = null
                    val caret = editor.caretByte
                    val generation = editor.generation
                    val job = coroutineContext[Job]!!
                    val (window, size, destination) = session.work {
                        val range = if (value.horizontal) horizontalLine(value.anchor.coerceIn(documentBom.toLong(), document.size)) { job.isActive } else null
                        val lower = range?.start ?: documentBom.toLong()
                        val upper = range?.end ?: document.size
                        val at = if (value.fraction >= 1f) upper else lower + ((upper - lower) * value.fraction.toDouble()).toLong()
                        Triple(window((at - TextWindow.WINDOW_BYTES / 2).coerceAtLeast(lower)), document.size, at to range)
                    }.await()
                    val (at, range) = destination
                    editor.finishComposition()
                    if (!busy && editor.generation == generation) {
                        fileSize = size; windowOffset = window.start
                        editor.documentSize = size
                        if (range != null && !editor.wrap)
                            editor.navigateHorizontal(window, session.documentCharset, at.coerceAtMost(size), caret, range, value.fraction)
                        else if (!value.horizontal) editor.navigate(window, session.documentCharset, at.coerceAtMost(size), caret)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error(e) }
            finally { seekJob = null; horizontalSeekAnchor = null; syncScrollBar(); resumeSeek(); updateSearchHighlights() }
        }
    }
    private fun load(at: Long, cursor: Long = at) {
        if (readOnlyVisible || busy || !session.initialized) return
        if (!editor.finishComposition()) return
        run({ window(at) to document.size }) { (window, size) -> fileSize = size; show(window, cursor) }
    }
    private fun loadEnd() {
        if (readOnlyVisible || busy || !session.initialized || !editor.finishComposition()) return
        run({ window((document.size - TextWindow.WINDOW_BYTES).coerceAtLeast(0)) to document.size }) { (window, size) ->
            fileSize = size; show(window, size)
        }
    }
    private fun history(redo: Boolean) {
        if (readOnlyVisible || busy || seekJob?.isActive == true || !session.initialized) return
        if (!editor.finishComposition()) return
        editor.stopScrolling()
        val start = editor.windowStart
        invalidateSearch(); searchRange = null
        searchScope = SearchScope.FILE
        updateScopeButton()
        run({
            val changedFrom = (if (redo) document.redoChange() else document.undoChange()) ?: return@run null
            val caret = changedFrom.coerceIn(documentBom.toLong(), document.size)
            cursor = caret
            val restored = windowAfterEdit(caret, start)
            Triple(restored, document.size, caret)
        }) { outcome ->
            val (window, size, caret) = outcome ?: return@run
            fileSize = size; uiDirty = session.document.dirty
            restoreEditorFocus()
            show(window, caret, preserveViewport = window.start == start, revealCaret = true)
        }
    }
    private fun save(replace: Boolean) {
        if (readOnlyVisible || busy || saveAs.isSaving || !session.writable) return
        if (!editor.finishComposition()) return
        run({ beginSave().let { it to prefersReplacement(it) } }) { (plan, replacementCheaper) ->
            if (plan.kind == SaveKind.UNCHANGED && !session.failedInPlace) { uiDirty = false; updateStatus(); return@run }
            EditorFileActions.save(this, session, plan, replace, replacementCheaper, ::performSave)
        }
    }
    private fun rememberSavedFile() {
        val saved = session.currentFile()
        intent.putExtra("scheme", saved.scheme).putExtra("path", saved.path).putExtra("name", saved.name)
        TextEncodingStore.put(this, saved, selectedCharset)
    }
    private fun performSave(replacement: Boolean) {
        run({
            if (replacement) saveReplacement() else saveOptimized()
            document.size
        }) { size ->
            fileSize = size; uiDirty = false
            rememberSavedFile()
            updateStatus()
            Toast.makeText(this, R.string.viewer_saved, Toast.LENGTH_SHORT).show()
            EditorFileActions.savedWarning(this, session.saveWarning)
        }
    }
    private fun prepareReplacement(request: ReplaceRequest) {
        if (busy) return
        val active = AtomicBoolean(true)
        val bytes = AtomicLong(request.start); val matches = AtomicLong()
        replacementActive = active
        if (searchCountJob?.isActive == true) clearSearchCount()
        cancelSearchHighlights()
        busy = true; editor.isEnabled = false; fastScroll.isEnabled = false; horizontalScroll.isEnabled = false
        highlightJob?.cancel()
        val dialog = AlertDialog.Builder(this).setTitle(R.string.editor_replace_all)
            .setMessage(getString(R.string.editor_replace_progress, 0L, 0L))
            .setNegativeButton(android.R.string.cancel) { _, _ -> active.set(false); regexProcess?.cancel() }
            .setOnCancelListener { active.set(false); regexProcess?.cancel() }.create()
        replacementDialog = dialog; dialog.show()
        lifecycleScope.launch {
            val ticker = launch {
                while (isActive) {
                    dialog.setMessage(getString(R.string.editor_replace_progress, bytes.get(), matches.get()))
                    delay(150)
                }
            }
            try {
                val runner = if (request.mode == ReplaceMode.LITERAL) JavaRegexRunner else {
                    RegexProcess(applicationContext, active).also { regexProcess = it }.apply { connect() }
                }
                val prepared = session.work {
                    prepareReplacement(request, runner, active::get) { at, count -> bytes.set(at); matches.set(count) }
                }.await()
                if (!active.get()) {
                    session.work { discardReplacement() }.await()
                } else {
                    val result = prepared.result
                    val message = getString(R.string.editor_replace_summary, result.count) +
                        result.previews.joinToString(separator = "", prefix = "\n") {
                            "\n@${it.start}: ${it.before.replace("\r", "\\r").replace("\n", "\\n")} → ${it.after.replace("\r", "\\r").replace("\n", "\\n")}"
                        }
                    val preview = AlertDialog.Builder(this@LargeEditorActivity)
                        .setTitle(R.string.editor_preview).setMessage(message)
                        .setNegativeButton(android.R.string.cancel, null)
                    if (result.count > 0) preview.setPositiveButton(R.string.editor_replace_all) { _, _ ->
                        run({
                            val oldSize = document.size
                            applyReplacement(prepared)
                            Pair(Triple(window(windowOffset.coerceAtMost(document.size)), document.size, document.dirty), document.size - oldSize)
                        }) { (state, delta) ->
                            val (window, size, dirty) = state
                            searchRange = searchRange?.let { it.first to (it.second + delta).coerceAtMost(size) }
                            invalidateSearch()
                            fileSize = size; uiDirty = dirty; show(window)
                        }
                    }
                    preview.create().apply {
                        setOnDismissListener { session.work { discardReplacement() } }
                        replacementDialog = this; show()
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                session.work { discardReplacement() }
                if (active.get()) error(e)
            } finally {
                ticker.cancel(); dialog.dismiss(); regexProcess?.close(); regexProcess = null
                active.set(false); replacementActive = null
                busy = false; editor.isEnabled = true; syncScrollBar(); updateSearchHighlights()
            }
        }
    }

    private fun intentFile() = XFile(intent.getStringExtra("scheme") ?: "file", intent.getStringExtra("path")!!, false,
        size = intent.getLongExtra("size", 0), lastModified = intent.getLongExtra("modified", 0),
        displayName = intent.getStringExtra("name"))

    private fun currentFile(): XFile = if (session.sourceReady) session.currentFile() else intentFile()
    private fun rememberEncoding() {
        if (intent.getBooleanExtra("encoding_manual", false) && selectedCharset == null) {
            TextEncodingStore.put(this, currentFile(), null)
            return
        }
        if (intent.getBooleanExtra("encoding_manual", false) && session.encodingIssue != LargeEditorSession.EncodingIssue.INVALID &&
            session.encodingIssue != LargeEditorSession.EncodingIssue.UNKNOWN)
            TextEncodingStore.put(this, currentFile(), selectedCharset)
    }

    private fun encodingMessage(issue: LargeEditorSession.EncodingIssue?, charset: Charset?): String = when (issue) {
        LargeEditorSession.EncodingIssue.UNKNOWN -> getString(R.string.editor_encoding_unknown)
        LargeEditorSession.EncodingIssue.UNSUPPORTED -> getString(R.string.editor_encoding_unsupported, charset?.name() ?: "")
        LargeEditorSession.EncodingIssue.INVALID -> getString(R.string.editor_encoding_invalid, charset?.name() ?: "")
        null -> getString(R.string.editor_encoding_ready, charset?.name() ?: "")
    }

    private fun createReadOnlyPanel(body: FrameLayout) {
        readOnlyPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE; setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        readOnlyInfo = TextView(this)
        readOnlyPanel.addView(readOnlyInfo)
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun action(label: Int, block: () -> Unit) = Button(this).apply {
            setText(label); textSize = 12f; minWidth = 0; minimumWidth = 0
            setOnClickListener { block() }; actions.addView(this, LinearLayout.LayoutParams(0, -2, 1f))
        }
        action(R.string.settings_text_charsets) { pickEncoding() }
        action(R.string.editor_start) { readOnlyPage(true) }
        readOnlyNext = action(R.string.editor_preview_next) { readOnlyPage(false) }
        readOnlyConvert = action(R.string.editor_convert_utf8) { convertUtf8() }
        readOnlyPanel.addView(actions)
        readOnlyText = TextView(this).apply { textSize = 14f; typeface = android.graphics.Typeface.MONOSPACE; setTextIsSelectable(true) }
        readOnlyPanel.addView(ScrollView(this).apply { addView(readOnlyText) }, LinearLayout.LayoutParams(-1, 0, 1f))
        body.addView(readOnlyPanel, FrameLayout.LayoutParams(-1, -1))
    }

    private fun updateEncodingActions() {
        updateSearchOptions()
        val available = session.sourceReady && !busy && !saveAs.isSaving
        for (i in 0 until toolbar.menu.size()) {
            val item = toolbar.menu.getItem(i)
            if (item === undoAction || item === redoAction || item === saveAction) continue
            item.isVisible = when (item.title) {
                getString(R.string.editor_replace) -> editMode && !previewMode && !session.externalContent
                getString(R.string.settings_text_charsets), getString(R.string.editor_search) -> true
                // Edit and format-specific preview actions are updated below.
                else -> !previewMode
            }
            item.isEnabled = when (item.title) {
                getString(R.string.settings_text_charsets) -> available || previewMode && isHtmlPreview && !busy
                getString(R.string.save_as) -> available
                getString(R.string.viewer_load_external_resources), getString(R.string.viewer_enable_javascript),
                getString(R.string.editor_search) -> previewMode || available && session.initialized && !readOnlyVisible
                getString(R.string.editor_convert_utf8) -> available && session.encodingIssue != LargeEditorSession.EncodingIssue.UNKNOWN
                else -> available && session.initialized && !readOnlyVisible
            }
        }
        updateActions()
        editItem.isVisible = !editMode && (previewMode && isHtmlPreview || session.writable && !readOnlyVisible)
        if (previewMode && isHtmlPreview) editItem.isEnabled = !busy
        preview?.updateActions(previewMode)
        readOnlyConvert.isEnabled = available && session.encodingIssue != LargeEditorSession.EncodingIssue.UNKNOWN
    }

    private fun showReadOnly() {
        if (previewMode) showSource()
        clearSearchCount()
        readOnlyVisible = true; navigationVersion++
        highlightJob?.cancel(); lineJob?.cancel(); seekJob?.cancel(); seekPending = null
        editor.stopScrolling(); editor.editable = false; editor.visibility = View.GONE
        fastScroll.visibility = View.GONE; horizontalScroll.isEnabled = false; searchPanel.visibility = View.GONE
        readOnlyPanel.visibility = View.VISIBLE
        session.stopLineScan()
        rememberEncoding()
        updateEncodingActions()
        readOnlyPage(true)
    }

    private fun readOnlyPage(restart: Boolean) {
        if (busy || !session.sourceReady) return
        readOnlyNext.isEnabled = false
        run({ readOnlyPage(restart) to document.size }) { (result, size) ->
            val (charset, page) = result
            fileSize = size
            readOnlyInfo.text = encodingMessage(session.encodingIssue, charset) + "\n" +
                getString(R.string.editor_preview_position, Format.size(page.consumed), Format.size(size)) +
                (page.invalidAt?.let { "\n" + getString(R.string.editor_invalid_at, it) } ?: "")
            readOnlyText.text = page.text
            (readOnlyText.parent as ScrollView).scrollTo(0, 0)
            readOnlyNext.isEnabled = !page.end && page.invalidAt == null
            toolbar.subtitle = charset?.name()
        }
    }

    private fun pickEncoding() {
        if (busy || saveAs.isSaving || !editor.finishComposition()) return
        val names = (listOf("UTF-8", "UTF-16LE", "UTF-16BE", "GBK", "US-ASCII") + TextCodec.CANDIDATES + "ISO-8859-1").distinct()
        val choices = listOf(getString(R.string.viewer_encoding_auto)) + names
        if (previewMode && isHtmlPreview && !session.sourceReady) {
            val checked = selectedCharset?.let { names.indexOf(it.name()) + 1 } ?: 0
            AlertDialog.Builder(this).setTitle(R.string.settings_text_charsets)
                .setSingleChoiceItems(choices.toTypedArray(), checked) { dialog, index ->
                    dialog.dismiss()
                    val charset = names.getOrNull(index - 1)?.let(Charset::forName)
                    if (charset != selectedCharset) {
                        selectedCharset = charset
                        TextEncodingStore.put(this, currentFile(), charset)
                        showPreview()
                    }
                }.setNegativeButton(android.R.string.cancel, null).show()
            return
        }
        if (!session.sourceReady) return
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), 0) }
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@LargeEditorActivity, android.R.layout.simple_spinner_dropdown_item, choices)
        }
        panel.addView(spinner)
        val message = TextView(this)
        panel.addView(message)
        val sample = TextView(this).apply { typeface = android.graphics.Typeface.MONOSPACE; textSize = 14f; setTextIsSelectable(true) }
        panel.addView(ScrollView(this).apply { addView(sample) }, LinearLayout.LayoutParams(-1, dp(220)))
        val checked = selectedCharset?.let { cs -> names.indexOfFirst { Charset.forName(it) == cs } + 1 } ?: 0
        spinner.setSelection(checked)
        var inspected: LargeEditorSession.EncodingInspection? = null
        var requested: Charset? = null
        val dialog = AlertDialog.Builder(this).setTitle(R.string.settings_text_charsets).setView(panel)
            .setPositiveButton(android.R.string.ok, null).setNegativeButton(android.R.string.cancel, null).create()
        encodingDialog = dialog
        dialog.setOnDismissListener { encodingPreviewJob?.cancel(); encodingPreviewJob = null; encodingDialog = null }
        dialog.show()
        fun preview(index: Int) {
            requested = if (index == 0) null else Charset.forName(names[index - 1])
            val charset = requested
            inspected = null; dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            message.setText(R.string.info_loading); sample.text = ""
            encodingPreviewJob?.cancel()
            encodingPreviewJob = lifecycleScope.launch {
                try {
                    val result = session.work { inspectEncoding(charset) }.await()
                    inspected = result
                    message.text = getString(R.string.editor_encoding_preview) + "\n" + encodingMessage(result.issue, result.charset) +
                        (result.page.invalidAt?.let { "\n" + getString(R.string.editor_invalid_at, it) } ?: "")
                    sample.text = result.page.text
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                        isEnabled = (result.charset != null || index == 0) &&
                            !(session.fullText && result.issue == LargeEditorSession.EncodingIssue.INVALID)
                        setText(if (result.issue == null) R.string.editor_open_encoding else R.string.editor_readonly_preview)
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { message.text = e.message }
            }
        }
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { preview(position) }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        preview(checked)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (inspected == null) return@setOnClickListener
            val charset = requested
            dialog.dismiss()
            reopenEncoding(charset)
        }
    }

    private fun reopenEncoding(charset: Charset?) {
        val reopen = {
            val file = currentFile()
            startActivity(com.twig.app.ui.TextViewerActivity.fileIntent(this, file)
                .putExtra("charset", charset?.name()).putExtra("encoding_manual", true)
                .putExtra("edit", editMode).putExtra("preview", previewHome).putExtra("previewFormat", previewFormat))
            finish()
        }
        if (uiDirty || pending > 0) AlertDialog.Builder(this).setMessage(R.string.editor_discard)
            .setPositiveButton(R.string.viewer_discard_ok) { _, _ -> reopen() }
            .setNegativeButton(android.R.string.cancel, null).show()
        else reopen()
    }

    private fun convertUtf8() {
        if (busy || saveAs.isSaving || !session.sourceReady || session.encodingIssue == LargeEditorSession.EncodingIssue.UNKNOWN ||
            !editor.finishComposition()) return
        val name = currentFile().name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val copyName = name.substring(0, dot) + ".utf8" + name.substring(dot)
        saveAs.offerStream(copyName, fileSize.takeIf { it > 0 } ?: session.target.size, { output, progress ->
            session.writeUtf8(output, progress)
        }) { saved ->
            TextEncodingStore.put(this, saved.file, Charsets.UTF_8)
            if (saved.file.scheme == "saf") com.twig.app.ui.TextViewerActivity.start(this, saved.file)
            else start(this, saved.file, "UTF-8")
        }
    }

    private var conflictDialog: AlertDialog? = null
    private var conflictPromptPending = false
    private fun reloadSource() {
        val file = currentFile()
        startActivity(com.twig.app.ui.TextViewerActivity.fileIntent(this, file)
            .putExtra("charset", selectedCharset?.name()).putExtra("encoding_manual", true)
            .putExtra("edit", editMode).putExtra("preview", previewHome).putExtra("previewFormat", previewFormat).putExtra("reload_offset", windowOffset))
        finish()
    }
    private fun checkExternalChange() {
        if (busy || pending > 0 || saveAs.isSaving || !session.initialized || session.sourceConflict) return
        lifecycleScope.launch {
            try { session.work { verifySource() }.await() }
            catch (e: LargeEditorSession.SourceChanged) { error(e) }
            catch (_: Exception) { /* A transient availability failure does not discard the document. */ }
        }
    }
    private fun sourceConflictDialog() {
        if (conflictPromptPending || conflictDialog?.isShowing == true || !session.initialized) return
        conflictPromptPending = true
        editor.finishComposition()
        session.conflictWindow = editor.currentWindow ?: session.conflictWindow
        editor.editable = false
        lifecycleScope.launch {
            // Accepted IME deltas are queued before deciding whether the document is clean.
            while (pending > 0 || busy) delay(16)
            val complete = session.work { completeVersionAvailable() }.await()
            uiDirty = uiDirty || session.document.dirty
            fileSize = session.document.size
            conflictPromptPending = false
            if (!uiDirty) { reloadSource(); return@launch }
            conflictDialog = EditorFileActions.conflict(this@LargeEditorActivity, complete, ::reloadSource, { offerSaveAs() },
                if (session.writable) ::confirmOverwrite else null, ::offerRecovery)
            updateStatus()
        }
    }
    private fun confirmOverwrite() {
        run({ externalVersion() }) { version ->
            EditorFileActions.confirmOverwrite(this) {
                run({ overwriteExternal(version); window(windowOffset.coerceAtMost(document.size)) }) { window ->
                    rememberSavedFile()
                    uiDirty = session.document.dirty; fileSize = session.document.size
                    editor.editable = editMode && session.writable; show(window)
                }
            }
        }
    }
    private fun offerRecovery() {
        if (saveAs.isSaving || busy) return
        EditorFileActions.offerRecovery(saveAs, session, currentFile().name)
    }
    private fun offerBackup() {
        if (saveAs.isSaving || busy || !session.initialized || !editor.finishComposition()) return
        run({ backupSnapshot() }) { snapshot ->
            EditorFileActions.offerSnapshot(saveAs, session, currentFile().name + ".backup", snapshot)
        }
    }
    private fun error(t: Throwable) {
        android.util.Log.w("LargeEditor", "Text editor operation failed", t)
        if (t is com.twig.core.edit.RemoteEditFile.OverwriteUnavailable) {
            EditorFileActions.save(this, session, t.plan, forceReplacement = true, cheaper = true, perform = ::performSave)
            return
        }
        if (t is LargeEditorSession.SourceChanged && session.initialized) { sourceConflictDialog(); return }
        if (t is LargeEditorSession.UnmappableOutput) {
            val saveCopy = convertingSaveAs; convertingSaveAs = false
            AlertDialog.Builder(this).setTitle(getString(R.string.viewer_charset_failed_title, t.encoding.name()))
                .setMessage(getString(R.string.viewer_charset_failed, t.encoding.name(), t.characters))
                .setPositiveButton(R.string.viewer_save_as_utf8) { _, _ ->
                    if (saveCopy) offerSaveAs(Charsets.UTF_8)
                    else run({ saveAsUtf8(); document.size }) { size ->
                        selectedCharset = Charsets.UTF_8; fileSize = size; uiDirty = false
                        rememberSavedFile(); updateStatus()
                    }
                }.setNegativeButton(android.R.string.cancel, null).show()
            return
        }
        convertingSaveAs = false
        if (t is LargeEditorSession.EncodingProblem || t is java.nio.charset.CharacterCodingException) {
            if (session.initialized) editor.finishComposition()
            if (t is java.nio.charset.CharacterCodingException ||
                (t is LargeEditorSession.EncodingProblem && t.issue == LargeEditorSession.EncodingIssue.INVALID && session.initialized))
                session.work { blockInvalidEncoding() }
            editor.editable = false; readOnlyVisible = true
            lifecycleScope.launch {
                // Search/replacement still own busy until their finally blocks release it.
                while (busy) delay(16)
                showReadOnly()
            }
            return
        }
        if (t is IllegalArgumentException && t.message?.contains("clipboard limit") == true) {
            Toast.makeText(this, R.string.editor_clipboard_limit, Toast.LENGTH_LONG).show(); return
        }
        AlertDialog.Builder(this).setTitle(R.string.editor_title)
            .setMessage(if (t is LargeEditorSession.SourceChanged) getString(R.string.editor_changed) else t.message ?: t.javaClass.simpleName)
            .setPositiveButton(android.R.string.ok, null).show()
    }
    private fun close() {
        if (searchPanel.visibility == View.VISIBLE) { toggleSearch(); return }
        if (busy || saveAs.isSaving) return
        if (!editor.finishComposition()) return
        if (uiDirty || pending > 0) {
            AlertDialog.Builder(this).setMessage(R.string.editor_discard)
                .setPositiveButton(R.string.viewer_discard_ok) { _, _ ->
                    if (session.sourceConflict) { reloadSource(); return@setPositiveButton }
                    run({ document.discardChanges(); window(windowOffset.coerceAtMost(document.size)) }) { window ->
                        uiDirty = false; show(window); leaveEdit()
                    }
                }.setNegativeButton(android.R.string.cancel, null).show()
        } else if (editMode) leaveEdit()
        else if (previewHome && isHtmlPreview && !previewMode) showPreview()
        else finish()
    }
    private fun leaveEdit() {
        editMode = false; editor.editable = false; updateEncodingActions()
        if (previewHome) showPreview()
    }
    override fun onPause() { sourceWatch?.cancel(); preview?.web?.onPause(); super.onPause() }
    private var sourceWatch: Job? = null
    override fun onResume() {
        super.onResume(); if (previewMode) preview?.web?.onResume()
        sourceWatch?.cancel()
        sourceWatch = lifecycleScope.launch {
            checkExternalChange()
            while (true) {
                delay(2000)
                // Local metadata is cheap; remote versions are checked on resume and IO/save.
                if (session.sourceReady && currentFile().scheme == "file") checkExternalChange()
            }
        }
    }
    override fun onStop() {
        preview?.stop()
        super.onStop()
    }

    override fun onDestroy() {
        if (::toolbar.isInitialized) slidingToolbar.reset()
        progress.removeCallbacks(showProgress)
        clearSearchCount()
        cancelSearchHighlights()
        conflictDialog?.dismiss()
        preview?.destroy()
        searchActive?.set(false); searchProcess?.cancel(); searchProcess?.close()
        replacementActive?.set(false); regexProcess?.cancel(); regexProcess?.close()
        replacementDialog?.dismiss(); session.work { discardReplacement() }
        encodingPreviewJob?.cancel(); encodingDialog?.dismiss()
        saveAs.destroy(); super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        editor.finishComposition()
        if (session.sourceConflict) session.conflictWindow = editor.currentWindow ?: session.conflictWindow
        outState.putString("document_session", session.identity)
        outState.putBoolean("pending_document_input", pending > 0 || documentReplacementPending)
        editor.selectedBytes?.let { outState.putLong("selection_start", it.first); outState.putLong("selection_end", it.second) }
        outState.putBoolean("actionsOpen", actionsOpen)
        outState.putBoolean("editing", editMode)
        outState.putBoolean("rendered_preview", previewMode)
        outState.putLong("offset", editor.viewportByte); outState.putLong("caret", editor.caretByte)
        outState.putString("find", findField.text.toString()); outState.putString("replacement", replaceField.text.toString())
        outState.putBoolean("previewMatchCase", previewMatchCase)
        outState.putBoolean("replacementExpanded", replacementExpanded)
        outState.putString("searchScope", searchScope.name)
        outState.putBoolean("searchOpen", searchPanel.visibility == View.VISIBLE)
        searchRange?.let { outState.putLong("searchStart", it.first); outState.putLong("searchEnd", it.second) }
        super.onSaveInstanceState(outState)
    }
}
