package com.twig.app.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import com.twig.app.Format
import com.twig.app.R
import com.twig.app.databinding.DialogConflictBinding
import com.twig.app.databinding.DialogCopyProgressBinding
import com.twig.core.CopyEngine
import com.twig.core.XFile
import com.twig.app.ui.share.ShareTransfers

/**
 * Progress dialog shared by transfers: current file + progress + speed/ETA.
 * Batches also show overall progress and remaining directories/files counts.
 *
 * **Just an observer of a [Transfers] session**, not the owner of the job: closing it
 * ("Run in background" / the screen is destroyed) only removes the observer, the
 * transport continues via the foreground service; tapping the notification brings
 * it back and reattaches, refilling from the session snapshot in one go, no need to
 * wait for the next callback.
 *
 * Pulled out of `PaneFragment` because the directory-compare page also needs to
 * copy/sync — same session mechanism, same progress/conflict interactions, no
 * reason to write a second one. Host differences are funnelled through these callbacks:
 * @param alive whether the host UI is still alive (a Fragment's view can be destroyed
 *   before its session)
 * @param onBackground "Run in background" pressed; the host asks for notification
 *   permission and shows the persistent notification
 * @param onDetach dialog got unhooked; the host clears its own reference
 * @param onFinished transfer is done (host refreshes the list, surfaces the result)
 */
class TransferBox(
    private val ctx: Context,
    private val inflater: LayoutInflater,
    private val session: Transfers.Session,
    private val alive: () -> Boolean,
    private val onBackground: () -> Unit,
    private val onDetach: () -> Unit,
    private val onFinished: (Transfers.Session) -> Unit,
) : Transfers.Ui {

    private val pb = DialogCopyProgressBinding.inflate(inflater)
    private val singleFile = !session.isDelete &&
        (session.work is Transfers.Work.Download || session.work.items.singleOrNull()?.isDir == false)
    private val title = ClosableDialogTitle(
        inflater.context,
        session.titleRes,
        R.drawable.ic_chevron_down,
        R.string.transfer_background,
    )
    private val dialog = AlertDialog.Builder(ctx)
        .setCustomTitle(title)
        .setView(pb.root)
        .setCancelable(false)
        .setNegativeButton(R.string.dialog_cancel) { _, _ -> session.cancel() }
        .create()

    init {
        if (singleFile) {
            pb.barTotal.visibility = View.GONE
            pb.counts.visibility = View.GONE
        }
        if (session.isDelete) {
            pb.barFile.isIndeterminate = true
            pb.tvTotalSize.visibility = android.view.View.GONE
            (pb.tvSpeed.parent as android.view.View).visibility = android.view.View.GONE
            (pb.ivDest.parent as android.view.View).visibility = android.view.View.GONE
        }
        if (session.isShare) (pb.ivDest.parent as android.view.View).visibility = android.view.View.GONE
        pb.tvDest.text = session.destLabel
        pb.ivDest.setImageResource(session.destIcon)
        title.setOnActionClick {
            detach()
            onBackground()
        }
        dialog.window?.let { window ->
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            dimWhenIdle(window)
        }
        dialog.show()
        Transfers.attach(this) // On attach, re-fill progress once (including any conflict dialog already waiting).
    }

    private fun dimWhenIdle(window: Window) {
        val decor = window.decorView
        val original = window.attributes.screenBrightness
        val timeout = android.provider.Settings.System.getLong(
            ctx.contentResolver, android.provider.Settings.System.SCREEN_OFF_TIMEOUT, 30_000L,
        ).coerceAtLeast(5_000L)
        val dim = Runnable { window.attributes = window.attributes.apply { screenBrightness = 0.05f } }
        fun reset(active: Boolean) {
            decor.removeCallbacks(dim)
            if (window.attributes.screenBrightness != original) {
                window.attributes = window.attributes.apply { screenBrightness = original }
            }
            if (active) decor.postDelayed(dim, timeout)
        }
        val callback = window.callback
        window.callback = object : Window.Callback by callback {
            override fun onWindowFocusChanged(hasFocus: Boolean) {
                callback.onWindowFocusChanged(hasFocus)
                reset(hasFocus)
            }

            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                reset(decor.hasWindowFocus())
                return callback.dispatchTouchEvent(event)
            }
        }
        dialog.setOnDismissListener { decor.removeCallbacks(dim) }
    }

    /** Detach the observer and dismiss the dialog (the task itself is unaffected). */
    fun detach() {
        if (Transfers.ui === this) Transfers.attach(null)
        onDetach()
        runCatching { dialog.dismiss() }
    }

    override fun onProgress(s: Transfers.Session) {
        if (!alive()) return
        pb.tvFile.text =
            if (s.pendingConflict != null) ctx.getString(R.string.transfer_waiting) else s.currentLabel(ctx)
        pb.barFile.isIndeterminate = s.isDelete || s.fileProgressUnknown
        val plan = s.plan
        pb.barTotal.isIndeterminate = s.unknownTotal
        pb.barFile.progress = s.fileProgress
        pb.barTotal.progress = s.totalProgress
        pb.tvDirs.text = if (plan == null) "…" else s.dirsLeft.toString()
        pb.tvFiles.text = if (plan == null) "…" else s.filesLeft.toString()
        val copied = if (s.preparingUpload) s.fileBytes else s.copiedBytes
        val total = if (s.preparingUpload) s.fileSize else plan?.bytes ?: 0L
        pb.tvTotalSize.text = when {
            total > 0 -> "${Format.size(copied)} / ${Format.size(total)}"
            copied > 0 -> Format.size(copied)
            else -> "…"
        }
        pb.tvSpeed.text =
            if (s.speed > 1 || s.stalled) ctx.getString(R.string.copy_speed, Format.size(s.speed.toLong())) else ""
        pb.tvEta.text = if (s.etaSeconds >= 0) formatEta(s.etaSeconds) else ""
    }

    override fun onConflict(s: Transfers.Session, c: Transfers.Conflict) {
        if (!alive()) return
        showConflictDialog(ctx, inflater, c.src, c.existing) { d, all ->
            if (d != null && all) s.applyAll = d
            c.answer(d)
        }
    }

    override fun onFinished(s: Transfers.Session) {
        onDetach()
        runCatching { dialog.dismiss() }
        if (s.isShare) { ShareTransfers.attach(ctx); return }
        if (!alive()) return
        onFinished.invoke(s)
    }
}

