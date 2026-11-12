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
import com.twig.app.TwigActivity
import com.twig.core.XFile
import com.twig.core.edit.SaveKind
import com.twig.core.edit.SavePlan
import com.twig.core.edit.TextWindow
import kotlinx.coroutines.launch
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
        toolbar.menu.add(R.string.large_editor_undo).setOnMenuItemClickListener { history(false); true }
        toolbar.menu.add(R.string.large_editor_redo).setOnMenuItemClickListener { history(true); true }
        toolbar.menu.add(R.string.large_editor_start).setOnMenuItemClickListener { load(0); true }
        toolbar.menu.add(R.string.large_editor_end).setOnMenuItemClickListener {
            load((fileSize - TextWindow.WINDOW_BYTES).coerceAtLeast(0), fileSize); true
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
                result.fold(onSuccess = { fileSize = it; updateStatus() }, onFailure = {
                    editor.editable = false; error(it)
                })
            }
        }
        editor.onProblem = { error(it) }
        val path = intent.getStringExtra("path") ?: return finish()
        val scheme = intent.getStringExtra("scheme") ?: "file"
        if (scheme != "file") { error(IllegalArgumentException(getString(R.string.large_editor_local_only))); return }
        val preferred = intent.getStringExtra("charset")?.let { runCatching { Charset.forName(it) }.getOrNull() }
            ?: TextEncodingStore.get(this, XFile(scheme, path, false))
        run({
            open(path, preferred)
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
        editor.lineEnding = session.lineEnding
        editor.show(window, session.charset, cursor)
        seek.progress = if (fileSize == 0L) 0 else (window.start.toDouble() / fileSize * seek.max).toInt()
        updateStatus()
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
        if (busy || !session.writable) return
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
            .setMessage(getString(R.string.large_editor_save_choice, Format.size(plan.writeBytes),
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
        }
    }
    private fun error(t: Throwable) {
        AlertDialog.Builder(this).setTitle(R.string.large_editor_error)
            .setMessage(t.message ?: t.javaClass.simpleName).setPositiveButton(android.R.string.ok, null).show()
    }
    @Suppress("DEPRECATION") override fun onBackPressed() = close()
    private fun close() {
        if (busy) return
        if (!editor.finishComposition()) return
        if (uiDirty || pending > 0) {
            AlertDialog.Builder(this).setMessage(R.string.large_editor_discard)
                .setPositiveButton(R.string.viewer_discard_ok) { _, _ -> finish() }
                .setNegativeButton(android.R.string.cancel, null).show()
        } else finish()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        editor.finishComposition()
        outState.putLong("offset", windowOffset); outState.putLong("caret", editor.caretByte)
        super.onSaveInstanceState(outState)
    }
}
