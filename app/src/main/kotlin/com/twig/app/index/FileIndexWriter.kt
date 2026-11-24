package com.twig.app.index

import java.io.Closeable

internal sealed interface IndexWriteEvent {
    data class Entry(val parent: String, val entry: IndexEntry) : IndexWriteEvent
    data class Listed(val parent: String, val state: IndexListing, val time: Long) : IndexWriteEvent
}

/** Bounded observations. Short batch transactions never hold a lock during filesystem I/O. */
class FileIndexWriter internal constructor(
    private val repository: FileIndexRepository,
    val jobId: Long,
    internal val rootKey: String,
    excludedRoots: Set<String>,
    borrowedRoots: Set<String>,
) : Closeable {
    internal val excludedRoots = excludedRoots.toMutableSet()
    private var ended = false
    internal val borrowedRoots = borrowedRoots.toMutableSet()
    internal var disabled = false
    internal var conflicted = false
    internal var retainCompletedRoot = false
    internal val observedDirectories = DirectoryIds()
    internal val openDirectories = DirectoryIds()
    internal val completedDirectories = DirectoryIds()
    internal val additionalRoots = HashSet<String>()
    internal val scopeRoots: Set<String> get() = additionalRoots + rootKey
    private val pending = ArrayList<Pair<String, IndexEntry>>(BATCH_SIZE)
    private val events = ArrayList<IndexWriteEvent>()
    internal var bufferedListings = false
    internal var clockNanos: () -> Long = System::nanoTime
    private var batchStarted = 0L
    var failure: Exception? = null
        private set
    internal fun owns(path: String) = !disabled && (indexContains(rootKey, path) || additionalRoots.any { indexContains(it, path) }) &&
        excludedRoots.none { indexContains(it, path) } && borrowedRoots.none { indexContains(it, path) }
    fun listing(parentKey: String, entries: Iterable<IndexEntry>, state: IndexListing = IndexListing.COMPLETE, coveredMs: Long): Boolean =
        synchronized(repository.lock) {
            if (ended) return@synchronized false
            safely { for (entry in entries) append(parentKey, entry); completeListing(parentKey, state, coveredMs) }
        }
    fun observe(parentKey: String, entry: IndexEntry): Boolean = synchronized(repository.lock) {
        if (ended) false else safely { append(parentKey, entry) }
    }
    fun listed(parentKey: String, state: IndexListing, coveredMs: Long): Boolean = synchronized(repository.lock) {
        if (ended) false else safely { completeListing(parentKey, state, coveredMs) }
    }
    private fun append(parentKey: String, entry: IndexEntry) {
        require(entry.key != rootKey) { "Listing escapes through the scan root" }
        if (disabled) return
        if (bufferedListings) enqueue(IndexWriteEvent.Entry(parentKey, entry)) else {
            pending += parentKey to entry
            if (pending.size == BATCH_SIZE) flush()
        }
    }
    private fun completeListing(parent: String, state: IndexListing, time: Long) {
        if (bufferedListings) enqueue(IndexWriteEvent.Listed(parent, state, time))
        else { flush(); repository.listed(this, parent, state, time) }
    }
    private fun enqueue(event: IndexWriteEvent) {
        if (disabled) return
        val now = clockNanos()
        if (events.isEmpty()) batchStarted = now
        events += event
        if (events.size >= 1024 || now - batchStarted >= 50_000_000L) flush()
    }
    private fun flush() {
        if (pending.isEmpty() && events.isEmpty()) return
        if (!repository.withinBudget()) throw IndexStorageLimitException()
        if (events.isNotEmpty()) { repository.apply(this, events); events.clear() }
        if (pending.isNotEmpty()) { repository.observe(this, pending); pending.clear() }
    }
    fun finish(outcome: IndexAttempt = IndexAttempt.COMPLETE, publishCompleted: Boolean = true): Boolean = synchronized(repository.lock) {
        if (ended) return@synchronized false
        require(outcome !in setOf(IndexAttempt.RUNNING, IndexAttempt.INTERRUPTED))
        if (!publishCompleted) retainCompletedRoot = false
        safely {
            if (bufferedListings || outcome in setOf(IndexAttempt.COMPLETE, IndexAttempt.LIMITED)) flush()
            repository.finished(this, outcome); ended = true; pending.clear(); events.clear()
        }
    }
    private inline fun safely(action: () -> Unit): Boolean = try { action(); true } catch (error: Exception) {
        failure = error; pending.clear(); events.clear(); ended = true; conflicted = true
        try { repository.finished(this, when (error) {
            is java.util.concurrent.CancellationException -> IndexAttempt.CANCELLED
            is IndexStorageLimitException, is android.database.sqlite.SQLiteFullException -> IndexAttempt.STORAGE_LIMIT
            else -> IndexAttempt.FAILED
        }) } catch (_: Exception) { repository.abandon(this) }
        if (error is java.util.concurrent.CancellationException) throw error
        false
    }
    internal fun published(): Boolean = repository.published(this)

    override fun close() { finish(IndexAttempt.CANCELLED) }
    companion object { internal const val BATCH_SIZE = 256 }
}
class IndexStorageLimitException : java.io.IOException("File index storage limit reached")
internal fun indexContains(root: String, path: String): Boolean {
    if (path == root) return true
    var end = root.length
    while (end > 0 && root[end - 1] == '/') end--
    return path.length > end && path[end] == '/' && path.regionMatches(0, root, 0, end)
}
internal fun parentPath(path: String) = path.substringBeforeLast('/', "").ifEmpty { "/" }
