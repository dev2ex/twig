package com.twig.app.ui.pane

import android.app.Activity
import android.os.Build
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.twig.app.AppsFileSystem
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.MainActivity
import com.twig.app.R
import com.twig.app.isMovableSource
import com.twig.core.CopyEngine
import com.twig.core.FsRegistry
import com.twig.core.SourceLayout
import com.twig.core.XFile
import com.twig.core.isWritableDir
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.twig.app.ui.CompressConfirmDialog
import com.twig.app.ui.CopyConfirmDialog
import com.twig.app.ui.DestinationState
import com.twig.app.ui.Session
import com.twig.app.ui.TransferBox
import com.twig.app.ui.Transfers
import com.twig.app.ui.share.PickerActivity
import com.twig.app.ui.share.ShareTransfers
import com.twig.app.ui.showTransferRetry

internal class PaneTransfer(private val pane: PaneFragment) {
    fun sourceParentLookup(): (XFile) -> XFile? {
        val parents = pane.viewModel.sourceParents()
        return { parents[it.toUri()] ?: SourceLayout.lexicalParent(it) }
    }

    fun normalizedSources(files: List<XFile>): List<XFile> =
        if (files.size < 2 || files.none { it.isDir }) files.distinctBy { it.toUri() }
        else SourceLayout.normalize(files, sourceParentLookup())

    fun spansSourceDirectories(files: List<XFile>, parentOf: (XFile) -> XFile?): Boolean {
        val first = files.firstOrNull() ?: return false
        val firstDirectory = (parentOf(first) ?: first).toUri()
        return files.drop(1).any { (parentOf(it) ?: it).toUri() != firstDirectory }
    }

    fun sourcePaths(files: List<XFile>, parentOf: (XFile) -> XFile?): Map<String, String>? = runCatching {
        SourceLayout.paths(files, parentOf) { root ->
            pane.viewModel.connOf(root.scheme)?.displayLabel()
                ?: if (root.scheme == "file") pane.getString(R.string.group_internal_storage) else root.name.takeIf { it != "/" } ?: root.scheme
        }
    }.getOrNull()

    // ---- Clipboard (cross-pane stash + paste) ----
    // The bar itself is in MainActivity (spanning the whole window); here we only provide the "target directory" and the actual move.

    /** Replace-mode put into the clipboard (no append); the bar refreshes itself via [FileClipboard]'s flow. */
    fun addToClipboard(files: List<XFile>) {
        if (files.isEmpty()) return
        FileClipboard.put(files)
        pane.clearCheckedFiles()
        pane.toast(pane.getString(R.string.msg_clip_added, files.size))
    }

    /**
     * Paste into this pane's current directory: **no confirmation dialog** — go straight to the move. The target and copy/move mode are both written on the clipboard bar
     * and visible before pressing paste, so confirming again would be pure overhead. The progress dialog and same-name-conflict handling are unchanged.
     */
    fun pasteFromClipboard() {
        val items = FileClipboard.items
        if (items.isEmpty()) return
        val dest = pane.clipTarget()
        if (dest == null) {
            pane.toast(pane.getString(R.string.msg_pick_dir_first)); return
        }
        if (!dest.isWritableDir()) {
            pane.toast(pane.getString(R.string.msg_dest_not_writable)); return
        }
        // The bar's button is already greyed out for this reason; this is the safety net: if the green frame just moved and the bar hasn't redrawn yet, the tap shouldn't take effect either.
        FileClipboard.pasteBlockReason(dest)?.let { pane.toast(pane.getString(it)); return }
        // "move" was already determined when the clipboard was filled (see FileClipboard.put), so just reuse it.
        startTransfer(items, dest, FileClipboard.move, plan0 = null, fromClipboard = true)
    }

    fun withLiveSources(files: List<XFile>, action: () -> Unit) {
        val registered = FsRegistry.all().mapTo(HashSet()) { it.scheme }
        val connections = com.twig.app.ConnectionStore.all(pane.requireContext()).filter { connection ->
            Connections.schemeOf(connection) !in registered && files.any { it.scheme==Connections.schemeOf(connection) }
        }
        if (connections.isEmpty()) { action(); return }
        pane.viewLifecycleOwner.lifecycleScope.launch {
            try {
                val app=pane.requireContext().applicationContext
                withContext(Dispatchers.IO) { connections.forEach { Connections.ensure(app,it) } }
                action()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                pane.toast(e.message.orEmpty())
            }
        }
    }

