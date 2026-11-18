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
        if (selection != null && FileIndexes.runtime(ctx).openRead(root,selection)?.use { true } != true) throw IndexAccessException()
        scanSearchFiltered(root, pattern, FileIndexes.observations(ctx, "search", useIndex = !forceLive, reused = { if (!indexed) { indexed=true; sourceSent=true; trySendBlocking(FileSearchEvent.Source(it)).getOrThrow() } }), filter::accepts).collect {
            context.ensureActive()
            if (Secrets.locked(ctx)) throw IndexAccessException()
            if (!sourceSent) { send(FileSearchEvent.Source(null)); sourceSent=true }
            send(FileSearchEvent.Hit(it)); hits++
        }
        if (!sourceSent) send(FileSearchEvent.Source(null))
        send(FileSearchEvent.Finished(hits >= 5000))
    } catch (e: java.util.concurrent.CancellationException) { throw e
    } catch (_: Exception) { send(FileSearchEvent.Failed) }
}.flowOn(Dispatchers.IO)
