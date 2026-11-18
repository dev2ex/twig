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
    ): Boolean = walk(candidate.directoryKey, filter, limit, checkpoint, matchesName, visit)

    internal fun scanTree(key: String, maxDepth: Int, checkpoint: () -> Unit,
        visit: (IndexEntry, String, IndexScanState, Long?) -> Unit,
    ): Boolean = walk(key, IndexFilter(), Int.MAX_VALUE, checkpoint, { true }, visit, maxDepth)

    private fun walk(directoryKey: String, filter: IndexFilter, limit: Int, checkpoint: () -> Unit,
        matchesName: (String) -> Boolean, visit: (IndexEntry, String, IndexScanState, Long?) -> Unit,
        maxDepth: Int = Int.MAX_VALUE,
    ): Boolean = synchronized(this) {
        check(!closed)
        require(limit >= 0)
        val conditions = ArrayList<String>()
        val bounds = ArrayList<String>()
        fun bound(column: String, operator: String, value: Long?) {
            if (value != null) { conditions += "e.$column$operator?"; bounds += value.toString() }
        }
        bound("size_bytes", ">=", filter.minBytes)
        bound("size_bytes", "<=", filter.maxBytes)
        bound("mtime_ms", ">=", filter.minMtimeMs)
        bound("mtime_ms", "<=", filter.maxMtimeMs)
        val accepted = if (conditions.isEmpty()) "1" else conditions.joinToString(" AND ")
        val root = scanDirectory(directoryKey) ?: return@synchronized false
        if (root.second == IndexListing.UNREADABLE) return@synchronized false
        val pending = ArrayDeque<Pair<String, Int>>().apply { addLast(directoryKey to 0) }
        val seen = HashSet<String>().apply { add(directoryKey) }
        var count = 0
        var depthLimited = false
        while (pending.isNotEmpty()) {
            checkpoint()
            val (parent, depth) = pending.removeFirst()
            if (depth >= maxDepth) { depthLimited = true; continue }
            repository.db.rawQuery(searchChildrenSql(accepted),
                (bounds + arrayOf(parent, candidate.revision.toString(), candidate.revision.toString()) + bounds).toTypedArray()).use { c ->
                while (c.moveToNext()) {
                    checkpoint()
                    val key = c.getString(0)
                    val kind = IndexKind.entries[c.getInt(3)]
                    if (kind == IndexKind.DIRECTORY && seen.add(key)) {
                        if (depth + 1 >= maxDepth) depthLimited = true
                        else if (c.getInt(9) != IndexListing.UNREADABLE.ordinal) pending.addLast(key to depth + 1)
                    }
                    if (key == directoryKey || c.getInt(10) == 0 || !matchesName(c.getString(2))) continue
                    if (count >= limit) return@synchronized true
                    visit(IndexEntry(key, c.getString(1), c.getString(2), kind, c.nullableLong(4), c.nullableLong(5)),
                        c.getString(6), IndexScanState.entries[c.getInt(7)], c.nullableLong(8))
                    count++
                }
            }
        }
        depthLimited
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

    internal fun scanDirectory(key: String): Pair<IndexDirectory, IndexListing>? = synchronized(this) {
        check(!closed)
        repository.db.rawQuery("SELECT * FROM index_entries WHERE entry_key=? AND kind=? AND ${visibleSql()}",
            arrayOf(key, IndexKind.DIRECTORY.ordinal.toString(), candidate.revision.toString(), candidate.revision.toString())).use {
            if (!it.moveToFirst()) null else it.values().directory() to IndexListing.entries[it.getInt(it.getColumnIndexOrThrow("listing_state"))]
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
