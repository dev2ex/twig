package com.twig.app.ui

import android.os.CancellationSignal
import com.twig.app.index.FileIndexRuntime
import com.twig.app.index.IndexLibrary
import com.twig.core.XFile

internal const val INSTANT_INDEX_LIMIT = 50

internal data class InstantIndexHit(
    val library: IndexLibrary,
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
    .thenBy { it.library.source.id }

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
