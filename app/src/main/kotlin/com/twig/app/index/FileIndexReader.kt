package com.twig.app.index

import android.database.Cursor
import java.io.Closeable

/** Worker-owned live reader. Directory identity is stable; old data versions are not retained. */
class FileIndexReader internal constructor(
    private val repository: FileIndexRepository,
    val candidate: IndexCandidate,
) : Closeable {
    private var closed = false
    private val rootScope = candidate.rootPath == "/" && repository.hasRootExclusions()

    internal fun validate() {
        check(!closed)
        repository.validateRead(candidate.revision)
    }

    fun totals(): IndexTotals = synchronized(this) {
        validate()
        repository.directory(candidate.directoryKey).totals.also { validate() }
    }

    /**
     * Stream entries through the existing name matcher after SQL size/time bounds.
     * The root is excluded, as in live search/statistics. Returns true on result
     * truncation, independently of stored scan state. Cancellation belongs
     * in checkpoint; its exception propagates and never changes stored scan state.
     */
    fun forEach(
        filter: IndexFilter = IndexFilter(),
        limit: Int = Int.MAX_VALUE,
        checkpoint: () -> Unit = {},
        matchesName: (String) -> Boolean = { true },
        rulesListed: ((IndexEntry, List<IndexEntry>) -> Unit)? = null,
        excludeDirectory: (IndexEntry) -> Boolean = { false }, maxDepth: Int = Int.MAX_VALUE,
        nameLikes: List<String> = emptyList(),
        visit: (entry: IndexEntry, parentKey: String, coverage: IndexScanState, coveredMs: Long?) -> Unit,
    ): Boolean = synchronized(this) {
        validate()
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
        val childrenSql = searchChildrenSql(accepted, rootScope, nameLikes.size)
        val directoryKey = candidate.directoryKey
        val actualRoot = repository.contentPath(directoryKey)
        val pending = ArrayDeque<Pair<String, Int>>()
        val seen = hashSetOf(actualRoot)
        val rootListing = listingState(actualRoot)
        if (rootListing != null && rootListing != IndexListing.UNREADABLE) pending.addLast(directoryKey to 0)
        var count = 0
        var depthLimited = false
        while (pending.isNotEmpty()) {
            checkpoint(); validate()
            val (parent, depth) = pending.removeFirst()
            if (depth >= maxDepth) { depthLimited = true; continue }
            val actual = repository.contentPath(parent)
            if (rulesListed != null) {
                val rules = repository.db.rawQuery(entryRowsSql("e.directory_id=(SELECT id FROM index_directories WHERE path=?) AND e.name IN ('.twigignore','.gitignore')"), arrayOf(actual)).use { c ->
                    buildList { while (c.moveToNext()) {
                        add(c.entry(relocateIndexPath(c.getString(1), actual, parent)))
                    } }
                }
                rulesListed(repository.directory(parent).entry.copy(key=parent,path=parent), rules)
            }
            repository.db.rawQuery(childrenSql,
                (bounds + listOf(actual, actual) + nameLikes + bounds).toTypedArray()).use { c ->
                while (c.moveToNext()) {
                    checkpoint()
                    val key = relocateIndexPath(c.getString(0), actual, parent)
                    val kind = IndexKind.entries[c.getInt(3)]
                    val directory = if (kind == IndexKind.DIRECTORY || kind == IndexKind.DIRECTORY_SYMLINK) c.entry(key) else null
                    if (directory != null && excludeDirectory(directory)) continue
                    if (kind == IndexKind.DIRECTORY) {
                        val content = c.getString(11)
                        val canonical = if (content == c.getString(0)) content else repository.contentPath(content)
                        if (seen.add(canonical)) {
                            if (depth + 1 >= maxDepth) depthLimited = true
                            else if (c.getInt(9) != IndexListing.UNREADABLE.ordinal) pending.addLast(key to depth + 1)
                        }
                    }
                    if (key == directoryKey || c.getInt(10) == 0 || !matchesName(c.getString(2))) continue
                    if (count >= limit) { validate(); return@synchronized true }
                    visit(directory ?: c.entry(key), parent, IndexScanState.entries[c.getInt(7)], c.nullableLong(8))
                    count++
                }
            }
        }
        validate()
        depthLimited
    }

    internal fun directory(key: String = candidate.directoryKey): IndexDirectory = synchronized(this) {
        validate()
        (if (rootScope && key != "/") repository.directoryWithinRoot(key) else repository.directory(key)).also { validate() }
    }

    internal fun directories(key: String, checkpoint: () -> Unit, visit: (IndexDirectory) -> Unit) = synchronized(this) {
        validate()
        var count = 0
        val actual = repository.contentPath(key)
        val unique = repository.uniqueChildTotals(actual,checkpoint,rootScope)
        repository.db.rawQuery(directoryRowsSql("d.parent_id=(SELECT id FROM index_directories WHERE path=?) AND d.rules_excluded=0${if(rootScope) " AND d.excluded_from_parent=0" else ""}") +
            " ORDER BY c.total_bytes DESC,d.path LIMIT 2001", arrayOf(actual)).use { cursor ->
            while (cursor.moveToNext()) {
                checkpoint()
                if (count++ >= 2000) break
                val stored = cursor.values().directory()
                val totals=unique?.get(stored.entry.path)
                val directory=if (totals == null) stored else stored.copy(totals=totals,scanState=if(rootScope) totals.scanState else stored.scanState)
                val path = relocateIndexPath(directory.entry.path,actual,key)
                visit(directory.copy(entry=directory.entry.copy(key=path,path=path)))
            }
        }
        validate()
    }

    private fun listingState(actual: String): IndexListing? =
        repository.db.rawQuery("SELECT listing_state FROM index_directories WHERE path=? AND present=1", arrayOf(actual)).use {
            if (it.moveToFirst()) IndexListing.entries[it.getInt(0)] else null
        }

    /** Direct leaves only; directory totals come from their stored summaries. */
    internal fun children(key: String, limit: Int, checkpoint: () -> Unit, visit: (IndexEntry) -> Unit): Boolean = synchronized(this) {
        validate()
        var count = 0
        val actual = repository.contentPath(key)
        repository.db.rawQuery(entryRowsSql("e.directory_id=(SELECT id FROM index_directories WHERE path=?)") +
            " ORDER BY e.size_bytes DESC,e.name LIMIT ?", arrayOf(actual, (limit + 1).toString())).use { cursor ->
            while (cursor.moveToNext()) {
                checkpoint()
                if (count++ >= limit) { validate(); return@synchronized true }
                visit(cursor.entry(relocateIndexPath(cursor.getString(1), actual, key)))
            }
        }
        validate()
        false
    }

    // Entry and directory projections share these six metadata columns.
    private fun Cursor.entry(path: String) = IndexEntry(path, path, getString(2),
        IndexKind.entries[getInt(3)], nullableLong(4), nullableLong(5))

    override fun close() = synchronized(this) {
        if (!closed) { closed = true; repository.release() }
    }
}

internal class IndexChangedException : java.io.IOException("Index changed; refresh the indexed view")
