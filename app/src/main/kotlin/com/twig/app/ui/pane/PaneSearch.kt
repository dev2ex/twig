package com.twig.app.ui.pane

import android.app.Application
import android.os.SystemClock
import com.twig.app.SafFileSystem
import com.twig.app.ui.pane.PaneViewModel.Companion.fileKey
import com.twig.app.ui.pane.PaneViewModel.FileNode
import com.twig.app.ui.pane.PaneViewModel.SearchNode
import com.twig.core.XFile
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import com.twig.app.ui.index.FileSearchEvent
import com.twig.app.ui.index.IndexBrowser
import com.twig.app.ui.index.searchFiles

/** Live state for one recursive wildcard search (owner directory fileKey -> this object). */
private class SearchState(
    val pattern: String,
    var index: com.twig.app.index.IndexSelection? = null,
    var truncated: Boolean = false,
    var failed: Boolean = false,
    val filter: com.twig.app.index.IndexFilter = com.twig.app.index.IndexFilter(),
    val sizeInput: Pair<String, String>? = null,
    var libraries: Map<String, com.twig.app.index.FileIndexSource> = emptyMap(),
    var scanning: Boolean = true,
    val results: MutableList<XFile> = mutableListOf(),
    var job: Job? = null,
) {
    val searchTerms = searchNameTerms(pattern)
    val deletedPaths = SearchDeletedPaths()
}

private class SearchDeletedPaths {
    private val entries = HashSet<Pair<String, String>>()
    private val directories = HashSet<Pair<String, String>>()

    fun add(files: List<XFile>) {
        for (file in files) {
            val key = file.scheme to file.path.trimEnd('/')
            entries.add(key)
            if (file.isDir && !file.isSymbolicLink && file.scheme != SafFileSystem.SCHEME) {
                directories.add(key)
            }
        }
    }

    fun contains(file: XFile): Boolean {
        if (entries.isEmpty()) return false
        val path = file.path.trimEnd('/')
        if (file.scheme to path in entries) return true
        if (directories.isEmpty()) return false
        var slash = path.lastIndexOf('/')
        while (slash >= 0) {
            if (file.scheme to path.substring(0, slash) in directories) return true
            slash = path.lastIndexOf('/', slash - 1)
        }
        return false
    }
}

internal class PaneSearch(
    private val app: Application,
    private val viewModelScope: kotlinx.coroutines.CoroutineScope,
    private val rebuild: () -> Unit,
    private val emitError: (String?) -> Unit,
) {
    private val searchState = HashMap<String, SearchState>()

    operator fun contains(key: String) = key in searchState

    /** A read-only view for one render. The running job and deletion tracking stay private. */
    class Rows(
        val header: SearchNode,
        val files: List<XFile>,
        val libraries: Map<String, com.twig.app.index.FileIndexSource>,
        val terms: List<String>,
    )

    fun rows(key: String, file: XFile, depth: Int): Rows? {
        val st = searchState[key] ?: return null
        val dirs = st.results.count { it.isDir }
        val header = SearchNode(
            file, depth, st.pattern, st.scanning,
            matchedFiles = st.results.size - dirs, matchedDirs = dirs,
            index = st.index, truncated = st.truncated, failed = st.failed, filter = st.filter,
            sizeInput = st.sizeInput,
        )
        return Rows(header, st.results, st.libraries, st.searchTerms)
    }

    fun cancel(key: String): Boolean {
        val search = searchState.remove(key) ?: return false
        search.job?.cancel()
        return true
    }

    fun clear() {
        searchState.values.forEach { it.job?.cancel() }
        searchState.clear()
    }

    fun foldIndexOutside(keep: Set<String>) {
        searchState.keys.filter { it.startsWith("f:index:") && "search:$it" !in keep }
            .forEach { cancel(it) }
    }

    fun retain(liveSearch: Set<String>, keepIndex: Boolean, removed: (String) -> Unit) {
        for (key in searchState.keys.toList()) {
            if (key in liveSearch || (keepIndex && key.startsWith("f:index:"))) continue
            cancel(key)
            removed(key)
        }
    }

    fun startSearch(
        root: XFile,
        pattern: String,
        forceLive: Boolean,
        selection: com.twig.app.index.IndexSelection?,
        filter: com.twig.app.index.IndexFilter,
        sizeInput: Pair<String, String>?,
        attached: () -> Unit,
    ) {
        val key = fileKey(root)
        cancel(key)
        val st = SearchState(pattern, filter = filter, sizeInput = sizeInput)
        searchState[key] = st
        attached()
        rebuild()
        var lastUi = 0L
        st.job = viewModelScope.launch {
            try {
                searchFiles(app, root, pattern, forceLive, selection, filter).collect { event ->
                    when (event) {
                        is FileSearchEvent.Source -> { st.index = event.selection }
                        is FileSearchEvent.Hit -> if (!st.deletedPaths.contains(event.file)) {
                            st.results.add(event.file)
                        }
                        is FileSearchEvent.Missing -> st.results.removeAll { it.path in event.paths }
                        is FileSearchEvent.Finished -> st.truncated = event.truncated
                        FileSearchEvent.Failed -> { st.results.clear(); st.index = null; st.failed = true }
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUi > 250 || event is FileSearchEvent.Source) {
                        rebuild()
                        // A slow render must not make the very next hit trigger another render.
                        lastUi = SystemClock.elapsedRealtime()
                    }
                }
            } finally {
                st.scanning = false
                rebuild()
            }
        }
    }

    internal fun removeDeletedSearchResults(files: List<XFile>) {
        if (files.isEmpty() || searchState.isEmpty()) return
        val deleted = SearchDeletedPaths().apply { add(files) }
        var changed = false
        for ((key, search) in searchState) {
            if (key.startsWith("f:index:")) continue
            if (search.scanning) search.deletedPaths.add(files)
            if (search.results.removeAll(deleted::contains)) changed = true
        }
        if (changed) rebuild()
    }

    fun startIndexSearch(
        node: FileNode?,
        pattern: String,
        filter: com.twig.app.index.IndexFilter,
        sizeInput: Pair<String, String>?,
        indexBrowser: IndexBrowser,
        attached: () -> Unit,
    ) {
        val key = fileKey(indexBrowser.anchor(node))
        cancel(key)
        val search = SearchState(pattern, filter = filter, sizeInput = sizeInput)
        searchState[key] = search
        attached()
        rebuild()
        search.job = viewModelScope.launch {
            try {
                val matches = indexBrowser.search(node, pattern, filter)
                search.libraries = matches.libraries
                search.results.addAll(matches.files)
                search.truncated = matches.truncated
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                search.failed = true
                emitError(e.message)
            } finally {
                search.scanning = false
                rebuild()
            }
        }
    }
}
