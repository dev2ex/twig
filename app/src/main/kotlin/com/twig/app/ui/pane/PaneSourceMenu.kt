package com.twig.app.ui.pane

import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.twig.app.CompareStore
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.EntryMenuItem
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.SafFileSystem
import com.twig.app.SavedConnection
import com.twig.app.favoriteDisplayName
import com.twig.app.favoriteFullPath
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.core.isWritableDir
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.twig.app.ui.MenuAct
import com.twig.app.ui.terminal.TerminalActivity
import com.twig.app.ui.DANGER
import com.twig.app.ui.entryMenuActions
import com.twig.app.ui.item
import com.twig.app.ui.showActionMenu
import com.twig.app.ui.index.showGenerateIndex
import com.twig.app.ui.showNameInput
import com.twig.app.ui.compare.syncFromSaved

/**
 * Shared menu body for "directory rows that shouldn't be renamed/deleted" (favorites / server roots / top-level storage nodes / document tree roots):
 * select all children / properties / refresh / new / treemap / search + [commonFileActions] (minus copy/move/rename/delete —
 * acting on the real directory the favorite points to, the server root, or the storage root is either semantically confusing or pointless).
 * [includeCopy] brings "copy" back alone: copy is **read-source**, copying an entire document tree is a real need,
 * but move/rename/delete act on the real directory the grant points to (see [safRootMenu]).
 * "Select" doesn't pick this row itself (it isn't a copy/delete target); instead it's a two-state toggle: select-all / deselect-all direct children,
 * same as the search-result row.
 */
private fun PaneFragment.dirRowActions(
    node: PaneViewModel.Node,
    target: XFile,
    refresh: () -> Unit,
    includeFavorite: Boolean = true,
    includeShell: Boolean = true,
    includeCopy: Boolean = false,
): ArrayList<MenuAct> {
    val actions = ArrayList<MenuAct>()
    fileMenu.addSelectAllChildren(actions, node)
    actions.entryItem(EntryMenuItem.INFO) { viewModel.toggleInfo(target) }
    actions.entryItem(EntryMenuItem.REFRESH, run = refresh)
    if (target.isWritableDir()) {
        actions.entryItem(EntryMenuItem.NEW_FOLDER) {
            fileActions.performNewFolder(target)
        }
        actions.entryItem(EntryMenuItem.NEW_TEXT) { fileActions.performNewTextFile(target) }
    }
    actions.entryItem(EntryMenuItem.TREEMAP) { treemap.enterTreemap(target) }
    actions.entryItem(EntryMenuItem.SEARCH) { promptSearch(target) }
    if (supportsGoto(target, viewModel.connOf(target.scheme))) {
        actions.item(getString(R.string.action_goto_path), R.drawable.ic_goto) {
            promptGoto(node.key, target)
        }
    }
    actions += fileMenu.commonFileActions(
        target,
        includeEdit = false,
        includeFavorite = includeFavorite,
        includeShell = includeShell,
        includeCopy = includeCopy,
    )
    return actions
}

/**
 * Long-press menu for top-level storage nodes (internal storage / root / Apps / locked root): uses the [dirRowActions] set.
 * Previously this just `return`-ed with zero entries — but properties/search/treemap/new apply just as well to storage roots.
 */
internal fun PaneFragment.rootNodeMenu(node: PaneViewModel.FileNode) {
    val actions = dirRowActions(node, node.file, refresh = { viewModel.refreshNode(node) })
    // Removable volume: some ROMs don't let ordinary APIs read USB drives (MANAGE_EXTERNAL_STORAGE doesn't help either),
    // then SAF is the only path — the system picker jumps straight to this card / this USB drive.
    com.twig.app.StorageVolumes.of(node.file.path)?.initialUri?.let { uri ->
        actions.item(getString(R.string.volume_grant_saf), R.drawable.ic_folder) {
            host?.openSafPicker(uri)
        }
    }
    showEntryMenu(node.file, node.label ?: node.file.name, actions)
}

/**
 * Long-press menu for the document-tree (SAF) root row = [dirRowActions] + "Remove document tree".
 *
 * This row looks like a directory but is actually **a grant**: rename/delete/move act on the real directory the grant points to,
 * while what the user wants when long-pressing it is "remove this tree from the sidebar" — these two collide, and the consequence is the directory getting deleted.
 * So it goes through the "non-mutable directory" path, with **copy** brought back alone (pure read-source; copying an entire tree is a real use case).
 *
 * There's also no per-grant revocation entry in system settings — without this entry the only way out is clearing the app's data.
 */
