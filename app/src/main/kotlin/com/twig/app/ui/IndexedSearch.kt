package com.twig.app.ui

import android.content.Context
import android.os.CancellationSignal
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexAccessException
import com.twig.app.index.IndexFilter
import com.twig.app.index.IndexEntry
import com.twig.app.index.IndexKind
import com.twig.app.index.parentPath
import com.twig.app.index.IndexSelection
import com.twig.app.index.ScanExclusions
import com.twig.app.index.ScanExclusionSettings
import com.twig.app.secure.Secrets
import com.twig.core.XFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn

sealed class FileSearchEvent {
    data class Source(val selection: IndexSelection?) : FileSearchEvent()
    data class Hit(val file: XFile) : FileSearchEvent()
    data class Finished(val truncated: Boolean) : FileSearchEvent()
    data object Failed : FileSearchEvent()
}

/** A necessary substring for SQL LIKE; the exact matcher still decides every result. */
internal fun indexSearchLike(pattern: String): String? {
    val parts = ArrayList<String>()
    val part = StringBuilder()
    fun flush() { if (part.isNotEmpty()) { parts += part.toString(); part.clear() } }
    for (c in pattern) {
        // Kotlin's Unicode ignoreCase folds i/k/s to non-ASCII characters too;
        // SQLite LIKE only folds ASCII. Keep only characters guaranteed not to
        // exclude a match, and avoid splitting surrogate pairs.
        val unsafe = c == '*' || c == '?' || c == '\u0000' || Character.isSurrogate(c) ||
            c.lowercaseChar() in "iks" || (c.code > 127 && (c.uppercaseChar() != c || c.lowercaseChar() != c))
        if (unsafe) flush() else part.append(c)
    }
    flush()
    val literal = parts.maxByOrNull { it.length } ?: return null
    return "%" + literal.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
}

/** Forward cancellation immediately, including while SQLite is filling a cursor window. */
internal suspend fun <T> cancellableIndexSearch(block: (CancellationSignal) -> T): T =
    suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        try {
            continuation.resume(block(signal))
        } catch (e: Exception) {
            continuation.resumeWithException(e)
        }
    }

/** One request uses one generation. Live updates apply the explicitly selected scan policy. */
fun searchFiles(ctx: Context, root: XFile, pattern: String, forceLive: Boolean = false,
    selection: IndexSelection? = null, filter: IndexFilter = IndexFilter(),
): Flow<FileSearchEvent> = channelFlow {
    val context = coroutineContext
    var hits = 0
    var sourceSent = false
    var indexed = false
    try {
        if (Secrets.locked(ctx)) throw IndexAccessException()
        val like = if (forceLive) null else indexSearchLike(pattern)
        if (like != null) {
            val read = FileIndexes.runtime(ctx).openRead(root,selection)
            if (selection != null && read == null) throw IndexAccessException()
            if (read != null) read.use {
                if (read.canSearchDirect()) {
                    val rules = ScanExclusions(root, ScanExclusionSettings.load(ctx, root))
                    val ready = object : LinkedHashMap<String, Boolean>(512,0.75f,true) {
                        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 512
                    }
                    fun permitted(path: String): Boolean {
                        ready[path]?.let { return it }
                        val directory = read.file(IndexEntry(path,path,path.substringAfterLast('/').ifEmpty { "/" },IndexKind.DIRECTORY))
                        if (path != read.selection.candidate.directoryKey && (!permitted(parentPath(path)) || rules.omitted(directory))) {
                            ready[path] = false
                            return false
                        }
                        rules.listed(directory,read.ruleFiles(path).map(read.file))
                        ready[path] = true
                        return true
                    }
                    val matches = searchMatcher(pattern)
                    send(FileSearchEvent.Source(read.selection))
                    cancellableIndexSearch { signal ->
                        read.searchCandidates(like,ScanLimits.MAX_DEPTH + 1, signal, { context.ensureActive() }) { entry, parent ->
                            val file = read.file(entry)
                            if (permitted(parent) && (!file.isDir || !rules.omitted(file)) && matches(file.name) && filter.accepts(file)) {
                                trySendBlocking(FileSearchEvent.Hit(file)).getOrThrow()
                                hits++
                            }
                            hits < 5000
                        }
                    }
                    send(FileSearchEvent.Finished(hits >= 5000))
                    return@channelFlow
                }
            }
        } else if (selection != null && FileIndexes.runtime(ctx).openRead(root,selection)?.use { true } != true) throw IndexAccessException()
        scanSearchFiltered(root, pattern, FileIndexes.observations(ctx, "search", useIndex = !forceLive, reused = { if (!indexed) { indexed=true; sourceSent=true; trySendBlocking(FileSearchEvent.Source(it)).getOrThrow() } }), filter::accepts).collect {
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
