package com.twig.app.ui.pane

import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.app.index.ScanObservationFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import com.twig.app.ui.ScanLimits
import com.twig.app.ui.observedScan
import com.twig.app.ui.walkTree
import com.twig.app.ui.attempt

private const val SEARCH_MAX_DEPTH = ScanLimits.MAX_DEPTH
private const val SEARCH_MAX_RESULTS = 5000
private val keywordSeparator = Regex("[\\s\\p{Z}]+")

internal fun searchKeywords(pattern: String): List<String> = pattern.split(keywordSeparator).filter(String::isNotEmpty)

internal fun searchNameTerms(pattern: String): List<String> =
    if (pattern.any { it == '*' || it == '?' }) pattern.split('*', '?').filter(String::isNotEmpty)
    else searchKeywords(pattern)

/** Match a full-name glob or require every whitespace-separated keyword anywhere in the name. */
fun matchesSearchPattern(name: String, pattern: String): Boolean = searchMatcher(pattern)(name)

/** Prepare the name matcher once per operation. */
internal fun searchMatcher(pattern: String): (String) -> Boolean {
    if (pattern.any { it == '*' || it == '?' }) return globMatcher(pattern)
    return keywordSearchMatcher(searchKeywords(pattern))
}

internal fun keywordSearchMatcher(keywords: List<String>): (String) -> Boolean =
    { name -> keywords.all { name.contains(it, ignoreCase = true) } }

/** Compile a case-insensitive full-name glob with `*` and `?`. */
internal fun globMatcher(pattern: String): (String) -> Boolean {
    val parts = pattern.split('*')
    fun StringBuilder.appendPart(part: String) {
        for (c in part) append(if (c == '?') "." else Regex.escape(c.toString()))
    }
    val regex = buildString {
        append("(?i)")
        appendPart(parts.first())
        // The earliest match for each interior part leaves the most room for the rest.
        // Commit to it so repeated stars cannot cause a combinatorial search.
        for (i in 1 until parts.lastIndex) {
            if (parts[i].isEmpty()) continue
            append("(?>.*?")
            appendPart(parts[i])
            append(')')
        }
        if (parts.size > 1) {
            append(".*")
            appendPart(parts.last())
        }
    }
    val compiled = regex.toRegex()
    return compiled::matches
}

/**
 * Recursive wildcard search under [root] (both file and directory names
 * participate in matching), emitting each hit as it's found so the UI can show incremental progress without
 * waiting for the entire subtree to finish scanning. If a single directory listing fails (network blip /
 * permissions / disconnected server), skip it per the existing [FsRegistry.of] convention; don't abort the whole
 * search (consistent with [scanImages] / [TreemapScanner]). [SEARCH_MAX_RESULTS] / [SEARCH_MAX_DEPTH] protect
 * against huge directory trees or cyclic links overwhelming memory / UI.
 */
fun scanSearch(root: XFile, pattern: String, observations: ScanObservationFactory? = null): Flow<XFile> =
    scanSearchFiltered(root, pattern, observations) { true }

internal fun scanSearchFiltered(root: XFile, pattern: String, observations: ScanObservationFactory? = null,
    accepts: (XFile) -> Boolean,
): Flow<XFile> = channelFlow {
    val matches = searchMatcher(pattern)
    // If the source can search itself, hand off to it (media servers): the BFS below would mean one HTTP round
    // trip per layer of the virtual tree, so a single search pulls down the entire library.
    // ★ The wildcard syntax is our own; the server doesn't understand it — strip those characters and send the
    // keyword, then filter the results against the original pattern (so `*night*` still works).
    val native = try {
        (FsRegistry.of(root) as? com.twig.core.SearchSource)
            ?.search(root, pattern.filter { it != '*' && it != '?' }.trim(), SEARCH_MAX_RESULTS)
    } catch (e: java.util.concurrent.CancellationException) {
        throw e
    } catch (_: Exception) { null }
    if (native != null) {
        // ★ The server searches across **multiple fields** (verified: SearchTerm can hit OriginalTitle — searching
        // "ice" for a movie scraped as "Ice Age" still finds it). Filtering the results again by `name` would
        // discard all those hits — that's exactly why "the pre-scrape name can't be found": not because it
        // wasn't found, but because we filtered it out ourselves. So only re-filter when **the user explicitly
        // used wildcards** (then they want name-pattern matching).
        val byName = pattern.any { it == '*' || it == '?' }
        for (f in native) if ((!byName || matches(f.name)) && accepts(f)) send(f)
        return@channelFlow
    }
    observedScan(root, observations) { observation ->
        val context = coroutineContext
        var count = 0
        val result = walkTree(root, SEARCH_MAX_DEPTH + 1, forSize = false,
            stopped = { context.ensureActive(); count >= SEARCH_MAX_RESULTS }, observation = observation,
        ) { _, file ->
            if (matches(file.name) && accepts(file)) {
                // Preserve backpressure and every hit for a slow collector.
                trySendBlocking(file).getOrThrow()
                count++
            }
        }
        context.ensureActive()
        if (result.failedListings) throw com.twig.core.FsException("Could not read the starting directory")
        result.attempt(count >= SEARCH_MAX_RESULTS)
    }
}.flowOn(Dispatchers.IO)
