package com.twig.app.index

import android.database.Cursor
import android.os.CancellationSignal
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
        visit: (entry: IndexEntry, parentKey: String, coverage: IndexScanState, coveredMs: Long?) -> Unit,
    ): Boolean = walk(filter, limit, checkpoint, matchesName, maxDepth, rulesListed, excludeDirectory) { entry, parent, state, time ->
        visit(entry, parent, state, time)
        true
    }

    internal fun searchStoredGraph(matchesName: (String) -> Boolean, checkpoint: () -> Unit,
        visit: (IndexEntry) -> Boolean,
    ) = walk(IndexFilter(), Int.MAX_VALUE, checkpoint, matchesName, Int.MAX_VALUE,
        null, { false }, stored = true) { entry, _, _, _ -> visit(entry) }

    private fun walk(filter: IndexFilter, limit: Int, checkpoint: () -> Unit, matchesName: (String) -> Boolean,
        maxDepth: Int, rulesListed: ((IndexEntry, List<IndexEntry>) -> Unit)?,
        excludeDirectory: (IndexEntry) -> Boolean, stored: Boolean = false,
        visit: (IndexEntry, String, IndexScanState, Long?) -> Boolean,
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
        val directoryKey = candidate.directoryKey
        val actualRoot = repository.contentPath(directoryKey)
        val pending = ArrayDeque<Pair<String, Int>>()
        val seen = HashSet<String>()
        fun enqueue(path: String, depth: Int) {
            if (seen.add(repository.contentPath(path))) pending.addLast(path to depth)
        }
        val rootListing = listingState(actualRoot)
        if (rootListing != null && rootListing != IndexListing.UNREADABLE) enqueue(directoryKey, 0)
        if (stored) {
            val keepGoing = repository.forEachDetachedRoot(actualRoot, checkpoint) { entry ->
                val path = relocate(entry.path, actualRoot, directoryKey)
                if (entry.kind == IndexKind.DIRECTORY && listingState(repository.contentPath(path)) != IndexListing.UNREADABLE)
                    enqueue(path, 0)
                !matchesName(entry.name) || visit(entry.copy(key = path, path = path), directoryKey, IndexScanState.UNVISITED, null)
            }
            if (!keepGoing) { validate(); return@synchronized true }
        }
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
                        add(c.entry(relocate(c.getString(1), actual, parent)))
                    } }
                }
                rulesListed(repository.directory(parent).entry.copy(key=parent,path=parent), rules)
            }
            repository.db.rawQuery(searchChildrenSql(accepted, rootScope && !stored),
                (bounds + arrayOf(actual, actual) + bounds).toTypedArray()).use { c ->
                while (c.moveToNext()) {
                    checkpoint()
                    val key = relocate(c.getString(0), actual, parent)
                    val kind = IndexKind.entries[c.getInt(3)]
                    val observed = c.entry(key)
                    if ((kind == IndexKind.DIRECTORY || kind == IndexKind.DIRECTORY_SYMLINK) && excludeDirectory(observed)) continue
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
                    if (!visit(observed, parent, IndexScanState.entries[c.getInt(7)], c.nullableLong(8))) {
                        validate()
                        return@synchronized true
                    }
                    count++
                }
            }
        }
        validate()
        depthLimited
    }

    /** Direct SQL search is reserved for ordinary trees; aliases retain the graph walker. */
    internal fun canSearchDirect(): Boolean = synchronized(this) {
        validate()
        !repository.db.rawQuery("SELECT 1 FROM index_directories WHERE target_id IS NOT NULL LIMIT 1", null).use { it.moveToFirst() }
    }

    /** Fetch only possible name matches; Kotlin applies the exact Unicode matcher and rules. */
    internal fun searchCandidates(like: String, maxDepth: Int, signal: CancellationSignal, checkpoint: () -> Unit,
        visit: (IndexEntry, String) -> Boolean): Boolean = synchronized(this) {
        validate()
        val root = repository.contentPath(candidate.directoryKey)
        val rootExclusion = if (rootScope) "AND d.excluded_from_parent=0" else ""
        val query = """WITH RECURSIVE scope(id,depth) AS (
            SELECT id,0 FROM index_directories WHERE path=? AND present=1 AND listing_state<>3
            UNION ALL SELECT d.id,s.depth+1 FROM scope s CROSS JOIN index_directories d
            WHERE d.parent_id=s.id AND s.depth<? AND d.present=1 AND d.target_id IS NULL AND d.is_link=0
              AND d.rules_excluded=0 AND d.listing_state<>3 $rootExclusion
        ) SELECT d.path,d.name,CASE WHEN d.is_link=1 THEN 5 ELSE 1 END,d.size_bytes,d.mtime_ms,p.path
          FROM scope s CROSS JOIN index_directories d ON d.parent_id=s.id JOIN index_directories p ON p.id=s.id
          WHERE d.present=1 AND d.rules_excluded=0 $rootExclusion AND d.name LIKE ? ESCAPE '\'
          UNION ALL
          SELECT rtrim(d.path,'/')||'/'||e.name,COALESCE(e.display_name,e.name),e.kind,e.size_bytes,e.mtime_ms,d.path
          FROM scope s CROSS JOIN index_entries e ON e.directory_id=s.id JOIN index_directories d ON d.id=s.id
          WHERE COALESCE(e.display_name,e.name) LIKE ? ESCAPE '\'"""
        var stopped = false
        repository.db.rawQuery(query, arrayOf(root, (maxDepth-1).toString(),like,like), signal).use { cursor ->
            while (cursor.moveToNext()) {
                checkpoint(); validate()
                val path = cursor.getString(0)
                val entry = IndexEntry(path,path,cursor.getString(1),IndexKind.entries[cursor.getInt(2)],
                    cursor.nullableLong(3),cursor.nullableLong(4))
                if (!visit(entry,cursor.getString(5))) { stopped = true; break }
            }
        }
        validate()
        stopped
    }

    internal fun ruleFiles(directory: String): List<IndexEntry> = synchronized(this) {
        validate()
        repository.db.rawQuery(entryRowsSql("e.directory_id=(SELECT id FROM index_directories WHERE path=?) AND e.name IN ('.twigignore','.gitignore')"), arrayOf(directory)).use { c ->
            buildList { while (c.moveToNext()) add(c.entry(c.getString(1))) }
        }.also { validate() }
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
                val path = relocate(directory.entry.path,actual,key)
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
                visit(cursor.entry(relocate(cursor.getString(1), actual, key)))
            }
        }
        validate()
        false
    }

    // Entry and directory projections share these six metadata columns.
    private fun Cursor.entry(path: String) = IndexEntry(path, path, getString(2),
        IndexKind.entries[getInt(3)], nullableLong(4), nullableLong(5))

    private fun relocate(path: String, actual: String, logical: String) =
        if (actual == logical) path else logical.trimEnd('/') + path.removePrefix(actual.trimEnd('/'))

    override fun close() = synchronized(this) {
        if (!closed) { closed = true; repository.release() }
    }
}

internal class IndexChangedException : java.io.IOException("Index changed; refresh the indexed view")
