package com.twig.app.ui.pane

import android.app.Application
import android.os.SystemClock
import com.twig.app.R
import com.twig.app.ui.pane.PaneViewModel.Companion.fileKey
import com.twig.app.ui.pane.PaneViewModel.FileNode
import com.twig.app.ui.pane.PaneViewModel.InfoNode
import com.twig.app.ui.pane.PaneViewModel.Node
import com.twig.core.FsRegistry
import com.twig.core.XFile
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.twig.app.ui.index.directoryStats
import com.twig.app.ui.index.selectionStats

/** Live state for one recursive directory scan (properties card directory fileKey -> this object). */
private class DirScanState(
    var stat: DirStat = DirStat(),
    var scanning: Boolean = true,
    var job: Job? = null,
)

internal class PaneProperties(
    private val app: Application,
    private val viewModelScope: kotlinx.coroutines.CoroutineScope,
    private val dispatcher: () -> kotlinx.coroutines.CoroutineDispatcher,
    private val rebuild: () -> Unit,
    private val str: (Int) -> String,
    private val refreshParent: (XFile) -> Unit,
) {
    private val io get() = dispatcher()
    /** File key (fileKey) for which the properties card is open; the card content is cached and dropped when closed/folded. */
    private val infoOpen = LinkedHashSet<String>()
    private data class SelectionInfo(val anchor: String, val targets: List<XFile>, val scan: DirScanState)
    private var selectionInfo: SelectionInfo? = null
    private val infoCache = HashMap<String, com.twig.app.FileInfo.Details>()
    private val infoLoads = HashMap<String, Job>()
    /** Currently selected tab on the card, already-computed hashes, keys currently computing. */
    private val infoTab = HashMap<String, Int>()
    private val requestedInfoTab = HashMap<String, Int>()
    private val hashCache = HashMap<String, List<Pair<String, String>>>()
    private val hashing = HashMap<String, Job>()
    /** Recursive stats for a directory properties card: directory fileKey -> live state (the card closing/folding cancels — see [rebuild]). */
    private val dirScan = HashMap<String, DirScanState>()

    fun close(key: String) {
        infoOpen.remove(key)
        stopDirScan(key)
    }

    fun toggleIndexInfo(anchor: XFile, load: () -> com.twig.app.FileInfo.Details) {
        val key = fileKey(anchor)
        if (!infoOpen.remove(key)) {
            infoOpen.add(key)
            val job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                try {
                    val details = withContext(io) { load() }
                    if (key in infoOpen) { infoCache[key] = details; rebuild() }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    if (key in infoOpen) {
                        infoCache[key] = com.twig.app.FileInfo.Details(emptyList(), str(R.string.index_read_failed))
                        rebuild()
                    }
                } finally { if (infoLoads[key] === coroutineContext[Job]) infoLoads.remove(key) }
            }
            infoLoads[key]?.cancel()
            infoLoads[key] = job
            job.start()
        } else infoLoads.remove(key)?.cancel()
        rebuild()
    }

    /** Open or focus properties; shortcut page indices refer to the final section list. */
    fun showInfo(file: XFile, tab: Int = 0) {
        val key = fileKey(file)
        requestedInfoTab[key] = tab
        if (file.isDir && tab != 0 && dirScan[key]?.scanning == true) stopDirScan(key)
        if (key !in infoOpen) toggleInfo(file, tab)
        if (key !in infoLoads) applyRequestedInfoTab(key, file)
    }

    private fun applyRequestedInfoTab(key: String, file: XFile) {
        val requested = requestedInfoTab.remove(key) ?: return
        val details = infoCache[key] ?: return
        val last = com.twig.app.FileInfo.tabs(app, file, details).lastIndex.coerceAtLeast(0)
        selectInfoTab(InfoNode(file, 0, details), requested.coerceIn(0, last))
    }

    /** Snapshot the selection and attach its aggregate properties above the first selected row. */
    fun toggleSelectionInfo(rows: List<Node>, targets: List<XFile>, anchorKey: String? = null) {
        val selectedKeys = targets.mapTo(HashSet()) { fileKey(it) }
        val anchor = rows.filterIsInstance<FileNode>()
            .firstOrNull { fileKey(it.file) in selectedKeys && (anchorKey == null || it.key == anchorKey) } ?: return
        val previous = selectionInfo
        closeSelectionInfo()
        if (previous?.targets == targets && previous.anchor == anchor.key) {
            rebuild()
            return
        }
        val scan = DirScanState()
        selectionInfo = SelectionInfo(anchor.key, targets.toList(), scan)
        rebuild()
        scan.job = viewModelScope.launch {
            val start = SystemClock.elapsedRealtime()
            try {
                selectionStats(app, targets, io).collect {
                    scan.stat = it
                    rebuild()
                }
                val left = DIR_SCAN_MIN_SPIN_MS - (SystemClock.elapsedRealtime() - start)
                if (left > 0) kotlinx.coroutines.delay(left)
            } finally {
                scan.scanning = false
                rebuild()
            }
        }
    }

    fun closeSelectionInfo() {
        selectionInfo?.scan?.job?.cancel()
        selectionInfo = null
    }

    /**
     * Drop the properties card of the current selection. The refresh button clears the
     * selection itself, so the card describing it would be a snapshot of nothing.
     */
    fun clearSelectionInfo() {
        if (selectionInfo == null) return
        closeSelectionInfo()
        rebuild()
    }

    /** The next rebuild discards card caches and cancels their loading and directory scans. */
    fun closeAllInfo() {
        infoOpen.clear()
        closeSelectionInfo()
    }

    /** Same as above but takes a file directly (favorite rows have no matching [FileNode]; the menu's "Properties" entry uses this). */
    fun toggleInfo(file: XFile) = toggleInfo(file, 0)

    private fun toggleInfo(file: XFile, initialTab: Int) {
        val key = fileKey(file)
        if (!infoOpen.remove(key)) {
            infoOpen.add(key)
            if (file.isDir && initialTab == 0) startDirScan(key, file)
            if (!infoCache.containsKey(key)) {
                loadInfo(key, file)
            }
        } else {
            stopDirScan(key)
        }
        rebuild()
    }

    private fun loadInfo(key: String, file: XFile) {
        val job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val initial = withContext(io) {
                    runCatching { com.twig.app.FileInfo.initial(app, file) }
                        .getOrElse { com.twig.app.FileInfo.Details(emptyList(), it.message ?: str(R.string.info_failed)) }
                }
                if (key !in infoCache) publishInfo(key, file, initial)
                if (initial.sections.isEmpty()) return@launch
                val d = try {
                    kotlinx.coroutines.runInterruptible(io) { com.twig.app.FileInfo.load(app, file) }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Preserve basic fields and finish any loading placeholder on failure.
                    initial.copy(sections = initial.sections.map { it.copy(loading = false) })
                }
                publishInfo(key, file, d)
            } finally {
                if (infoLoads[key] === coroutineContext[Job]) {
                    infoLoads.remove(key)
                    if (key in infoOpen) applyRequestedInfoTab(key, file)
                }
            }
        }
        infoLoads[key] = job
        job.start()
    }

    private fun publishInfo(key: String, file: XFile, details: com.twig.app.FileInfo.Details) {
        if (key !in infoOpen) return
        val previous = infoCache[key]
        val selected = infoTab[key] ?: 0
        if (previous != null) {
            com.twig.app.FileInfo.tabs(app, file, previous).getOrNull(selected)?.title?.let { title ->
                infoTab[key] = com.twig.app.FileInfo.tabs(app, file, details)
                    .indexOfFirst { it.title == title }.coerceAtLeast(0)
            }
        }
        infoCache[key] = details
        rebuild()
    }

    fun exifRemoved(file: XFile) {
        val key = fileKey(file)
        hashing.remove(key)?.cancel()
        hashCache.remove(key)
        refreshParent(file)
        if (key !in infoOpen) return
        infoLoads.remove(key)?.cancel()
        // The initial sections omit Image, so keep the selected title until the full probe finishes.
        loadInfo(key, file)
    }

    internal suspend fun saveUnixField(file: XFile, field: com.twig.app.FileInfo.UnixField, value: Long): Boolean {
        if (field == com.twig.app.FileInfo.UnixField.MODIFIED) {
            val modified = withContext(io) {
                if (value <= 0 || !com.twig.app.FileInfo.supportsTimeEdit(file)) return@withContext null
                val fs = FsRegistry.of(file)
                if (!fs.setModifiedTime(file, value)) return@withContext null
                fs.stat(file.path)?.lastModified
            }
            refreshParent(file)
            if (modified == null || modified <= 0) return false
            val key = fileKey(file)
            infoCache[key]?.let { details ->
                val label = app.getString(com.twig.app.R.string.info_modified)
                publishInfo(key, file, details.copy(sections = details.sections.map { section ->
                    if (field !in section.unixEdits) section else section.copy(
                        rows = section.rows.map { if (it.first == label) label to com.twig.app.Format.time(modified, app) else it },
                        unixEdits = mapOf(field to modified)
                    )
                }))
            }
            return modified / 60000 == value / 60000
        }
        if (field != com.twig.app.FileInfo.UnixField.PERMISSIONS && value !in 0..com.twig.app.UnixFiles.MAX_OWNERSHIP_ID) return false
        val (section, saved) = withContext(io) {
            val fs = FsRegistry.of(file)
            val source = fs as? com.twig.core.UnixMetadataSource ?: return@withContext null to false
            val writer = fs as? com.twig.core.UnixMetadataWrite ?: return@withContext null to false
            val current = source.unixMetadata(file, includeContext = false) ?: return@withContext null to false
            if (field !in com.twig.app.FileInfo.unixEdits(file, current)) return@withContext null to false
            val requested = when (field) {
                com.twig.app.FileInfo.UnixField.MODIFIED -> return@withContext null to false
                com.twig.app.FileInfo.UnixField.PERMISSIONS ->
                    com.twig.core.TransferAttributes(mode = (current.mode and 0xE00) or (value.toInt() and 0x1FF))
                com.twig.app.FileInfo.UnixField.UID -> com.twig.core.TransferAttributes(uid = value)
                com.twig.app.FileInfo.UnixField.GID -> com.twig.core.TransferAttributes(gid = value)
            }
            fun matches(attributes: com.twig.core.UnixMetadata): Boolean =
                (requested.mode == null || attributes.mode and 0xFFF == requested.mode) &&
                    (requested.uid == null || attributes.uid == requested.uid) &&
                    (requested.gid == null || attributes.gid == requested.gid)
            if (!matches(current)) writer.applyMetadata(file, requested)
            val updated = source.unixMetadata(file) ?: return@withContext null to false
            val section = com.twig.app.FileInfo.unixSection(app, file, updated)
            section to (!updated.isSymbolicLink && matches(updated))
        }
        if (section != null) {
            val key = fileKey(file)
            infoCache[key]?.let { details ->
                publishInfo(key, file, details.copy(sections = details.sections.map {
                    if (it.title == section.title) section else it
                }))
            }
            refreshParent(file)
        }
        return saved
    }

    /**
     * Recursive stats for a directory's properties card (file count / dir count /
     * total size): scan begins when the Basic tab is selected, refreshing along the way.
     * Leaving Basic cancels unfinished work; completed stats remain until the card closes.
     * Closing the card (toggling via [toggleInfo] again / ✕) or collapsing the
     * directory (clean-up inside [rebuild]) cancels it — scanning large trees,
     * especially on network sources, is expensive and shouldn't keep running
     * when the card is no longer visible.
     */

    private fun startDirScan(key: String, dir: XFile, forceLive: Boolean = false,
        selection: com.twig.app.index.IndexSelection? = null,
    ) {
        dirScan.remove(key)?.job?.cancel()
        val st = DirScanState()
        dirScan[key] = st
        st.job = viewModelScope.launch {
            val t0 = SystemClock.elapsedRealtime()
            try {
                directoryStats(app, dir, io, forceLive, selection).collect {
                    st.stat = it
                    rebuild()
                }
                // If the scan finishes too quickly, keep the spinner a bit longer (see
                // DIR_SCAN_MIN_SPIN_MS): the numbers are already final, this half-second
                // only affects when the spinner stops.
                val left = DIR_SCAN_MIN_SPIN_MS - (SystemClock.elapsedRealtime() - t0)
                if (left > 0) kotlinx.coroutines.delay(left)
            } finally {
                st.scanning = false
                rebuild()
            }
        }
    }

    fun updateInfoStats(node: InfoNode, forceLive: Boolean = false, selected: com.twig.app.index.IndexSelection? = null) {
        if (node.file.scheme == "index") return
        if (node.selection) {
            val info = selectionInfo ?: return
            info.scan.job?.cancel()
            info.scan.stat = DirStat()
            info.scan.scanning = true
            info.scan.job = viewModelScope.launch {
                try {
                    selectionStats(app, info.targets, io, forceLive).collect { info.scan.stat = it; rebuild() }
                } finally {
                    info.scan.scanning = false
                    rebuild()
                }
            }
        } else if (fileKey(node.file) in infoOpen) {
            startDirScan(fileKey(node.file), node.file, forceLive, selected)
        }
        rebuild()
    }

    private fun stopDirScan(key: String) {
        dirScan.remove(key)?.job?.cancel()
    }

    /** For unit tests only: count of in-flight directory-recursive stat scans (must drop to zero after the card is closed/collapsed). */
    internal fun activeDirScans(): Int = dirScan.count { it.value.job?.isActive == true } +
        if (selectionInfo?.scan?.job?.isActive == true) 1 else 0

    /**
     * Switch the properties card's tab. Switching to Hash auto-starts computation
     * for local files; network files wait for the user
     * to tap "Compute" (a whole-file read — bandwidth/time is up to the user).
     */
    fun selectInfoTab(n: InfoNode, idx: Int) {
        if (n.selection || n.file.scheme == "index") return // Aggregate properties have only the Basic tab, with no single-file hash.
        val key = fileKey(n.file)
        requestedInfoTab.remove(key) // A manual tab choice supersedes a pending shortcut.
        infoTab[key] = idx
        if (n.file.isDir) {
            if (idx == 0 && key !in dirScan) startDirScan(key, n.file)
            else if (idx != 0 && dirScan[key]?.scanning == true) stopDirScan(key)
        }
        val page = com.twig.app.FileInfo.tabs(app, n.file, n.details, n.selection).getOrNull(idx)
        val isHash = page != null && page.section == null
        if (isHash && n.file.scheme == "file" && !hashCache.containsKey(key) && !hashing.containsKey(key)) {
            startHash(key, n.file)
        }
        rebuild()
    }

    /** Manual "compute hash" button on the Hash tab (network files). */
    fun computeHash(n: InfoNode) {
        if (n.selection || n.file.scheme == "index") return
        val key = fileKey(n.file)
        if (!hashCache.containsKey(key) && !hashing.containsKey(key)) startHash(key, n.file)
        rebuild()
    }

    private fun startHash(key: String, file: XFile) {
        hashing[key] = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val r = runCatching {
                withContext(io) { com.twig.app.FileInfo.hashes(file) }
            }
            if (hashing[key] !== coroutineContext[Job]) return@launch
            hashing.remove(key)
            if (infoOpen.contains(key)) {
                hashCache[key] = r.getOrElse { listOf(str(R.string.err_hash_failed) to (it.message ?: str(R.string.err_hash_read_error))) }
                rebuild()
            }
        }
        hashing.getValue(key).start()
    }

    fun finishRows(rows: MutableList<Node>) {
        selectionInfo?.let { info ->
            val index = rows.indexOfFirst { it.key == info.anchor }
            if (index < 0) closeSelectionInfo()
            else {
                val anchor = rows[index] as FileNode
                rows.add(index, InfoNode(anchor.file, anchor.depth + 1,
                    com.twig.app.FileInfo.selection(app, info.targets, info.scan.stat),
                    scanning = info.scan.scanning, selection = true, dirStat = info.scan.stat))
            }
        }
        // Auto-close and discard the cache of info cards whose containing directory was collapsed (so no card row was built).
        val liveInfo = rows.mapNotNullTo(HashSet()) { (it as? InfoNode)?.takeUnless { it.selection }?.let { n -> fileKey(n.file) } }
        infoOpen.retainAll(liveInfo)
        infoCache.keys.retainAll(infoOpen)
        infoLoads.keys.toList().forEach { key -> if (key !in infoOpen) infoLoads.remove(key)?.cancel() }
        infoTab.keys.retainAll(infoOpen)
        requestedInfoTab.keys.retainAll(infoOpen)
        hashCache.keys.retainAll(infoOpen)
        // If a card is gone (closed / collapsed), stop scanning its directory.
        dirScan.keys.toList().forEach { k -> if (k !in infoOpen) dirScan.remove(k)?.job?.cancel() }
    }

    fun append(rows: MutableList<Node>, key: String, file: XFile, depth: Int, expandableFile: Boolean, sqlite: Boolean) {
        if (infoOpen.contains(key)) {
            rows += InfoNode(
                file, depth + 1, infoCache[key],
                tab = infoTab[key] ?: 0,
                hashRows = hashCache[key],
                hashing = hashing.containsKey(key),
                dirStat = dirScan[key]?.stat,
                scanning = dirScan[key]?.scanning == true,
                expandableFile = expandableFile,
                sqlite = sqlite,
            )
        }
    }
}
