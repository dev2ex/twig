package com.twig.app.index

import java.io.Closeable

/** One source revision, pinned until close. Do not retain beyond the request. */
class FileIndexReader internal constructor(
    private val repository: FileIndexRepository,
    val candidate: IndexCandidate,
) : Closeable {
    private var closed = false

    fun totals(): IndexTotals = synchronized(this) {
        check(!closed)
        repository.directory(candidate.directoryKey, candidate.revision).totals
    }

    /**
     * Stream entries through the existing name matcher after SQL size/time bounds.
     * The root is excluded, as in live search/statistics. Returns true on result
     * truncation, independently of the snapshot's scan state. Cancellation belongs
     * in checkpoint; its exception propagates and never changes stored scan state.
     */
    fun forEach(
        filter: IndexFilter = IndexFilter(),
        limit: Int = Int.MAX_VALUE,
        checkpoint: () -> Unit = {},
        matchesName: (String) -> Boolean = { true },
        visit: (entry: IndexEntry, parentKey: String, coverage: IndexScanState, coveredMs: Long?) -> Unit,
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
        repository.db.rawQuery("""${subtreeSql()}
            SELECT entry_key,path,name,kind,size_bytes,mtime_ms,parent_key,scan_state,listed_ms
            FROM selected WHERE entry_key<>?$where""".trimIndent(),
            subtreeArgs(candidate) + candidate.directoryKey + bounds).use { c ->
            while (c.moveToNext()) {
                checkpoint()
                if (!matchesName(c.getString(2))) continue
                if (count >= limit) return@synchronized true
                visit(IndexEntry(c.getString(0), c.getString(1), c.getString(2), IndexKind.entries[c.getInt(3)],
                    c.nullableLong(4), c.nullableLong(5)), c.getString(6), IndexScanState.entries[c.getInt(7)], c.nullableLong(8))
                count++
            }
        }
        false
    }

    internal fun directory(key: String = candidate.directoryKey): IndexDirectory = synchronized(this) {
        check(!closed)
        repository.directory(key, candidate.revision)
    }

    internal fun directories(key: String, checkpoint: () -> Unit, visit: (IndexDirectory) -> Unit) = synchronized(this) {
        check(!closed)
        var count = 0
        repository.db.rawQuery("""SELECT * FROM index_entries WHERE parent_key=? AND kind=? AND ${visibleSql()}
            ORDER BY total_bytes DESC,entry_key LIMIT 2001""", arrayOf(key, IndexKind.DIRECTORY.ordinal.toString(),
                candidate.revision.toString(), candidate.revision.toString())).use { cursor ->
            while (cursor.moveToNext()) {
                checkpoint()
                if (count++ >= 2000) break
                visit(cursor.values().directory())
            }
        }
    }

    /** Direct leaves only; directory totals come from their stored summaries. */
    internal fun children(key: String, limit: Int, checkpoint: () -> Unit, visit: (IndexEntry) -> Unit): Boolean = synchronized(this) {
        check(!closed)
        var count = 0
        repository.db.rawQuery("""SELECT * FROM index_entries WHERE parent_key=? AND kind<>? AND ${visibleSql()}
            ORDER BY size_bytes DESC,entry_key LIMIT ?""", arrayOf(key, IndexKind.DIRECTORY.ordinal.toString(),
                candidate.revision.toString(), candidate.revision.toString(), (limit + 1).toString())).use { cursor ->
            while (cursor.moveToNext()) {
                checkpoint()
                if (count++ >= limit) return@synchronized true
                visit(cursor.values().entry())
            }
        }
        false
    }

    override fun close() = synchronized(this) {
        if (!closed) { closed = true; repository.release(candidate) }
    }
}
