package com.twig.app.ui.index

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.twig.app.Format
import com.twig.app.R
import com.twig.app.databinding.DialogIndexScanProgressBinding
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexScopeBusyException
import com.twig.core.XFile
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import com.twig.app.ui.ClosableDialogTitle
import com.twig.app.ui.pane.DirStat
import com.twig.app.ui.pane.scanDirStat
import com.twig.app.ui.showScanExclusions

/** Generation has one policy: a fresh, exclusion-aware traversal of the selected scope. */
internal fun showGenerateIndex(activity: Activity, owner: LifecycleOwner, root: XFile) {
    if (IndexScanService.active != null) {
        showIndexScanProgress(activity, owner)
        return
    }
    val dialog = AlertDialog.Builder(activity).setTitle(R.string.index_generate).setMessage(root.path)
        .setNeutralButton(R.string.scan_exclusions) { _, _ ->
            showScanExclusions(activity, owner, listOf(root), onSaved = { showGenerateIndex(activity, owner, root) })
        }.setNegativeButton(R.string.dialog_cancel, null)
        .setPositiveButton(R.string.index_generate) { _, _ ->
            try {
                IndexScanService.start(activity, root)
                showIndexScanProgress(activity, owner)
            } catch (e: Exception) {
                Toast.makeText(activity, e.message ?: activity.getString(R.string.err_failed), Toast.LENGTH_LONG).show()
            }
        }.create()
    val observer = object : DefaultLifecycleObserver { override fun onDestroy(owner: LifecycleOwner) { dialog.dismiss() } }
    owner.lifecycle.addObserver(observer)
    dialog.setOnDismissListener { owner.lifecycle.removeObserver(observer) }
    dialog.show()
}

internal fun generationStats(
    ctx: Context, root: XFile, onPublished: () -> Unit, onWaiting: () -> Unit = {},
    onDirectory: ((String) -> Unit)? = null,
    onFailure: ((Exception) -> Unit)? = null,
) = flow {
    val observations = FileIndexes.observations(ctx, "generate", onPublished = onPublished, waitForOwner = true, onFailure = onFailure)
    while (true) {
        try {
            emitAll(scanDirStat(root, observations = observations, onDirectory = onDirectory, excludeBeyondDepth = true))
            return@flow
        } catch (busy: IndexScopeBusyException) {
            onWaiting()
            busy.released.await()
        }
    }
}

internal fun DirStat.generationCounts(ctx: Context): String =
    ctx.getString(R.string.index_generation_progress, dirs, files, Format.size(bytes))

internal fun showIndexScanProgress(activity: Activity, owner: LifecycleOwner) {
    val session = IndexScanService.active ?: return
    if (session.dialogAttached || !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return

    val inflater = LayoutInflater.from(activity)
    val title = ClosableDialogTitle(
        activity,
        R.string.index_generate,
        R.drawable.ic_chevron_down,
        R.string.transfer_background,
    )
    val content = DialogIndexScanProgressBinding.inflate(inflater)
    // Reserve the full line box before assigning text so wrapping cannot move the dialog.
    for (field in listOf(content.indexScanPath, content.indexScanCounts)) {
        val font = field.paint.fontMetricsInt
        field.layoutParams.height = field.lineHeight * (field.maxLines - 1) + font.bottom - font.top
    }
    val dialog = AlertDialog.Builder(activity).setCustomTitle(title)
        .setView(content.root)
        .setCancelable(false)
        .setNegativeButton(R.string.dialog_cancel, null)
        .create()
    session.dialogAttached = true

    fun render(progress: IndexScanService.Progress) {
        val outcome = progress.outcome
        if (outcome != null) {
            if (outcome.cancelled) {
                dialog.dismiss()
                return
            }
            content.indexScanPath.visibility = View.GONE
            content.indexScanCounts.visibility = View.GONE
            content.indexScanResult.text = outcome.message
            content.indexScanResult.visibility = View.VISIBLE
            title.hideAction()
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).apply {
                setText(R.string.dialog_ok)
                setOnClickListener { dialog.dismiss() }
            }
            return
        }
        content.indexScanPath.text = progress.directory
        content.indexScanCounts.text = if (progress.waiting) activity.getString(R.string.index_updating)
            else progress.stats.generationCounts(activity)
    }

    var attached = true
    fun detach() {
        if (attached) {
            attached = false
            session.dialogAttached = false
        }
        dialog.dismiss()
    }
    val observer = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) { detach() }
    }
    owner.lifecycle.addObserver(observer)
    dialog.show()
    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
        session.cancel()
        detach()
    }
    title.setOnActionClick {
        detach()
        if (Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        } else if (NotificationManagerCompat.from(activity).areNotificationsEnabled()) {
            Toast.makeText(activity, R.string.transfer_background_hint, Toast.LENGTH_SHORT).show()
        }
    }
    render(session.progress.value)
    val observerJob = owner.lifecycleScope.launch {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            session.progress.collect { render(it) }
        }
    }
    dialog.setOnDismissListener {
        observerJob.cancel()
        owner.lifecycle.removeObserver(observer)
        if (attached) session.dialogAttached = false
    }
}
