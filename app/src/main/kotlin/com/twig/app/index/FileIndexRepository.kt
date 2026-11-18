package com.twig.app.index

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.Closeable
import java.io.File

/** One current tree per source. Scope ownership is in memory; SQLite stores only current observations. */
class FileIndexRepository internal constructor(context: Context, internal val file: File,
    private val maxBytes: Long, private val now: () -> Long,
) : Closeable {
    internal val lock = Any()
    private val helper = FileIndexDatabase(context, file).apply { setWriteAheadLoggingEnabled(true) }
    internal val db: SQLiteDatabase = helper.writableDatabase
    private val writers = LinkedHashMap<Long, FileIndexWriter>()
    private val ids = object : LinkedHashMap<String, Long>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > 512
    }
    private var readers = 0
    @Volatile private var revision = 0L
    private var mutation = 0L
    private var nextRun = 0L
    private var needsPrune = false
    private var closed = false
    @Volatile internal var retired = false
        private set
    private var retirement: (() -> Unit)? = null
    init {
        require(maxBytes > 0)
        try {
            db.setMaximumSize(maxBytes.coerceAtLeast(file.length()))
            write {
                nextRun = db.rawQuery("SELECT COALESCE(MAX(run_id),0) FROM index_records", null).use { it.moveToFirst(); it.getLong(0) }
                val interrupted = db.rawQuery("SELECT directory_id FROM index_records WHERE state=?",
                    arrayOf(IndexAttempt.RUNNING.ordinal.toString())).use { c -> buildList { while(c.moveToNext()) add(c.getLong(0)) } }
                for (directoryId in interrupted) db.execSQL("UPDATE index_directories SET interrupted=1 WHERE id=?", arrayOf(directoryId))
                db.execSQL("UPDATE index_records SET state=?,finished_ms=? WHERE state=?",
                    arrayOf(IndexAttempt.INTERRUPTED.ordinal, now(), IndexAttempt.RUNNING.ordinal))
                val unfinished = db.rawQuery("SELECT id FROM index_directories WHERE refresh_run IS NOT NULL", null).use {
                    buildList { while (it.moveToNext()) add(it.getLong(0)) }
                }
                db.execSQL("UPDATE index_directories SET refresh_run=NULL,listing_state=?,interrupted=1 WHERE refresh_run IS NOT NULL",
                    arrayOf(IndexListing.PARTIAL.ordinal))
                recomputeAffected(unfinished + interrupted)
            }
        } catch (error: Exception) { helper.close(); throw error }
    }
    private fun <T> write(action: () -> T): T = try {
        db.transaction(action).also { revision++ }
    } catch (error: Exception) { ids.clear(); throw error }
    private fun id(path: String): Long? = ids[path] ?: db.rawQuery("SELECT id FROM index_directories WHERE path=?", arrayOf(path)).use {
        if (it.moveToFirst()) it.getLong(0).also { value -> ids[path] = value } else null
    }
    private fun intern(path: String): Long = id(path) ?: db.insertOrThrow("index_directories", null, ContentValues().apply {
        put("path", path); put("name", path.substringAfterLast('/').ifEmpty { "/" }); put("present", 0)
    }).also { ids[path] = it }
    private fun row(path: String): ContentValues? = db.rawQuery("SELECT * FROM index_directories WHERE path=?", arrayOf(path)).use {
        if (it.moveToFirst()) it.values() else null
    }
    private fun hasActiveBelow(path: String, except: FileIndexWriter? = null) = writers.values.any {
        it !== except && !it.disabled && indexContains(path, it.rootKey)
    }
    /** A covered observer may still scan for UI results; it simply receives no database sink. */
    fun begin(root: IndexEntry, trigger: String, excludedRoots: Set<String> = emptySet()): FileIndexWriter? = synchronized(lock) {
        checkOpen(); require(root.kind == IndexKind.DIRECTORY && root.key == root.path && root.path.startsWith('/') && trigger.isNotBlank())
        if (retired || !withinBudget() || writers.values.any { it.owns(root.key) }) return@synchronized null
        val borrowed = writers.values.filter { !it.disabled && indexContains(root.key, it.rootKey) }.mapTo(HashSet()) { it.rootKey }
        val writer = FileIndexWriter(this, ++nextRun, root.key, mutation, excludedRoots + borrowed, borrowed)
        try {
            write {
                val rootId = directory(root, null, null, true)
                val values = ContentValues().apply {
                    put("run_id", writer.jobId); put("started_ms", now()); putNull("finished_ms"); put("trigger", trigger)
                    put("state", IndexAttempt.RUNNING.ordinal); put("traversal_done", 0)
                }
                if (db.update("index_records", values, "directory_id=?", arrayOf(rootId.toString())) == 0) {
                    values.put("directory_id", rootId); db.insertOrThrow("index_records", null, values)
                }
                open(writer, root.key)
                recompute(rootId)
                // If publication later fails, ancestors must not advertise the old tree as complete.
                db.execSQL("""WITH RECURSIVE ancestors(id) AS (
                    SELECT parent_id FROM index_directories WHERE id=? AND parent_id IS NOT NULL
                    UNION SELECT d.parent_id FROM index_directories d JOIN ancestors a ON d.id=a.id WHERE d.parent_id IS NOT NULL
                    ) UPDATE index_directories SET scan_state=? WHERE id IN (SELECT id FROM ancestors)""",
                    arrayOf(rootId, IndexScanState.INTERRUPTED.ordinal))
            }
            // A parent that excluded a completed child must also protect a later
            // refresh of that child from its older missing-entry observations.
            writers.values.filter { !it.disabled && indexContains(it.rootKey, root.key) }.forEach { it.borrowedRoots += root.key }
            writers[writer.jobId] = writer
            writer
        } catch (_: android.database.sqlite.SQLiteException) { null }
    }
    private fun directory(entry: IndexEntry, parent: String?, seen: Long?, metadata: Boolean): Long {
        val directoryId = intern(entry.key)
        val values = ContentValues().apply {
            if (parent != null) put("parent_id", intern(parent))
            if (seen != null) put("seen_run", seen)
            if (metadata) {
                put("present", 1); put("name", entry.name); put("size_bytes", entry.sizeBytes); put("mtime_ms", entry.mtimeMs)
            }
        }
        if (values.size() > 0) db.update("index_directories", values, "id=?", arrayOf(directoryId.toString()))
        return directoryId
    }
    private fun open(writer: FileIndexWriter, path: String): Long? {
        if (!writer.owns(path)) return null
        require(path in writer.observedDirectories) { "Listing parent was not observed" }
        require(path !in writer.completedDirectories) { "Directory already listed" }
        val directoryId = id(path) ?: error("Directory identity unavailable")
        if (writer.openDirectories.add(path)) db.execSQL(
            "UPDATE index_directories SET refresh_run=?,listing_state=?,interrupted=1 WHERE id=?",
            arrayOf(writer.jobId, IndexListing.PARTIAL.ordinal, directoryId))
        return directoryId
    }
    internal fun observe(writer: FileIndexWriter, entries: List<Pair<String, IndexEntry>>) {
        if (writer.disabled || retired) return
        write {
            for ((parent, entry) in entries) {
                if (!writer.owns(parent)) continue
                val parentId = open(writer, parent) ?: continue
                require(entry.key == entry.path && parentPath(entry.path) == parent) { "Entry must be a direct source-path child" }
                if (entry.kind == IndexKind.DIRECTORY) {
                    val own = writer.owns(entry.key)
                    if (own) {
                        db.delete("index_entries", "directory_id=? AND name=?", arrayOf(parentId.toString(), entry.path.substringAfterLast('/')))
                        writer.observedDirectories += entry.key
                    }
                    directory(entry, parent, writer.jobId, own)
                } else {
                    val oldDirectory = row(entry.key)
                    if (oldDirectory?.getAsInteger("present") == 1 && !removeTree(writer, entry.key)) { writer.conflicted = true; continue }
                    db.insertWithOnConflict("index_entries", null, ContentValues().apply {
                        put("directory_id", parentId); put("name", entry.path.substringAfterLast('/'))
                        put("display_name", entry.name.takeIf { it != entry.path.substringAfterLast('/') })
                        put("kind", entry.kind.ordinal); put("size_bytes", entry.sizeBytes); put("mtime_ms", entry.mtimeMs)
                        put("seen_run", writer.jobId); put("known_changed", if (writer.startMutation == mutation) 0 else 1)
                    }, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) { "Unable to record indexed file" } }
                }
            }
        }
    }
    private fun removeTree(writer: FileIndexWriter, path: String): Boolean {
        if (writer.borrowedRoots.any { indexContains(path, it) || indexContains(it, path) } || hasActiveBelow(path, writer)) return false
        val directoryId = id(path) ?: return true
        val subtree = db.rawQuery("""WITH RECURSIVE tree(id) AS (
            SELECT ? UNION SELECT d.id FROM index_directories d JOIN tree t ON d.parent_id=t.id WHERE d.present=1
            ) SELECT id FROM tree""", arrayOf(directoryId.toString())).use { c -> buildList { while(c.moveToNext()) add(c.getLong(0)) } }
        needsPrune = true
        for (child in subtree) {
            db.delete("index_entries", "directory_id=?", arrayOf(child.toString()))
            db.execSQL("UPDATE index_directories SET present=0,refresh_run=NULL,scan_state=?,listing_state=? WHERE id=?",
                arrayOf(IndexScanState.UNVISITED.ordinal, IndexListing.UNVISITED.ordinal, child))
            db.execSQL("UPDATE index_records SET state=?,finished_ms=? WHERE directory_id=?", arrayOf(IndexAttempt.INTERRUPTED.ordinal, now(), child))
        }
        return true
    }
    internal fun listed(writer: FileIndexWriter, path: String, listing: IndexListing, time: Long) {
        if (writer.disabled || retired || !writer.owns(path) || path in writer.reusedKeys) return
        require(listing != IndexListing.UNVISITED)
        write {
            val directoryId = open(writer, path) ?: return@write
            if (listing == IndexListing.COMPLETE) {
                db.delete("index_entries", "directory_id=? AND seen_run<>?", arrayOf(directoryId.toString(), writer.jobId.toString()))
                val missing = db.rawQuery("SELECT path FROM index_directories WHERE parent_id=? AND present=1 AND seen_run<>?",
                    arrayOf(directoryId.toString(), writer.jobId.toString())).use { c -> buildList { while(c.moveToNext()) add(c.getString(0)) } }
                for (child in missing) if (!removeTree(writer, child)) writer.conflicted = true
            }
            db.execSQL("UPDATE index_directories SET refresh_run=NULL,listing_state=?,listed_ms=?,interrupted=?,known_changed=? WHERE id=?",
                arrayOf(listing.ordinal, time, if (listing == IndexListing.PARTIAL) 1 else 0,
                    if (writer.startMutation == mutation) 0 else 1, directoryId))
            writer.openDirectories -= path; writer.completedDirectories += path
            recompute(directoryId)
        }
    }
    internal fun finished(writer: FileIndexWriter, outcome: IndexAttempt) = synchronized(lock) {
        if (writers[writer.jobId] !== writer) return@synchronized
        if (!writer.disabled && !retired) write {
            val rootId = id(writer.rootKey) ?: error("Scan root unavailable")
            for (path in writer.openDirectories) id(path)?.let {
                db.execSQL("UPDATE index_directories SET refresh_run=NULL,listing_state=?,interrupted=1 WHERE id=? AND refresh_run=?",
                    arrayOf(IndexListing.PARTIAL.ordinal, it, writer.jobId))
            }
            val actual = if (writer.conflicted && outcome == IndexAttempt.COMPLETE) IndexAttempt.LIMITED else outcome
            if (actual != IndexAttempt.COMPLETE) {
                db.execSQL("UPDATE index_directories SET interrupted=1 WHERE id=?", arrayOf(rootId))
            }
            recomputeAffected(writer.observedDirectories.mapNotNull(::id))
            db.execSQL("UPDATE index_records SET traversal_done=1,state=?,finished_ms=? WHERE directory_id=? AND run_id=?",
                arrayOf(if (actual == IndexAttempt.COMPLETE) IndexAttempt.RUNNING.ordinal else actual.ordinal,
                    if (actual == IndexAttempt.COMPLETE) null else now(), rootId, writer.jobId))
            settle(writer)
        }
        writers.remove(writer.jobId)
        pruneAbsentDirectories()
        finishRetirement()
    }
    private fun pruneAbsentDirectories() {
        if (!needsPrune || writers.isNotEmpty() || retired || !file.exists()) return
        runCatching {
            write {
                db.execSQL("UPDATE index_directories SET parent_id=NULL WHERE present=0")
                db.execSQL("""DELETE FROM index_directories WHERE present=0
                    AND id NOT IN (SELECT directory_id FROM index_records)
                    AND NOT EXISTS (SELECT 1 FROM index_directories child WHERE child.parent_id=index_directories.id)""")
            }
            ids.clear(); needsPrune = false
        }
    }
    private fun settle(except: FileIndexWriter? = null) {
        val pending = db.rawQuery("""SELECT d.id,d.path,d.scan_state FROM index_records r JOIN index_directories d ON d.id=r.directory_id
            WHERE r.state=? AND r.traversal_done=1""", arrayOf(IndexAttempt.RUNNING.ordinal.toString())).use { c ->
            buildList { while(c.moveToNext()) add(Triple(c.getLong(0), c.getString(1), c.getInt(2))) }
        }
        for ((directoryId, path, scan) in pending) {
            if (hasActiveBelow(path, except)) continue
            val result = when (scan) {
                IndexScanState.COMPLETE.ordinal -> IndexAttempt.COMPLETE
                IndexScanState.FAILED.ordinal -> IndexAttempt.FAILED
                else -> IndexAttempt.LIMITED
            }
            db.execSQL("UPDATE index_records SET state=?,finished_ms=? WHERE directory_id=?", arrayOf(result.ordinal, now(), directoryId))
        }
    }
    /** Summaries use indexed direct children only; completed directories update all learned ancestors. */
    private fun recomputeAffected(changed: Collection<Long>) {
        val affected = HashMap<Long, Int>()
        for (start in changed) {
            var next: Long? = start
            val chain = HashSet<Long>()
            while (next != null) {
                val directoryId = next
                check(chain.add(directoryId)) { "Cyclic directory parent chain" }
                if (directoryId in affected) break
                val values = db.rawQuery("SELECT path,parent_id FROM index_directories WHERE id=? AND present=1", arrayOf(directoryId.toString())).use {
                    if (it.moveToFirst()) it.getString(0) to it.nullableLong(1) else null
                } ?: break
                affected[directoryId] = values.first.length; next = values.second
            }
        }
        for (directoryId in affected.keys.sortedByDescending { affected.getValue(it) }) recompute(directoryId)
    }
    private fun recompute(directoryId: Long) {
        val current = db.rawQuery("SELECT * FROM index_directories WHERE id=? AND present=1", arrayOf(directoryId.toString())).use {
            if (it.moveToFirst()) it.values() else null
        } ?: return
        val files = db.rawQuery("""SELECT COUNT(*),COALESCE(SUM(CASE WHEN kind=${IndexKind.FILE.ordinal} THEN 1 ELSE 0 END),0),
            COALESCE(SUM(CASE WHEN kind=${IndexKind.FILE.ordinal} THEN COALESCE(size_bytes,0) ELSE 0 END),0),
            COALESCE(SUM(CASE WHEN kind=${IndexKind.FILE.ordinal} AND size_bytes IS NULL THEN 1 ELSE 0 END),0),
            COALESCE(SUM(CASE WHEN kind IN (${IndexKind.SPECIAL.ordinal},${IndexKind.UNSUPPORTED.ordinal}) THEN 1 ELSE 0 END),0),
            COALESCE(MAX(known_changed),0) FROM index_entries WHERE directory_id=?""", arrayOf(directoryId.toString())).use {
            it.moveToFirst(); LongArray(6) { i -> it.getLong(i) }
        }
        val children = db.rawQuery("""SELECT COUNT(*),COALESCE(SUM(total_files),0),COALESCE(SUM(1+total_dirs),0),
            COALESCE(SUM(total_bytes),0),COALESCE(SUM(unknown_sizes),0),COALESCE(SUM(unsupported_entries),0),COALESCE(SUM(skipped_dirs),0),
            COALESCE(MAX(CASE WHEN scan_state NOT IN (${IndexScanState.COMPLETE.ordinal},${IndexScanState.FAILED.ordinal}) THEN 1 ELSE 0 END),0),
            COALESCE(MAX(known_changed),0) FROM index_directories WHERE parent_id=? AND present=1""", arrayOf(directoryId.toString())).use {
            it.moveToFirst(); LongArray(9) { i -> it.getLong(i) }
        }
        val unreadable = current.getAsInteger("listing_state") == IndexListing.UNREADABLE.ordinal
        val values = ContentValues().apply {
            put("total_files", files[1]+children[1]); put("total_dirs", children[2]); put("total_bytes", files[2]+children[3])
            put("unknown_sizes", files[3]+children[4]); put("unsupported_entries", files[4]+children[5]); put("skipped_dirs", children[6])
            put("direct_leaves", files[0]); put("direct_bytes", files[2]); put("direct_unknown", files[3]); put("direct_dirs", children[0])
            if (unreadable) { keySet().toList().forEach { put(it, 0L) }; put("skipped_dirs", 1L) }
            put("scan_state", when {
                unreadable -> IndexScanState.FAILED
                current.getAsInteger("interrupted") != 0 || current.getAsLong("refresh_run") != null -> IndexScanState.INTERRUPTED
                current.getAsInteger("listing_state") == IndexListing.UNVISITED.ordinal -> IndexScanState.UNVISITED
                current.getAsInteger("listing_state") == IndexListing.PARTIAL.ordinal || children[7] > 0 -> IndexScanState.INTERRUPTED
                else -> IndexScanState.COMPLETE
            }.ordinal)
            if (!unreadable && (files[5] > 0 || children[8] > 0)) put("known_changed", 1)
        }
        db.update("index_directories", values, "id=?", arrayOf(directoryId.toString()))
    }
    internal fun hasScanRecords(root: String): Boolean = synchronized(lock) {
        checkOpen()
        !retired && db.rawQuery("SELECT 1 FROM index_directories WHERE present=1 AND (path=? OR substr(path,1,?)=?) LIMIT 1",
            arrayOf(root, (root.trimEnd('/')+"/").length.toString(), root.trimEnd('/')+"/")).use { it.moveToFirst() }
    }
    internal fun completedTaskRoots(): Set<String> = db.rawQuery("""SELECT d.path FROM index_records r JOIN index_directories d ON d.id=r.directory_id
        WHERE r.state=? AND d.present=1 AND d.scan_state=?""", arrayOf(IndexAttempt.COMPLETE.ordinal.toString(), IndexScanState.COMPLETE.ordinal.toString())).use {
        buildSet { while(it.moveToNext()) { val path = it.getString(0); if (writers.values.none { w -> !w.disabled && (w.owns(path) || indexContains(path, w.rootKey)) }) add(path) } }
    }
    internal fun scanning(path: String): Boolean = synchronized(lock) {
        writers.values.any { !it.disabled && (it.owns(path) || indexContains(path, it.rootKey)) }
    }
    fun candidates(directoryKey: String, requireExactSizes: Boolean = false): List<IndexCandidate> = synchronized(lock) {
        checkOpen(); if (retired) return@synchronized emptyList()
        val current = row(directoryKey)?.takeIf { it.getAsInteger("present") == 1 } ?: return@synchronized emptyList()
        var scan = IndexScanState.entries[current.getAsInteger("scan_state")]
        if (scan == IndexScanState.FAILED) return@synchronized emptyList()
        if (writers.values.any { !it.disabled && (it.owns(directoryKey) || indexContains(directoryKey, it.rootKey)) }) scan = IndexScanState.INTERRUPTED
        val record = db.rawQuery("SELECT state,finished_ms FROM index_records WHERE directory_id=?", arrayOf(current.getAsLong("id").toString())).use {
            if (it.moveToFirst()) IndexAttempt.entries[it.getInt(0)] to it.nullableLong(1) else null
        }
        val candidate = IndexCandidate(directoryKey, directoryKey, revision, current.getAsLong("listed_ms"), scan,
            current.getAsInteger("known_changed") != 0, record?.first ?: if(scan==IndexScanState.COMPLETE) IndexAttempt.COMPLETE else IndexAttempt.LIMITED,
            record?.second ?: current.getAsLong("listed_ms"))
        if (requireExactSizes && scan != IndexScanState.COMPLETE) emptyList() else listOf(candidate)
    }
    fun acquire(candidate: IndexCandidate): FileIndexReader? = synchronized(lock) {
        checkOpen()
        val fresh = candidates(candidate.directoryKey).singleOrNull() ?: return@synchronized null
        if (fresh.revision != candidate.revision) return@synchronized null
        readers++; FileIndexReader(this, fresh)
    }
    internal fun scanReader(root: IndexEntry): FileIndexReader = synchronized(lock) {
        checkOpen(); check(!retired); readers++
        FileIndexReader(this, IndexCandidate(root.key, root.path, revision, null, IndexScanState.UNVISITED, false, IndexAttempt.RUNNING, null), scan = true)
    }
    internal fun validateRead(expected: Long, scan: Boolean) = synchronized(lock) {
        checkOpen()
        if (retired || !scan && expected != revision) throw IndexChangedException()
    }
    internal fun release(@Suppress("UNUSED_PARAMETER") candidate: IndexCandidate) = synchronized(lock) { readers--; finishRetirement() }
    internal fun directory(key: String, @Suppress("UNUSED_PARAMETER") revision: Long): IndexDirectory = db.rawQuery(
        directoryRowsSql("d.path=?"), arrayOf(key)).use { check(it.moveToFirst()) { "Indexed directory unavailable" }; it.values().directory() }
    internal fun abandon(writer: FileIndexWriter) = synchronized(lock) {
        runCatching { finished(writer, IndexAttempt.INTERRUPTED) }
        writers.remove(writer.jobId); finishRetirement()
    }
    fun markChanged() = synchronized(lock) {
        checkOpen(); mutation++
        write {
            // Source invalidation is deliberately conservative; no path/version bookkeeping is needed.
            db.execSQL("UPDATE index_entries SET known_changed=1")
            db.execSQL("UPDATE index_directories SET known_changed=1 WHERE present=1")
        }
    }
    fun clear() = synchronized(lock) {
        checkOpen(); writers.values.forEach { it.disabled = true }; mutation++; needsPrune = true
        write {
            db.delete("index_entries", null, null)
            db.execSQL("UPDATE index_directories SET present=0,refresh_run=NULL,scan_state=?", arrayOf(IndexScanState.UNVISITED.ordinal))
            db.execSQL("UPDATE index_records SET state=?,finished_ms=?", arrayOf(IndexAttempt.CANCELLED.ordinal, now()))
        }
    }
    internal fun retire(onIdle: () -> Unit) = synchronized(lock) {
        retired = true; writers.values.forEach { it.disabled = true }
        if (file.exists()) clear()
        retirement = onIdle; finishRetirement()
    }
    private fun finishRetirement() { if (writers.isEmpty() && readers == 0) retirement?.let { retirement = null; it() } }
    internal fun withinBudget(): Boolean {
        fun pragma(name: String) = db.rawQuery("PRAGMA $name", null).use { it.moveToFirst(); it.getLong(0) }
        return (pragma("page_count")-pragma("freelist_count"))*pragma("page_size") + File(file.path+"-wal").length() < maxBytes
    }
    fun storageBytes(): Long = synchronized(lock) { listOf("", "-wal", "-shm", "-journal").sumOf { File(file.path+it).length() } }
    internal fun checkOpen() = check(!closed) { "File index is closed" }
    override fun close() = synchronized(lock) { if (!closed) { check(writers.isEmpty() && readers == 0); helper.close(); closed = true } }
}

