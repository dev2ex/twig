package com.twig.app.ui

import android.content.Context
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.twig.app.Format
import com.twig.app.R
import com.twig.app.ui.largeeditor.LargeEditorSession
import com.twig.core.edit.ByteSnapshot
import com.twig.core.edit.SavePlan
import com.twig.core.edit.readFully

/** Shared save policy and file-action prompts for the text and binary editor hosts. */
internal object EditorFileActions {
    fun save(context: Context, session: LargeEditorSession, plan: SavePlan,
        forceReplacement: Boolean, cheaper: Boolean, perform: (Boolean) -> Unit) {
        if (session.externalContent) {
            perform(true); return
        }
        if (session.fullText && !forceReplacement && !session.failedInPlace) {
            perform(cheaper); return
        }
        val replacementOnly = forceReplacement || cheaper || session.failedInPlace
        val large = plan.writeBytes > 16L * 1024 * 1024 || plan.destructiveBytes > 16L * 1024 * 1024
        if (!replacementOnly && !large) { perform(false); return }
        val message = if (!replacementOnly && session.selectiveRemote) context.getString(R.string.editor_remote_selective_save,
            Format.size(plan.writeBytes), Format.size(plan.newSize))
        else if (session.remote) context.getString(R.string.editor_remote_save, Format.size(plan.newSize))
        else context.getString(R.string.editor_save_choice, Format.size(plan.writeBytes),
            Format.size(plan.destructiveBytes), Format.size(plan.newSize))
        val dialog = AlertDialog.Builder(context).setTitle(R.string.viewer_save).setMessage(message)
            .setPositiveButton(R.string.editor_replace) { _, _ -> perform(true) }
            .setNegativeButton(android.R.string.cancel, null)
        if (!replacementOnly) dialog.setNeutralButton(R.string.editor_in_place) { _, _ -> perform(false) }
        dialog.show()
    }

    fun savedWarning(context: Context, warning: String?) {
        warning?.let { AlertDialog.Builder(context).setMessage(it).setPositiveButton(android.R.string.ok, null).show() }
    }

    fun conflict(context: Context, complete: Boolean, reload: () -> Unit, saveCopy: () -> Unit,
        overwrite: (() -> Unit)?, recovery: () -> Unit, dismissed: () -> Unit = {}): AlertDialog {
        val actions = mutableListOf(R.string.editor_reload_discard to reload)
        if (complete) {
            actions.add(R.string.save_as to saveCopy)
            overwrite?.let { actions.add(R.string.editor_overwrite_external to it) }
        }
        actions.add(R.string.editor_export_recovery to recovery)
        return AlertDialog.Builder(context).setTitle(R.string.editor_conflict_actions)
            .setItems(actions.map { context.getString(it.first) }.toTypedArray()) { _, index -> actions[index].second() }
            .setView(TextView(context).apply {
                setPadding(24, 12, 24, 12)
                setText(if (complete) R.string.editor_conflict_complete else R.string.editor_conflict_incomplete)
            })
            .setNegativeButton(android.R.string.cancel, null).create().also {
                it.setOnDismissListener { dismissed() }; it.show()
            }
    }

    fun confirmOverwrite(context: Context, confirmed: () -> Unit) {
        AlertDialog.Builder(context).setTitle(R.string.editor_overwrite_external)
            .setMessage(R.string.editor_overwrite_warning)
            .setPositiveButton(R.string.editor_overwrite_external) { _, _ -> confirmed() }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    fun offerSnapshot(dialog: SaveAsDialog, session: LargeEditorSession, name: String,
        snapshot: ByteSnapshot, saved: suspend (SaveAsDialog.Saved) -> Unit = {}) {
        dialog.offer(name, snapshot.size, { offset, count ->
            session.work { ByteArray(count).also { snapshot.readFully(offset, it) } }.await()
        }, onFinished = { session.work { releaseExport(snapshot) } }, onSaved = saved)
    }

    fun offerRecovery(dialog: SaveAsDialog, session: LargeEditorSession, name: String) {
        dialog.offerStream(name + ".twig-recovery.zip", null, { output, _ -> session.exportRecovery(output) })
    }
}
