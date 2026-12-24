package com.twig.app.ui.index

import android.content.Context
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.twig.app.R
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexImportException
import com.twig.app.index.IndexImportExistsException
import com.twig.app.index.IndexAttempt
import com.twig.core.XFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

internal fun showImportIndex(ctx: Context, owner: LifecycleOwner, root: XFile, input: XFile) {
    val dialog = AlertDialog.Builder(ctx).setTitle(R.string.index_import).setMessage(R.string.index_importing)
        .setPositiveButton(R.string.index_import, null).setNegativeButton(R.string.dialog_cancel, null).create()
    dialog.show()
    val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply { isEnabled = false }
    val job = owner.lifecycleScope.launch {
        try {
            suspend fun confirmReplacement() {
                dialog.setMessage(ctx.getString(R.string.index_import_replace, root.path))
                positive.isEnabled = true
                suspendCancellableCoroutine<Unit> { continuation ->
                    positive.setOnClickListener { if (continuation.isActive) continuation.resume(Unit) }
                }
                positive.isEnabled = false
                dialog.setMessage(ctx.getString(R.string.index_importing))
            }
            val runtime = FileIndexes.runtime(ctx)
            var replace = withContext(Dispatchers.IO) { runtime.hasImportOverlap(root) }
            if (replace) confirmReplacement()
            suspend fun import() = withContext(Dispatchers.IO) {
                val context = coroutineContext
                runtime.importIndex(root, input, replace) { context.ensureActive() }
            }
            val imported = try { import() } catch (_: IndexImportExistsException) {
                // A scan may have published between the initial check and the download.
                confirmReplacement()
                replace = true
                import()
            }
            positive.visibility = View.GONE
            val message = ctx.getString(R.string.index_imported) +
                if (imported == IndexAttempt.COMPLETE) "" else "\n" + ctx.getString(R.string.index_update_incomplete)
            dialog.setMessage(message)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).apply {
                setText(R.string.dialog_ok); setOnClickListener { dialog.dismiss() }
            }
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            dialog.dismiss()
            val reason = if (e is IndexImportException) ctx.getString(e.messageRes) else e.localizedMessage.orEmpty()
            Toast.makeText(ctx, ctx.getString(R.string.index_import_failed, reason), Toast.LENGTH_LONG).show()
        }
    }
    val observer = object : DefaultLifecycleObserver { override fun onDestroy(owner: LifecycleOwner) { dialog.dismiss() } }
    owner.lifecycle.addObserver(observer)
    dialog.setOnDismissListener { job.cancel(); owner.lifecycle.removeObserver(observer) }
}