internal fun PaneFragment.safRootMenu(node: PaneViewModel.FileNode) {
    val actions = dirRowActions(
        node, node.file,
        refresh = { viewModel.refreshNode(node) },
        includeCopy = true,
    )
    actions.item(getString(R.string.action_remove_saf), R.drawable.ic_close, DANGER) {
        confirmRemoveSaf(node.file)
    }
    showEntryMenu(node.file, node.file.name, actions)
}

private fun PaneFragment.confirmRemoveSaf(file: XFile) {
    AlertDialog.Builder(requireContext())
        .setMessage(getString(R.string.confirm_remove_saf, file.name))
        .setNegativeButton(R.string.dialog_cancel, null)
        .setPositiveButton(R.string.dialog_ok) { _, _ ->
            if (!SafFileSystem.release(requireContext(), file)) {
                toast(getString(R.string.saf_remove_failed)); return@setPositiveButton
            }
            viewModel.forgetSaf(file)
            host?.onSafGrantsChanged() // Refresh cached local routes and both panes as well as the SAF roots.
        }
        .show()
}

/**
 * Long-press menu for the favorite row = [dirRowActions] + "Remove favorite", minus "Add to favorite" (it already is one).
 * Directory-related items only make sense once we have the real directory; if the favorite hasn't been expanded yet (not connected / not unlocked), only "Remove favorite" remains.
 */
internal fun PaneFragment.favoriteMenu(node: PaneViewModel.FavoriteNode) {
    val actions = ArrayList<MenuAct>()
    val target = viewModel.favoriteTarget(node)
    if (target != null) {
        actions += dirRowActions(
            node, target,
            refresh = { viewModel.refreshFavorite(node) },
            includeFavorite = false,
        )
    }
    if (node.fav.kind == "restic") {
        actions.item(getString(R.string.restic_location_details), R.drawable.ic_info) {
            showResticLocation(com.twig.app.resticLocation(node.fav, node.conn))
        }
    }
    val label = favoriteDisplayName(node.fav, node.conn)
    actions.item(getString(R.string.action_rename), R.drawable.ic_rename) {
        promptRenameFavorite(node.fav, label)
    }
    actions.item(getString(R.string.action_remove_favorite), R.drawable.ic_star, DANGER) {
        confirmRemoveFavorite(node.fav, label)
    }
    val title = if (node.fav.kind == "restic") label else target?.name?.ifEmpty { null } ?: label
    val context = requireContext()
    showActionMenu(context, title, entryMenuActions(context, folder = true, actions))
}

internal fun PaneFragment.showResticLocation(location: com.twig.app.ResticLocation) {
    val dialog = AlertDialog.Builder(requireContext())
        .setTitle(R.string.restic_location_details)
        .setMessage(location.details(requireContext()))
        .setPositiveButton(R.string.dialog_ok, null)
        .show()
    dialog.findViewById<android.widget.TextView>(android.R.id.message)?.setTextIsSelectable(true)
}

private fun PaneFragment.confirmRemoveFavorite(fav: com.twig.app.Favorite, label: String) {
    AlertDialog.Builder(requireContext())
        .setMessage(getString(R.string.confirm_remove_favorite, label))
        .setNegativeButton(R.string.dialog_cancel, null)
        .setPositiveButton(R.string.dialog_ok) { _, _ -> viewModel.removeFavorite(fav) }
        .show()
}

/** Rename dialog: favorite / saved compare share the same interaction, writing to their respective Stores. */
private fun PaneFragment.promptRenameLabel(title: Int, current: String, onRenamed: (String) -> Unit) {
    val ctx = requireContext()
    val input = EditText(ctx).apply {
        setText(current)
        setSingleLine()
        setSelection(text.length)
    }
    AlertDialog.Builder(ctx)
        .setTitle(title)
        .setView(input)
        .setNegativeButton(R.string.dialog_cancel, null)
        .setPositiveButton(R.string.dialog_ok) { _, _ ->
            val name = input.text.toString().trim()
            if (name.isNotEmpty()) onRenamed(name)
        }
        .create().showNameInput(input)
}

private fun PaneFragment.promptRenameFavorite(fav: com.twig.app.Favorite, current: String) {
    promptRenameLabel(R.string.action_rename, current) { viewModel.renameFavorite(fav, it) }
}

/**
 * Long-press menu for a saved compare row: unlike favorites it can't be "expanded to see content" (it's two locations, not
 * a single browsable directory), so it gets "Show both paths" instead — rename / delete share the favorite row's interaction.
 */
