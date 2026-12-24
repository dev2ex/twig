package com.twig.app.ui.pane

import android.content.Intent
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.twig.app.AppsFileSystem
import com.twig.app.R
import com.twig.core.FsRegistry
import com.twig.core.NameConflictException
import com.twig.core.XFile
import com.twig.core.isMutable
import com.twig.core.isWritableDir
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.twig.app.ui.BatchRenameDialog
import com.twig.app.ui.DeleteUi
import com.twig.app.ui.DuplicateConfirmDialog
import com.twig.app.ui.DuplicateEntries
import com.twig.app.ui.Session
import com.twig.app.ui.TextViewerActivity
import com.twig.app.ui.Transfers
import com.twig.app.ui.showNameInput

internal class PaneFileActions(private val pane: PaneFragment) {
    /** Create a folder directly inside [dir], independent of currentDir — used by the directory long-press menu; works even if the directory hasn't been expanded or selected. */
    fun performNewFolder(dir: XFile) {
        if (!dir.isWritableDir()) return
        val input = EditText(pane.requireContext()).apply { hint = pane.getString(R.string.common_name) }
        showFileNameDialog(R.string.action_new_folder, input, operation = { name ->
            val fs = FsRegistry.of(dir)
            if (dir.isLocalNameTaken(name)) throw NameConflictException(name)
            fs.mkdir(dir, name)
        }) {
            pane.viewModel.invalidate(dir)
            pane.viewModel.refresh()
        }
    }

    private fun XFile.isLocalNameTaken(name: String): Boolean =
        scheme == "file" && FsRegistry.of(this).stat(java.io.File(path, name).path) != null

    /**
     * Create an empty text file inside [dir], then jump straight into editing — creating an empty file is itself useless,
     * what the user wants is to start writing immediately. The default name's extension is not auto-completed: .md/.sh/.json are all common,
     * and pre-selecting just the stem part lets the user replace it directly.
     */
    fun performNewTextFile(dir: XFile) {
        if (!dir.isWritableDir()) return
        val preset = pane.getString(R.string.new_text_default)
        val input = EditText(pane.requireContext()).apply {
            hint = pane.getString(R.string.common_name)
            setText(preset)
        }
        showFileNameDialog(R.string.action_new_text, input, selectStem = true, operation = { name ->
            val fs = FsRegistry.of(dir)
            if (dir.isLocalNameTaken(name)) throw NameConflictException(name)
            val target = fs.createFile(dir, name)
            if (fs.exists(target)) throw NameConflictException(name)
            fs.openOutput(target).use { }
            target
        }) { created ->
            pane.viewModel.invalidate(dir)
            pane.viewModel.refresh()
            TextViewerActivity.start(pane.requireContext(), created, edit = true)
        }
    }