    /** Copy/move checked items (or the current node), choosing a target first when the other pane has no writable directory. */
    fun actionCopy(move: Boolean, immediate: Boolean = false) {
        val sel = pane.selectionOrCurrent(readOnly = !move)
        if (sel.isEmpty()) {
            pane.toast(pane.getString(R.string.msg_no_selection)); return
        }
        pane.noteSourceDirs(sel)
        val allowMove = move || pane.selectionOrCurrent().toHashSet().containsAll(sel)
        withLiveSources(sel) { performCopy(sel, move, allowMove = allowMove, immediate = immediate) }
    }

    fun performCopy(selected: List<XFile>, move: Boolean, allowMove: Boolean = true, immediate: Boolean = false) {
        val sel = normalizedSources(selected)
        // Move = copy + delete source. Apps can't be deleted (uninstall is a different thing), and the document tree root
        // can't be deleted (it's a grant, see [isMovableSource]); the action bar's "Move" and batch-after-check bypass the menu,
        // so we catch the failure here rather than failing after the copy completes.
        val movable = allowMove && sel.all { it.isMovableSource() }
        if (move && !movable) {
            pane.toast(
                pane.getString(
                    if (sel.any { it.scheme == AppsFileSystem.SCHEME }) R.string.apps_read_only
                    else R.string.saf_root_no_move,
                ),
            )
            return
        }
        val sibling = pane.host?.siblingOf(pane)
        val dest = sibling?.operationDirectory()
        if (immediate && dest?.isWritableDir() == true && FileClipboard.pasteBlockReason(dest, sel) == null) {
            startTransfer(sel, dest, move, null)
            return
        }

        // Keep the source snapshot while the destination picker is open.
        if (pane.childFragmentManager.findFragmentByTag(DestinationState.CONFIRMATION_TAG) != null) return
        val state = pane.destinationState
        val parentOf = sourceParentLookup()
        val spansDirectories = spansSourceDirectories(sel, parentOf)
        state.prepare(DestinationState.Draft(sel.toList(), dest, move, movable,
            relativePaths = if (spansDirectories) sourcePaths(sel, parentOf) else emptyMap(),
            canKeepStructure = spansDirectories))
        if (dest?.isWritableDir() == true) showDestinationConfirmation() else chooseDestination()
    }

