package com.twig.app.ui.pane

import com.twig.app.AppsFileSystem
import com.twig.app.Connections
import com.twig.app.EntryMenuItem
import com.twig.app.Format
import com.twig.app.OpenFiles
import com.twig.app.PrivShell
import com.twig.app.Privileged
import com.twig.app.R
import com.twig.app.SafFileSystem
import com.twig.app.isMovableSource
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.core.isMutable
import com.twig.core.isWritableDir
import kotlinx.coroutines.launch
import com.twig.app.ui.GitActivity
import com.twig.app.ui.MenuAct
import com.twig.app.ui.Thumbs
import com.twig.app.ui.TrashDialogs
import com.twig.app.ui.share.ShareDialogs
import com.twig.app.ui.terminal.TerminalActivity
import com.twig.app.ui.DANGER
import com.twig.app.ui.index.showGenerateIndex
import com.twig.app.ui.index.showImportIndex
import com.twig.app.ui.item

internal class PaneFileMenu(
    private val pane: PaneFragment,
    private val currentAdapter: () -> FileAdapter,
    private val scrollToInfo: () -> Unit,
) {
    private val adapter get() = currentAdapter()

    fun longClickFile(node: PaneViewModel.FileNode): Unit = with(pane) {
        if (node.file.scheme == "trash") {
            val selected = adapter.selectedItems()
            if (adapter.isSelected(node) && selected.size > 1) { showBatchMenu(selected, node.file); return }
            TrashDialogs(requireContext(), viewLifecycleOwner) { refreshTrashPanes() }.show(node.file, trashFileActions(node))
            return
        }
        if (node.file.isDir && node.file.scheme.startsWith("git")) {
            val actions = ArrayList<MenuAct>()
            actions.entryItem(EntryMenuItem.REFRESH) { viewModel.refreshNode(node) }
            actions.entryItem(EntryMenuItem.SEARCH) { promptSearch(node.file) }
            showEntryMenu(node.file, node.file.name, actions)
            return
        }
        if (node.label != null) { rootNodeMenu(node); return } // Top-level storage nodes take the "non-mutable directory" path.
        if (SafFileSystem.isTreeRoot(node.file)) { safRootMenu(node); return }
        // Long-press hit one of the already-checked multi-selection items (and not just itself) → batch-specific menu;
        // otherwise (not checked, or only it is selected) treat as a normal single-file menu.
        val selItems = adapter.selectedItems()
        if (adapter.isSelected(node) && selItems.size > 1) {
            showBatchMenu(selItems, node.file)
            return
        }
        // Tree-node-only items + the generic items shared with the treemap.
        val actions = ArrayList<MenuAct>()
        actions.entryItem(EntryMenuItem.SELECT) { adapter.toggleSelection(node) }
        if (node.file.isDir) addSelectAllChildren(actions, node)
        actions.entryItem(EntryMenuItem.INFO) { viewModel.toggleInfo(node) }
        if (node.expandable) {
            actions.entryItem(EntryMenuItem.REFRESH) { viewModel.refreshNode(node) }
        }
        if (viewModel.isSqlite(node.file, node.key)) {
            actions.item(getString(R.string.sqlite_sql_query), R.drawable.ic_terminal) { sqlite.promptSqliteSql(node) }
            actions.entryItem(EntryMenuItem.SEARCH) { sqlite.promptSqliteSearch(node) }
        }
        if (OpenFiles.isInstallable(node.file)) {
            actions.item(getString(R.string.open_as_archive), R.drawable.ic_file_archive) {
                viewModel.openAsArchive(node)
            }
        }
        if (node.file.isDir) {
            // Operate directly on this directory, independent of currentDir — works even if not yet expanded / not yet selected (so we can create / run treemap analysis here).
            // ★ Both "New" entries have to check writability: on read-only sources (media server / restic / archive / git view …) we currently
            // still expose the entry and a tap only errors out. Previously only "New text file" had the check.
            if (node.file.isWritableDir()) {
                actions.entryItem(EntryMenuItem.NEW_FOLDER) {
                    fileActions.performNewFolder(node.file)
                }
                actions.entryItem(EntryMenuItem.NEW_TEXT) {
                    fileActions.performNewTextFile(node.file)
                }
            }
            actions.entryItem(EntryMenuItem.TREEMAP) { treemap.enterTreemap(node.file) }
            actions.entryItem(EntryMenuItem.SEARCH) { promptSearch(node.file) }
        }
        actions += commonFileActions(node.file, sourceNode = node)
        showEntryMenu(node.file, node.file.name, actions) {
            noteSourceDirs(listOf(node.file))
        }
    }

    /** Deleted entries remain read-only; inspection and export use their virtual source. */
    private fun trashFileActions(node: PaneViewModel.FileNode): List<MenuAct> = with(pane) {
        val file = node.file
        val actions = ArrayList<MenuAct>()
        if (file.path == "/") {
            addSelectAllChildren(actions, node)
            actions.entryItem(EntryMenuItem.REFRESH_THUMB) { refreshThumb(listOf(file)) }
            return actions
        }
        actions.entryItem(EntryMenuItem.INFO) { viewModel.toggleInfo(node) }
        actions.entryItem(EntryMenuItem.SELECT) { adapter.toggleSelection(node) }
        if (!file.isReadable) return actions // A deleted symlink can be inspected/restored, never followed.
        if (file.isDir || Thumbs.canThumb(file)) {
            actions.entryItem(EntryMenuItem.REFRESH_THUMB) {
                refreshThumb(listOf(file))
            }
        }
        if (file.isDir) {
            actions.entryItem(EntryMenuItem.REFRESH) { viewModel.refreshNode(node) }
            actions.entryItem(EntryMenuItem.SEARCH) { promptSearch(file) }
            actions.entryItem(EntryMenuItem.TREEMAP) { treemap.enterTreemap(file) }
        } else {
            actions.entryItem(EntryMenuItem.OPEN_WITH) { opener.openExternal(file) }
            actions.entryItem(EntryMenuItem.OPEN_AS) { opener.showOpenAsMenu(file) }
            actions.entryItem(EntryMenuItem.SHARE_FILE) { shareFile(file) }
        }
        actions.entryItem(EntryMenuItem.CLIPBOARD) { transfer.addToClipboard(listOf(file)) }
        actions.entryItem(EntryMenuItem.COPY) { transfer.performCopy(listOf(file), move = false) }
        actions.entryItem(EntryMenuItem.COMPRESS) { archiveActions.performCompressFromMenu(listOf(file), file) }
        return actions
    }

    /**
     * Multi-selection (> 1 checked) menu, including aggregate properties and system sharing for files.
     * Single-file operations such as Open with / Favorite are hidden.
     * The title uses the check count instead of a file name.
     */
    private fun showBatchMenu(selected: List<XFile>, anchor: XFile): Unit = with(pane) {
        val targets = transfer.normalizedSources(selected)
        val actions = ArrayList<MenuAct>()
        addSelectionReview(actions)
        if (targets.all { it.scheme == "trash" && it.path != "/" }) {
            actions.item(getString(R.string.trash_restore), R.drawable.ic_up) {
                TrashDialogs(requireContext(), viewLifecycleOwner) { adapter.clearSelection(); refreshTrashPanes() }
                    .restoreSelected(targets)
            }
            actions.item(getString(R.string.trash_delete_permanently), R.drawable.ic_delete, DANGER) {
                TrashDialogs(requireContext(), viewLifecycleOwner) { adapter.clearSelection(); refreshTrashPanes() }
                    .purgeSelected(targets)
            }
        }
        actions.entryItem(EntryMenuItem.INFO) {
            val infoAnchor = adapter.currentList.filterIsInstance<PaneViewModel.FileNode>().firstOrNull { adapter.isSelected(it) }
            scrollToInfo()
            viewModel.toggleSelectionInfo(targets, infoAnchor?.key)
        }
        if (canShareFiles(targets)) {
            actions.entryItem(EntryMenuItem.SHARE_FILE) { shareFiles(targets) }
        }
        if (targets.all { it.isReadable } && targets.any { it.isDir || Thumbs.canThumb(it) }) {
            actions.entryItem(EntryMenuItem.REFRESH_THUMB) {
                refreshThumb(targets)
            }
        }
        if (targets.all { it.isReadable }) actions.entryItem(EntryMenuItem.CLIPBOARD) { transfer.addToClipboard(targets) }
        // Same as commonFileActions: copy / compress are pure read-source and always allowed; move / delete require *every* source to be mutable.
        val mutable = targets.all { it.isMutable() }
        if (targets.all { it.isReadable }) actions.entryItem(EntryMenuItem.COPY) { transfer.performCopy(targets, move = false) }
        if (targets.all { it.isMovableSource() }) {
            actions.entryItem(EntryMenuItem.MOVE) { transfer.performCopy(targets, move = true) }
        }
        if (targets.all { it.isReadable }) actions.entryItem(EntryMenuItem.COMPRESS) { archiveActions.performCompressFromMenu(targets, anchor) }
        if (mutable) {
            actions.item(getString(R.string.batch_rename), R.drawable.ic_rename) { fileActions.performBatchRename(targets) }
            actions.entryItem(EntryMenuItem.DELETE, tint = DANGER) { fileActions.performDelete(targets) }
        }
        showEntryMenu(anchor, getString(R.string.title_selected_count, targets.size), actions) {
            noteSourceDirs(targets)
        }
    }

    /**
     * Menu items shared between the tree and the treemap: directory (show on other side / slideshow / Git / terminal / desktop shortcut),
     * file (open), favorite + the action bar's copy/move/rename (+ delete; the treemap tile menu already has its own dedicated delete,
     * so [includeDelete] turns off the generic one here to avoid duplication). Always operates on a single [file] — batch operations
     * go through [showBatchMenu], this is not reused.
     * [includeEdit] turns off the whole copy/move/rename/delete group ([includeCopy] can bring just "copy" back,
     * used by the document tree root), [includeFavorite] turns off "add to favorite" — the favorite row's own menu uses
     * this ([favoriteMenu]: rename/delete target the real directory the favorite points to, which is semantically too easy
     * to confuse with "unfavorite"; and it already is a favorite anyway). [includeShell] turns off the terminal/command shortcut
     * entries for SFTP directories — those entries are given by the server row itself and land in $HOME rather than the root path, see [serverMenu].
     */
    fun commonFileActions(
        file: XFile,
        includeDelete: Boolean = true,
        includeEdit: Boolean = true,
        includeFavorite: Boolean = true,
        includeShell: Boolean = true,
        includeCopy: Boolean = includeEdit,
        sourceNode: PaneViewModel.FileNode? = null,
    ): ArrayList<MenuAct> = with(pane) {
        val actions = ArrayList<MenuAct>()
        addSelectionReview(actions)
        if (file.isDir) {
            if (com.twig.app.index.FileIndexes.supports(file)) {
                actions.entryItem(EntryMenuItem.GENERATE_INDEX) { showGenerateIndex(requireActivity(), viewLifecycleOwner, file) }
                viewModel.portableIndexFile(file)?.let { index ->
                    val label = if (index.lastModified > 0) getString(R.string.index_import_dated, Format.time(index.lastModified, requireContext()))
                        else getString(R.string.index_import)
                    actions.item(label, R.drawable.ic_index_import) { showImportIndex(requireContext(), viewLifecycleOwner, file, index) }
                }
            }
            if (file.scheme == "file" || viewModel.isConnScheme(file.scheme)) {
                actions.entryItem(EntryMenuItem.REVEAL) {
                    revealInSibling(file)
                }
            }
            actions.entryItem(EntryMenuItem.SLIDESHOW) { opener.startSlideshow(file) }
            if (file.scheme == "file" && com.twig.git.GitRepo.isRepo(java.io.File(file.path))) {
                actions.item("Git", R.drawable.ic_git) { GitActivity.start(requireContext(), file.path) }
            }
            // Local directory: open a local shell at this working directory (system-provided mksh + toybox).
            if (includeShell && file.scheme == "file") {
                actions.entryItem(EntryMenuItem.TERMINAL) {
                    TerminalActivity.startLocal(requireContext(), file.path)
                }
                // When privileged access is on, **add a separate entry** instead of changing the existing one's behavior — silently
                // swapping a plain shell for root lets the user think they're trying commands under the app's uid, when a single
                // `rm` would be wiping the whole disk. The identity is in the menu text, so the user knows where they're going before tapping.
                privTerminalItem()?.let { (item, mode) ->
                    actions.entryItem(item) {
                        TerminalActivity.startLocal(requireContext(), file.path, mode)
                    }
                }
            }
            // SFTP directory: open a terminal with this working directory.
            if (includeShell &&
                runCatching { FsRegistry.of(file) }.getOrNull() is com.twig.fs.network.SftpFileSystem
            ) {
                // The shell needs the server's own path, which differs from the one on
                // screen when the connection is rooted at a sub-directory (Connections.shellPath).
                val shellDir = Connections.shellPath(file.scheme, file.path)
                actions.entryItem(EntryMenuItem.TERMINAL) {
                    TerminalActivity.start(requireContext(), file.scheme, file.name, shellDir)
                }
                viewModel.connOf(file.scheme)?.let { conn ->
                    actions.entryItem(EntryMenuItem.COMMAND) {
                        commandDialog.show(conn, file.scheme, shellDir, getString(R.string.cmd_title_dir, file.name))
                    }
                }
            }
            actions.entryItem(EntryMenuItem.SHORTCUT) { pinFileShortcut(file) }
            // WiFi sharing this directory: scope is passed straight through, no need to pick it in the main menu.
            actions.entryItem(EntryMenuItem.SHARE_FOLDER) {
                (activity as? androidx.appcompat.app.AppCompatActivity)
                    ?.let { ShareDialogs.show(it, file) }
            }
        } else if (file.scheme == AppsFileSystem.SCHEME) {
            // App entries have package-specific actions. The tree menu supplies archive browsing.
            actions.item(getString(R.string.apps_launch), R.drawable.ic_play) { fileActions.launchApp(file) }
            actions.item(getString(R.string.apps_app_info), R.drawable.ic_info) { fileActions.openAppInfo(file) }
            actions.entryItem(EntryMenuItem.SHARE_FILE) { shareFile(file) }
            if (!fileActions.isSystemApp(file)) {
                actions.item(getString(R.string.apps_uninstall), R.drawable.ic_delete, DANGER) {
                    fileActions.uninstallApps(listOf(file))
                }
            }
        } else {
            actions.entryItem(EntryMenuItem.OPEN_WITH) { opener.openExternal(file) }
            actions.entryItem(EntryMenuItem.OPEN_AS) { opener.showOpenAsMenu(file, sourceNode) }
            actions.entryItem(EntryMenuItem.SHORTCUT) { pinFileOpenShortcut(file) }
            actions.entryItem(EntryMenuItem.SHARE_FILE) { shareFile(file) }
        }
        if (includeFavorite) {
            viewModel.favoriteFrom(file)?.let { fav ->
                actions.entryItem(EntryMenuItem.FAVORITE) {
                    viewModel.addFavorite(fav); toast(getString(R.string.msg_added_favorite))
                }
            }
        }
        if (file.isDir || Thumbs.canThumb(file)) {
            actions.entryItem(EntryMenuItem.REFRESH_THUMB) {
                refreshThumb(listOf(file))
            }
        }
        // Just stash, don't touch the source — the favorite row set (includeEdit=false) is included too, so a favorite directory can be pasted elsewhere too.
        actions.entryItem(EntryMenuItem.CLIPBOARD) { transfer.addToClipboard(listOf(file)) }
        // ★ Copy / pack are **pure read-source** and always allowed; move (the "delete source" step) / rename / delete require the source
        // to be mutable — media servers, restic, 7z/RAR, git view, "Apps" all have writable() == false. (App entries'
        // "delete" semantics is uninstall, already covered by the "Uninstall" entry above.)
        // Move has another rule: the document tree root can't be deleted (see [isMovableSource]), but copy is still allowed.
        if (includeCopy) {
            actions.entryItem(EntryMenuItem.COPY) {
                transfer.performCopy(listOf(file), move = false)
            }
            val archiveScheme = com.twig.fs.archive.Archives.schemeFor(file)
            if (file.isReadable && archiveScheme != null &&
                runCatching { FsRegistry.of(archiveScheme) is com.twig.fs.archive.ArchiveFileSystem }.getOrDefault(false)) {
                actions.entryItem(EntryMenuItem.EXTRACT) { archiveActions.performExtract(file) }
            }
        }
        if (includeEdit) {
            val mutable = file.isMutable()
            if (file.isMovableSource()) {
                actions.entryItem(EntryMenuItem.MOVE) {
                    transfer.performCopy(listOf(file), move = true)
                }
            }
            actions.entryItem(EntryMenuItem.COMPRESS) {
                archiveActions.performCompressFromMenu(listOf(file), file)
            }
            if (mutable) {
                actions.entryItem(EntryMenuItem.RENAME) { fileActions.performRename(file) }
                if (includeDelete) {
                    actions.entryItem(EntryMenuItem.DELETE, tint = DANGER) {
                        fileActions.performDelete(listOf(file))
                    }
                }
            }
        }
        return actions
    }

    fun addSelectAllChildren(actions: MutableList<MenuAct>, node: PaneViewModel.Node): Unit = with(pane) {
        if (adapter.hasChildren(node)) {
            actions.entryItem(EntryMenuItem.SELECT_ALL) { adapter.toggleChildrenSelection(node) }
        }
    }

    /**
     * Which privileged terminal can currently be opened → (menu text, mode); null if none can.
     *
     * The criterion is **privileged access has connected** ([Privileged.active]), not "is there su on the device" —
     * showing this entry when it isn't connected just leads to a tap that errors out, better to not show it. The extra
     * [PrivShell.available] layer is because "file access can elevate" doesn't equal "a terminal can launch":
     * the Shizuku route also needs to fetch the rish dex from its APK.
     */
    private fun privTerminalItem(): Pair<EntryMenuItem, Int>? = with(pane) {
        val mode = Privileged.active
        if (mode == Privileged.OFF) return null
        if (!PrivShell.available(requireContext(), mode)) return null
        val item = when (mode) {
            Privileged.ROOT -> EntryMenuItem.ROOT_TERMINAL
            else -> EntryMenuItem.SHIZUKU_TERMINAL
        }
        return item to mode
    }

    /** Trash is shared by both trees, including a sibling whose root is collapsed or hidden. */
    private fun refreshTrashPanes(): Unit = with(pane) {
        viewModel.refreshTrash()
        host?.siblingOf(pane)?.viewModel?.refreshTrash()
    }

    private fun addSelectionReview(actions: ArrayList<MenuAct>): Unit = with(pane) {
        if (treemap.mapMode) return
        val count = checkedFiles().size
        if (count > 0) actions.entryItem(EntryMenuItem.SELECTION, getString(R.string.title_selected_count, count)) { showCheckedItems() }
    }
}
