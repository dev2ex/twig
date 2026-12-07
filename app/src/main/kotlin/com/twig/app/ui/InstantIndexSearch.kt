package com.twig.app.ui

import android.os.CancellationSignal
import com.twig.app.index.FileIndexRuntime
import com.twig.app.index.IndexLibrary
import com.twig.core.XFile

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

    fun forEachMatch(name: String, mark: (start: Int, end: Int) -> Unit) {
        for (term in keywords) {
            var start = name.indexOf(term, ignoreCase = true)
            while (start >= 0) {
                mark(start, start + term.length)
                start = name.indexOf(term, start + 1, ignoreCase = true)
            }
        }
    }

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
