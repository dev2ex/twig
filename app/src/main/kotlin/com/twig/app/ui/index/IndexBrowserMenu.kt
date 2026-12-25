package com.twig.app.ui.index

import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.twig.app.EntryMenuItem
import com.twig.app.R
import com.twig.app.index.ScanExclusionSettings
import com.twig.app.ui.pane.PaneViewModel.FileNode
import com.twig.core.FsRegistry
import com.twig.core.XFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.twig.app.ui.InfoCardTabs
import com.twig.app.ui.MenuAct
import com.twig.app.ui.pane.PaneFragment
import com.twig.app.ui.pane.PaneViewModel
import com.twig.app.ui.DANGER
import com.twig.app.ui.item
import com.twig.app.ui.showActionMenu

/** Browsing stored facts is offline. Resolve a connection only when a live action is invoked. */
internal fun PaneFragment.showIndexMenu(
    node: FileNode?,
    inMap: Boolean,
    search: () -> Unit,
    usage: (FileNode) -> Unit,
    slideshow: (XFile, FileNode) -> Unit,
    copy: (XFile) -> Unit,
    compress: (XFile) -> Unit,
) {
    val actions = ArrayList<MenuAct>()
    actions.entryItem(EntryMenuItem.INFO) {
        if (inMap) showIndexInfo(node) else viewModel.toggleIndexInfo(node)
    }
    if (node == null) {
        actions.item(getString(R.string.index_search_all), R.drawable.ic_search, run = search)
    } else if (node.file.isDir) {
        actions.entryItem(EntryMenuItem.SEARCH, run = search)
        actions.item(getString(R.string.index_delete), R.drawable.ic_delete, DANGER) { confirmDeleteIndex(node) }
    }
    if (node != null) {
        fun resolved(action: suspend (XFile) -> Unit) {
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val file = withContext(Dispatchers.IO) { viewModel.resolveIndexRoot(node) }
                    action(file)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    toast(e.message.orEmpty())
                }
            }
        }
        if (node.file.isDir) {
            actions.entryItem(EntryMenuItem.TREEMAP) { usage(node) }
            actions.entryItem(EntryMenuItem.GENERATE_INDEX, getString(R.string.index_regenerate)) {
                resolved { showGenerateIndex(requireActivity(), viewLifecycleOwner, it) }
            }
            actions.entryItem(EntryMenuItem.SLIDESHOW) { resolved { slideshow(it, node) } }
        }
        actions.entryItem(EntryMenuItem.COPY) { resolved { copy(it) } }
        actions.entryItem(EntryMenuItem.COMPRESS) { resolved { compress(it) } }
        actions.item(getString(R.string.index_go_to_directory), R.drawable.ic_pane_to_right) {
            resolved { file ->
                val sibling = host?.siblingOf(this) ?: return@resolved
                val directory = withContext(Dispatchers.IO) {
                    val path = if (file.isDir) file.path else file.parentPath
                    FsRegistry.of(file).stat(path) ?: XFile(file.scheme, path, true, canWrite = false)
                }
                sibling.mountPinnedDirectory(directory, null, file.takeUnless { it.isDir })
                host?.focusPane(sibling)
            }
        }
    }
    if (node == null) {
        showActionMenu(requireContext(), getString(R.string.index_title), actions)
    } else {
        showEntryMenu(node.file, node.label ?: node.file.name, actions)
    }
}

private fun PaneFragment.confirmDeleteIndex(node: FileNode) {
    var exclude = false
    val dialog = AlertDialog.Builder(requireContext()).setTitle(R.string.index_delete)
    if (!node.indexRecords && ScanExclusionSettings.canExcludeFromParent(node.file)) {
        dialog.setMultiChoiceItems(arrayOf(getString(R.string.index_delete_exclude)), booleanArrayOf(false)) { _, _, checked ->
            exclude = checked
        }
    }
    dialog.setNegativeButton(R.string.dialog_cancel, null)
        .setPositiveButton(R.string.action_delete) { _, _ ->
            viewModel.deleteIndex(node, exclude) { host?.siblingOf(this)?.viewModel?.reloadIndexBrowser() }
        }
        .show()
}

/** Map properties use the same stored Basic section as tree cards. */
internal fun PaneFragment.showIndexInfo(node: FileNode?) {
    viewLifecycleOwner.lifecycleScope.launch {
        try {
            val details = withContext(Dispatchers.IO) { viewModel.indexInfo(node) }
            if (view == null) return@launch
            val content = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
            val tabs = LinearLayout(requireContext())
            val text = TextView(requireContext()).apply {
                val density = resources.displayMetrics.density
                setPadding((24 * density).toInt(), (16 * density).toInt(), (24 * density).toInt(), (16 * density).toInt())
                setTextIsSelectable(true)
                text = details.sections.single().rows.joinToString("\n\n") { (label, value) -> "$label: $value" }
            }
            content.addView(tabs)
            content.addView(ScrollView(requireContext()).apply { addView(text) })
            val dialog = AlertDialog.Builder(requireContext()).setTitle(R.string.file_info).setView(content).create()
            InfoCardTabs.bind(tabs, listOf(getString(R.string.info_section_basic)), 0, 13f,
                onTab = {}, onClose = { dialog.dismiss() })
            dialog.show()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            toast(getString(R.string.index_read_failed))
        }
    }
}
