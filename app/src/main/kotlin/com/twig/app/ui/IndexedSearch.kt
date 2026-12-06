package com.twig.app.ui

import android.content.Context
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexAccessException
import com.twig.app.index.IndexFilter
import com.twig.app.index.IndexSelection
import com.twig.app.index.ScanExclusions
import com.twig.app.index.ScanExclusionSettings
import com.twig.app.secure.Secrets
import com.twig.core.XFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn

sealed class FileSearchEvent {
    data class Source(val selection: IndexSelection?) : FileSearchEvent()
    data class Hit(val file: XFile) : FileSearchEvent()
    data class Finished(val truncated: Boolean) : FileSearchEvent()
    data object Failed : FileSearchEvent()
}

/** Prepare once and reuse across all stored libraries in a request. */
internal class IndexNameQuery(pattern: String) {
    private val glob = pattern.any { it == '*' || it == '?' }
    val keywords: List<String> = (if (glob) pattern.split('*', '?').filter(String::isNotEmpty) else searchKeywords(pattern))
        .fold(mutableListOf<String>()) { terms, term ->
            if (terms.none { it.equals(term, ignoreCase = true) }) terms.add(term)
            terms
        }

    val matches = if (glob) globMatcher(pattern) else keywordSearchMatcher(keywords)
    val nameLikes = indexKeywordLikes(if (glob) listOf(pattern) else keywords)
    val exactNameLikes = if (glob) null else exactIndexNameLikes(keywords)
    val foldAscii = exactNameLikes != null && keywords.any { term -> term.any { it.lowercaseChar() in "iks" } }
}

/** Necessary SQL substrings, limited to the longest and most selective literals. */
private fun indexKeywordLikes(keywords: List<String>): List<String> =
    keywords.mapNotNull(::indexSearchLiteral).distinct().sortedByDescending { it.length }.take(8).map(::indexLiteralLike)

private fun indexLiteralLike(literal: String): String =
    "%" + literal.take(256).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

/** A complete SQL predicate for ASCII and uncased Unicode, with the ASCII folds below. */
private fun exactIndexNameLikes(keywords: List<String>): List<String>? {
    if (keywords.isEmpty() || keywords.size > 8) return null
    if (keywords.any { term ->
        term.length > 256 || term.any { c ->
            c == '\u0000' || Character.isSurrogate(c) ||
                (c.code > 127 && (c.isLowerCase() || c.isUpperCase() || c.isTitleCase()))
        }
    }) return null
    return keywords.map(::indexLiteralLike)
}

private fun indexSearchLiteral(pattern: String): String? {
    val parts = ArrayList<String>()
    val part = StringBuilder()
    fun flush() { if (part.isNotEmpty()) { parts += part.toString(); part.clear() } }
    for (c in pattern) {
        // Kotlin's Unicode ignoreCase folds i/k/s to non-ASCII characters too;
        // SQLite LIKE only folds ASCII. Keep only characters guaranteed not to
        // exclude a match, and avoid splitting surrogate pairs.
        val unsafe = c == '*' || c == '?' || c == '\u0000' || Character.isSurrogate(c) ||
            c.lowercaseChar() in "iks" || (c.code > 127 && (c.isLowerCase() || c.isUpperCase() || c.isTitleCase()))
        if (unsafe) flush() else part.append(c)
    }
    flush()
    return parts.maxByOrNull { it.length }
}

/** One request uses one generation. Live updates apply the explicitly selected scan policy. */
fun searchFiles(ctx: Context, root: XFile, pattern: String, forceLive: Boolean = false,
    selection: IndexSelection? = null, filter: IndexFilter = IndexFilter(),
): Flow<FileSearchEvent> = channelFlow {
    val context = coroutineContext
    var hits = 0
    var sourceSent = false
    try {
        if (Secrets.locked(ctx)) throw IndexAccessException()
        if (!forceLive) {
            val read = FileIndexes.runtime(ctx).openRead(root,selection)
            if (selection != null && read == null) throw IndexAccessException()
            if (read != null) read.use {
                val rules = ScanExclusions(root, ScanExclusionSettings.load(ctx, root))
                val query = IndexNameQuery(pattern)
                send(FileSearchEvent.Source(read.selection))
                try {
                    read.forEach(filter = filter, limit = 5000, matches = query.matches, nameLikes = query.nameLikes,
                        checkpoint = { context.ensureActive(); if (hits >= 5000) throw IndexSearchLimitReached() },
                        rulesListed = { parent, entries -> rules.listed(read.file(parent), entries.map(read.file)) },
                        excludeDirectory = { rules.omitted(read.file(it)) }, maxDepth = ScanLimits.MAX_DEPTH + 1,
                    ) { entry, _, _, _ ->
                        trySendBlocking(FileSearchEvent.Hit(read.file(entry))).getOrThrow()
                        hits++
                    }
                } catch (_: IndexSearchLimitReached) { read.validate() }
                send(FileSearchEvent.Finished(hits >= 5000))
                return@channelFlow
            }
        } else if (selection != null && FileIndexes.runtime(ctx).openRead(root,selection)?.use { true } != true) throw IndexAccessException()
        scanSearchFiltered(root, pattern, FileIndexes.observations(ctx, "search"), filter::accepts).collect {
            context.ensureActive()
            if (Secrets.locked(ctx)) throw IndexAccessException()
            if (!sourceSent) { send(FileSearchEvent.Source(null)); sourceSent=true }
            send(FileSearchEvent.Hit(it)); hits++
        }
        if (!sourceSent) send(FileSearchEvent.Source(null))
        send(FileSearchEvent.Finished(hits >= 5000))
    } catch (e: java.util.concurrent.CancellationException) { throw e
    } catch (_: Exception) {
        context.ensureActive()
        send(FileSearchEvent.Failed)
    }
}.flowOn(Dispatchers.IO)

private class IndexSearchLimitReached : RuntimeException(null, null, false, false)