    private val destinationPicker = pane.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val state = pane.destinationState
        val draft = state.draft ?: return@registerForActivityResult
        val data = result.data
        val scheme = data?.getStringExtra(PickerActivity.EXTRA_PICKED_SCHEME)
        val path = data?.getStringExtra(PickerActivity.EXTRA_PICKED_PATH)
        val picked = result.resultCode == Activity.RESULT_OK && scheme != null && path != null
        if (picked) {
            draft.destination = XFile(scheme, path, true,
                displayName = data.getStringExtra(PickerActivity.EXTRA_PICKED_NAME))
            draft.usePickedDestination()
        }
        val confirm = picked || state.returnToConfirmation
        state.returnToConfirmation = false
        if (confirm) showDestinationConfirmation() else state.clear()
    }

    internal fun chooseDestination() {
        if (pane.host?.chooseDestination(pane) == true) return
        val confirmation = pane.childFragmentManager.findFragmentByTag(DestinationState.CONFIRMATION_TAG) as? androidx.fragment.app.DialogFragment
        pane.destinationState.returnToConfirmation = confirmation != null
        confirmation?.dismiss()
        val title = when {
            pane.destinationState.draft?.extraction != null -> R.string.extract_to
            pane.destinationState.draft?.compression != null -> R.string.compress_save_to
            else -> R.string.copy_to
        }
        destinationPicker.launch(PickerActivity.dirIntent(pane.requireContext(), pane.getString(title)))
    }

    internal fun showDestinationConfirmation() {
        val draft = pane.destinationState.draft ?: return
        val dialog = if (draft.compression == null) CopyConfirmDialog() else CompressConfirmDialog()
        dialog.show(pane.childFragmentManager, DestinationState.CONFIRMATION_TAG)
    }

    /** Hand the move to the background session, and attach the progress dialog (see [Transfers]). */
    internal fun startTransfer(
        sel: List<XFile>,
        dest: XFile,
        move: Boolean,
        plan0: CopyEngine.Plan?,
        fromClipboard: Boolean = false,
        targetPaths: Map<String, String> = emptyMap(),
        extraction: Boolean = false,
        destinationFolder: String? = null,
        streamingTar: XFile? = null,
        preservePermissions: Boolean = false,
    ) {
        launchSession(
            Transfers.Session(
                Transfers.Work.Copy(sel, dest, move, fromClipboard, targetPaths, destinationFolder, streamingTar, preservePermissions),
                if (extraction) R.string.progress_extract else if (move) R.string.progress_move else R.string.progress_copy,
                pane.pathLabel(dest) + destinationFolder?.let { "/$it" }.orEmpty(), pane.pathIcon(dest), plan0,
            ),
        )
    }

    /** Start the session + pop the progress dialog; if a transfer is already running, don't steal the session (it's a singleton, see [Transfers.start]). */
    fun launchSession(session: Transfers.Session) {
        val started = runCatching { Transfers.start(pane.requireContext().applicationContext, session) }
            .getOrElse { pane.toast(it.message?.takeIf { message -> message.isNotBlank() } ?: pane.getString(R.string.err_failed)); return }
        if (!started) { pane.toast(pane.getString(R.string.transfer_busy)); return }
        // The session owns its source list now; dismiss the clipboard bar immediately.
        if ((session.work as? Transfers.Work.Copy)?.fromClipboard == true) FileClipboard.clear()
        showTransferBox()
    }

    /**
     * Attach the progress dialog to the running session (starting a new task, or returning from the notification).
     * If the session is gone / the dialog is already up, do nothing.
     */
    fun showTransferBox() {
        // `active` is cleared by the transfer thread (right at completion); copy it locally before checking, don't crash on `!!`.
        val session = Transfers.active ?: return
        if (session.isShare) { ShareTransfers.attach(pane.requireContext(), reveal = true); return }
        if (!pane.hasBinding || Transfers.ui != null) return
        progressBox = TransferBox(
            pane.requireContext(), pane.layoutInflater, session,
            alive = { pane.hasBinding },
            onBackground = {
                requestNotifPermission()
                pane.toast(pane.getString(R.string.transfer_background_hint))
            },
            onDetach = { progressBox = null },
            onFinished = { finishTransfer(it) },
        )
    }

    private var progressBox: TransferBox? = null

    /**
     * Transfer finished: clear selection, refresh both panes, surface the result. The session can finish while the UI is away;
     * [MainActivity] calls back into here after returning to the foreground to cover that case (so it can't live only in the progress dialog).
     */
    fun finishTransfer(s: Transfers.Session) {
        pane.clearCheckedFiles()
        pane.clearMapSelection()
        removeDeletedSearchResults(s.deletedFiles)
        pane.viewModel.refresh()
        pane.host?.siblingOf(pane)?.viewModel?.refresh()
        if (s.finished == null) return
        pane.host?.onTransferFinished(s)
        showTransferRetry(pane.requireContext(), s, onStarted = { showTransferBox() })
    }

    fun removeDeletedSearchResults(files: List<XFile>) {
        if (files.isEmpty()) return
        pane.viewModel.removeDeletedSearchResults(files)
        pane.host?.siblingOf(pane)?.viewModel?.removeDeletedSearchResults(files)
    }

    /** Android 13+ requires runtime permission for notifications; only ask the moment we go to background — before that the notification is just a side effect. */
    private fun requestNotifPermission() {
        val act = pane.activity ?: return
        if (Build.VERSION.SDK_INT >= 33 &&
            act.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            runCatching {
                act.requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
            }
        }
    }

    fun detach() { progressBox?.detach() }
}
