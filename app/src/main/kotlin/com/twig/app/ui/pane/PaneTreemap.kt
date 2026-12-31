package com.twig.app.ui.pane

import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.EntryMenuItem
import com.twig.app.Format
import com.twig.app.R
import com.twig.app.databinding.FragmentPaneBinding
import com.twig.core.XFile
import com.twig.core.isMutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.twig.app.ui.DeleteUi
import com.twig.app.ui.MenuAct
import com.twig.app.ui.index.UsageNavigation
import com.twig.app.ui.index.UsageResult
import com.twig.app.ui.DANGER
import com.twig.app.ui.index.label
import com.twig.app.ui.index.readUsage

internal class PaneTreemap(
    private val pane: PaneFragment,
    private val binding: () -> FragmentPaneBinding?,
    private val setPathText: (XFile?) -> Unit,
    private val updateSelectionCount: () -> Unit,
    private val restoreTree: () -> Unit,
) {
    private val b get() = binding()!!

    var mapLibrary: com.twig.app.index.FileIndexSource? = null
        private set
    var mapMode = false
        private set
    private var mapIndexPolicy = true
    private var mapJob: kotlinx.coroutines.Job? = null
    private var mapScanner: TreemapScanner? = null
    private var mapIndexed: UsageNavigation? = null
    private var mapLoadJob: kotlinx.coroutines.Job? = null
    private var mapTarget: XFile? = null
    private val mapStack = ArrayList<TreemapEntry>()
    /** Multi-selection inside the treemap (toggled via the menu's "Select"); side-bar copy/move/delete/rename prefer it. */
    private val mapSelected = LinkedHashSet<TreemapEntry>()

    val selectionCount get() = mapSelected.size
    val selectedFiles get() = mapSelected.map { it.file }
    val infoTarget get() = mapSelected.singleOrNull()?.file ?: mapStack.lastOrNull()?.file ?: mapTarget

    /** Action bar "Treemap" toggle: for the green-highlighted directory / archive (current directory when nothing is highlighted). */
    fun actionTreemap() {
        if (mapMode) { exitTreemap(); return }
        val t = pane.viewModel.currentSelection() ?: pane.operationDirectory()
        if (t == null || (!t.isDir && !com.twig.fs.archive.Archives.isArchive(t))) {
            pane.toast(pane.getString(R.string.msg_pick_dir_first)); return
        }
        val indexed = pane.viewModel.state.value.rows.filterIsInstance<PaneViewModel.FileNode>()
            .firstOrNull { it.key==pane.viewModel.state.value.currentKey && it.indexBrowse }
        if (indexed != null) { enterTreemap(indexed.file, library = indexed.indexLibrary); return }
        if (t.isDir) pane.viewModel.noteChangedIn(t) else pane.noteSourceDirs(listOf(t))
        enterTreemap(t)
    }

    fun enterTreemap(target: XFile, forceLive: Boolean = false, library: com.twig.app.index.FileIndexSource? = null) {
        mapLibrary = library
        mapIndexPolicy = com.twig.app.index.ScanExclusionSettings.usageUseIndex(pane.requireContext())
        stopMapWork()
        mapStack.clear()
        clearMapSelection()
        mapTarget = target
        mapMode = true
        updateSelectionCount()
        b.list.visibility = View.GONE
        b.fastScroll.isEnabled = false
        b.tvEmpty.visibility = View.GONE
        pane.host?.onClipTargetChanged()
        b.mapPanel.visibility = View.VISIBLE
        b.map.visibility = View.VISIBLE
        showMapLoading(target)
        b.map.clear()
        b.map.onTapTile = { e ->
            if (e.isDir) {
                navigateMap(e)
            } else if (e.aggregated == 0) {
                if (mapLibrary != null) pane.transfer.withLiveSources(listOf(e.file)) { pane.opener.open(e.file) } else pane.opener.open(e.file)
            } else showUsageGroup(e)
        }
        b.map.onLongTile = { e -> if (e.aggregated == 0) treemapMenu(e) else showUsageGroup(e) }
        mapJob = pane.viewLifecycleOwner.lifecycleScope.launch {
            val scanner = TreemapScanner(pane.requireContext().cacheDir)
            mapScanner = scanner
            val ticker = launch { trackMapScan(scanner) }
            var prepared: UsageResult? = null
            var delivered = false
            try {
                val context = coroutineContext
                val app = pane.requireContext().applicationContext
                withContext(Dispatchers.IO) {
                    prepared = readUsage(app, target, scanner, forceLive, library=library) {
                        context.ensureActive()
                        if (scanner.stop) throw java.util.concurrent.CancellationException()
                    }
                }
                ticker.cancel()
                if (binding() == null || !mapMode) return@launch
                val result = prepared!!
                mapIndexed = if (result.library != null || result.indexed != null || result.layered) UsageNavigation(app, forceLive, result) else null
                delivered = true
                val root = result.root
                if (!root.incomplete) pane.viewModel.retainUsage(result.analysis, root)
                mapStack.clear()
                mapStack.add(root)
                renderMap()
            } catch (e: java.util.concurrent.CancellationException) { throw e
            } catch (_: Exception) {
                coroutineContext.ensureActive()
                if (binding() != null && mapMode && scanner === mapScanner) showMapReadError()
            } finally {
                ticker.cancel()
                if (!delivered) com.twig.app.index.FileIndexes.closeLater(prepared?.indexed)
            }
        }
    }

    private fun showMapLoading(file: XFile) {
        setPathText(file)
        b.ivPathIcon.setImageResource(pane.pathBarIcon(file))
        b.mapScanPath.visibility = View.GONE
        b.mapStatus.setText(R.string.info_loading)
        b.mapStatus.visibility = View.VISIBLE
    }

    private suspend fun trackMapScan(scanner: TreemapScanner) {
        while (true) {
            scanner.currentDirectory?.let { path ->
                b.mapStatus.text = pane.getString(R.string.treemap_scanning, scanner.scanned, Format.size(scanner.bytes))
                b.mapStatus.visibility = View.VISIBLE
                if (b.mapScanPath.text != path) b.mapScanPath.text = path
                b.mapScanPath.visibility = View.VISIBLE
            }
            kotlinx.coroutines.delay(200)
        }
    }

    private fun showMapReadError() {
        b.map.clear()
        b.mapScanPath.visibility = View.GONE
        b.mapStatus.setText(R.string.index_read_failed)
        b.mapStatus.visibility = View.VISIBLE
    }

    private fun navigateMap(entry: TreemapEntry) {
        mapLoadJob?.cancel()
        val snapshot = mapIndexed
        if (snapshot == null) {
            if (!entry.children.isNullOrEmpty()) { mapStack.add(entry); renderMap() }
            return
        }
        showMapLoading(entry.file)
        mapLoadJob = pane.viewLifecycleOwner.lifecycleScope.launch {
            val scanner = TreemapScanner(pane.requireContext().cacheDir)
            val ticker = launch { trackMapScan(scanner) }
            var prepared: UsageResult? = null
            var delivered = false
            try {
                val context = coroutineContext
                withContext(Dispatchers.IO) { prepared = snapshot.prepare(entry, scanner) { context.ensureActive() } }
                if (snapshot !== mapIndexed || !mapMode) return@launch
                snapshot.show(entry, prepared!!)
                delivered = true
                val root = mapStack.firstOrNull() ?: entry
                if (!root.incomplete && !entry.incomplete) pane.viewModel.retainUsage(snapshot.analysis, root, entry)
                mapStack.add(entry)
                renderMap()
            } catch (e: java.util.concurrent.CancellationException) { throw e
            } catch (_: Exception) {
                coroutineContext.ensureActive()
                if (binding() != null && mapMode && snapshot === mapIndexed) {
                    showMapReadError()
                    mapStack.clear(); clearMapSelection()
                    com.twig.app.index.FileIndexes.closeLater(mapIndexed); mapIndexed = null
                }
            } finally {
                ticker.cancel()
                if (!delivered) com.twig.app.index.FileIndexes.closeLater(prepared?.indexed)
            }
        }
    }

    private fun showUsageGroup(entry: TreemapEntry) {
        val parent = entry.parent?.file ?: mapTarget ?: return
        AlertDialog.Builder(pane.requireContext()).setTitle(entry.name)
            .setItems(arrayOf(pane.getString(R.string.treemap_reveal))) { _, _ -> pane.revealInSibling(parent) }
            .setNegativeButton(R.string.dialog_cancel, null).show()
    }

    private fun stopMapWork() {
        mapScanner?.stop = true
        mapScanner = null
        mapJob?.cancel(); mapJob = null
        mapLoadJob?.cancel(); mapLoadJob = null
        com.twig.app.index.FileIndexes.closeLater(mapIndexed)
        mapIndexed = null
    }

    private fun renderMap() {
        val cur = mapStack.lastOrNull() ?: return
        b.mapScanPath.visibility = View.GONE
        b.map.show(cur)
        val index = cur.index
        val indexLabel = index?.label(pane.requireContext(), compact = true, showTime = mapStack.size == 1).orEmpty()
        b.mapStatus.text = when {
            cur.incomplete && (index == null || index.candidate.scanState == com.twig.app.index.IndexScanState.COMPLETE) ->
                pane.getString(R.string.index_partial)
            !cur.incomplete && cur.children.isNullOrEmpty() -> pane.getString(R.string.treemap_empty)
            else -> ""
        }
        b.mapStatus.visibility = if (b.mapStatus.text.isEmpty()) View.GONE else View.VISIBLE
        val items = cur.children.orEmpty().sumOf { if (it.size > 0) it.aggregated.coerceAtLeast(1) else 0 }
        val summary = buildString {
            append(pane.getString(
                R.string.treemap_path_summary,
                pane.pathLabel(cur.file), Format.size(cur.size), items,
            ))
            if (indexLabel.isNotEmpty()) append(" · ").append(indexLabel)
        }
        b.tvPath.text = summary
        b.tvPath.contentDescription = summary
    }

    fun exitTreemap() {
        mapMode = false
        stopMapWork()
        mapTarget = null
        mapStack.clear()
        clearMapSelection()
        val bb = binding() ?: return
        bb.map.clear()
        bb.map.visibility = View.GONE
        bb.mapPanel.visibility = View.GONE
        bb.mapStatus.visibility = View.GONE
        bb.mapScanPath.visibility = View.GONE
        bb.list.visibility = View.VISIBLE
        pane.host?.onClipTargetChanged()
        restoreTree() // Restore path bar / empty state.
    }

    fun handleBack(): Boolean {
        if (!mapMode) return false
        if (mapStack.size > 1) {
            val parent = mapStack[mapStack.size - 2]
            mapStack.removeAt(mapStack.size - 1)
            mapStack.removeAt(mapStack.size - 1)
            navigateMap(parent)
        } else {
            exitTreemap()
        }
        return true
    }

    private fun toggleMapSelection(e: TreemapEntry) {
        if (!mapSelected.remove(e)) mapSelected.add(e)
        b.map.selectedKeys = mapSelected.mapTo(HashSet()) { TreemapView.keyOf(it) }
        updateSelectionCount()
        // Tile selection is the same input as the tree's checks (see selectionOrCurrent), so the host's write actions follow it too.
        pane.host?.onSelectionChanged()
    }

    fun clearMapSelection() {
        if (mapSelected.isEmpty()) return
        mapSelected.clear()
        binding()?.map?.selectedKeys = emptySet()
        updateSelectionCount()
        pane.host?.onSelectionChanged()
    }

    /** Tile menu = Select + tree's directory/file long-press menu (shared) + Delete. */
    private fun treemapMenu(e: TreemapEntry) {
        mapLibrary?.let { library ->
            pane.indexNodeMenu(PaneViewModel.FileNode(e.file,0,e.isDir,false,indexBrowse=true,indexLibrary=library,
                sourceConnection=com.twig.app.ConnectionStore.all(pane.requireContext()).firstOrNull { Connections.schemeOf(it)==e.file.scheme }))
            return
        }
        pane.viewLifecycleOwner.lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) { sizeScanActionFile(e.file) }
            if (binding() == null || !mapMode) return@launch
            e.file = file
            showTreemapMenu(e)
        }
    }

    private fun showTreemapMenu(e: TreemapEntry) = with(pane) {
        val actions = ArrayList<MenuAct>()
        actions.entryItem(EntryMenuItem.SELECT) { toggleMapSelection(e) }
        actions += fileMenu.commonFileActions(e.file, includeDelete = false)
        // The tile menu's own Delete (with the size confirmation dialog) also has to check whether the source is mutable — the common
        // delete in commonFileActions has already checked it; this one is a separate path, missing the check leaves a delete entry on read-only sources.
        if (e.file.isMutable()) {
            actions.entryItem(EntryMenuItem.DELETE, tint = DANGER) { confirmDeleteEntry(e) }
        }
        showEntryMenu(e.file, e.name, actions) {
            pane.noteSourceDirs(listOf(e.file))
        }
    }

    private fun confirmDeleteEntry(e: TreemapEntry) {
        DeleteUi.confirm(pane.requireContext(), pane.viewLifecycleOwner, listOf(e.file), onDeleted = pane.transfer::removeDeletedSearchResults) { success ->
            if (success) {
                e.parent?.children?.remove(e)
                var p = e.parent
                while (p != null) { p.size -= e.size; p = p.parent }
                while (mapStack.size > 1 && mapStack.last() === e) mapStack.removeAt(mapStack.size - 1)
                if (mapMode && mapStack.isNotEmpty()) renderMap()
            }
            pane.viewModel.refresh()
        }
    }

    fun onResume() {
        if (mapMode && mapLibrary == null && mapIndexPolicy != com.twig.app.index.ScanExclusionSettings.usageUseIndex(pane.requireContext())) {
            (mapStack.lastOrNull()?.file ?: mapTarget)?.let { enterTreemap(it) }
        }
    }

    fun destroyView() {
        stopMapWork()
        mapMode = false
        mapTarget = null
        mapStack.clear()
        mapSelected.clear()
    }
}
