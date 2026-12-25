package com.twig.app.ui.index

import android.app.Application
import com.twig.app.FileInfo
import com.twig.app.R
import com.twig.app.index.FileIndexSource
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexBrowserEntry
import com.twig.app.index.IndexFilter
import com.twig.app.index.IndexScanState
import com.twig.app.index.IndexTotals
import com.twig.app.index.outermostRoots
import com.twig.app.index.toFile
import com.twig.app.ui.pane.PaneViewModel.Companion.fileKey
import com.twig.app.ui.pane.PaneViewModel.FileNode
import com.twig.core.XFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.twig.app.ui.FileIcons
import com.twig.app.ui.LanguagePref
import com.twig.app.ui.pane.PaneViewModel
import com.twig.app.ui.pane.accepts

/** Per-pane stored listings. The pane owns tree expansion, selection and search attachments. */
internal class IndexBrowser(
    private val app: Application,
    private val scope: CoroutineScope,
    private val io: () -> CoroutineDispatcher,
    private val sort: (String, List<XFile>) -> List<XFile>,
    private val changed: () -> Unit,
    private val reportError: (String?) -> Unit,
) {
    val root = XFile("index", "/", true, canWrite = false)
    private var sourcesById = emptyMap<FileIndexSource, FileNode>()
    val sources get() = sourcesById.values
    private val listings = HashMap<String, List<IndexBrowserEntry>>()
    private var epoch = 0L
    private var reloadJob: Job? = null
    val reloading get() = reloadJob != null

    fun anchor(node: FileNode?) = if (node == null) root else
        XFile("index", node.key, true, displayName = node.label ?: node.file.name, canWrite = false)

    private fun loadSources(): Map<FileIndexSource, FileNode> {
        val libraries = FileIndexes.runtime(app).libraries()
        return libraries.zip(indexLibraryLabels(app, libraries)).associate { (library, label) ->
            val connection = library.connection
            library.source to FileNode(library.root, 1, true, false,
                label = label, keyPrefix = "index:source:${library.source.id}:", indexLibrary = library.source,
                indexBrowse = true, indexRecords = true, sourceConnection = connection,
                sourceIcon = connection?.type?.let(FileIcons::sourceIconOfType) ?: R.drawable.ic_storage_root)
        }
    }

    fun openRoot() {
        val request = ++epoch
        scope.launch {
            try {
                val loaded = withContext(io()) { loadSources() }
                if (request != epoch) return@launch
                sourcesById = loaded
                changed()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (request == epoch) reportError(e.message)
            }
        }
    }

    private suspend fun read(node: FileNode): List<IndexBrowserEntry> {
        val worker = currentCoroutineContext()
        worker.ensureActive()
        return FileIndexes.runtime(app).browseLibrary(checkNotNull(node.indexLibrary), node.file, node.indexRecords) {
            worker.ensureActive()
        }
    }

    /** Always complete the pane's pending expansion, even for a superseded read. */
    fun open(node: FileNode, finished: (Boolean) -> Unit) {
        val request = epoch
        scope.launch {
            var loaded = false
            try {
                val rows = withContext(io()) { read(node) }
                if (request != epoch) return@launch
                listings[node.key] = sorted(node.key, node.file, rows)
                loaded = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (request == epoch) reportError(e.message)
            } finally {
                finished(loaded)
            }
        }
    }

    /** Retain visible rows on refresh, but discard them before foreground reauthorization. */
    fun reload(active: Boolean, opened: List<FileNode>, clearBeforeRead: Boolean) {
        val request = ++epoch
        val previous = reloadJob
        reloadJob = null
        previous?.cancel()
        if (clearBeforeRead) listings.clear()
        if (!active) {
            // The cancelled job no longer owns the reload flag, so publish its removal here.
            if (previous != null) changed()
            return
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val (available, fresh) = withContext(io()) {
                    val available = loadSources()
                    val schemes = available.values.mapTo(HashSet()) { it.file.scheme }
                    val fresh = HashMap<String, List<IndexBrowserEntry>>()
                    for (node in opened) {
                        if (node.file.scheme != "file" && node.file.scheme !in schemes) continue
                        try {
                            fresh[node.key] = read(node)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // One unavailable listing must not hide the remaining libraries.
                        }
                    }
                    available to fresh
                }
                if (request != epoch) return@launch
                sourcesById = available
                listings.clear()
                for (node in opened) {
                    fresh[node.key]?.let { listings[node.key] = sorted(node.key, node.file, it) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (request == epoch) reportError(e.message)
            } finally {
                if (reloadJob === coroutineContext[Job]) {
                    reloadJob = null
                    changed()
                }
            }
        }
        reloadJob = job
        changed()
        job.start()
    }

    /** Sort by record time where available, retaining the original metadata and totals. */
    private fun sorted(key: String, root: XFile, rows: List<IndexBrowserEntry>): List<IndexBrowserEntry> {
        val byPath = rows.associateBy { it.entry.path }
        val files = rows.map { row ->
            val file = row.entry.toFile(root.scheme)
            row.indexedMs?.let { file.copy(lastModified = it) } ?: file
        }
        return sort(key, files).map { byPath.getValue(it.path) }
    }

    fun resort(files: Map<String, XFile>) {
        for ((key, rows) in listings) {
            files[key]?.let { listings[key] = sorted(key, it, rows) }
        }
    }

    fun children(node: FileNode): List<FileNode> = listings[node.key].orEmpty().map { row ->
        val file = row.entry.toFile(node.file.scheme)
        FileNode(file, node.depth + 1, file.isDir && !file.isSymbolicLink, false,
            label = if (node.indexRecords) file.path else null,
            keyPrefix = if (node.indexRecords) "index:scope:${node.indexLibrary?.id}:${fileKey(file)}:" else node.keyPrefix,
            indexLibrary = node.indexLibrary, sourceConnection = node.sourceConnection,
            indexBrowse = true, indexEntry = row)
    }

    fun searchRow(file: XFile, depth: Int, owner: String, library: FileIndexSource?, terms: List<String>) =
        FileNode(file, depth, file.isDir && !file.isSymbolicLink, false,
            keyPrefix = "index:search:$owner:", indexLibrary = library,
            sourceConnection = sourcesById[library]?.sourceConnection, indexBrowse = true,
            searchTerms = terms, searchGroupKey = owner)

    class Matches(val files: List<XFile>, val libraries: Map<String, FileIndexSource>) {
        val truncated get() = files.size >= SEARCH_LIMIT
    }

    suspend fun search(node: FileNode?, pattern: String, filter: IndexFilter): Matches {
        val request = epoch
        val (available, matches) = withContext(io()) {
            val worker = currentCoroutineContext()
            val runtime = FileIndexes.runtime(app)
            val query = IndexNameQuery(pattern)
            val available = if (node == null) loadSources() else null
            val targets = available?.values ?: listOf(checkNotNull(node))
            val libraries = HashMap<String, FileIndexSource>()
            val files = ArrayList<XFile>()
            for (target in targets) {
                val library = checkNotNull(target.indexLibrary)
                runtime.searchStored(library, target.file, query, { worker.ensureActive() }) { file ->
                    if (filter.accepts(file) && libraries.putIfAbsent(fileKey(file), library) == null) files += file
                    files.size < SEARCH_LIMIT
                }
                if (files.size >= SEARCH_LIMIT) break
            }
            available to Matches(files, libraries)
        }
        if (available != null && request == epoch) sourcesById = available
        return matches
    }

    fun delete(node: FileNode, exclude: Boolean, finished: () -> Unit) {
        if (!node.indexBrowse || !node.file.isDir) return
        val library = node.indexLibrary ?: return
        epoch++
        scope.launch {
            try {
                withContext(io()) {
                    val runtime = FileIndexes.runtime(app)
                    if (node.indexRecords) runtime.deleteLibrary(library)
                    else runtime.deleteStored(node.file, exclude, library)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e.message)
            } finally {
                finished()
            }
        }
    }

    private companion object {
        const val SEARCH_LIMIT = 5000
    }

    /** Build a Basic-only card using private libraries, including disconnected sources. */
    fun info(node: FileNode?): FileInfo.Details {
        val runtime = FileIndexes.runtime(app)
        val available = runtime.libraries().map { it.source }
        val libraries = node?.indexLibrary?.let { source ->
            check(source in available) { LanguagePref.appContext(app).getString(R.string.index_read_failed) }
            listOf(source)
        } ?: available
        var file = node?.file ?: root
        var totals: IndexTotals? = null
        var directCounts: Pair<Long, Long>? = if (node == null) libraries.size.toLong() to 0L else null
        if (node != null && !file.isDir) {
            val library = checkNotNull(node.indexLibrary)
            val row = runtime.browseLibrary(library, file.copy(path = file.parentPath, isDir = true), false)
                .firstOrNull { it.entry.path == file.path }
            checkNotNull(row) { LanguagePref.appContext(app).getString(R.string.index_read_failed) }
            file = row.entry.toFile(file.scheme)
        } else {
            val parts = libraries.flatMap { library ->
                val directory = if (node != null)
                    runtime.openStoredRead(library, file)?.use { it.directory() } else null
                if (directory != null) {
                    file = directory.entry.toFile(file.scheme)
                    directCounts = directory.directDirectories.toLong() to directory.directLeaves.toLong()
                }
                if (directory != null && node?.indexRecords != true) {
                    listOf(directory.totals)
                } else if (node == null || node.indexRecords || file.path == "/") {
                    runtime.browseLibrary(library, file, true).outermostRoots().mapNotNull { row -> row.totals?.let { total ->
                        total.copy(directories = total.directories + if (row.entry.path == "/") 0 else 1)
                    } }
                } else error(LanguagePref.appContext(app).getString(R.string.index_read_failed))
            }
            totals = IndexTotals(
                parts.sumOf { it.files }, parts.sumOf { it.directories }, parts.sumOf { it.knownBytes },
                parts.sumOf { it.unknownSizeFiles }, parts.sumOf { it.unsupportedEntries },
                if (parts.all { it.exact }) IndexScanState.COMPLETE else IndexScanState.INTERRUPTED,
                parts.sumOf { it.skippedDirectories })
        }
        return FileInfo.stored(app, file,
            node?.label ?: node?.file?.name ?: LanguagePref.appContext(app).getString(R.string.index_title), totals, directCounts)
    }
}
