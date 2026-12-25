package com.twig.app.ui.index

import android.content.Context
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.view.Gravity
import androidx.appcompat.app.AlertDialog
import com.twig.app.Connections
import com.twig.app.R
import com.twig.app.SavedConnection
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexAccessException
import com.twig.app.index.IndexFilter
import com.twig.app.index.IndexSelection
import com.twig.app.index.ScanExclusions
import com.twig.app.index.ScanExclusionSettings
import com.twig.app.secure.Secrets
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import com.twig.app.ui.ScanLimits
import com.twig.app.ui.pane.accepts
import com.twig.app.ui.pane.globMatcher
import com.twig.app.ui.pane.keywordSearchMatcher
import com.twig.app.ui.pane.scanSearchFiltered
import com.twig.app.ui.pane.searchNameTerms

sealed class FileSearchEvent {
    data class Source(val selection: IndexSelection?) : FileSearchEvent()
    data class Hit(val file: XFile) : FileSearchEvent()
    data class Missing(val paths: Set<String>) : FileSearchEvent()
    data class Finished(val truncated: Boolean) : FileSearchEvent()
    data object Failed : FileSearchEvent()
}

/** Prepare once and reuse across all stored libraries in a request. */
internal class IndexNameQuery(pattern: String) {
    private val glob = pattern.any { it == '*' || it == '?' }
    val keywords: List<String> = searchNameTerms(pattern)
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
            val fs = FsRegistry.of(root)
            val read = FileIndexes.runtime(ctx).openRead(root,selection)
            if (selection != null && read == null) throw IndexAccessException()
            if (read != null) {
                val rules = ScanExclusions(root, ScanExclusionSettings.load(ctx, root))
                val query = IndexNameQuery(pattern)
                val pathsByParent = linkedMapOf<String, MutableList<String>>()
                read.use {
                    send(FileSearchEvent.Source(read.selection))
                    try {
                        read.forEach(filter = filter, limit = 5000, matches = query.matches, nameLikes = query.nameLikes,
                            checkpoint = { context.ensureActive(); if (hits >= 5000) throw IndexSearchLimitReached() },
                            rulesListed = { parent, entries -> rules.listed(read.file(parent), entries.map(read.file)) },
                            excludeDirectory = { rules.omitted(read.file(it)) }, maxDepth = ScanLimits.MAX_DEPTH + 1,
                        ) { entry, _, _, _ ->
                            val file = read.file(entry)
                            trySendBlocking(FileSearchEvent.Hit(file)).getOrThrow()
                            pathsByParent.getOrPut(file.parentPath) { ArrayList() }.add(file.path)
                            hits++
                        }
                    } catch (_: IndexSearchLimitReached) { read.validate() }
                }
                for ((parent, paths) in pathsByParent) {
                    context.ensureActive()
                    if (Secrets.locked(ctx)) throw IndexAccessException()
                    if (runCatching { FsRegistry.of(root) }.getOrNull() !== fs) break
                    val directory = XFile(root.scheme, parent, isDir = true)
                    val children = try {
                        if (fs is LocalFileSystem) fs.listForBrowsing(directory) else fs.list(directory)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        continue
                    }
                    context.ensureActive()
                    if (Secrets.locked(ctx)) throw IndexAccessException()
                    if (runCatching { FsRegistry.of(root) }.getOrNull() !== fs) break
                    // Document routes can return opaque paths that cannot be compared with indexed paths.
                    if (children.any { it.scheme != root.scheme }) continue
                    val present = children.mapTo(HashSet()) { it.path }
                    val missing = paths.filterNotTo(HashSet()) { it in present }
                    if (missing.isNotEmpty()) send(FileSearchEvent.Missing(missing))
                }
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

/** Match the live tree's entry. A backend's standalone stat can differ from its listing. */
internal fun resolveIndexedEntry(file: XFile): XFile? {
    val fs = FsRegistry.of(file)
    val parent = XFile(file.scheme, file.parentPath, isDir = true)
    val entries = if (fs is LocalFileSystem) fs.listForBrowsing(parent) else fs.list(parent)
    return entries.firstOrNull { it.path == file.path }
}

/** Resolve the current binding before touching the live source. */
internal fun resolveIndexedTarget(
    context: Context,
    file: XFile,
    sourceId: String?,
    connect: (SavedConnection) -> Unit = { Connections.ensure(context, it) },
): XFile {
    fun unreadable() = context.getString(R.string.err_read_failed, file.path)
    check(!Secrets.locked(context)) { unreadable() }
    val connection = sourceId?.let { id ->
        val library = FileIndexes.runtime(context).libraries().firstOrNull { it.source.id == id }
            ?: error(unreadable())
        library.connection
    }
    val scheme = connection?.let(Connections::schemeOf) ?: "file"
    check(scheme == file.scheme) { unreadable() }
    connection?.let(connect)
    return resolveIndexedEntry(file) ?: error(unreadable())
}

internal suspend fun <T> loadOpenTarget(read: () -> T): Result<T> = withContext(Dispatchers.IO) {
    try {
        Result.success(read())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
}

/** Keep the current screen visible when dispatch needs to wait for source I/O. */
internal suspend fun <T> withFileOpeningFeedback(context: Context, file: XFile, load: suspend () -> T): T = coroutineScope {
    val job = coroutineContext.job
    val content = FrameLayout(context).apply {
        val padding = (24 * resources.displayMetrics.density).toInt()
        setPadding(padding, padding, padding, padding)
        addView(ProgressBar(context), FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
        ))
    }
    val dialog = AlertDialog.Builder(context)
        .setTitle(R.string.info_loading)
        .setMessage(file.name)
        .setView(content)
        .setNegativeButton(android.R.string.cancel) { _, _ -> job.cancel() }
        .setOnCancelListener { job.cancel() }
        .show()
    try {
        async { load() }.await()
    } finally {
        dialog.dismiss()
    }
}