internal fun PaneFragment.compareFavMenu(node: PaneViewModel.CompareNode) {
    val s = node.session
    val actions = ArrayList<MenuAct>()
    actions.item(getString(R.string.action_show_compare_paths), R.drawable.ic_compare) { showComparePaths(s) }
    // Sync doesn't need to enter the compare page first: the direction is fixed in the menu, the background scans and goes straight to the confirmation dialog
    // (see [syncFromSaved]). If the incremental switch is toggled in the dialog it's saved back to **this** favorite, not the global default.
    for (to in 0..1) {
        val toName = getString(if (to == 0) R.string.compare_side_left else R.string.compare_side_right)
        actions.item(getString(R.string.compare_sync_to, toName), R.drawable.ic_sync, DANGER) {
            syncFromSaved(
                requireContext(), viewLifecycleOwner.lifecycleScope, s, to,
                onOptions = { o -> CompareStore.updateOptions(requireContext(), s, o) },
                // Progress dialog pops up as usual, same set as paste/compress; the user can switch to background by tapping "Hide" themselves.
                onStarted = { showTransferBox() },
            )
        }
    }
    actions.item(getString(R.string.action_rename), R.drawable.ic_rename) {
        promptRenameLabel(R.string.action_rename, s.label) { name -> viewModel.renameCompare(s, name) }
    }
    actions.item(getString(R.string.compare_remove), R.drawable.ic_delete, DANGER) {
        confirmRemoveCompare(s)
    }
    showActionMenu(requireContext(), s.label, actions)
}

private fun PaneFragment.showComparePaths(s: com.twig.app.CompareSession) {
    val conns = ConnectionStore.all(requireContext()).associateBy { it.label() }
    // Same as the line under the favorite row: use favoriteFullPath, so the SAF side doesn't spread out an entire document URI.
    val left = favoriteFullPath(s.left, conns[s.left.connLabel])
    val right = favoriteFullPath(s.right, conns[s.right.connLabel])
    AlertDialog.Builder(requireContext())
        .setTitle(s.label)
        .setMessage(getString(R.string.compare_paths_msg, left, right))
        .setPositiveButton(R.string.dialog_ok, null)
        .show()
}

private fun PaneFragment.confirmRemoveCompare(s: com.twig.app.CompareSession) {
    AlertDialog.Builder(requireContext())
        .setMessage(getString(R.string.compare_remove_confirm, s.label))
        .setNegativeButton(R.string.dialog_cancel, null)
        .setPositiveButton(R.string.dialog_ok) { _, _ -> viewModel.removeCompare(s) }
        .show()
}

/** Favorite tap: local / network → expand directly; restic uses the saved password — only when there's no saved password does it prompt; failure shows the actual error. */
internal fun PaneFragment.onFavoriteClick(node: PaneViewModel.FavoriteNode) {
    val saved = if (node.fav.kind == "restic") {
        Prefs.resticPassword(requireContext(), node.fav.repoPath)
    } else null
    viewModel.toggleFavorite(node, saved) { ok, err ->
        if (!ok) {
            // Restic without a saved password → prompt; otherwise (network / saved password) just show the actual error.
            if (node.fav.kind == "restic" && saved == null) {
                promptFavoriteRestic(node)
            } else {
                toast(err ?: getString(R.string.err_operation_failed))
            }
        }
    }
}

private fun PaneFragment.promptFavoriteRestic(node: PaneViewModel.FavoriteNode) {
    promptResticPassword(node.fav.repoPath) { password, result ->
        viewModel.toggleFavorite(node, password, result)
    }
}

internal fun PaneFragment.promptResticPassword(
    repoPath: String,
    unlock: (String, (Boolean, String?) -> Unit) -> Unit,
) {
    val ctx = requireContext()
    val pw = EditText(ctx).apply {
        hint = getString(R.string.restic_password)
        inputType = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
    }
    val save = android.widget.CheckBox(ctx).apply { text = getString(R.string.restic_save_pw) }
    val box = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val p = (20 * resources.displayMetrics.density).toInt()
        setPadding(p, p / 2, p, 0); addView(pw); addView(save)
    }
    AlertDialog.Builder(ctx)
        .setTitle(R.string.restic_repo)
        .setView(box)
        .setNegativeButton(R.string.dialog_cancel, null)
        .setPositiveButton(R.string.dialog_ok) { _, _ ->
            val text = pw.text.toString()
            if (text.isEmpty()) return@setPositiveButton
            unlock(text) { ok, err ->
                if (ok) {
                    if (save.isChecked) Prefs.setResticPassword(ctx, repoPath, text)
                } else {
                    toast(err ?: getString(R.string.info_failed))
                }
            }
        }
        .show()
}

