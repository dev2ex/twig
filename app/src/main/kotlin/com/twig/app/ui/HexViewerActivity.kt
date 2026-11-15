package com.twig.app.ui

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.twig.app.TwigActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.ViewModelProvider
import com.twig.app.ui.largeeditor.LargeEditorSession
import com.twig.core.edit.readFully
import kotlinx.coroutines.CancellationException
import androidx.recyclerview.widget.RecyclerView
import com.twig.app.Format
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.databinding.ActivityHexViewerBinding
import com.twig.core.FsRegistry
import com.twig.core.XFile
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Hex viewer/editor. Uses the shared byte document and backend-aware save engine.
 *
 * The table itself lives in [HexPane] (shared with [HexCompareActivity]); this class owns the
 * toolbar, the search bar, theme picking, pinch zoom and the fast scroll bar. A few design notes:
 *  - **Virtual scrolling**: one RecyclerView item per row, bytes are pulled on demand from [HexEditorSession]'s
 *    chunk cache; when a chunk is missing a placeholder is drawn first, then visible rows refresh once the
 *    chunk arrives. This removes the read-everything cap, so even a 10GB file opens — and at open time only
 *    the title bar's one screen has been read.
 *  - **No horizontal scrolling**: bytes per row is computed from pane width ÷ character width
 *    ([HexPane.computeBpr]), and recomputed whenever font size changes.
 *  - **Search**: text (UTF-8, ASCII case-insensitive) and hex modes both scan the same byte stream, and hits
 *    are highlighted in both the hex and char columns simultaneously — through [HexPane.hits], the same hook
 *    the compare page feeds byte differences into.
 *  - The colour scheme is shared with the text viewer's [CodeHighlighter.THEMES], switchable from the menu;
 *    font size is adjustable via two-finger pinch and stored in [Prefs.hexTextSize].
 */
class HexViewerActivity : TwigActivity() {

    private lateinit var b: ActivityHexViewerBinding
    private lateinit var file: XFile
    private lateinit var pane: HexPane
    private lateinit var selection: HexSelection

    private val session by lazy { ViewModelProvider(this)[HexEditorSession::class.java] }
    private val saveAs by lazy { SaveAsDialog(this) }
    private var busy = false
    private var ready = false
    private var watcher: Job? = null
    private var conflictPrompt = false
    private var editDialog: AlertDialog? = null
    private lateinit var replaceControls: HexReplaceController
    private var searchRevision = -1L
    private var conflictDialog: AlertDialog? = null
    private var gotoDialog: AlertDialog? = null
    private var gotoMenuItem: MenuItem? = null
    private val boundaryMenuItems = mutableListOf<MenuItem>()
    private val documentItems = ArrayList<MenuItem>()
    private var pendingRelayout = false

    // search
    private var hexMode = false
    private var matches: List<Long> = emptyList()
    private var patLen = 0
    private var cur = -1
    private var searchJob: Job? = null
    private var searchMenuItem: MenuItem? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityHexViewerBinding.inflate(layoutInflater)
        setContentView(b.root)

        val scheme = intent.getStringExtra(EXTRA_SCHEME) ?: return finish()
        val path = intent.getStringExtra(EXTRA_PATH) ?: return finish()
        val name = intent.getStringExtra(EXTRA_NAME) ?: path

        b.toolbar.title = name
        b.toolbar.overflowIcon = androidx.appcompat.content.res.AppCompatResources
            .getDrawable(this, R.drawable.ic_more_vert)?.mutate()?.apply {
                setTint(android.graphics.Color.WHITE)
            }
        b.toolbar.setNavigationOnClickListener { handleBack() }
        @Suppress("DEPRECATION") setTaskDescription(ActivityManager.TaskDescription(name))
        saveAs // Register the destination picker before STARTED.
        buildMenu()

