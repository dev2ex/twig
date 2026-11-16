package com.twig.app.index

import java.io.Closeable

/** One immutable generation, pinned until close. Do not retain beyond the request. */
class FileIndexReader internal constructor(
    private val repository: FileIndexRepository,
    val candidate: IndexCandidate,
) : Closeable {
    private var closed = false

    fun totals(): IndexTotals = synchronized(this) {
        check(!closed)
        repository.totals(candidate)
    }

    /**
     * Stream entries through the existing name matcher after SQL size/time bounds.
     * The root is excluded, as in live search/statistics. Returns true on result
     * truncation, independently of the generation's coverage. Cancellation belongs
     * in checkpoint; its exception propagates and never changes stored coverage.
     */
    fun forEach(
        filter: IndexFilter = IndexFilter(),
        limit: Int = Int.MAX_VALUE,
        checkpoint: () -> Unit = {},
        matchesName: (String) -> Boolean = { true },
        visit: (entry: IndexEntry, parentKey: String, coverage: IndexCoverage, coveredMs: Long?) -> Unit,
    ): Boolean = synchronized(this) {
        check(!closed)
        require(limit >= 0)
        val conditions = ArrayList<String>()
        val bounds = ArrayList<String>()
        fun bound(column: String, operator: String, value: Long?) {
            if (value != null) { conditions += "$column$operator?"; bounds += value.toString() }
        }
        bound("size_bytes", ">=", filter.minBytes)
        bound("size_bytes", "<=", filter.maxBytes)
        bound("mtime_ms", ">=", filter.minMtimeMs)
        bound("mtime_ms", "<=", filter.maxMtimeMs)
        val where = if (conditions.isEmpty()) "" else " AND " + conditions.joinToString(" AND ")
        var count = 0
        repository.db.rawQuery("""${subtreeSql(candidate)}
            SELECT entry_key,path,name,kind,size_bytes,mtime_ms,parent_key,subtree_state,covered_ms
            FROM selected WHERE entry_key<>?$where""".trimIndent(),
            subtreeArgs(candidate) + candidate.directoryKey + bounds).use { c ->
            while (c.moveToNext()) {
                checkpoint()
                if (!matchesName(c.getString(2))) continue
                if (count >= limit) return@synchronized true
                visit(IndexEntry(c.getString(0), c.getString(1), c.getString(2), IndexKind.entries[c.getInt(3)],
                    c.nullableLong(4), c.nullableLong(5)), c.getString(6), IndexCoverage.entries[c.getInt(7)], c.nullableLong(8))
                count++
            }
        }
        false
    }

    /** Direct leaf details for one visible directory, never a recursive query per child. */
    internal fun children(key: String, limit: Int, checkpoint: () -> Unit, visit: (IndexEntry) -> Unit): Boolean = synchronized(this) {
        check(!closed)
        var count = 0
        repository.db.rawQuery("""SELECT entry_key,path,name,kind,size_bytes,mtime_ms FROM index_entries
            WHERE scope_id=? AND generation=? AND parent_key=? AND kind<>?
            ORDER BY size_bytes DESC,entry_key LIMIT ?""".trimIndent(),
            arrayOf(candidate.scopeId.toString(), candidate.generation.toString(), key,
                IndexKind.DIRECTORY.ordinal.toString(), (limit + 1).toString())).use { c ->
            while (c.moveToNext()) {
                checkpoint()
                if (count++ >= limit) return@synchronized true
                visit(IndexEntry(c.getString(0), c.getString(1), c.getString(2), IndexKind.entries[c.getInt(3)],
                    c.nullableLong(4), c.nullableLong(5)))
            }
        }
        false
    }

    override fun close() = synchronized(this) {
        if (!closed) { closed = true; repository.release(candidate) }
    }
}
