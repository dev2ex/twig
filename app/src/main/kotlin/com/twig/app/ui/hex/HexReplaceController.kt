package com.twig.app.ui.hex

import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.twig.app.R
import com.twig.app.TwigActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicBoolean

internal fun EditText.searchBytes(hex: Boolean, warning: View): ByteArray? {
    val input = text.toString()
    return try {
        val bytes = if (hex) HexEditorSession.parseBytes(input) else input.toByteArray(Charsets.UTF_8)
        error = null
        warning.visibility = View.GONE
        bytes
    } catch (e: HexEditorSession.InvalidInput) {
        val message = context.getString(when (e.reason) {
            HexEditorSession.InputError.TOO_LONG -> R.string.hex_input_too_long
            HexEditorSession.InputError.INVALID_BYTES -> R.string.hex_input_invalid
        })
        warning.contentDescription = message
        warning.setOnClickListener { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
        warning.visibility = View.VISIBLE
        null
    }
}

/** Inline replacements use the current search match; batches scan independently of the hit cap. */
internal class HexReplaceController(
    private val activity: TwigActivity,
    private val session: HexEditorSession,
    private val find: EditText,
    private val value: EditText,
    private val findWarning: View,
    private val valueWarning: View,
    private val one: ImageButton,
    private val all: ImageButton,
    private val hexMode: () -> Boolean,
    private val current: () -> HexEditorSession.ByteMatch?,
    private val findNext: () -> Unit,
    private val offset: () -> Long,
    private val busy: (Boolean) -> Unit,
    private val changed: (Long, Long, Long) -> Unit,
    private val failure: (Exception) -> Unit,
) {
    private var running: AtomicBoolean? = null
    private var progressDialog: AlertDialog? = null
    private var destroyed = false
    init {
        androidx.appcompat.widget.TooltipCompat.setTooltipText(one, one.contentDescription)
        androidx.appcompat.widget.TooltipCompat.setTooltipText(all, all.contentDescription)
        one.setOnClickListener { replace(false) }
        all.setOnClickListener { replace(true) }
    }
    fun destroy() {
        destroyed = true; running?.set(false)
        progressDialog?.dismiss()
    }

    private fun replace(allMatches: Boolean) {
        val pattern = find.searchBytes(hexMode(), findWarning) ?: return
        if (pattern.isEmpty()) {
            find.error = activity.getString(R.string.editor_search_empty)
            return
        }
        val replacement = value.searchBytes(hexMode(), valueWarning) ?: return
        val current = if (allMatches) null else this.current() ?: run { findNext(); return }
        val startOffset = current?.offset ?: offset()
        val fold = !hexMode()
        execute({ active, progress ->
            if (current != null) check(document.revision == current.revision) {
                activity.getString(R.string.editor_search_stale)
            }
            val start = current?.offset ?: 0L
            val end = current?.let { it.offset + pattern.size } ?: document.size
            val prepared = prepareByteReplacement(pattern, replacement, start, end, active, progress, fold)
            if (!active()) throw InterruptedIOException("Replacement cancelled")
            applyReplacement(prepared)
            refreshDisplay()
            prepared.result.count
        }) { count ->
            val next = current?.let { it.offset + replacement.size } ?: 0L
            changed(startOffset, next, count)
        }
    }
    private fun <T> execute(
        block: HexEditorSession.(() -> Boolean, (Long, Long) -> Unit) -> T,
        done: (T) -> Unit,
    ) {
        if (running != null) return
        val active = AtomicBoolean(true)
        running = active; busy(true)
        val progress = AlertDialog.Builder(activity).setMessage(activity.getString(R.string.editor_replace_progress, 0L, 0L))
            .setNegativeButton(android.R.string.cancel, null).create()
        progress.setOnCancelListener { active.set(false) }
        progressDialog = progress; progress.show()
        progress.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            active.set(false); progress.dismiss()
        }
        activity.lifecycleScope.launch {
            try {
                var reportedAt = 0L
                val result = session.work {
                    if (!active.get()) throw InterruptedIOException("Replacement cancelled")
                    session.block(active::get) { offset, count ->
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - reportedAt >= 100) {
                            reportedAt = now
                            activity.runOnUiThread {
                                if (!destroyed && active.get()) progress.setMessage(activity.getString(
                                    R.string.editor_replace_progress, offset, count))
                            }
                        }
                    }
                }.await()
                if (!destroyed) { busy(false); done(result) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (!destroyed && active.get()) failure(e) }
            finally {
                active.set(false)
                // work() remains serialized even when this Activity's await is cancelled.
                session.work { discardReplacement() }
                running = null
                progress.dismiss(); progressDialog = null
                if (!destroyed) busy(false)
            }
        }
    }
}