        pane = HexPane(b.list, lifecycleScope, b.hexRuler).apply {
            setTextSize(Prefs.hexTextSize(this@HexViewerActivity))
            hits = { off, len -> hitsIn(off, len) }
            onRowLongClick = { pos ->
                if (session.writable && !session.sourceConflict) editRange(pos.toLong() * bpr, minOf(bpr.toLong(), size - pos.toLong() * bpr))
                else copyRow(pos)
            }
            onReadError = { operationError(it) }
        }
        applyTheme()
        wirePinchZoom()
        wireFastScroll()
        selection = HexSelection(this, b.list, pane,
            available = { ready && !busy && !saveAs.isSaving && !session.sourceConflict },
            editable = { session.writable && !session.sourceConflict },
            copy = { start, end, hex -> copySelection(start, end, hex) },
            edit = { start, end, hex -> editRange(start, end - start, textMode = !hex) },
            changed = { syncBar() })
        wireSearchBar()
        // Width changed (rotation / split-screen) requires recomputing bytes-per-row; the case where the file is read
        // first and the view hasn't measured its width yet is also caught here ([pendingRelayout]).
        // ★ Must post before computing: this callback fires during layout traversal; calling notifyDataSetChanged
        // here would trigger "requestLayout during layout", and the update for this frame is just dropped by the system.
        b.list.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ ->
            if (r - l != or - ol || pendingRelayout) {
                pendingRelayout = false
                b.list.post { relayout(force = true) }
            }
        }

        file = XFile(scheme = scheme, path = path, isDir = false, displayName = name)
        if (!session.sourceReady) {
            session.viewport = intent.getLongExtra("offset", 0)
        }
        open(intent.getLongExtra(EXTRA_SIZE, 0L), savedInstanceState)
    }

    override fun onDestroy() {
        if (::selection.isInitialized) selection.destroy()
        if (::replaceControls.isInitialized) replaceControls.destroy()
        editDialog?.dismiss(); conflictDialog?.dismiss(); gotoDialog?.dismiss(); saveAs.destroy()
        pane.close(closeSource = false)
        super.onDestroy()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() = handleBack()

    private fun handleBack() {
        if (pane.selection != null) { selection.clear(); return }
        if (b.searchBar.visibility == View.VISIBLE) { toggleSearch(false); return }
        if (busy || saveAs.isSaving) return
        if (ready && session.document.dirty) AlertDialog.Builder(this@HexViewerActivity).setMessage(R.string.large_editor_discard)
            .setPositiveButton(R.string.viewer_discard_ok) { _, _ -> finish() }
            .setNegativeButton(android.R.string.cancel, null).show()
        else finish()
    }

    private fun buildMenu() {
        fun action(title: Int, id: Int = 0, callback: () -> Unit): MenuItem =
            b.toolbar.menu.add(0, id, 0, title).apply {
                setOnMenuItemClickListener { if (!busy) callback(); true }
                documentItems.add(this)
            }
        action(R.string.viewer_save, R.id.viewer_save) { saveDocument(false) }.apply {
            setIcon(R.drawable.ic_save)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        searchMenuItem = b.toolbar.menu.add(R.string.viewer_search).apply {
            setIcon(R.drawable.ic_search)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { toggleSearch(true); true }
        }
        gotoMenuItem = b.toolbar.menu.add(R.string.hex_goto_address).apply {
            isEnabled = false
            setOnMenuItemClickListener { goToAddress(); true }
        }
        for ((title, end) in listOf(R.string.large_editor_start to false, R.string.large_editor_end to true)) {
            boundaryMenuItems += b.toolbar.menu.add(title).apply {
                isEnabled = false
                setOnMenuItemClickListener { jumpToBoundary(end); true }
            }
        }
        action(R.string.hex_append) { editRange(pane.size, 0) }
        action(R.string.large_editor_replace) { saveDocument(true) }
        action(R.string.save_as) { offerCopy(false) }
        action(R.string.large_editor_undo) { history(false) }
        action(R.string.large_editor_redo) { history(true) }
        action(R.string.editor_backup) { offerCopy(true) }
        b.toolbar.menu.add(R.string.viewer_text_bigger).setOnMenuItemClickListener {
            applyTextSize(pane.textSp + 1f, persist = true); true
        }
        b.toolbar.menu.add(R.string.viewer_text_smaller).setOnMenuItemClickListener {
            applyTextSize(pane.textSp - 1f, persist = true); true
        }
        b.toolbar.menu.add(R.string.viewer_theme).setOnMenuItemClickListener { pickTheme(); true }
    }

    // ---- load ----

    private fun open(@Suppress("UNUSED_PARAMETER") declaredSize: Long, saved: Bundle?) {
        operation({
            openBytes(file)
            if (!hasDisplay()) refreshDisplay()
        }) {
            ready = true
            pane.readsPaused = session.sourceConflict
            pane.open(session.displaySource())
            relayout(force = true)
            b.list.post {
                pane.scrollToOffset(session.viewport); syncBar()
                if (saved != null) selection.restore(saved.getLong("selectionStart", -1),
                    saved.getLong("selectionEnd", -1), saved.getBoolean("selectionHex", true))
            }
            updateEditorUi()
            if (session.sourceConflict) showConflict()
        }
    }

    private fun <T> operation(block: HexEditorSession.() -> T, done: (T) -> Unit) {
        if (busy) return
        searchJob?.cancel(); b.searchCount.text = ""
        busy = true; b.loading.visibility = View.VISIBLE; updateEditorUi()
        lifecycleScope.launch {
            try {
                val value = session.work { session.block() }.await()
                busy = false; done(value)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { busy = false; operationError(e) }
            finally { busy = false; b.loading.visibility = View.GONE; updateEditorUi() }
        }
    }
    private fun updateEditorUi() {
        if (!::pane.isInitialized) return
        gotoMenuItem?.isEnabled = ready && !busy && !saveAs.isSaving && !session.sourceConflict && pane.size > 0
        for (item in boundaryMenuItems) item.isEnabled = gotoMenuItem?.isEnabled == true
        if (::selection.isInitialized) selection.refreshActions()
        for (item in documentItems) {
            item.isVisible = ready && (session.writable || item.title == getString(R.string.save_as) || item.title == getString(R.string.editor_backup))
            item.isEnabled = !busy && !saveAs.isSaving && (!session.sourceConflict || item.title == getString(R.string.save_as))
            if (item.itemId == R.id.viewer_save) {
                item.isVisible = item.isVisible && session.document.dirty
            }
        }
        pane.onByteClick = if (ready && session.writable && !session.sourceConflict) { at, hex ->
            val count = minOf(24L, pane.size)
            val start = (at - 12).coerceIn(0, pane.size - count)
            editRange(start, count, at, textMode = !hex)
        } else null
        b.hexReplaceRow.visibility = if (ready && session.writable) View.VISIBLE else View.GONE
        val searchEnabled = ready && !busy && !saveAs.isSaving && !session.sourceConflict
        b.searchInput.isEnabled = searchEnabled
        b.searchMode.isEnabled = searchEnabled
        b.searchPrev.isEnabled = searchEnabled
        b.searchNext.isEnabled = searchEnabled
        b.hexReplaceValue.isEnabled = searchEnabled
        b.hexReplaceOne.isEnabled = searchEnabled
        b.hexReplaceAll.isEnabled = searchEnabled
        if (ready) {
            b.toolbar.title = (if (session.document.dirty) "* " else "") + session.currentFile().name
            b.toolbar.subtitle = Format.size(session.document.size)
        }
    }
    private fun jumpToBoundary(end: Boolean) {
        if (!ready || busy || saveAs.isSaving || session.sourceConflict || pane.size == 0L) return
        val at = if (end) pane.size - 1 else 0L
        searchJob?.cancel(); b.searchCount.text = ""
        b.list.stopScroll()
        selection.clear()
        pane.scrollToOffset(at)
        session.viewport = at
        b.list.post { syncBar() }
    }

    private fun goToAddress() {
        if (!ready || busy || saveAs.isSaving || session.sourceConflict || pane.size == 0L) return
        if (gotoDialog?.isShowing == true) return
        val form = layoutInflater.inflate(R.layout.dialog_hex_goto, null)
        val address = form.findViewById<android.widget.EditText>(R.id.hex_goto_address)
        val choices = form.findViewById<android.widget.RadioGroup>(R.id.hex_goto_radix)
        var radix = 16
        fun parse(): Long? {
            val raw = address.text.toString().trim()
            val digits = if (radix == 16 && raw.startsWith("0x", ignoreCase = true)) raw.drop(2) else raw
            if (digits.isEmpty() || digits.any { Character.digit(it, radix) < 0 }) return null
            return digits.toLongOrNull(radix)
        }
        address.setText(pane.topOffset().toString(16).uppercase(Locale.ROOT))
        address.doAfterTextChanged { address.error = null }
        choices.setOnCheckedChangeListener { _, checked ->
            val value = parse()
            radix = if (checked == R.id.hex_goto_dec) 10 else 16
            address.inputType = if (radix == 10) android.text.InputType.TYPE_CLASS_NUMBER
                else android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                    android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            if (value != null) address.setText(value.toString(radix).uppercase(Locale.ROOT))
            address.setSelection(address.length())
            address.error = null
        }
        val dialog = AlertDialog.Builder(this).setTitle(R.string.hex_goto_address).setView(form)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null).create()
        gotoDialog = dialog
        dialog.setOnDismissListener { gotoDialog = null }
        dialog.showNameInput(address)
        fun submit() {
            if (!ready || busy || saveAs.isSaving || session.sourceConflict) return
            val at = parse()
            if (at == null || at < 0 || at >= pane.size) {
                val max = (pane.size - 1).toString(radix).uppercase(Locale.ROOT)
                address.error = getString(R.string.hex_address_invalid, max)
                return
            }
            searchJob?.cancel(); b.searchCount.text = ""
            b.list.stopScroll()
            selection.clear()
            pane.scrollToOffset(at)
            session.viewport = at
            selection.restore(at, at + 1, true)
            b.list.post { syncBar() }
            dialog.dismiss()
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { submit() }
        address.setOnEditorActionListener { _, action, _ ->
            if (action == android.view.inputmethod.EditorInfo.IME_ACTION_GO) { submit(); true } else false
        }
    }

    private fun refreshDocument(at: Long = pane.topOffset()) {
        selection.clear()
        file = session.currentFile()
        intent.putExtra(EXTRA_SCHEME, file.scheme).putExtra(EXTRA_PATH, file.path).putExtra(EXTRA_NAME, file.name)
        matches = emptyList(); cur = -1; b.searchCount.text = ""
        pane.readsPaused = session.sourceConflict
        pane.open(session.displaySource()); relayout(force = true)
        b.list.post { pane.scrollToOffset(at.coerceIn(0, pane.size)); pane.refreshVisible(); syncBar() }
        updateEditorUi()
    }
    private fun editRange(at: Long, delete: Long, caretAt: Long? = null, textMode: Boolean = false) {
        if (busy || !ready || session.sourceConflict || !session.writable) return
        operation({ document.revision to document.snapshot() }) { (revision, snapshot) ->
            val editor = HexEditDialog(this, lifecycleScope, snapshot.size, at, delete,
                initialByte = caretAt?.let { (it - at).toInt() } ?: 0,
                initialTextMode = textMode,
                read = { start, count -> session.work {
                    check(document.revision == revision) { getString(R.string.editor_selection_changed) }
                    readBytes(snapshot, start, count)
                }.await() },
                failure = { operationError(it) },
                apply = { start, remove, bytes ->
                    operation({
                        check(document.revision == revision) { getString(R.string.editor_selection_changed) }
                        replaceBytes(start, remove, bytes); refreshDisplay()
                    }) { refreshDocument(start) }
                })
            editDialog = editor.dialog
            editor.show()
        }
    }
    private fun history(redo: Boolean) {
        if (!ready || session.sourceConflict) return
        operation({ verifySource(); if (redo) document.redo() else document.undo(); refreshDisplay() }) { refreshDocument() }
    }
    private fun saveDocument(forceReplacement: Boolean) {
        if (!ready || !session.writable || !session.document.dirty || saveAs.isSaving) return
        operation({ val result = plan(); result to prefersReplacement(result) }) { (plan, cheaper) ->
            val large = plan.writeBytes > 16L * 1024 * 1024 || plan.destructiveBytes > 16L * 1024 * 1024
            if (forceReplacement || large || cheaper || session.failedInPlace) {
                val message = if (session.selectiveRemote) getString(R.string.large_editor_remote_selective_save,
                    Format.size(plan.writeBytes), Format.size(plan.newSize))
                else if (session.remote) getString(R.string.large_editor_remote_save, Format.size(plan.newSize))
                else getString(R.string.large_editor_save_choice, Format.size(plan.writeBytes),
                    Format.size(plan.destructiveBytes), Format.size(plan.newSize))
                val choice = AlertDialog.Builder(this@HexViewerActivity).setTitle(R.string.viewer_save).setMessage(message)
                    .setPositiveButton(R.string.large_editor_replace) { _, _ -> performSave(true) }
                    .setNegativeButton(android.R.string.cancel, null)
                if (!forceReplacement && !cheaper && !session.failedInPlace)
                    choice.setNeutralButton(R.string.large_editor_in_place) { _, _ -> performSave(false) }
                choice.show()
            } else performSave(false)
        }
    }
    private fun performSave(replacement: Boolean) {
        operation({ if (replacement) saveReplacement() else saveOptimized(); refreshDisplay() }) {
            pane.open(session.displaySource()); pane.refreshVisible()
            updateEditorUi(); toast(getString(R.string.viewer_saved))
            session.saveWarning?.let { warning -> AlertDialog.Builder(this@HexViewerActivity).setMessage(warning).setPositiveButton(android.R.string.ok, null).show() }
        }
    }
    private fun offerCopy(backup: Boolean) {
        if (!ready || saveAs.isSaving) return
        operation({ (if (backup) backupSnapshot() else exportSnapshot()) to document.snapshot() }) { (snapshot, content) ->
            saveAs.offer(file.name + if (backup) ".backup" else "", snapshot.size, { offset, count ->
                session.work { ByteArray(count).also { snapshot.readFully(offset, it) } }.await()
            }) { saved ->
                if (!backup) lifecycleScope.launch {
                    while (busy) delay(16)
                    operation({ adoptSaved(saved.file, saved.directory, snapshot, content = content); refreshDisplay() }) { refreshDocument() }
                }
            }
        }
    }
    private fun reloadSource() {
        val next = Intent(this, HexViewerActivity::class.java).putExtra(EXTRA_SCHEME, file.scheme)
            .putExtra(EXTRA_PATH, file.path).putExtra(EXTRA_NAME, file.name)
            .putExtra("offset", pane.topOffset())
        startActivity(next); finish()
    }
    private fun operationError(error: Throwable) {
        android.util.Log.w("HexEditor", "Hex editor operation failed", error)
        if (error is LargeEditorSession.SourceChanged && session.initialized) { showConflict(); return }
        if (!ready) { showFatal(error); return }
        AlertDialog.Builder(this@HexViewerActivity).setTitle(R.string.large_editor_error).setMessage(error.message)
            .setPositiveButton(android.R.string.ok, null).show()
    }
    private fun showConflict() {
        if (conflictPrompt || !session.initialized) return
        selection.clear()
        conflictPrompt = true; pane.readsPaused = true; pane.onByteClick = null; editDialog?.dismiss(); gotoDialog?.dismiss()
        lifecycleScope.launch {
            while (busy) delay(16)
            operation({ completeVersionAvailable() to document.dirty }) { (complete, dirty) ->
                if (!dirty) { reloadSource(); return@operation }
                val actions = mutableListOf<Pair<Int, () -> Unit>>()
                actions.add(R.string.editor_reload_discard to { reloadSource() })
                if (complete) {
                    actions.add(R.string.save_as to { offerCopy(false) })
                    if (session.writable && !session.failedInPlace) actions.add(R.string.editor_overwrite_external to {
                        operation({ externalVersion() }) { version ->
                            AlertDialog.Builder(this@HexViewerActivity).setTitle(R.string.editor_overwrite_external).setMessage(R.string.editor_overwrite_warning)
                                .setPositiveButton(R.string.editor_overwrite_external) { _, _ ->
                                    operation({ overwriteExternal(version); refreshDisplay() }) { refreshDocument() }
                                }.setNegativeButton(android.R.string.cancel, null).show()
                        }
                    })
                }
                actions.add(R.string.editor_export_recovery to {
                    saveAs.offerStream(file.name + ".twig-recovery.zip", null, { output, _ -> session.exportRecovery(output) })
                })
                conflictDialog = AlertDialog.Builder(this@HexViewerActivity).setTitle(R.string.editor_conflict_actions)
                    .setItems(actions.map { getString(it.first) }.toTypedArray()) { _, index -> actions[index].second() }
                    .setView(android.widget.TextView(this@HexViewerActivity).apply {
                        setPadding(24, 12, 24, 12)
                        setText(if (complete) R.string.editor_conflict_complete else R.string.editor_conflict_incomplete)
                    })
                    .setNegativeButton(android.R.string.cancel, null).create()
                conflictDialog!!.setOnDismissListener { conflictPrompt = false }
                conflictDialog!!.show()
            }
        }
    }
    private fun checkSource() {
        if (!ready || busy || saveAs.isSaving || session.sourceConflict) return
        lifecycleScope.launch {
            try { session.work { verifySource() }.await() }
            catch (e: LargeEditorSession.SourceChanged) { operationError(e) }
            catch (_: Exception) { /* Keep the current view during a transient availability failure. */ }
        }
    }
    override fun onResume() {
        super.onResume()
        watcher = lifecycleScope.launch {
            checkSource()
            while (true) { delay(2000); if (ready && file.scheme == "file") checkSource() }
        }
    }
    override fun onPause() {
        watcher?.cancel()
        if (::selection.isInitialized) selection.cancelGesture()
        if (ready) session.viewport = pane.topOffset()
        super.onPause()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        if (ready) session.viewport = pane.topOffset()
        pane.selection?.let { (start, end) ->
            outState.putLong("selectionStart", start); outState.putLong("selectionEnd", end)
            outState.putBoolean("selectionHex", selection.isHexColumn)
        }
        super.onSaveInstanceState(outState)
    }

    private fun showFatal(e: Throwable) {
        AlertDialog.Builder(this@HexViewerActivity)
            .setMessage(getString(R.string.viewer_load_failed, e.message ?: ""))
            .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
            .setOnDismissListener { finish() }
            .show()
    }

    // ---- layout: bytes per row ----

    private fun relayout(force: Boolean) {
        if (pane.src == null) return
        val digits = HexLayout.offsetDigits(pane.size)
        val newBpr = pane.computeBpr(digits)
        if (newBpr == 0) {
            // Width not measured yet (the file read finished before the first layout). **Don't post a retry yourself** —
            // that creates an endlessly spinning chain of messages; just flag it and wait for the layout callback to call us.
            pendingRelayout = true
            return
        }
        if (pane.applyLayout(newBpr, digits, force)) b.list.post { syncBar() }
    }

    private fun applyTextSize(sp: Float, persist: Boolean) {
        // Quantize to 0.5sp: pinch gestures come every frame, so without quantization we'd relayout the whole table every frame
        val v = (sp.coerceIn(MIN_SP, MAX_SP) * 2).roundToInt() / 2f
        if (pane.setTextSize(v)) relayout(force = true)
        if (persist) Prefs.setHexTextSize(this, pane.textSp)
    }

    private fun wirePinchZoom() {
        val detector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(d: ScaleGestureDetector): Boolean {
                    applyTextSize(pane.textSp * d.scaleFactor, persist = false)
                    return true
                }

                override fun onScaleEnd(d: ScaleGestureDetector) {
                    Prefs.setHexTextSize(this@HexViewerActivity, pane.textSp)
                }
            },
        )
        b.list.addOnItemTouchListener(object : RecyclerView.OnItemTouchListener {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                if (e.pointerCount >= 2 && ::selection.isInitialized) selection.cancelGesture()
                detector.onTouchEvent(e)
                return e.pointerCount >= 2 || detector.isInProgress
            }

            override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
                detector.onTouchEvent(e)
            }

            override fun onRequestDisallowInterceptTouchEvent(disallow: Boolean) = Unit
        })
    }

    // ---- fast scroll bar ----

    private fun wireFastScroll() {
        b.fastscroll.onDrag = { f, ended ->
            if (pane.rowCount > 1) {
                val row = (maxFirstRow() * f).roundToInt().coerceIn(0, pane.rowCount - 1)
                pane.scrollToRow(row)
                showDragHint(row.toLong() * pane.bpr, !ended)
            }
        }
        b.list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, state: Int) {
                if (state == RecyclerView.SCROLL_STATE_DRAGGING) { searchJob?.cancel(); b.searchCount.text = "" }
            }
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (!b.fastscroll.dragging) syncBar()
            }
        })
    }

    /**
     * First-row index corresponding to thumb fraction 1.0 — it's "total rows - one screen of rows", not "total rows".
     * If you used total rows as the denominator, dragging to the bottom only gets you to the second-to-last screen,
     * and the very last screen would never be reachable.
     */
    private fun maxFirstRow(): Int {
        val first = pane.firstVisibleRow()
        val last = pane.lastVisibleRow()
        val onScreen = if (first in 0..last) last - first + 1 else 1
        return (pane.rowCount - onScreen).coerceAtLeast(1)
    }

    private fun syncBar() {
        val first = pane.firstVisibleRow()
        val last = pane.lastVisibleRow()
        val onScreen = if (first in 0..last) last - first + 1 else 0
        b.fastscroll.isEnabled = pane.selection == null && pane.rowCount > onScreen && pane.rowCount > 1
        b.fastscroll.invalidate()
        if (first >= 0 && pane.rowCount > 1) b.fastscroll.fraction = first.toFloat() / maxFirstRow()
    }

    private fun showDragHint(off: Long, show: Boolean) {
        b.dragHint.visibility = if (show) View.VISIBLE else View.GONE
        if (show) b.dragHint.text = String.format(Locale.US, "%0${pane.offDigits}X", off)
    }

    // ---- search ----

    private fun wireSearchBar() {
        syncSearchMode()
        b.searchMode.setOnClickListener {
            hexMode = !hexMode
            syncSearchMode()
            runSearch(jumpFirst = true)
        }
        b.searchInput.doAfterTextChanged { runSearch(jumpFirst = true) }
        b.searchInput.setOnEditorActionListener { _, _, _ -> move(1); true }
        b.searchPrev.setOnClickListener { move(-1) }
        b.searchNext.setOnClickListener { move(1) }
        b.searchClose.setOnClickListener { toggleSearch(false) }
        replaceControls = HexReplaceController(this, session, b.searchInput, b.hexReplaceValue,
            b.hexReplaceOne, b.hexReplaceAll, hexMode = { hexMode },
            current = { matches.getOrNull(cur)?.let { HexEditorSession.ByteMatch(searchRevision, it) } },
            findNext = { move(1) }, offset = { pane.topOffset() },
            busy = { value ->
                if (value) searchJob?.cancel()
                busy = value; updateEditorUi()
            },
            changed = { at, next, count ->
                refreshDocument(at)
                Toast.makeText(this, getString(R.string.hex_replace_done, count), Toast.LENGTH_SHORT).show()
                runSearch(jumpFirst = true, fromOverride = next)
            }, failure = { operationError(it) })
    }

    private fun syncSearchMode() {
        b.searchMode.setText(if (hexMode) R.string.hex_search_hex else R.string.hex_search_text)
        b.hexReplaceValue.hint = getString(if (hexMode) R.string.hex_replace_value else R.string.large_editor_replacement)
        b.searchInput.hint = getString(
            if (hexMode) R.string.hex_search_hint_hex else R.string.hex_search_hint_text,
        )
    }

    private fun toggleSearch(show: Boolean) {
        b.searchBar.visibility = if (show) View.VISIBLE else View.GONE
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (show) {
            b.searchInput.requestFocus()
            imm.showSoftInput(b.searchInput, 0)
        } else {
            imm.hideSoftInputFromWindow(b.searchInput.windowToken, 0)
            b.searchInput.setText("") // also clears hit highlights as a bonus
        }
    }

    private fun runSearch(jumpFirst: Boolean, fromOverride: Long? = null) {
        searchJob?.cancel()
        val q = b.searchInput.text.toString()
        val pat = try {
            (if (hexMode) HexEditorSession.parseBytes(q) else q.toByteArray(Charsets.UTF_8))
                .also { b.searchInput.error = null }
        } catch (e: IllegalArgumentException) {
            b.searchInput.error = e.message
            byteArrayOf()
        }
        matches = emptyList()
        cur = -1
        patLen = pat.size
        if (pat.isEmpty() || !ready || busy || session.sourceConflict) {
            b.searchCount.text = ""
            pane.refreshVisible()
            return
        }
        b.searchCount.text = "…"
        pane.refreshVisible()
        val from = fromOverride ?: pane.topOffset()
        val fold = !hexMode
        searchJob = lifecycleScope.launch {
            delay(SEARCH_DEBOUNCE) // don't re-scan the whole file on every keystroke during typing
            val job = coroutineContext[Job]!!
            val revision = session.document.revision
            val found = try { session.work { searchBytes(pat, fold, MAX_MATCHES) { job.isActive } }.await() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { operationError(e); b.searchCount.text = ""; return@launch }
            if (session.document.revision != revision) return@launch
            matches = found
            searchRevision = revision
            patLen = pat.size
            if (found.isEmpty()) {
                b.searchCount.text = "0"
                pane.refreshVisible()
            } else if (jumpFirst) {
                // Find the nearest hit at or after the current screen position, instead of always jumping back to the file start
                val i = found.indexOfFirst { it >= from }
                jumpTo(if (i >= 0) i else 0)
            } else {
                b.searchCount.text = "${matches.size}"
                pane.refreshVisible()
            }
        }
    }

    private fun move(delta: Int) {
        if (matches.isEmpty()) return
        jumpTo((cur + delta + matches.size) % matches.size)
    }

    private fun jumpTo(index: Int) {
        cur = index
        val off = matches[index]
        b.searchCount.text = "${index + 1}/${matches.size}"
        pane.scrollToOffset(off, b.list.height / 3)
        b.list.post {
            pane.refreshVisible()
            syncBar()
        }
    }

    /** Hit ranges within a row; [HexHit.current] flags the one navigation is sitting on. */
    private fun hitsIn(off: Long, len: Int): List<HexHit> {
        if (matches.isEmpty() || patLen <= 0) return emptyList()
        val out = ArrayList<HexHit>(2)
        // First hit that could intersect this row: its end position must cross the row start, i.e. m > off - patLen
        var i = matches.binarySearch { m -> if (m <= off - patLen) -1 else 1 }
        if (i < 0) i = -i - 1
        while (i < matches.size && matches[i] < off + len) {
            val s = maxOf(0L, matches[i] - off).toInt()
            val e = minOf(len.toLong(), matches[i] + patLen - off).toInt()
            if (e > s) out.add(HexHit(s, e, i == cur))
            i++
        }
        return out
    }

    // ---- theme ----

    private fun theme(): CodeHighlighter.Theme =
        CodeColorTheme.resolve(this)

    private fun applyTheme() {
        pane.theme = theme()
        b.list.setBackgroundColor(theme().bg)
        NavBarTint.apply(this, theme().bg) // navigation bar matches the body area
    }

    private fun pickTheme() {
        CodeColorTheme.pick(this) {
            applyTheme()
            pane.refreshAll()
        }
    }

    private fun copyRow(pos: Int) {
        val line = pane.rowText(pos) ?: return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("hex", line))
        toast(getString(R.string.info_copied))
    }

    private fun copySelection(start: Long, end: Long, hex: Boolean) {
        val count = end - start
        val characters = if (hex) count * 3 - 1 else count
        if (characters > 256 * 1024) { toast(getString(R.string.editor_clipboard_limit)); return }
        operation({
            val bytes = readBytes(document.snapshot(), start, count.toInt())
            if (hex) buildString(bytes.size * 3) {
                val digits = "0123456789ABCDEF"
                for ((index, byte) in bytes.withIndex()) {
                    if (index > 0) append(' ')
                    val value = byte.toInt() and 255
                    append(digits[value ushr 4]); append(digits[value and 15])
                }
            } else buildString(bytes.size) {
                for (byte in bytes) {
                    val value = byte.toInt() and 255
                    append(if (value in 0x20..0x7E) value.toChar() else '.')
                }
            }
        }) { text ->
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText(if (hex) "hex" else "text", text))
            toast(getString(R.string.info_copied))
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val EXTRA_SCHEME = "scheme"
        private const val EXTRA_PATH = "path"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_SIZE = "size"
        private const val MIN_SP = 7f
        private const val MAX_SP = 28f
        private const val MAX_MATCHES = 2000
        private const val SEARCH_DEBOUNCE = 250L

        fun start(context: Context, file: XFile) {
            context.startActivity(
                Intent(context, HexViewerActivity::class.java).apply {
                    putExtra(EXTRA_SCHEME, file.scheme)
                    putExtra(EXTRA_PATH, file.path)
                    putExtra(EXTRA_NAME, file.name)
                    putExtra(EXTRA_SIZE, file.size)
                },
            )
        }
    }
}