    fun actionDuplicate(immediate: Boolean = false) {
        val files = pane.selectionOrCurrent().distinctBy { it.scheme to it.path }
        if (files.isEmpty()) return pane.toast(pane.getString(R.string.msg_no_selection))
        if (!files.all { it.isMutable() }) return
        val parents = files.associateWith(pane.viewModel::renameParent)
        pane.noteSourceDirs(files)
        val context = pane.requireContext()
        pane.viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val pairs = DuplicateEntries.parents(context, files, parents)
                    pairs to if (immediate) null else DuplicateEntries.names(pairs)
                }
            }.onSuccess { (pairs, names) ->
                if (names == null) startDuplicate(pairs)
                else DuplicateConfirmDialog.show(context, pane.viewLifecycleOwner, pairs, names) { chosen ->
                    startDuplicate(pairs, chosen)
                }
            }.onFailure { pane.toast(it.message?.takeIf { message -> message.isNotBlank() } ?: pane.getString(R.string.err_failed)) }
        }
    }

    private fun startDuplicate(pairs: List<Pair<XFile, XFile>>, names: Map<String, String>? = null) {
        pane.transfer.launchSession(Transfers.Session(
            Transfers.Work.Sync(pairs, move = false, duplicate = true).apply { targetNames = names },
            R.string.progress_copy, pane.getString(R.string.strip_duplicate), R.drawable.ic_duplicate, null,
        ))
    }

    fun actionNumberedRename() {
        val files = pane.selectionOrCurrent().distinctBy { it.scheme to it.path }
        if (files.isEmpty()) return pane.toast(pane.getString(R.string.msg_no_selection))
        if (!files.all { it.isMutable() }) return
        val parents = files.associateWith(pane.viewModel::renameParent)
        pane.noteSourceDirs(files)
        val context = pane.requireContext()
        pane.viewLifecycleOwner.lifecycleScope.launch {
            var changed = false
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val pairs = DuplicateEntries.parents(context, files, parents)
                    val names = DuplicateEntries.names(pairs)
                    BatchRenameDialog.execute(context, files, files.map { names.getValue(it.toUri()) }, parents) {
                        changed = true
                    }
                }
            }
            if (changed) {
                pane.clearCheckedFiles(); pane.clearMapSelection(); pane.viewModel.refresh(); pane.host?.refreshTrees()
            }
            result.onFailure { pane.toast(it.message?.takeIf { message -> message.isNotBlank() } ?: pane.getString(R.string.err_failed)) }
        }
    }

    fun actionRename() {
        val sel = pane.selectionOrCurrent()
        if (sel.isEmpty()) {
            pane.toast(pane.getString(R.string.msg_no_selection)); return
        }
        if (!sel.all { it.isMutable() }) return
        pane.noteSourceDirs(sel)
        if (sel.size == 1) performRename(sel.first()) else performBatchRename(sel)
    }

    fun performBatchRename(targets: List<XFile>) {
        BatchRenameDialog.show(pane.requireContext(), pane, targets.distinctBy { it.scheme to it.path }, pane.viewModel::renameParent) {
            pane.clearCheckedFiles(); pane.clearMapSelection(); pane.viewModel.refresh()
        }
    }

    fun performRename(target: XFile) {
        if (target.scheme == AppsFileSystem.SCHEME) {
            pane.toast(pane.getString(R.string.apps_read_only)); return
        }
        val input = EditText(pane.requireContext()).apply { setText(target.name) }
        showFileNameDialog(
            R.string.action_rename, input, selectStem = !target.isDir, unchangedName = target.name,
            operation = { FsRegistry.of(target).rename(target, it) },
        ) {
            pane.clearCheckedFiles()
            pane.clearMapSelection()
            pane.viewModel.refresh()
        }
    }

    private fun <T> showFileNameDialog(
        title: Int,
        input: EditText,
        selectStem: Boolean = false,
        unchangedName: String? = null,
        operation: (String) -> T,
        onSuccess: (T) -> Unit,
    ) {
        val ctx = pane.requireContext()
        val warning = TextView(ctx).apply {
            isVisible = false
            setTextColor(androidx.core.content.ContextCompat.getColor(ctx, R.color.menu_icon_danger))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val inset = (24 * pane.resources.displayMetrics.density).roundToInt()
            setPaddingRelative(inset, 0, inset, 0)
            addView(input)
            addView(warning)
        }
        input.doAfterTextChanged { warning.isVisible = false }
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(title)
            .setView(content)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok, null)
            .create().showNameInput(input, selectStem)
        val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        confirm.setOnClickListener {
            val name = input.text.toString().trim()
            if (name.isEmpty() || name == unchangedName) {
                dialog.dismiss()
                return@setOnClickListener
            }
            confirm.isEnabled = false
            cancel.isEnabled = false
            input.isEnabled = false
            dialog.setCancelable(false)
            warning.isVisible = false
            pane.viewLifecycleOwner.lifecycleScope.launch {
                val result = try {
                    withContext(Dispatchers.IO) { operation(name) }
                } catch (e: NameConflictException) {
                    warning.text = pane.getString(R.string.new_text_exists, name)
                    warning.isVisible = true
                    input.isEnabled = true
                    confirm.isEnabled = true
                    cancel.isEnabled = true
                    dialog.setCancelable(true)
                    return@launch
                } catch (e: CancellationException) {
                    dialog.dismiss()
                    throw e
                } catch (e: Exception) {
                    dialog.dismiss()
                    pane.toast(e.message.orEmpty())
                    return@launch
                }
                dialog.dismiss()
                onSuccess(result)
            }
        }
    }

    fun actionDelete(skipTrashConfirmation: Boolean = false) {
        val sel = pane.selectionOrCurrent()
        if (sel.isEmpty()) {
            pane.toast(pane.getString(R.string.msg_no_selection)); return
        }
        pane.noteSourceDirs(sel)
        performDelete(sel, skipTrashConfirmation)
    }

    /**
     * Delete. For app entries, "delete" means **uninstall** and is delegated to the system uninstall UI (which has its own confirmation, so we don't layer ours on top); for a mixed selection across sources, apps go to uninstall and the rest are deleted as usual.
     */
    fun performDelete(sel: List<XFile>, skipTrashConfirmation: Boolean = false) {
        val apps = sel.filter { it.scheme == AppsFileSystem.SCHEME }
        if (apps.isNotEmpty()) uninstallApps(apps)
        val rest = sel.filterNot { it.scheme == AppsFileSystem.SCHEME }
        if (rest.isEmpty()) return
        DeleteUi.confirm(
            pane.requireContext(), pane.viewLifecycleOwner, rest,
            skipTrashConfirmation = skipTrashConfirmation && apps.isEmpty(),
            onDeleted = pane.transfer::removeDeletedSearchResults,
        ) {
            pane.clearCheckedFiles(); pane.clearMapSelection(); pane.viewModel.refresh()
        }
    }

    // ---- App management (scheme=apps) ----

    /** Pending uninstall package-name queue: the system uninstall UI only accepts one at a time, batches must line up (see [uninstallNext]). */
    private val uninstallQueue = ArrayDeque<String>()

    /** Returned from uninstall (whether completed or user-cancelled): if the queue still has items, start the next one; only when it's empty do we refresh the tree. */
    private val uninstallLauncher =
        pane.registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) {
            if (!uninstallNext()) {
                pane.clearCheckedFiles(); pane.clearMapSelection(); pane.viewModel.refresh()
            }
        }

    private fun appsFs(): AppsFileSystem? =
        runCatching { FsRegistry.of(AppsFileSystem.SCHEME) }.getOrNull() as? AppsFileSystem

    /**
     * Launch the system uninstall UI (one per app; the system itself shows the confirmation). System apps can't be uninstalled — we only
     * expose the uninstall entry in the "Installed" category, and this catch-all here is a safety net so paths like the treemap / multi-select don't sneak one through.
     *
     * Multi-select **must queue**: launching several uninstall intents in a row, the system only displays the last one and silently drops the earlier ones.
     * After queueing, [uninstallNext] launches them one at a time — only the previous one returning triggers the next.
     */
    fun uninstallApps(files: List<XFile>) {
        val fs = appsFs() ?: return
        val busy = uninstallQueue.isNotEmpty()
        var skippedSystem = false
        for (f in files) {
            if (isSystemApp(f)) { skippedSystem = true; continue }
            fs.packageOf(f)?.let { uninstallQueue.addLast(it) }
        }
        if (skippedSystem) pane.toast(pane.getString(R.string.apps_uninstall_system))
        if (!busy) uninstallNext()
    }

    /**
     * Launch the system uninstall UI for the head of the queue; returns false when the queue is empty (caller finishes up by refreshing the tree).
     * ★ This intent requires the manifest to declare `REQUEST_DELETE_PACKAGES` (Android 8+); otherwise the system uninstall UI just calls finish,
     * which looks like "tap does nothing".
     */
    private fun uninstallNext(): Boolean {
        while (true) {
            val pkg = uninstallQueue.firstOrNull() ?: return false
            val intent = Intent(Intent.ACTION_UNINSTALL_PACKAGE, android.net.Uri.parse("package:$pkg"))
                .putExtra(Intent.EXTRA_RETURN_RESULT, true)
            val ok = runCatching { uninstallLauncher.launch(intent) }
                .onFailure { pane.toast(it.message ?: "") }
                .isSuccess
            // If launching fails (device has no uninstall UI, etc.) just skip it and continue — don't deadlock the whole queue.
            uninstallQueue.removeFirst()
            if (ok) return true
        }
    }

    /** The system Settings "App info" page (permissions / storage / disable; system apps' "Uninstall updates" lives there too). */
    fun openAppInfo(file: XFile) {
        val pkg = appsFs()?.packageOf(file) ?: return
        val intent = Intent(
            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            android.net.Uri.parse("package:$pkg"),
        )
        runCatching { pane.startActivity(intent) }.onFailure { pane.toast(it.message ?: "") }
    }

    /** [fallbackToInfo]: when there's no launch entry, open the app info page instead (a tap walks this path; the menu item only hints at it). */
    fun launchApp(file: XFile, fallbackToInfo: Boolean = false) {
        val pkg = appsFs()?.packageOf(file) ?: return
        val intent = pane.requireContext().packageManager.getLaunchIntentForPackage(pkg)
        if (intent == null) {
            if (fallbackToInfo) openAppInfo(file) else pane.toast(pane.getString(R.string.apps_launch_failed))
            return
        }
        runCatching { pane.startActivity(intent) }.onFailure { pane.toast(it.message ?: "") }
    }

    /** Whether the app entry is in the "System" category (path shape: apps:/system/<package>). */
    fun isSystemApp(file: XFile): Boolean =
        file.scheme == AppsFileSystem.SCHEME && file.path.startsWith("/system/")
}
