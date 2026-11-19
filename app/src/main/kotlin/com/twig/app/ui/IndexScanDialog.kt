package com.twig.app.ui

import android.content.Context
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.twig.app.Format
import com.twig.app.R
import com.twig.app.index.FileIndexes
import com.twig.core.XFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Generation has one policy: a fresh, exclusion-aware traversal of the selected scope. */
internal fun showGenerateIndex(ctx: Context, owner: LifecycleOwner, root: XFile, onFinished: (() -> Unit)? = null) {
    val dialog = AlertDialog.Builder(ctx).setTitle(R.string.index_generate).setMessage(root.path)
        .setNeutralButton(R.string.scan_exclusions) { _, _ ->
            showScanExclusions(ctx, owner, listOf(root), onSaved = { showGenerateIndex(ctx, owner, root, onFinished) })
        }.setNegativeButton(R.string.dialog_cancel, null)
        .setPositiveButton(R.string.index_generate) { _, _ -> generateIndex(ctx, owner, root, onFinished) }.create()
    val observer = object : DefaultLifecycleObserver { override fun onDestroy(owner: LifecycleOwner) { dialog.dismiss() } }
    owner.lifecycle.addObserver(observer)
    dialog.setOnDismissListener { owner.lifecycle.removeObserver(observer) }
    dialog.show()
}

private fun generateIndex(ctx: Context, owner: LifecycleOwner, root: XFile, onFinished: (() -> Unit)? = null) {
    val dialog = AlertDialog.Builder(ctx).setTitle(R.string.index_generate).setMessage(root.path)
        .setNegativeButton(R.string.dialog_cancel, null).create()
    val job = owner.lifecycleScope.launch {
        try {
            val before = withContext(Dispatchers.IO) { FileIndexes.candidates(ctx, root).firstOrNull()?.candidate?.revision ?: -1 }
            scanDirStat(root, observations = FileIndexes.observations(ctx, "generate")).collect { stats ->
                dialog.setMessage(ctx.getString(R.string.index_generation_progress, stats.dirs, stats.files, Format.size(stats.bytes)))
                if (stats.failed) throw java.io.IOException(ctx.getString(R.string.index_read_failed))
            }
            val complete = withContext(Dispatchers.IO) {
                FileIndexes.runtime(ctx).openRead(root)?.use { it.selection.candidate.revision > before } == true
            }
            onFinished?.invoke()
            dialog.setMessage(ctx.getString(if (complete) R.string.index_generated else R.string.index_update_incomplete))
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).apply { setText(R.string.dialog_ok); setOnClickListener { dialog.dismiss() } }
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            dialog.dismiss()
            Toast.makeText(ctx, ctx.getString(R.string.scan_rules_error, e.message.orEmpty()), Toast.LENGTH_LONG).show()
        }
    }
    val observer = object : DefaultLifecycleObserver { override fun onDestroy(owner: LifecycleOwner) { dialog.dismiss() } }
    owner.lifecycle.addObserver(observer)
    dialog.setOnDismissListener { job.cancel(); owner.lifecycle.removeObserver(observer) }
    dialog.show()
}