internal fun Cursor.nullableLong(column: Int): Long? = if (isNull(column)) null else getLong(column)
internal fun Cursor.values() = ContentValues().also { result ->
    for (i in 0 until columnCount) when (getType(i)) {
        Cursor.FIELD_TYPE_NULL -> result.putNull(getColumnName(i))
        Cursor.FIELD_TYPE_INTEGER -> result.put(getColumnName(i), getLong(i))
        else -> result.put(getColumnName(i), getString(i))
    }
}
internal fun ContentValues.entry() = IndexEntry(getAsString("entry_key"), getAsString("path"), getAsString("name"),
    IndexKind.entries[getAsInteger("kind")], getAsLong("size_bytes"), getAsLong("mtime_ms"))
internal fun ContentValues.directory(scan: IndexScanState = IndexScanState.entries[getAsInteger("scan_state")]) = IndexDirectory(
    entry(), scan, getAsLong("listed_ms"), IndexTotals(getAsLong("total_files"), getAsLong("total_dirs"), getAsLong("total_bytes"),
        getAsLong("unknown_sizes"), getAsLong("unsupported_entries"), scan, getAsLong("skipped_dirs")),
    getAsInteger("direct_leaves"), getAsLong("direct_bytes"), getAsInteger("direct_unknown"), getAsInteger("direct_dirs"))
