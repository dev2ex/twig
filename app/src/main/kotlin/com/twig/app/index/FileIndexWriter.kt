package com.twig.app.index

import java.io.Closeable

/**
 * Optional observation sink. Calls consume at most BATCH_SIZE entries in one
 * transaction. A write failure disables this sink and never fails the live task.
 * Every directory must receive a listing, including empty directories. Symlinks
 * are leaves; adapters must not follow them or pass descendants through them.
 */
class FileIndexWriter internal constructor(
    private val repository: FileIndexRepository,
    val scopeId: Long,
    val generation: Long,
    private val rootKey: String,
    internal val policyVersion: Int,
) : Closeable {
    private var ended = false
    private var maxDepth = 0
    private val pending = ArrayList<Pair<String, IndexEntry>>(BATCH_SIZE)
    var failure: Exception? = null
        private set

    /** False means optional observation has stopped; keep running the original task. */
    fun listing(
        parentKey: String,
        entries: Iterable<IndexEntry>,
        state: IndexCoverage = IndexCoverage.COMPLETE,
        coveredMs: Long,
    ): Boolean = synchronized(repository.lock) {
        if (ended) return@synchronized false
        safely {
            for (entry in entries) append(parentKey, entry)
            flush()
            recordListing(parentKey, state, coveredMs)
        }
    }

    /** Stream a walker entry; at most one bounded batch waits in memory. */
    fun observe(parentKey: String, entry: IndexEntry): Boolean = synchronized(repository.lock) {
        if (ended) return@synchronized false
        safely { append(parentKey, entry) }
    }

    /** Every listing, including an empty or failed one, ends with this event. */
    fun listed(parentKey: String, state: IndexCoverage, coveredMs: Long): Boolean = synchronized(repository.lock) {
        if (ended) return@synchronized false
        safely {
            flush()
            recordListing(parentKey, state, coveredMs)
        }
    }

    private fun append(parentKey: String, entry: IndexEntry) {
        require(entry.key != rootKey) { "Listing escapes through the scope root" }
        pending += parentKey to entry
        if (pending.size == BATCH_SIZE) flush()
    }

    private fun parentDepth(parentKey: String): Int = repository.db.rawQuery(
        "SELECT kind,depth,listing_state FROM index_entries WHERE scope_id=? AND generation=? AND entry_key=?",
        arrayOf(scopeId.toString(), generation.toString(), parentKey),
    ).use {
        require(it.moveToFirst()) { "Listing parent was not observed" }
        require(it.getInt(0) == IndexKind.DIRECTORY.ordinal) { "Cannot traverse a non-directory" }
        require(it.getInt(2) == IndexCoverage.UNVISITED.ordinal) { "Directory already listed in this generation" }
        it.getInt(1)
    }

    private fun flush() {
        if (pending.isEmpty()) return
        if (!repository.withinBudget()) throw IndexStorageLimitException()
        repository.db.transaction {
            val depths = HashMap<String, Int>()
            for ((parent, entry) in pending) {
                val depth = depths.getOrPut(parent) { parentDepth(parent) } + 1
                repository.insert(scopeId, generation, entry, parent, depth)
                maxDepth = maxOf(maxDepth, depth)
            }
        }
        pending.clear()
    }

    private fun recordListing(parentKey: String, state: IndexCoverage, coveredMs: Long) {
        require(state != IndexCoverage.UNVISITED)
        parentDepth(parentKey)
        repository.db.execSQL("UPDATE index_entries SET listing_state=?,covered_ms=? WHERE scope_id=? AND generation=? AND entry_key=?",
            arrayOf(state.ordinal, coveredMs, scopeId, generation, parentKey))
    }

    /**
     * COMPLETE is a producer's normal termination, not a coverage assertion.
     * The repository derives coverage from every observed listing. Cancellation,
     * failure and storage limits always discard staging data.
     */
    fun finish(outcome: IndexAttempt = IndexAttempt.COMPLETE): Boolean = synchronized(repository.lock) {
        if (ended) return@synchronized false
        require(outcome !in setOf(IndexAttempt.RUNNING, IndexAttempt.INTERRUPTED))
        safely {
            if (outcome in setOf(IndexAttempt.COMPLETE, IndexAttempt.PARTIAL, IndexAttempt.LIMITED)) {
                flush()
                foldCoverage()
                if (outcome != IndexAttempt.COMPLETE) repository.db.execSQL(
                    "UPDATE index_entries SET subtree_state=? WHERE scope_id=? AND generation=? AND entry_key=? AND subtree_state=?",
                    arrayOf(IndexCoverage.PARTIAL.ordinal, scopeId, generation, rootKey, IndexCoverage.COMPLETE.ordinal),
                )
            }
            repository.finished(this, outcome)
            pending.clear()
            ended = true
        }
    }

    private fun foldCoverage() {
        val db = repository.db
        // Directory depths come from actual listing parents. Indexed parent lookups
        // fold coverage in O(entries), with one bounded update per depth level.
        for (depth in maxDepth downTo 0) db.transaction {
            db.execSQL("""UPDATE index_entries SET subtree_state=CASE
                WHEN listing_state=${IndexCoverage.UNREADABLE.ordinal} THEN ${IndexCoverage.UNREADABLE.ordinal}
                WHEN listing_state<>${IndexCoverage.COMPLETE.ordinal} THEN ${IndexCoverage.PARTIAL.ordinal}
                WHEN EXISTS (SELECT 1 FROM index_entries c WHERE c.scope_id=index_entries.scope_id
                    AND c.generation=index_entries.generation AND c.parent_key=index_entries.entry_key
                    AND ((c.kind=${IndexKind.DIRECTORY.ordinal} AND c.subtree_state<>${IndexCoverage.COMPLETE.ordinal})
                        OR c.kind=${IndexKind.UNSUPPORTED.ordinal})) THEN ${IndexCoverage.PARTIAL.ordinal}
                ELSE ${IndexCoverage.COMPLETE.ordinal} END,
                covered_ms=CASE WHEN covered_ms IS NULL THEN (SELECT MAX(c.covered_ms) FROM index_entries c
                    WHERE c.scope_id=index_entries.scope_id AND c.generation=index_entries.generation
                    AND c.parent_key=index_entries.entry_key AND c.kind=${IndexKind.DIRECTORY.ordinal})
                    ELSE MAX(covered_ms,COALESCE((SELECT MAX(c.covered_ms) FROM index_entries c
                    WHERE c.scope_id=index_entries.scope_id AND c.generation=index_entries.generation
                    AND c.parent_key=index_entries.entry_key AND c.kind=${IndexKind.DIRECTORY.ordinal}),covered_ms)) END
                WHERE scope_id=? AND generation=? AND depth=? AND kind=?""".trimIndent(),
                arrayOf(scopeId, generation, depth, IndexKind.DIRECTORY.ordinal))
        }
    }

    private inline fun safely(action: () -> Unit): Boolean {
        return try {
            action()
            true
        } catch (e: Exception) {
            failure = e
            ended = true
            pending.clear()
            // Best effort: process-death recovery removes staging if even this
            // small cleanup transaction cannot be written (e.g. a full disk).
            try {
                repository.finished(this, when (e) {
                    is java.util.concurrent.CancellationException -> IndexAttempt.CANCELLED
                    is IndexStorageLimitException -> IndexAttempt.STORAGE_LIMIT
                    else -> IndexAttempt.FAILED
                })
            } catch (_: Exception) {
                repository.abandon(this)
            }
            if (e is java.util.concurrent.CancellationException) throw e
            false
        }
    }

    /** Closing without normal completion cannot publish a partial traversal. */
    override fun close() { finish(IndexAttempt.CANCELLED) }

    companion object { internal const val BATCH_SIZE = 256 }
}

private class IndexStorageLimitException : RuntimeException("File index storage budget reached")
