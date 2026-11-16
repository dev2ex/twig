package com.twig.app.ui

import android.content.Context
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexAccessException
import com.twig.app.index.IndexFilter
import com.twig.app.index.IndexSelection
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

/** One request uses one generation. Refresh always scans the requested directory. */
fun searchFiles(ctx: Context, root: XFile, pattern: String, forceLive: Boolean = false,
    selection: IndexSelection? = null, filter: IndexFilter = IndexFilter(),
): Flow<FileSearchEvent> = channelFlow {
    val context = coroutineContext
    var indexed = false
    try {
        if (Secrets.locked(ctx)) throw IndexAccessException()
        if (!forceLive) {
            val result = FileIndexes.runtime(ctx).search(root, selection, filter, searchMatcher(pattern),
                checkpoint = { context.ensureActive() },
                chosen = { indexed = true; trySendBlocking(FileSearchEvent.Source(it)).getOrThrow() },
                visit = { trySendBlocking(FileSearchEvent.Hit(it)).getOrThrow() })
            if (result != null) {
                send(FileSearchEvent.Finished(result))
                return@channelFlow
            }
        }
    } catch (e: java.util.concurrent.CancellationException) { throw e
    } catch (e: Exception) {
        if (indexed || e is SecurityException) {
            send(FileSearchEvent.Failed)
            return@channelFlow
        }
        // Optional storage failure before any indexed result: preserve live search.
    }
    send(FileSearchEvent.Source(null))
    var hits = 0
    try {
        scanSearchFiltered(root, pattern, FileIndexes.observations(ctx, "search"), filter::accepts).collect {
            context.ensureActive()
            if (Secrets.locked(ctx)) throw IndexAccessException()
            send(FileSearchEvent.Hit(it)); hits++
        }
        send(FileSearchEvent.Finished(hits >= 5000))
    } catch (e: java.util.concurrent.CancellationException) { throw e
    } catch (_: Exception) { send(FileSearchEvent.Failed) }
}.flowOn(Dispatchers.IO)
