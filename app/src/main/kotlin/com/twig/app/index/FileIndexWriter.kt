package com.twig.app.index

import java.io.Closeable

/** One bounded observation buffer. Staging never modifies the shared visible tree. */
class FileIndexWriter internal constructor(
    private val repository: FileIndexRepository,
    val jobId: Long,
    internal val rootKey: String,
    internal val startRevision: Long,
    internal val startMutation: Long,
) : Closeable {
    private var ended = false
    internal val reusedKeys = HashSet<String>()
    private val pending = ArrayList<Pair<String, IndexEntry>>(BATCH_SIZE)
    var failure: Exception? = null
        private set

    fun listing(parentKey: String, entries: Iterable<IndexEntry>, state: IndexListing = IndexListing.COMPLETE,
        coveredMs: Long,
    ): Boolean = synchronized(repository.lock) {
        if (ended) return@synchronized false
        safely {
            for (entry in entries) append(parentKey, entry)
            flush(); repository.stageListed(jobId, parentKey, state, coveredMs)
        }
    }
    fun observe(parentKey: String, entry: IndexEntry): Boolean = synchronized(repository.lock) {
        if (ended) return@synchronized false
        safely { append(parentKey, entry) }
    }
    fun listed(parentKey: String, state: IndexListing, coveredMs: Long): Boolean = synchronized(repository.lock) {
        if (ended) return@synchronized false
        safely { flush(); repository.stageListed(jobId, parentKey, state, coveredMs) }
    }
    internal fun reused(key: String) = synchronized(repository.lock) { reusedKeys += key }
    private fun append(parentKey: String, entry: IndexEntry) {
        require(entry.key != rootKey) { "Listing escapes through the scan root" }
        pending += parentKey to entry
        if (pending.size == BATCH_SIZE) flush()
    }
    private fun flush() {
        if (pending.isEmpty()) return
        if (!repository.withinBudget()) throw IndexStorageLimitException()
        repository.stage(jobId, pending)
        pending.clear()
    }
    fun finish(outcome: IndexAttempt = IndexAttempt.COMPLETE): Boolean = synchronized(repository.lock) {
        if (ended) return@synchronized false
        require(outcome !in setOf(IndexAttempt.RUNNING, IndexAttempt.INTERRUPTED))
        safely {
            if (outcome in setOf(IndexAttempt.COMPLETE, IndexAttempt.LIMITED)) flush()
            repository.finished(this, outcome)
            ended = true; pending.clear()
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