/**
 * Server long-press menu = the directory set when connected ([dirRowActions], aimed at the server root)
 * + the server's own Edit / Remove (SFTP additionally gets an SSH terminal and command shortcut).
 * The directory group only exists once the server has been connected at least once (so we have its root); otherwise it's just the original entries.
 * [dirRowActions]' terminal/command entries are turned off: the ones here land in the post-login default directory (home),
 * which is more useful than opening at root "/", and offering both would just duplicate.
 */
internal fun PaneFragment.serverMenu(node: PaneViewModel.ServerNode) {
    val conn = node.conn
    val actions = ArrayList<MenuAct>()
    val target = viewModel.serverTarget(node)
    if (target != null) {
        actions += dirRowActions(
            node, target,
            refresh = { viewModel.refreshServer(node) },
            includeShell = false,
        )
    } else if (!conn.isMediaServer()) {
        if (conn.type in com.twig.app.index.FileIndexes.hierarchicalTypes) actions.entryItem(EntryMenuItem.GENERATE_INDEX) {
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val root = withContext(Dispatchers.IO) { FsRegistry.of(Connections.ensure(requireContext().applicationContext, conn)).root() }
                    showGenerateIndex(requireActivity(), viewLifecycleOwner, root)
                } catch (e: java.util.concurrent.CancellationException) { throw e }
                catch (_: Exception) { toast(getString(R.string.index_read_failed)) }
            }
        }
        // Never connected in this session, so there is no root XFile yet — but the
        // jump still holds: revealUnder connects the server on its way down.
        actions.item(getString(R.string.action_goto_path), R.drawable.ic_goto) {
            promptGoto(node.key, null)
        }
    }
    actions.item(getString(R.string.server_edit), R.drawable.ic_edit) { host?.onEditServer(conn) }
    actions.item(getString(R.string.server_remove), R.drawable.ic_delete, DANGER) { confirmDeleteServer(conn) }
    if (conn.type == "sftp") {
        if (conn.hostKey.isNotEmpty()) {
            actions.item(getString(R.string.server_forget_hostkey), R.drawable.ic_close, DANGER) {
                confirmForgetHostKey(conn)
            }
        }
        actions.item(getString(R.string.terminal_menu), R.drawable.ic_terminal) { openTerminal(conn, dir = null) }
        actions.item(getString(R.string.cmd_shortcut), R.drawable.ic_play) {
            commandDialog.show(conn, null, "", getString(R.string.cmd_title_server, conn.shortLabel()))
        }
    }
    val context = requireContext()
    showActionMenu(context, conn.displayLabel(), entryMenuActions(context, folder = true, actions))
}

/** Open an SSH terminal (connect first if needed, on the IO thread). */
private fun PaneFragment.openTerminal(conn: SavedConnection, dir: String?) {
    toast(getString(R.string.ftp_connecting))
    viewLifecycleOwner.lifecycleScope.launch {
        val scheme = withContext(Dispatchers.IO) { viewModel.connSchemeBlocking(conn) }
        if (scheme == null) {
            toast(getString(R.string.terminal_failed))
        } else {
            TerminalActivity.start(requireContext(), scheme, conn.displayLabel(), dir)
        }
    }
}

/**
 * Forget the remembered host key (TOFU reset). After a server reinstall / hardware swap the fingerprint changes and
 * the connection gets refused, prompting to come here; after clearing, a new one is recorded on the next connect.
 * Also forgetServer: the SftpFileSystem in the registry is still holding the old knownHostKey, and unless it's unregistered,
 * the next expand will reuse it and still fail to connect.
 */
private fun PaneFragment.confirmForgetHostKey(conn: SavedConnection) {
    AlertDialog.Builder(requireContext())
        .setTitle(R.string.server_forget_hostkey)
        .setMessage(getString(R.string.server_forget_hostkey_msg, conn.hostKey))
        .setNegativeButton(R.string.dialog_cancel, null)
        .setPositiveButton(R.string.dialog_ok) { _, _ ->
            ConnectionStore.save(requireContext(), conn.copy(hostKey = ""))
            viewModel.forgetServer(conn.label())
            host?.siblingOf(this)?.viewModel?.forgetServer(conn.label())
            host?.refreshTrees()
            toast(getString(R.string.server_forget_hostkey_done))
        }
        .show()
}

private fun PaneFragment.confirmDeleteServer(conn: SavedConnection) {
    AlertDialog.Builder(requireContext())
        .setMessage(getString(R.string.confirm_delete_server, conn.displayLabel()))
        .setNegativeButton(R.string.dialog_cancel, null)
        .setPositiveButton(R.string.dialog_ok) { _, _ ->
            ConnectionStore.remove(requireContext(), conn)
            host?.refreshTrees()
        }
        .show()
}
