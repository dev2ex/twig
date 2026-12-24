package com.twig.app.ui.index

import android.content.Context
import android.os.CancellationSignal
import com.twig.app.index.FileIndexRuntime
import com.twig.app.index.FileIndexSource
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexLibrary
import com.twig.core.XFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import com.twig.app.ui.player.MediaStoreSearch

internal const val INSTANT_INDEX_LIMIT = 50

/** A hit from a stored library, or from the system media library when [library] is null. */
internal data class InstantIndexHit(
    val library: IndexLibrary?,
    val file: XFile,
    val relevance: InstantIndexRelevance,
)

internal data class InstantIndexRelevance(
    val inOrder: Boolean,
    val nameMatch: Int,
    val gap: Int,
)

internal class InstantIndexMatcher(private val query: String) {
    val nameQuery = IndexNameQuery(query)
    private val keywords = nameQuery.keywords

    fun relevance(name: String): InstantIndexRelevance {
        val nameMatch = when {
            name.equals(query, ignoreCase = true) -> 2
            name.startsWith(query, ignoreCase = true) -> 1
            else -> 0
        }
        var previousEnd = 0
        var gap = 0
        for ((index, term) in keywords.withIndex()) {
            val position = name.indexOf(term, previousEnd, ignoreCase = true)
            if (position < 0) return InstantIndexRelevance(false, nameMatch, Int.MAX_VALUE)
            if (index > 0) gap += position - previousEnd
            previousEnd = position + term.length
        }
        return InstantIndexRelevance(true, nameMatch, gap)
    }
}

internal val instantIndexOrder = compareByDescending<InstantIndexHit> { it.relevance.inOrder }
    .thenByDescending { it.relevance.nameMatch }
    .thenBy { it.relevance.gap }
    .thenComparator { a, b -> a.file.name.compareTo(b.file.name, ignoreCase = true) }
    .thenBy { it.file.path }
    .thenBy { it.library?.source?.id ?: "" }

internal fun searchInstantIndexLibrary(
    runtime: FileIndexRuntime,
    library: IndexLibrary,
    matcher: InstantIndexMatcher,
    cancellation: CancellationSignal? = null,
    includeDirectories: Boolean = true,
    includeFiles: Boolean = true,
    checkpoint: () -> Unit,
): List<InstantIndexHit> {
    val hits = ArrayList<InstantIndexHit>(INSTANT_INDEX_LIMIT)
    runtime.searchStored(
        library.source, library.root, matcher.nameQuery, checkpoint, cancellation = cancellation,
        matchLimit = INSTANT_INDEX_LIMIT,
        includeDirectories = includeDirectories, includeFiles = includeFiles,
    ) { file ->
        hits += InstantIndexHit(library, file, matcher.relevance(file.name))
        true
    }
    return hits
}

/**
 * Merge [added] into [current], keeping one row per backend path.
 *
 * A stored-library row wins over a media-library row for the same path: it carries the
 * library label and the index's own metadata. Rows from one library are never duplicated
 * by a later library that reaches the same path through an alias.
 */
internal fun mergeInstantIndexHits(
    current: List<InstantIndexHit>,
    added: List<InstantIndexHit>,
): List<InstantIndexHit> {
    if (added.isEmpty()) return current
    val merged = LinkedHashMap<String, InstantIndexHit>(current.size + added.size)
    for (hit in current + added) {
        val key = hit.file.scheme + "\u0000" + hit.file.path
        val existing = merged[key]
        if (existing == null || (existing.library == null && hit.library != null)) merged[key] = hit
    }
    return merged.values.sortedWith(instantIndexOrder)
}

@OptIn(ExperimentalCoroutinesApi::class)
private val indexSearchDispatcher = Dispatchers.IO.limitedParallelism(4)

internal data class InstantIndexSearchState(
    // Null includes libraries added between searches.
    var selectedSources: Set<FileIndexSource>? = null,
    var includeDirectories: Boolean = true,
    var includeFiles: Boolean = true,
) {
    var lastQuery = ""
}

internal data class InstantSearchPage(
    val hits: List<InstantIndexHit> = emptyList(),
    val matcher: InstantIndexMatcher? = null,
    val searching: Boolean = true,
    val failed: Boolean = false,
    val failedSources: Set<FileIndexSource> = emptySet(),
)

private suspend fun searchLibrary(
    runtime: FileIndexRuntime,
    library: IndexLibrary,
    matcher: InstantIndexMatcher,
    filters: InstantIndexSearchState,
): List<InstantIndexHit> = withContext(indexSearchDispatcher) {
    val queryContext = coroutineContext
    suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        continuation.resumeWith(runCatching {
            searchInstantIndexLibrary(runtime, library, matcher, signal,
                filters.includeDirectories, filters.includeFiles) { queryContext.ensureActive() }
        })
    }
}

private suspend fun searchMedia(context: Context, matcher: InstantIndexMatcher?) =
    withContext(Dispatchers.IO) {
        val queryContext = coroutineContext
        MediaStoreSearch.search(context, matcher) { queryContext.ensureActive() }.map { file ->
            val relevance = matcher?.relevance(file.name) ?: InstantIndexRelevance(true, 0, 0)
            InstantIndexHit(null, file, relevance)
        }
    }

/** Children publish on the caller's dispatcher. Cancelling the caller stops all sources. */
internal suspend fun runInstantSearch(
    context: Context,
    text: String,
    filters: InstantIndexSearchState,
    onLibraries: (Map<FileIndexSource, String>) -> Unit,
    onPage: (InstantSearchPage) -> Unit,
) {
    if (text.isNotEmpty()) delay(180)
    val failedSources = mutableSetOf<FileIndexSource>()
    var page = InstantSearchPage()
    fun append(matches: List<InstantIndexHit>) {
        if (matches.isEmpty()) return
        val hits = if (text.isEmpty()) matches else mergeInstantIndexHits(page.hits, matches)
        page = page.copy(hits = hits)
        onPage(page)
    }
    try {
        val matcher = if (text.isEmpty()) null else withContext(Dispatchers.Default) { InstantIndexMatcher(text) }
        page = page.copy(matcher = matcher)
        coroutineScope {
            if (filters.includeFiles) launch {
                val matches = try {
                    searchMedia(context, matcher)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@launch // MediaStore supplements the stored libraries.
                }
                append(matches)
            }
            val (runtime, libraries) = try {
                withContext(Dispatchers.IO) {
                    val runtime = FileIndexes.runtime(context)
                    runtime to runtime.libraries()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                page = page.copy(failed = true)
                return@coroutineScope
            }
            onLibraries(libraries.zip(indexLibraryLabels(context, libraries))
                .associate { (library, label) -> library.source to label })
            if (matcher == null || !(filters.includeDirectories || filters.includeFiles)) return@coroutineScope
            for (library in libraries) {
                if (filters.selectedSources?.contains(library.source) == false) continue
                launch {
                    val matches = try {
                        searchLibrary(runtime, library, matcher, filters)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failedSources.add(library.source)
                        return@launch
                    }
                    append(matches)
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        page = page.copy(failed = true)
    }
    onPage(page.copy(searching = false, failedSources = failedSources))
}