/** Same-name conflict dialog: overwrite / skip / rename + apply to all; cancel aborts the transfer. */
fun showConflictDialog(
    ctx: Context,
    inflater: LayoutInflater,
    src: XFile,
    existing: XFile,
    onResult: (CopyEngine.Decision?, Boolean) -> Unit,
) {
    val cb = DialogConflictBinding.inflate(inflater)
    cb.tvName.text = src.name
    cb.tvDetail.text = ctx.getString(
        R.string.conflict_detail, Format.size(src.size), Format.size(existing.size),
    )
    AlertDialog.Builder(ctx)
        .setTitle(R.string.conflict_title)
        .setView(cb.root)
        .setCancelable(false)
        .setNegativeButton(R.string.dialog_cancel) { _, _ -> onResult(null, false) }
        .setPositiveButton(R.string.dialog_ok) { _, _ ->
            val d = when (cb.rgDecision.checkedRadioButtonId) {
                R.id.rb_skip -> CopyEngine.Decision.SKIP
                R.id.rb_rename -> CopyEngine.Decision.RENAME
                else -> CopyEngine.Decision.OVERWRITE
            }
            onResult(d, cb.cbAll.isChecked)
        }
        .show()
}

/** Remaining time: -mm:ss / -h:mm:ss. */
private fun formatEta(seconds: Double): String {
    val t = seconds.toLong().coerceAtLeast(0)
    val h = t / 3600
    val m = (t % 3600) / 60
    val s = t % 60
    return if (h > 0) "-%d:%02d:%02d".format(h, m, s) else "-%d:%02d".format(m, s)
}
