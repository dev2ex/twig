package com.twig.app.ui.largeeditor

import android.content.Intent
import android.os.Bundle
import android.view.View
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
    private lateinit var seek: SeekBar
    private lateinit var progress: ProgressBar
    private lateinit var controls: LinearLayout
    private var busy = false
    private var pending = 0
    private var uiDirty = false
    private var windowOffset = 0L
    private var fileSize = 0L
    private var navigated = 0L
    private var rolling = false
    private var highlightJob: Job? = null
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
        status = TextView(this).apply { setPadding(12, 4, 12, 4); text = getString(R.string.large_editor_loading) }
        root.addView(status, LinearLayout.LayoutParams(-1, -2))
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true }
        root.addView(progress, LinearLayout.LayoutParams(-1, 4))
        editor = LargeTextView(this)
        root.addView(editor, LinearLayout.LayoutParams(-1, 0, 1f))
        seek = SeekBar(this).apply { max = 10000 }
        root.addView(seek, LinearLayout.LayoutParams(-1, -2))
        controls = LinearLayout(this)
        fun button(label: Int, block: () -> Unit) {
            controls.addView(Button(this).apply { setText(label); setOnClickListener { block() } }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        button(R.string.large_editor_previous) { load((windowOffset - TextWindow.WINDOW_BYTES).coerceAtLeast(0)) }
        button(R.string.large_editor_next) { load(editor.windowEnd) }
        button(R.string.viewer_save) { save(false) }
        root.addView(controls)
        setContentView(root)
        // Register the picker before STARTED, including after Activity recreation.
        saveAs
        toolbar.menu.add(R.string.large_editor_replace_all).setOnMenuItemClickListener { replaceAllDialog(); true }
        toolbar.menu.add(R.string.large_editor_undo).setOnMenuItemClickListener { history(false); true }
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
        toolbar.menu.add(R.string.large_editor_help).setOnMenuItemClickListener {
            AlertDialog.Builder(this).setTitle(R.string.large_editor_title).setMessage(R.string.large_editor_help_text)
                .setPositiveButton(android.R.string.ok, null).show()
            true
        }
        toolbar.menu.add(R.string.viewer_wrap).apply {
            isCheckable = true; isChecked = true
            setOnMenuItemClickListener { isChecked = !isChecked; editor.wrap = isChecked; true }
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, position: Int, fromUser: Boolean) {
                if (fromUser) navigated = (fileSize * (position / 10000.0)).toLong().coerceIn(0, fileSize)
            }
            override fun onStartTrackingTouch(bar: SeekBar?) { editor.finishComposition() }
            override fun onStopTrackingTouch(bar: SeekBar?) { load(navigated) }
        })
        editor.onDelta = { start, end, text ->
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
        editor.onTextReady = { highlight() }
        editor.onRevealCaret = { caret -> load((caret - TextWindow.WINDOW_BYTES / 2).coerceAtLeast(0), caret) }
        editor.onWindowRequest = { at, generation ->
            if (!busy && !rolling) {
                rolling = true
                lifecycleScope.launch {
                    try {
                        val window = session.work { window(at) }.await()
                        if (!busy && editor.roll(window, session.charset, generation)) {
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
        }
    }

    private fun <T> run(block: LargeEditorSession.() -> T, done: (T) -> Unit) {
        if (busy) return
        busy = true; editor.isEnabled = false; seek.isEnabled = false
        for (i in 0 until controls.childCount) controls.getChildAt(i).isEnabled = false
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val result = try { Result.success(session.work(block).await()) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { Result.failure(e) }
            busy = false; editor.isEnabled = true; seek.isEnabled = true
            for (i in 0 until controls.childCount) controls.getChildAt(i).isEnabled = true
            progress.visibility = View.GONE
            result.fold(onSuccess = done, onFailure = { error(it) })
        }
    }

    private fun show(window: TextWindow, cursor: Long = window.start) {
        windowOffset = window.start
        editor.documentSize = fileSize; editor.bom = session.bom
        editor.lineEnding = session.lineEnding
        editor.show(window, session.charset, cursor)
        seek.progress = if (fileSize == 0L) 0 else (window.start.toDouble() / fileSize * seek.max).toInt()
        updateStatus()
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

    private fun updateStatus() {
        status.text = getString(R.string.large_editor_status, windowOffset, editor.windowEnd, fileSize, session.charset.name()) +
            if (uiDirty || pending > 0) " *" else ""
    }
    private fun load(at: Long, cursor: Long = at) {
        if (busy || !session.initialized) return
        if (!editor.finishComposition()) return
        run({ window(at) to document.size }) { (window, size) -> fileSize = size; show(window, cursor) }
    }
    private fun history(redo: Boolean) {
        if (busy || !session.initialized) return
        if (!editor.finishComposition()) return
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
        busy = true; editor.isEnabled = false; seek.isEnabled = false
        for (i in 0 until controls.childCount) controls.getChildAt(i).isEnabled = false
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
                busy = false; editor.isEnabled = true; seek.isEnabled = true
                for (i in 0 until controls.childCount) controls.getChildAt(i).isEnabled = true
            }
        }
    }

    private fun error(t: Throwable) {
        AlertDialog.Builder(this).setTitle(R.string.large_editor_error)
            .setMessage(t.message ?: t.javaClass.simpleName).setPositiveButton(android.R.string.ok, null).show()
    }
    @Suppress("DEPRECATION") override fun onBackPressed() = close()
    private fun close() {
        if (busy || saveAs.isSaving) return
        if (!editor.finishComposition()) return
        if (uiDirty || pending > 0) {
            AlertDialog.Builder(this).setMessage(R.string.large_editor_discard)
                .setPositiveButton(R.string.viewer_discard_ok) { _, _ -> finish() }
                .setNegativeButton(android.R.string.cancel, null).show()
        } else finish()
    }
    override fun onDestroy() {
        replacementActive?.set(false); regexProcess?.cancel(); regexProcess?.close()
        replacementDialog?.dismiss(); session.work { discardReplacement() }
        saveAs.destroy(); super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        editor.finishComposition()
        outState.putLong("offset", editor.viewportByte); outState.putLong("caret", editor.caretByte)
        super.onSaveInstanceState(outState)
    }
}
