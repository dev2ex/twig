package com.twig.app.ui

import android.content.Context
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.twig.app.R
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexScanOptions
import com.twig.app.index.IndexScanState
import com.twig.core.XFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** The choice belongs to this scan, not global settings. Cancelling starts no traversal. */
internal suspend fun chooseIndexScanOptions(ctx: Context, owner: LifecycleOwner, roots: List<XFile>,
    automatic: Boolean = false,
): IndexScanOptions {
    val needsChoice = withContext(Dispatchers.IO) {
        roots.any { root ->
            try {
                if (automatic && FileIndexes.candidates(ctx, root).any {
                    it.candidate.scanState == IndexScanState.COMPLETE && !it.candidate.knownChanged
                }) false else FileIndexes.hasScanRecords(ctx, root)
            } catch (e: java.util.concurrent.CancellationException) { throw e
            } catch (e: SecurityException) { throw e
            } catch (_: Exception) { false }
        }
    }
    if (!needsChoice) return IndexScanOptions.FULL
    return showIndexScanOptions(ctx, owner)
}

internal suspend fun showIndexScanOptions(ctx: Context, owner: LifecycleOwner): IndexScanOptions =
    withContext(Dispatchers.Main.immediate) {
        if (owner.lifecycle.currentState == Lifecycle.State.DESTROYED) throw java.util.concurrent.CancellationException()
        suspendCancellableCoroutine { continuation ->
            val scanned = CheckBox(ctx).apply {
                setText(R.string.index_skip_scanned)
                isChecked = true
            }
            val fields = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                val padding = (20 * resources.displayMetrics.density).toInt()
                setPadding(padding, 0, padding, 0)
                addView(TextView(ctx).apply { setText(R.string.index_scan_reuse_note) })
                addView(scanned)
            }
            val dialog = AlertDialog.Builder(ctx).setTitle(R.string.index_scan_options)
                .setView(ScrollView(ctx).apply { addView(fields) })
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.dialog_ok) { _, _ ->
                    if (continuation.isActive) continuation.resume(IndexScanOptions(scanned.isChecked))
                }.create()
            val observer = object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) { dialog.dismiss() }
            }
            owner.lifecycle.addObserver(observer)
            dialog.setOnDismissListener {
                owner.lifecycle.removeObserver(observer)
                if (continuation.isActive) continuation.cancel()
            }
            continuation.invokeOnCancellation { android.os.Handler(android.os.Looper.getMainLooper()).post { dialog.dismiss() } }
            if (continuation.isActive) dialog.show()
        }
    }
