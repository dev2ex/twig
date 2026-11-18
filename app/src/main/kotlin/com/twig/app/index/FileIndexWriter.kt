package com.twig.app.index

import java.io.Closeable

/** Bounded observations. Short batch transactions never hold a lock during filesystem I/O. */
class FileIndexWriter internal constructor(
    private val repository: FileIndexRepository,
    val jobId: Long,
    internal val rootKey: String,
    internal val startMutation: Long,
    excludedRoots: Set<String>,
    borrowedRoots: Set<String>,
) : Closeable {
    internal val excludedRoots = excludedRoots.toMutableSet()
    private var ended = false
    internal val borrowedRoots = borrowedRoots.toMutableSet()
    internal var disabled = false
    internal var conflicted = false
    internal var retainCompletedBranches = false
    internal val observedDirectories = hashSetOf(rootKey)
    internal val openDirectories = HashSet<String>()
    internal val completedDirectories = HashSet<String>()
    internal val additionalRoots = HashSet<String>()
    internal val scopeRoots: Set<String> get() = additionalRoots + rootKey
    private val pending = ArrayList<Pair<String, IndexEntry>>(BATCH_SIZE)
    var failure: Exception? = null
        private set
    internal fun owns(path: String) = !disabled && (indexContains(rootKey, path) || additionalRoots.any { indexContains(it, path) }) &&
        excludedRoots.none { indexContains(it, path) } && borrowedRoots.none { indexContains(it, path) }
    fun listing(parentKey: String, entries: Iterable<IndexEntry>, state: IndexListing = IndexListing.COMPLETE, coveredMs: Long): Boolean =
        synchronized(repository.lock) {
            if (ended) return@synchronized false
            safely { for (entry in entries) append(parentKey, entry); flush(); repository.listed(this, parentKey, state, coveredMs) }
        }
    fun observe(parentKey: String, entry: IndexEntry): Boolean = synchronized(repository.lock) {
        if (ended) false else safely { append(parentKey, entry) }
    }
    fun listed(parentKey: String, state: IndexListing, coveredMs: Long): Boolean = synchronized(repository.lock) {
        if (ended) false else safely { flush(); repository.listed(this, parentKey, state, coveredMs) }
    }
    private fun append(parentKey: String, entry: IndexEntry) {
        require(entry.key != rootKey) { "Listing escapes through the scan root" }
        if (disabled) return
        pending += parentKey to entry
        if (pending.size == BATCH_SIZE) flush()
    }
    private fun flush() {
        if (pending.isEmpty()) return
        if (!repository.withinBudget()) throw IndexStorageLimitException()
        repository.observe(this, pending); pending.clear()
    }
    fun finish(outcome: IndexAttempt = IndexAttempt.COMPLETE, publishCompleted: Boolean = true): Boolean = synchronized(repository.lock) {
        if (ended) return@synchronized false
        require(outcome !in setOf(IndexAttempt.RUNNING, IndexAttempt.INTERRUPTED))
        if (!publishCompleted) retainCompletedBranches = false
        safely {
            if (outcome in setOf(IndexAttempt.COMPLETE, IndexAttempt.LIMITED)) flush()
            repository.finished(this, outcome); ended = true; pending.clear()
        }
    }
    private inline fun safely(action: () -> Unit): Boolean = try { action(); true } catch (error: Exception) {
        failure = error; pending.clear(); ended = true
        try { repository.finished(this, when (error) {
            is java.util.concurrent.CancellationException -> IndexAttempt.CANCELLED
            is IndexStorageLimitException, is android.database.sqlite.SQLiteFullException -> IndexAttempt.STORAGE_LIMIT
            else -> IndexAttempt.FAILED
        }) } catch (_: Exception) { repository.abandon(this) }
        if (error is java.util.concurrent.CancellationException) throw error
        false
    }
    override fun close() { finish(IndexAttempt.CANCELLED) }
    companion object { internal const val BATCH_SIZE = 256 }
}
class IndexStorageLimitException : java.io.IOException("File index storage limit reached")
internal fun indexContains(root: String, path: String) = path == root || path.startsWith(root.trimEnd('/') + "/")
internal fun parentPath(path: String) = path.substringBeforeLast('/', "").ifEmpty { "/" }
