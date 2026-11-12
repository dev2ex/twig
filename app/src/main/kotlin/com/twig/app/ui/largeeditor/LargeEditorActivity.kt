package com.twig.app.ui.largeeditor

import android.content.Intent
import android.os.Bundle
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
import com.twig.app.R
import com.twig.app.TextEncodingStore
import com.twig.app.ui.SaveAsDialog
import com.twig.app.TwigActivity
import com.twig.core.XFile
import com.twig.core.edit.ReplaceMode
import com.twig.core.edit.ReplaceRequest
import com.twig.core.edit.JavaRegexRunner
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import com.twig.core.edit.SaveKind
import com.twig.core.edit.SavePlan
import com.twig.core.edit.TextWindow
import com.twig.core.edit.readFully
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.yield
import kotlinx.coroutines.CancellationException
import java.nio.charset.Charset

/** Isolated experimental entry: bounded native windows and explicit byte navigation, never a truncated document. */
class LargeEditorActivity : TwigActivity() {
    companion object {
        fun start(context: android.content.Context, file: XFile, charset: String? = null) {
            context.startActivity(Intent(context, LargeEditorActivity::class.java)
                .putExtra("scheme", file.scheme).putExtra("path", file.path).putExtra("name", file.name)
                .putExtra("charset", charset))
        }
    }
    private lateinit var session: LargeEditorSession
    internal lateinit var editor: LargeTextView
    private lateinit var toolbar: Toolbar
    private lateinit var status: TextView
    internal lateinit var fastScroll: FastScrollBar
    internal lateinit var findField: EditText
    internal lateinit var replaceField: EditText
    private lateinit var searchPanel: LinearLayout
    private lateinit var modeButton: Button
    private var searchMode = ReplaceMode.LITERAL
    private var found: LargeEditorSession.FoundMatch? = null
    private var searchActive: AtomicBoolean? = null
    private var searchProcess: RegexProcess? = null
    private var searchVersion = 0L
    private var searchRange: Pair<Long, Long>? = null
    private var seekJob: Job? = null
    private var seekPending: Float? = null
    private lateinit var progress: ProgressBar
    private var busy = false
    private var pending = 0
    private var uiDirty = false
    private var windowOffset = 0L
    private var fileSize = 0L
    private var rolling = false
    private var navigationVersion = 0L
    private var highlightJob: Job? = null
    private var lineJob: Job? = null
    private var lineGeneration = -1L
    private var lineRefresh = false
    private var replacementActive: AtomicBoolean? = null
    private var regexProcess: RegexProcess? = null
    private var replacementDialog: AlertDialog? = null
    private val saveAs by lazy { SaveAsDialog(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session = ViewModelProvider(this)[LargeEditorSession::class.java]
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        toolbar = Toolbar(this).apply {
            title = intent.getStringExtra("name") ?: getString(R.string.large_editor_title)
            val color = android.util.TypedValue()
            theme.resolveAttribute(R.attr.twigToolbar, color, true)
            setBackgroundColor(color.data)
            setTitleTextColor(android.graphics.Color.WHITE)
            setNavigationIcon(com.twig.app.R.drawable.ic_up)
            setNavigationOnClickListener { close() }
        }
        root.addView(toolbar, LinearLayout.LayoutParams(-1, (56 * resources.displayMetrics.density).toInt()))
        createSearchPanel(root)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true; visibility = View.GONE
        }
        root.addView(progress, LinearLayout.LayoutParams(-1, dp(2)))
        editor = LargeTextView(this)
        fastScroll = FastScrollBar(this).apply { contentDescription = getString(R.string.large_editor_scroll) }
        val body = FrameLayout(this)
        body.addView(editor, FrameLayout.LayoutParams(-1, -1))
        body.addView(fastScroll, FrameLayout.LayoutParams(dp(24), -1, Gravity.RIGHT))
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        status = TextView(this).apply { setPadding(dp(12), dp(3), dp(12), dp(3)); textSize = 12f }
        root.addView(status, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)
        // Register the picker before STARTED, including after Activity recreation.
        saveAs
        toolbar.menu.add(R.string.large_editor_search).apply {
            setIcon(R.drawable.ic_search); setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { toggleSearch(); true }
        }
        toolbar.menu.add(R.string.viewer_save).apply {
            setIcon(R.drawable.ic_save); setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { save(false); true }
        }
        toolbar.menu.add(R.string.large_editor_replace_all).setOnMenuItemClickListener { replaceAllDialog(); true }
        toolbar.menu.add(R.string.large_editor_undo).apply {
            setIcon(R.drawable.ic_undo); setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            setOnMenuItemClickListener { history(false); true }
        }
        toolbar.menu.add(R.string.large_editor_redo).setOnMenuItemClickListener { history(true); true }
        toolbar.menu.add(R.string.large_editor_start).setOnMenuItemClickListener { load(0); true }
        toolbar.menu.add(R.string.large_editor_end).setOnMenuItemClickListener {
            load((fileSize - TextWindow.WINDOW_BYTES).coerceAtLeast(0), fileSize); true
        }
        toolbar.menu.add(R.string.save_as).setOnMenuItemClickListener {
            if (!busy && editor.finishComposition()) run({ exportSnapshot() }) { snapshot ->
                saveAs.offer(intent.getStringExtra("name") ?: "document.txt", snapshot.size, { offset, count ->
                    session.work { ByteArray(count).also { snapshot.readFully(offset, it) } }.await()
                })
            }
            true
        }
        toolbar.menu.add(R.string.large_editor_replace).setOnMenuItemClickListener { save(true); true }
        val indexLines = toolbar.menu.add(R.string.large_editor_index_lines).setOnMenuItemClickListener {
            if (session.initialized) {
                if (session.lineScanRunning.value) session.stopLineScan()
                else if (session.remote) AlertDialog.Builder(this).setTitle(R.string.large_editor_index_lines)
                    .setMessage(getString(R.string.large_editor_index_remote, Format.size(fileSize)))
                    .setPositiveButton(android.R.string.ok) { _, _ -> session.startLineScan() }
                    .setNegativeButton(android.R.string.cancel, null).show()
                else session.startLineScan()
            }
            true
        }
        lifecycleScope.launch {
            session.lineScanRunning.collect { running ->
                indexLines.setTitle(if (running) R.string.large_editor_index_cancel else R.string.large_editor_index_lines)
            }
        }
        lifecycleScope.launch {
            session.lineIndexChanges.collect {
                // Cache fills during a whole-file save must not enqueue one lookup per page.
                delay(80)
                if (session.initialized && editor.firstLineNumber == null) updateLineNumbers()
            }
        }
        toolbar.menu.add(R.string.large_editor_help).setOnMenuItemClickListener {
            AlertDialog.Builder(this).setTitle(R.string.large_editor_title).setMessage(R.string.large_editor_help_text)
                .setPositiveButton(android.R.string.ok, null).show()
            true
        }
        toolbar.menu.add(R.string.viewer_wrap).apply {
            isCheckable = true; isChecked = true
            setOnMenuItemClickListener { isChecked = !isChecked; editor.wrap = isChecked; true }
        }
        fastScroll.onDrag = { fraction, _ -> seekTo(fraction) }
        editor.onViewportChanged = { syncScrollBar() }
        editor.onDelta = { start, end, text ->
            found = null; searchRange = null
            pending++; uiDirty = true
            lifecycleScope.launch {
                val result = try { Result.success(session.work { edit(start, end, text); document.size }.await()) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { Result.failure(e) }
                pending--
                result.fold(onSuccess = { fileSize = it; editor.documentSize = it; updateStatus() }, onFailure = {
                    editor.editable = false; error(it)
                })
            }
        }
        editor.onProblem = { error(it) }
        editor.onTextReady = { highlight(); updateLineNumbers() }
        editor.onRevealCaret = { caret -> load((caret - TextWindow.WINDOW_BYTES / 2).coerceAtLeast(0), caret) }
        editor.onWindowRequest = { at, generation ->
            if (!busy && !rolling && seekJob?.isActive != true) {
                rolling = true
                val navigation = navigationVersion
                lifecycleScope.launch {
                    try {
                        val window = session.work { window(at) }.await()
                        if (!busy && navigation == navigationVersion && editor.roll(window, session.charset, generation)) {
                            windowOffset = window.start; updateStatus()
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error(e) }
                    finally { rolling = false }
                }
            }
        }
        val path = intent.getStringExtra("path") ?: return finish()
        val scheme = intent.getStringExtra("scheme") ?: "file"
        val preferred = intent.getStringExtra("charset")?.let { runCatching { Charset.forName(it) }.getOrNull() }
            ?: TextEncodingStore.get(this, XFile(scheme, path, false))
        run({
            open(XFile(scheme, path, false), preferred)
            val at = savedInstanceState?.getLong("offset") ?: cursor
            window(at) to document.size
        }) { (window, size) ->
            fileSize = size; uiDirty = session.document.dirty
            editor.editable = session.writable
            show(window, savedInstanceState?.getLong("caret") ?: window.start)
            if (savedInstanceState != null) {
                findField.setText(savedInstanceState.getString("find", "")); replaceField.setText(savedInstanceState.getString("replacement", ""))
                searchMode = ReplaceMode.entries[savedInstanceState.getInt("searchMode", 0).coerceIn(0, 2)]
                modeButton.text = when (searchMode) { ReplaceMode.LITERAL -> "Ab"; ReplaceMode.REGEX_LINES -> ".*"; else -> "↵.*" }
                if (savedInstanceState.containsKey("searchStart")) searchRange = savedInstanceState.getLong("searchStart") to savedInstanceState.getLong("searchEnd")
                if (savedInstanceState.getBoolean("searchOpen")) searchPanel.visibility = View.VISIBLE
            }
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun createSearchPanel(root: LinearLayout) {
        searchPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        fun field(hint: Int) = EditText(this).apply {
            setHint(hint); setSingleLine(true); textSize = 14f
            filters = arrayOf(android.text.InputFilter.LengthFilter(com.twig.core.edit.BatchReplace.MAX_QUERY_UNITS))
        }
        fun row() = LinearLayout(this).also { searchPanel.addView(it, LinearLayout.LayoutParams(-1, dp(48))) }
        fun button(row: LinearLayout, label: String, description: Int, action: () -> Unit): Button =
            Button(this).apply {
                text = label; contentDescription = getString(description); textSize = 14f
                minWidth = 0; minimumWidth = 0; setPadding(0, 0, 0, 0)
                androidx.appcompat.widget.TooltipCompat.setTooltipText(this, contentDescription)
                setOnClickListener { action() }; row.addView(this, LinearLayout.LayoutParams(dp(44), -1))
            }
        val top = row()
        findField = field(R.string.large_editor_find)
        top.addView(findField, LinearLayout.LayoutParams(0, -1, 1f))
        button(top, "↑", R.string.large_editor_find_previous) { search(true) }
        button(top, "↓", R.string.large_editor_find_next) { search(false) }
        button(top, "×", R.string.large_editor_search_close) { toggleSearch() }
        val bottom = row()
        replaceField = field(R.string.large_editor_replacement)
        bottom.addView(replaceField, LinearLayout.LayoutParams(0, -1, 1f))
        modeButton = button(bottom, "Ab", R.string.large_editor_search_mode) {
            PopupMenu(this, modeButton).apply {
                for ((index, title) in listOf(R.string.large_editor_literal, R.string.large_editor_regex_lines,
                    R.string.large_editor_regex_window).withIndex()) {
                    menu.add(title).setOnMenuItemClickListener {
                        searchMode = ReplaceMode.entries[index]
                        searchRange = editor.selectedBytes ?: (editor.windowStart to editor.windowEnd)
                        modeButton.text = when (searchMode) { ReplaceMode.LITERAL -> "Ab"; ReplaceMode.REGEX_LINES -> ".*"; else -> "↵.*" }
                        invalidateSearch(); true
                    }
                }
            }.show()
        }
        button(bottom, getString(R.string.large_editor_replace_one_label), R.string.large_editor_replace_one) {
            search(false, replaceCurrent = true)
        }.layoutParams = LinearLayout.LayoutParams(dp(72), -1)
        root.addView(searchPanel, LinearLayout.LayoutParams(-1, -2))
        findField.doAfterTextChanged { invalidateSearch() }
        findField.setOnEditorActionListener { _, _, _ -> search(false); true }
        replaceField.doAfterTextChanged {
            searchActive?.set(false); searchProcess?.cancel()
        }
    }
    private fun invalidateSearch() {
        searchVersion++; found = null
        searchActive?.set(false); searchProcess?.cancel()
    }
    private fun toggleSearch() {
        if (searchPanel.visibility == View.VISIBLE) {
            invalidateSearch(); searchPanel.visibility = View.GONE
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(findField.windowToken, 0)
            editor.requestFocus()
        } else if (!busy && session.initialized && editor.finishComposition()) {
            searchRange = editor.selectedBytes ?: (editor.windowStart to editor.windowEnd)
            searchPanel.visibility = View.VISIBLE; findField.requestFocus()
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .showSoftInput(findField, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }
    private fun search(backwards: Boolean, replaceCurrent: Boolean = false) {
        if (busy || seekJob?.isActive == true || !session.initialized || !editor.finishComposition()) return
        if (searchMode == ReplaceMode.LITERAL && findField.text.isEmpty()) return
        val old = found
        if (replaceCurrent && old == null) { search(false); return }
        val scope = if (searchMode == ReplaceMode.REGEX_RANGE)
            (searchRange ?: editor.selectedBytes ?: (editor.windowStart to editor.windowEnd)).also { searchRange = it }
            else null
        val request = ReplaceRequest(findField.text.toString(), replaceField.text.toString(), searchMode,
            scope?.first ?: session.bom.toLong(), scope?.second ?: Long.MAX_VALUE)
        val active = AtomicBoolean(true); searchActive = active
        val version = searchVersion
        val caret = editor.caretByte
        busy = true; editor.isEnabled = false; fastScroll.isEnabled = false; progress.visibility = View.VISIBLE
        highlightJob?.cancel()
        lifecycleScope.launch {
            var again = false
            try {
                val runner = if (searchMode == ReplaceMode.LITERAL) JavaRegexRunner else
                    RegexProcess(applicationContext, active).also { searchProcess = it }.apply { connect() }
                val outcome = session.work {
                    val snapshot = document.snapshot()
                    val valid = old?.takeIf { it.revision == document.revision }
                    if (replaceCurrent) {
                        check(valid != null) { getString(R.string.large_editor_search_stale) }
                        val refreshed = find(request, valid.match.start, false, runner, active::get)
                        check(refreshed?.match?.start == valid.match.start && refreshed.match.end == valid.match.end) {
                            getString(R.string.large_editor_search_stale)
                        }
                        check(active.get()) { "Search cancelled" }
                        replaceFound(refreshed!!)
                        val delta = document.size - snapshot.size
                        SearchOutcome(null, window((cursor - TextWindow.WINDOW_BYTES / 2).coerceAtLeast(bom.toLong())), document.size,
                            document.dirty, false, delta)
                    } else {
                        val zero = valid?.match?.takeIf { it.start == it.end }?.start
                        val from = if (valid == null) caret else if (zero != null) zero
                            else if (backwards) valid.match.start else valid.match.end
                        var hit = find(request, from, backwards, runner, active::get, excludeZeroAt = zero)
                        var wrapped = false
                        if (hit == null) {
                            wrapped = true
                            hit = find(request, if (backwards) minOf(request.end, document.size) else maxOf(request.start, bom.toLong()),
                                backwards, runner, active::get)
                        }
                        SearchOutcome(hit, hit?.let { window((it.match.start - 256).coerceAtLeast(bom.toLong())) }, document.size,
                            document.dirty, wrapped, 0)
                    }
                }.await()
                if (replaceCurrent || (active.get() && version == searchVersion)) {
                    fileSize = outcome.size; uiDirty = outcome.dirty; found = outcome.hit
                    outcome.window?.let { show(it, outcome.hit?.match?.start ?: session.cursor) }
                    outcome.hit?.let { editor.showMatch(it.match.start, it.match.end) }
                    if (replaceCurrent) {
                        searchRange = searchRange?.let { it.first to (it.second + outcome.delta).coerceAtMost(fileSize) }
                        again = active.get() && version == searchVersion
                    } else if (outcome.hit == null) Toast.makeText(this@LargeEditorActivity, R.string.large_editor_not_found, Toast.LENGTH_SHORT).show()
                    else if (outcome.wrapped) Toast.makeText(this@LargeEditorActivity, R.string.large_editor_search_wrapped, Toast.LENGTH_SHORT).show()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (active.get()) error(e) }
            finally {
                searchProcess?.close(); searchProcess = null; searchActive = null
                busy = false; editor.isEnabled = true; progress.visibility = View.GONE; syncScrollBar()
                if (again) editor.post { search(false) }
            }
        }
    }
    private data class SearchOutcome(val hit: LargeEditorSession.FoundMatch?, val window: TextWindow?, val size: Long,
        val dirty: Boolean, val wrapped: Boolean, val delta: Long)

    private fun <T> run(block: LargeEditorSession.() -> T, done: (T) -> Unit) {
        if (busy) return
        busy = true; editor.isEnabled = false; fastScroll.isEnabled = false
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val result = try { Result.success(session.work(block).await()) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { Result.failure(e) }
            busy = false; editor.isEnabled = true; syncScrollBar()
            progress.visibility = View.GONE
            result.fold(onSuccess = done, onFailure = { error(it) })
        }
    }

    private fun show(window: TextWindow, cursor: Long = window.start) {
        windowOffset = window.start
        editor.documentSize = fileSize; editor.bom = session.bom
        editor.lineEnding = session.lineEnding
        editor.show(window, session.charset, cursor)
        updateStatus(); syncScrollBar()
    }
    private fun highlight() {
        highlightJob?.cancel()
        val generation = editor.generation
        val start = editor.windowStart
        val text = editor.windowText
        val name = intent.getStringExtra("name") ?: ""
        highlightJob = lifecycleScope.launch {
            delay(80)
            try {
                while (isActive && editor.generation == generation) {
                    val tokens = session.work { highlight(start, text, name) }.await()
                    if (tokens != null) { editor.applyHighlight(generation, tokens); break }
                    yield()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { android.util.Log.w("LargeEditor", "Window highlighting failed", e) }
        }
    }

    private fun updateLineNumbers() {
        if (lineJob?.isActive == true && lineGeneration == editor.generation) { lineRefresh = true; return }
        lineJob?.cancel()
        if (!session.initialized) return
        val generation = editor.generation; val start = editor.windowStart
        lineGeneration = generation; lineRefresh = false
        lineJob = lifecycleScope.launch {
            try {
                do {
                    lineRefresh = false
                    val location = session.work { lineLocation(start) }.await()
                    editor.applyLineNumbers(generation, location.number, location.startsLine)
                    if (editor.generation != generation || (!location.pending && !lineRefresh)) break
                    delay(16)
                } while (isActive)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { android.util.Log.w("LargeEditor", "Line lookup failed", e) }
        }
    }

    private fun updateStatus() {
        if (!session.initialized) return
        val dirty = uiDirty || pending > 0
        val title = (intent.getStringExtra("name") ?: getString(R.string.large_editor_title)) + if (dirty) " *" else ""
        if (toolbar.title != title) toolbar.title = title
        val label = "${session.charset.name()} · ${Format.size(fileSize)} · ${(editor.scrollFraction * 100).toInt()}%"
        if (status.text.toString() != label) status.text = label
    }
    private fun syncScrollBar() {
        val enabled = !busy && editor.canScrollDocument
        if (fastScroll.isEnabled != enabled) {
            fastScroll.isEnabled = enabled
            if (enabled) fastScroll.poke()
        }
        if (!fastScroll.dragging && seekJob?.isActive != true) fastScroll.fraction = editor.scrollFraction
        updateStatus()
    }
    private fun seekTo(fraction: Float) {
        if (busy || !session.initialized || !editor.finishComposition()) return
        navigationVersion++
        editor.stopScrolling()
        if (editor.scrollWithinDocument(fraction)) return
        seekPending = fraction
        if (seekJob?.isActive == true) return
        seekJob = lifecycleScope.launch {
            try {
                while (seekPending != null && !busy) {
                    val value = seekPending!!; seekPending = null
                    val caret = editor.caretByte
                    val generation = editor.generation
                    val (window, size, at) = session.work {
                        val at = if (value >= 1f) document.size else bom + ((document.size - bom) * value.toDouble()).toLong()
                        Triple(window((at - TextWindow.WINDOW_BYTES / 2).coerceAtLeast(bom.toLong())), document.size, at)
                    }.await()
                    editor.finishComposition()
                    if (!busy && editor.generation == generation) {
                        fileSize = size; windowOffset = window.start
                        editor.documentSize = size
                        editor.navigate(window, session.charset, at.coerceAtMost(size), caret)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error(e) }
            finally { seekJob = null; syncScrollBar() }
        }
    }
    private fun load(at: Long, cursor: Long = at) {
        if (busy || !session.initialized) return
        if (!editor.finishComposition()) return
        run({ window(at) to document.size }) { (window, size) -> fileSize = size; show(window, cursor) }
    }
    private fun history(redo: Boolean) {
        if (busy || seekJob?.isActive == true || !session.initialized) return
        if (!editor.finishComposition()) return
        found = null; searchRange = null
        run({
            if (redo) document.redo() else document.undo()
            val at = windowOffset.coerceAtMost(document.size)
            Triple(window(at), document.size, document.dirty)
        }) { (window, size, dirty) -> fileSize = size; uiDirty = dirty; show(window) }
    }
    private fun save(replace: Boolean) {
        if (busy || saveAs.isSaving || !session.writable) return
        if (!editor.finishComposition()) return
        run({ plan().let { it to prefersReplacement(it) } }) { (plan, replacementCheaper) ->
            if (plan.kind == SaveKind.UNCHANGED && !session.failedInPlace) { uiDirty = false; updateStatus(); return@run }
            val large = plan.writeBytes > 16L * 1024 * 1024 || plan.destructiveBytes > 16L * 1024 * 1024
            if (replace || large || replacementCheaper || session.failedInPlace)
                chooseSave(plan, replace || replacementCheaper || session.failedInPlace)
            else performSave(false)
        }
    }
    private fun chooseSave(plan: SavePlan, replacementOnly: Boolean) {
        val dialog = AlertDialog.Builder(this).setTitle(R.string.viewer_save)
            .setMessage(if (session.selectiveRemote) getString(R.string.large_editor_remote_selective_save,
                    Format.size(plan.writeBytes), Format.size(plan.newSize))
                else if (session.remote) getString(R.string.large_editor_remote_save, Format.size(plan.newSize))
                else getString(R.string.large_editor_save_choice, Format.size(plan.writeBytes),
                    Format.size(plan.destructiveBytes), Format.size(plan.newSize)))
            .setPositiveButton(R.string.large_editor_replace) { _, _ -> performSave(true) }
            .setNegativeButton(android.R.string.cancel, null)
        if (!replacementOnly) dialog.setNeutralButton(R.string.large_editor_in_place) { _, _ -> performSave(false) }
        dialog.show()
    }
    private fun performSave(replacement: Boolean) {
        run({
            if (replacement) saveReplacement() else saveOptimized()
            document.size
        }) { size ->
            fileSize = size; uiDirty = false; updateStatus()
            Toast.makeText(this, R.string.viewer_saved, Toast.LENGTH_SHORT).show()
            session.saveWarning?.let { warning ->
                AlertDialog.Builder(this).setMessage(warning).setPositiveButton(android.R.string.ok, null).show()
            }
        }
    }
    private fun replaceAllDialog() {
        if (busy || !session.writable || !editor.finishComposition()) return
        val selected = editor.selectedBytes
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt(); setPadding(pad, 0, pad, 0)
        }
        val find = EditText(this).apply { filters = arrayOf(android.text.InputFilter.LengthFilter(com.twig.core.edit.BatchReplace.MAX_QUERY_UNITS)); hint = getString(R.string.large_editor_find); maxLines = 4 }
        val replacement = EditText(this).apply { filters = arrayOf(android.text.InputFilter.LengthFilter(com.twig.core.edit.BatchReplace.MAX_QUERY_UNITS)); hint = getString(R.string.large_editor_replacement); maxLines = 4 }
        val modes = Spinner(this).apply {
            adapter = ArrayAdapter(this@LargeEditorActivity, android.R.layout.simple_spinner_dropdown_item,
                arrayOf(getString(R.string.large_editor_literal), getString(R.string.large_editor_regex_lines),
                    getString(R.string.large_editor_regex_range)))
        }
        val selection = CheckBox(this).apply {
            setText(R.string.large_editor_selection_only); isEnabled = selected != null; isChecked = selected != null
        }
        fields.addView(find); fields.addView(replacement); fields.addView(modes); fields.addView(selection)
        fields.addView(TextView(this).apply { setText(R.string.large_editor_replace_help) })
        val dialog = AlertDialog.Builder(this).setTitle(R.string.large_editor_replace_all).setView(ScrollView(this).apply { addView(fields) })
            .setPositiveButton(R.string.large_editor_preview, null).setNegativeButton(android.R.string.cancel, null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val mode = ReplaceMode.entries[modes.selectedItemPosition]
                if (mode == ReplaceMode.LITERAL && find.text.isEmpty()) {
                    find.error = getString(R.string.large_editor_find); return@setOnClickListener
                }
                val range = if (selection.isChecked) selected else null
                val request = ReplaceRequest(find.text.toString(), replacement.text.toString(), mode,
                    range?.first ?: session.bom.toLong(), range?.second ?: Long.MAX_VALUE)
                dialog.dismiss(); prepareReplacement(request)
            }
        }
        dialog.show()
    }
    private fun prepareReplacement(request: ReplaceRequest) {
        if (busy) return
        val active = AtomicBoolean(true)
        val bytes = AtomicLong(request.start); val matches = AtomicLong()
        replacementActive = active
        busy = true; editor.isEnabled = false; fastScroll.isEnabled = false
        highlightJob?.cancel()
        val dialog = AlertDialog.Builder(this).setTitle(R.string.large_editor_replace_all)
            .setMessage(getString(R.string.large_editor_replace_progress, 0L, 0L))
            .setNegativeButton(android.R.string.cancel) { _, _ -> active.set(false); regexProcess?.cancel() }
            .setOnCancelListener { active.set(false); regexProcess?.cancel() }.create()
        replacementDialog = dialog; dialog.show()
        lifecycleScope.launch {
            val ticker = launch {
                while (isActive) {
                    dialog.setMessage(getString(R.string.large_editor_replace_progress, bytes.get(), matches.get()))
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
                    val message = getString(R.string.large_editor_replace_summary, result.count) +
                        result.previews.joinToString(separator = "", prefix = "\n") {
                            "\n@${it.start}: ${it.before.replace("\r", "\\r").replace("\n", "\\n")} → ${it.after.replace("\r", "\\r").replace("\n", "\\n")}"
                        }
                    val preview = AlertDialog.Builder(this@LargeEditorActivity)
                        .setTitle(R.string.large_editor_preview).setMessage(message)
                        .setNegativeButton(android.R.string.cancel, null)
                    if (result.count > 0) preview.setPositiveButton(R.string.large_editor_replace_all) { _, _ ->
                        run({
                            applyReplacement(prepared)
                            Triple(window(windowOffset.coerceAtMost(document.size)), document.size, document.dirty)
                        }) { (window, size, dirty) -> fileSize = size; uiDirty = dirty; show(window) }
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
                busy = false; editor.isEnabled = true; syncScrollBar()
            }
        }
    }

    private fun error(t: Throwable) {
        AlertDialog.Builder(this).setTitle(R.string.large_editor_error)
            .setMessage(t.message ?: t.javaClass.simpleName).setPositiveButton(android.R.string.ok, null).show()
    }
    @Suppress("DEPRECATION") override fun onBackPressed() = close()
    private fun close() {
        if (searchPanel.visibility == View.VISIBLE) { toggleSearch(); return }
        if (busy || saveAs.isSaving) return
        if (!editor.finishComposition()) return
        if (uiDirty || pending > 0) {
            AlertDialog.Builder(this).setMessage(R.string.large_editor_discard)
                .setPositiveButton(R.string.viewer_discard_ok) { _, _ -> finish() }
                .setNegativeButton(android.R.string.cancel, null).show()
        } else finish()
    }
    override fun onDestroy() {
        searchActive?.set(false); searchProcess?.cancel(); searchProcess?.close()
        replacementActive?.set(false); regexProcess?.cancel(); regexProcess?.close()
        replacementDialog?.dismiss(); session.work { discardReplacement() }
        saveAs.destroy(); super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        editor.finishComposition()
        outState.putLong("offset", editor.viewportByte); outState.putLong("caret", editor.caretByte)
        outState.putString("find", findField.text.toString()); outState.putString("replacement", replaceField.text.toString())
        outState.putInt("searchMode", searchMode.ordinal); outState.putBoolean("searchOpen", searchPanel.visibility == View.VISIBLE)
        searchRange?.let { outState.putLong("searchStart", it.first); outState.putLong("searchEnd", it.second) }
        super.onSaveInstanceState(outState)
    }
}
