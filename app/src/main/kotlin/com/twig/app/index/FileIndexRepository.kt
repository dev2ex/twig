package com.twig.app.index

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.Closeable
import java.io.File

/** A source-wide tree. Only changed rows are versioned while readers pin an older revision. */
class FileIndexRepository internal constructor(context: Context, internal val file: File,
    private val maxBytes: Long, private val now: () -> Long,
) : Closeable {
    internal val lock = Any()
    private val helper = FileIndexDatabase(context, file).apply { setWriteAheadLoggingEnabled(true) }
    internal val db: SQLiteDatabase = helper.writableDatabase
    private val writers = HashMap<Long, FileIndexWriter>()
    private val leases = HashMap<Long, Int>()
    private var closed = false
    @Volatile internal var retired = false
        private set
    private var retirement: (() -> Unit)? = null

    init {
        require(maxBytes > 0)
        try {
            db.setMaximumSize(maxBytes.coerceAtLeast(file.length()))
            db.transaction {
                db.execSQL("UPDATE index_attempts SET state=?,finished_ms=? WHERE state=?",
                    arrayOf(IndexAttempt.INTERRUPTED.ordinal, now(), IndexAttempt.RUNNING.ordinal))
                db.delete("index_staging", null, null)
                prune()
            }
        } catch (error: Exception) { helper.close(); throw error }
    }
    private fun state(column: String): Long = db.rawQuery("SELECT $column FROM index_state WHERE id=1", null).use {
        it.moveToFirst(); it.getLong(0)
    }
    private fun nextRevision(): Long {
        db.execSQL("UPDATE index_state SET revision=revision+1 WHERE id=1")
        return state("revision")
    }
    fun begin(root: IndexEntry, trigger: String): FileIndexWriter? = synchronized(lock) {
        checkOpen()
        require(root.kind == IndexKind.DIRECTORY && trigger.isNotBlank())
        if (retired || writers.values.any { it.rootKey == root.key } || !withinBudget()) return@synchronized null
        try {
            lateinit var writer: FileIndexWriter
            db.transaction {
                db.delete("index_attempts", "root_key=?", arrayOf(root.key))
                val revision = state("revision")
                val mutation = state("mutation_seq")
                val id = db.insertOrThrow("index_attempts", null, ContentValues().apply {
                    put("root_key", root.key); put("start_revision", revision); put("start_mutation", mutation)
                    put("started_ms", now()); put("trigger", trigger); put("state", IndexAttempt.RUNNING.ordinal)
                })
                insertStage(id, root, null, 0)
                writer = FileIndexWriter(this, id, root.key, revision, mutation)
            }
            writers[writer.jobId] = writer
            writer
        } catch (_: android.database.sqlite.SQLiteException) { null }
    }
    private fun metadata(entry: IndexEntry) = ContentValues().apply {
        put("entry_key", entry.key); put("path", entry.path); put("name", entry.name); put("kind", entry.kind.ordinal)
        if (entry.sizeBytes == null) putNull("size_bytes") else put("size_bytes", entry.sizeBytes)
        if (entry.mtimeMs == null) putNull("mtime_ms") else put("mtime_ms", entry.mtimeMs)
    }
    private fun insertStage(job: Long, entry: IndexEntry, parent: String?, depth: Int) {
        db.insertOrThrow("index_staging", null, metadata(entry).apply {
            put("job_id", job); if (parent == null) putNull("parent_key") else put("parent_key", parent)
            put("depth", depth)
        })
    }
    private fun stageDepth(job: Long, key: String): Int = db.rawQuery(
        "SELECT depth,kind,listing_state FROM index_staging WHERE job_id=? AND entry_key=?", arrayOf(job.toString(), key),
    ).use {
        require(it.moveToFirst()) { "Listing parent was not observed" }
        require(it.getInt(1) == IndexKind.DIRECTORY.ordinal && it.getInt(2) == IndexListing.UNVISITED.ordinal) {
            "Directory already listed or is not traversable"
        }
        it.getInt(0)
    }
    internal fun stage(job: Long, entries: List<Pair<String, IndexEntry>>) = db.transaction {
        val depths = HashMap<String, Int>()
        for ((parent, entry) in entries) insertStage(job, entry, parent, depths.getOrPut(parent) { stageDepth(job, parent) } + 1)
    }
    internal fun stageListed(job: Long, key: String, listing: IndexListing, time: Long) {
        require(listing != IndexListing.UNVISITED)
        stageDepth(job, key)
        db.execSQL("UPDATE index_staging SET listing_state=?,listed_ms=? WHERE job_id=? AND entry_key=?",
            arrayOf(listing.ordinal, time, job, key))
    }
    internal fun hasScanRecords(root: String): Boolean = synchronized(lock) {
        checkOpen()
        if (retired) return@synchronized false
        val prefix = root.trimEnd('/') + "/"
        db.rawQuery("SELECT 1 FROM index_entries WHERE dead_rev IS NULL AND kind=? AND (entry_key=? OR substr(entry_key,1,?)=?) LIMIT 1",
            arrayOf(IndexKind.DIRECTORY.ordinal.toString(), root, prefix.length.toString(), prefix)).use { it.moveToFirst() }
    }
    internal fun completedTaskRoots(): Set<String> = db.rawQuery(
        "SELECT root_key FROM index_attempts WHERE state=?", arrayOf(IndexAttempt.COMPLETE.ordinal.toString()),
    ).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
    internal fun scanReader(root: IndexEntry): FileIndexReader = synchronized(lock) {
        checkOpen(); check(!retired)
        val revision = state("revision")
        leases[revision] = (leases[revision] ?: 0) + 1
        FileIndexReader(this, IndexCandidate(root.key, root.path, revision, null, IndexScanState.UNVISITED,
            false, IndexAttempt.RUNNING, null))
    }
    private fun current(key: String): ContentValues? = db.rawQuery(
        "SELECT * FROM index_entries WHERE entry_key=? AND dead_rev IS NULL", arrayOf(key),
    ).use { if (it.moveToFirst()) it.values() else null }
    private fun save(row: ContentValues, revision: Long, previousRevision: Long? = row.getAsLong("born_rev")) {
        val key = row.getAsString("entry_key")
        // Reuse the version already read by the caller instead of querying it again.
        if (previousRevision == revision) {
            row.put("born_rev", revision); row.putNull("dead_rev")
            db.update("index_entries", row, "entry_key=? AND born_rev=?", arrayOf(key, revision.toString()))
        } else {
            db.execSQL("UPDATE index_entries SET dead_rev=? WHERE entry_key=? AND dead_rev IS NULL", arrayOf(revision, key))
            row.put("born_rev", revision); row.putNull("dead_rev")
            db.insertOrThrow("index_entries", null, row)
        }
    }
    private fun tombstoned(key: String, start: Long): Boolean = db.rawQuery(
        "SELECT revision FROM index_tombstones WHERE entry_key=?", arrayOf(key),
    ).use { it.moveToFirst() && it.getLong(0) > start }
    private fun putMetadata(entry: IndexEntry, parent: String?, writer: FileIndexWriter, revision: Long,
        knownChanged: Int, old: ContentValues? = current(entry.key),
    ): Boolean {
        if (tombstoned(entry.key, writer.startRevision)) return false
        if (old != null && old.getAsLong("metadata_rev") > writer.startRevision && old.getAsLong("born_rev") != revision) {
            // An independently scanned root can learn its parent without regressing its newer contents.
            if (old.getAsString("parent_key") == null && parent != null) {
                old.put("parent_key", parent); save(old, revision)
            }
            return false
        }
        if (old != null && old.getAsInteger("kind") == IndexKind.DIRECTORY.ordinal && entry.kind != IndexKind.DIRECTORY) {
            directKeys(entry.key).forEach { removeTree(it, revision) }
        }
        val row = if (old?.getAsInteger("kind") == entry.kind.ordinal) old else metadata(entry)
        row.putAll(metadata(entry)); row.put("metadata_rev", revision)
        if (entry.kind != IndexKind.DIRECTORY) row.put("known_changed", knownChanged)
        if (parent != null) row.put("parent_key", parent) else if (old == null) row.putNull("parent_key")
        save(row, revision, old?.getAsLong("born_rev"))
        return true
    }
    private fun directKeys(key: String): List<String> = db.rawQuery(
        "SELECT entry_key FROM index_entries WHERE parent_key=? AND dead_rev IS NULL", arrayOf(key),
    ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
    private fun treeKeys(key: String): List<String> = db.rawQuery("""WITH RECURSIVE tree(entry_key) AS (
        SELECT entry_key FROM index_entries WHERE entry_key=? AND dead_rev IS NULL
        UNION SELECT e.entry_key FROM tree p CROSS JOIN index_entries e
        WHERE e.parent_key=p.entry_key AND e.dead_rev IS NULL) SELECT entry_key FROM tree""", arrayOf(key),
    ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
    private fun newerTree(key: String, start: Long, publishing: Long): Boolean = treeKeys(key).any {
        val row = current(it)!!
        row.getAsLong("born_rev") != publishing && maxOf(row.getAsLong("metadata_rev"), row.getAsLong("listing_rev")) > start
    }
    private fun removeTree(key: String, revision: Long) {
        for (entry in treeKeys(key)) {
            db.execSQL("UPDATE index_entries SET dead_rev=? WHERE entry_key=? AND dead_rev IS NULL", arrayOf(revision, entry))
            db.execSQL("INSERT OR REPLACE INTO index_tombstones VALUES (?,?)", arrayOf(entry, revision))
        }
    }
    internal fun finished(writer: FileIndexWriter, outcome: IndexAttempt) = synchronized(lock) {
        if (writers[writer.jobId] !== writer) return@synchronized
        db.transaction {
            var actual = outcome
            if (!retired && outcome in setOf(IndexAttempt.COMPLETE, IndexAttempt.LIMITED) &&
                !tombstoned(writer.rootKey, writer.startRevision)) {
                val root = db.rawQuery("SELECT * FROM index_staging WHERE job_id=? AND entry_key=?",
                    arrayOf(writer.jobId.toString(), writer.rootKey)).use { check(it.moveToFirst()); it.values() }
                if (root.getAsInteger("listing_state") == IndexListing.UNREADABLE.ordinal) actual = IndexAttempt.FAILED
                else if (!(outcome == IndexAttempt.LIMITED && current(writer.rootKey)?.getAsInteger("scan_state") == IndexScanState.COMPLETE.ordinal)) {
                    publish(writer, root, outcome)
                    if (current(writer.rootKey)?.getAsInteger("scan_state") != IndexScanState.COMPLETE.ordinal) actual = IndexAttempt.LIMITED
                }
            }
            db.execSQL("UPDATE index_attempts SET state=?,finished_ms=? WHERE id=?", arrayOf(actual.ordinal, now(), writer.jobId))
            db.delete("index_staging", "job_id=?", arrayOf(writer.jobId.toString()))
        }
        writers.remove(writer.jobId)
        prune(); finishRetirement()
    }
    private fun publish(writer: FileIndexWriter, root: ContentValues, outcome: IndexAttempt) {
        if (!withinBudget()) throw IndexStorageLimitException()
        val revision = nextRevision()
        // Publication holds the source lock and one transaction, so this cannot change mid-publish.
        val knownChanged = if (state("mutation_seq") == writer.startMutation) 0 else 1
        val dirty = HashSet<String>()
        if (writer.rootKey !in writer.reusedKeys) putMetadata(root.entry(), null, writer, revision, knownChanged)
        db.rawQuery("SELECT * FROM index_staging WHERE job_id=? AND kind=? ORDER BY depth,entry_key",
            arrayOf(writer.jobId.toString(), IndexKind.DIRECTORY.ordinal.toString())).use { dirs ->
            while (dirs.moveToNext()) {
                val staged = dirs.values()
                val key = staged.getAsString("entry_key")
                // Reused subtrees preserve metadata, coverage and known-change flags.
                // Live descendants still recompute these ancestors through the dirty set.
                if (key in writer.reusedKeys) {
                    val row = current(key) ?: continue
                    if (row.getAsLong("listing_rev") <= writer.startRevision) {
                        val interrupted = if (key == writer.rootKey && outcome == IndexAttempt.LIMITED) 1 else 0
                        if (row.getAsInteger("interrupted") != interrupted) {
                            row.put("interrupted", interrupted)
                            save(row, revision)
                            dirty += key
                        }
                    }
                    continue
                }
                val row = current(key) ?: continue
                if (row.getAsLong("listing_rev") > writer.startRevision) continue
                val listing = IndexListing.entries[staged.getAsInteger("listing_state")]
                if (listing == IndexListing.UNVISITED && row.getAsInteger("listing_state") != IndexListing.UNVISITED.ordinal) continue
                val seen = HashSet<String>()
                if (listing != IndexListing.UNREADABLE) db.rawQuery(
                    "SELECT * FROM index_staging WHERE job_id=? AND parent_key=?", arrayOf(writer.jobId.toString(), key),
                ).use { children ->
                    while (children.moveToNext()) {
                        val child = children.values().entry()
                        seen += child.key
                        val previous = current(child.key)
                        val previousParent = previous?.getAsString("parent_key")
                        val metadata = if (child.key in writer.reusedKeys && previous != null) previous.entry() else child
                        putMetadata(metadata, key, writer, revision, knownChanged, previous)
                        if (previousParent != null) dirty += previousParent
                    }
                }
                if (listing == IndexListing.COMPLETE) for (old in directKeys(key)) {
                    if (old !in seen && !newerTree(old, writer.startRevision, revision)) removeTree(old, revision)
                }
                val updated = current(key) ?: continue
                updated.put("listing_state", listing.ordinal); updated.put("listing_rev", revision)
                if (staged.getAsLong("listed_ms") == null) updated.putNull("listed_ms") else updated.put("listed_ms", staged.getAsLong("listed_ms"))
                updated.put("interrupted", if (key == writer.rootKey && outcome == IndexAttempt.LIMITED) 1 else 0)
                updated.put("known_changed", knownChanged)
                save(updated, revision); dirty += key
            }
        }
        recompute(dirty, revision)
        if (!withinBudget()) throw IndexStorageLimitException()
    }
    private fun recompute(changed: Set<String>, revision: Long) {
        val affected = HashSet<String>()
        for (key in changed) {
            var cursor: String? = key
            val seen = HashSet<String>()
            while (cursor != null) {
                check(seen.add(cursor)) { "Cyclic index parent chain" }
                if (!affected.add(cursor)) break
                val row = current(cursor) ?: break
                cursor = row.getAsString("parent_key")
            }
        }
        val depths = HashMap<String, Int>()
        fun depth(key: String): Int {
            val chain = ArrayList<String>(); var cursor: String? = key
            while (cursor != null && cursor !in depths) { val part = cursor!!; chain += part; cursor = current(part)?.getAsString("parent_key") }
            var value = cursor?.let { depths[it] } ?: 0
            for (part in chain.asReversed()) depths[part] = ++value
            return depths.getValue(key)
        }
        for (key in affected.sortedByDescending(::depth)) {
            val row = current(key) ?: continue
            if (row.getAsInteger("kind") != IndexKind.DIRECTORY.ordinal) continue
            val listing = IndexListing.entries[row.getAsInteger("listing_state")]
            val unreadable = listing == IndexListing.UNREADABLE
            val sums = db.rawQuery("""SELECT
                COALESCE(SUM(CASE WHEN kind=${IndexKind.FILE.ordinal} THEN 1 WHEN kind=${IndexKind.DIRECTORY.ordinal} THEN total_files ELSE 0 END),0),
                COALESCE(SUM(CASE WHEN kind=${IndexKind.DIRECTORY.ordinal} THEN 1+total_dirs ELSE 0 END),0),
                COALESCE(SUM(CASE WHEN kind=${IndexKind.FILE.ordinal} THEN COALESCE(size_bytes,0) WHEN kind=${IndexKind.DIRECTORY.ordinal} THEN total_bytes ELSE 0 END),0),
                COALESCE(SUM(CASE WHEN kind=${IndexKind.FILE.ordinal} AND size_bytes IS NULL THEN 1 WHEN kind=${IndexKind.DIRECTORY.ordinal} THEN unknown_sizes ELSE 0 END),0),
                COALESCE(SUM(CASE WHEN kind IN (${IndexKind.SPECIAL.ordinal},${IndexKind.UNSUPPORTED.ordinal}) THEN 1 WHEN kind=${IndexKind.DIRECTORY.ordinal} THEN unsupported_entries ELSE 0 END),0),
                COALESCE(SUM(CASE WHEN kind=${IndexKind.DIRECTORY.ordinal} THEN skipped_dirs ELSE 0 END),0),
                COALESCE(SUM(CASE WHEN kind<>${IndexKind.DIRECTORY.ordinal} THEN 1 ELSE 0 END),0),
                COALESCE(SUM(CASE WHEN kind=${IndexKind.FILE.ordinal} THEN COALESCE(size_bytes,0) ELSE 0 END),0),
                COALESCE(SUM(CASE WHEN kind=${IndexKind.FILE.ordinal} AND size_bytes IS NULL THEN 1 ELSE 0 END),0),
                COALESCE(MAX(CASE WHEN kind=${IndexKind.DIRECTORY.ordinal} AND scan_state NOT IN (${IndexScanState.COMPLETE.ordinal},${IndexScanState.FAILED.ordinal}) THEN 1 ELSE 0 END),0),
                COALESCE(MAX(known_changed),0),
                COALESCE(SUM(CASE WHEN kind=${IndexKind.DIRECTORY.ordinal} THEN 1 ELSE 0 END),0)
                FROM index_entries WHERE parent_key=? AND dead_rev IS NULL""".trimIndent(), arrayOf(key)).use { c ->
                c.moveToFirst(); LongArray(12) { c.getLong(it) }
            }
            val names = listOf("total_files", "total_dirs", "total_bytes", "unknown_sizes", "unsupported_entries", "skipped_dirs", "direct_leaves", "direct_bytes", "direct_unknown")
            names.forEachIndexed { i, name -> row.put(name, if (unreadable) if (name == "skipped_dirs") 1L else 0L else sums[i]) }
            row.put("direct_dirs", if (unreadable) 0L else sums[11])
            row.put("scan_state", when {
                unreadable -> IndexScanState.FAILED
                row.getAsInteger("interrupted") != 0 -> IndexScanState.INTERRUPTED
                listing == IndexListing.UNVISITED -> IndexScanState.UNVISITED
                listing == IndexListing.PARTIAL || sums[9] > 0 -> IndexScanState.INTERRUPTED
                else -> IndexScanState.COMPLETE
            }.ordinal)
            if (sums[10] > 0 && !unreadable) row.put("known_changed", 1)
            save(row, revision)
        }
    }
    fun candidates(directoryKey: String, requireExactSizes: Boolean = false): List<IndexCandidate> = synchronized(lock) {
        checkOpen()
        if (retired) return@synchronized emptyList()
        val row = current(directoryKey) ?: return@synchronized emptyList()
        if (row.getAsInteger("kind") != IndexKind.DIRECTORY.ordinal || row.getAsInteger("scan_state") == IndexScanState.FAILED.ordinal) return@synchronized emptyList()
        val scan = IndexScanState.entries[row.getAsInteger("scan_state")]
        var attempt = if (scan == IndexScanState.COMPLETE) IndexAttempt.COMPLETE else IndexAttempt.LIMITED
        var finished: Long? = row.getAsLong("listed_ms")
        db.rawQuery("SELECT state,finished_ms FROM index_attempts WHERE root_key=?", arrayOf(directoryKey)).use {
            if (it.moveToFirst()) { attempt = IndexAttempt.entries[it.getInt(0)]; finished = it.nullableLong(1) }
        }
        val candidate = IndexCandidate(directoryKey, row.getAsString("path"), state("revision"), row.getAsLong("listed_ms"),
            scan, row.getAsInteger("known_changed") != 0, attempt, finished)
        if (requireExactSizes && !row.directory(candidate.scanState).totals.exact) emptyList() else listOf(candidate)
    }
    fun acquire(candidate: IndexCandidate): FileIndexReader? = synchronized(lock) {
        checkOpen()
        val fresh = candidates(candidate.directoryKey).singleOrNull() ?: return@synchronized null
        if (fresh.revision != candidate.revision) return@synchronized null
        leases[fresh.revision] = (leases[fresh.revision] ?: 0) + 1
        FileIndexReader(this, fresh)
    }
    internal fun release(candidate: IndexCandidate) = synchronized(lock) {
        val count = leases.getValue(candidate.revision) - 1
        if (count == 0) leases.remove(candidate.revision) else leases[candidate.revision] = count
        prune(); finishRetirement()
    }
    internal fun directory(key: String, revision: Long): IndexDirectory = db.rawQuery(
        "SELECT * FROM index_entries WHERE entry_key=? AND ${visibleSql()}", arrayOf(key, revision.toString(), revision.toString()),
    ).use { check(it.moveToFirst()) { "Indexed directory unavailable" }; it.values().directory() }
    internal fun abandon(writer: FileIndexWriter) { writers.remove(writer.jobId); prune(); finishRetirement() }
    private fun prune() {
        val oldest = leases.keys.minOrNull()
        if (oldest == null) db.delete("index_entries", "dead_rev IS NOT NULL", null)
        else db.delete("index_entries", "dead_rev<=?", arrayOf(oldest.toString()))
        val writerStart = writers.values.minOfOrNull { it.startRevision }
        if (writerStart == null) db.delete("index_tombstones", null, null)
        else db.delete("index_tombstones", "revision<=?", arrayOf(writerStart.toString()))
    }
    fun markChanged(keys: Set<String>? = null) = synchronized(lock) {
        checkOpen()
        db.transaction {
            db.execSQL("UPDATE index_state SET mutation_seq=mutation_seq+1 WHERE id=1")
            if (keys == null) db.execSQL("UPDATE index_entries SET known_changed=1 WHERE dead_rev IS NULL")
            else {
                val changed = HashSet<String>()
                for (key in keys) {
                    changed += treeKeys(key)
                    var cursor = current(key)?.getAsString("parent_key")
                    while (cursor != null && changed.add(cursor)) cursor = current(cursor)?.getAsString("parent_key")
                }
                for (key in changed) db.execSQL("UPDATE index_entries SET known_changed=1 WHERE entry_key=? AND dead_rev IS NULL", arrayOf(key))
            }
        }
    }
    fun clear() = synchronized(lock) {
        checkOpen()
        db.transaction {
            val revision = nextRevision()
            db.execSQL("UPDATE index_entries SET dead_rev=? WHERE dead_rev IS NULL", arrayOf(revision))
            for (writer in writers.values) db.execSQL("INSERT OR REPLACE INTO index_tombstones VALUES (?,?)", arrayOf(writer.rootKey, revision))
        }
        prune()
    }
    internal fun retire(onIdle: () -> Unit) = synchronized(lock) {
        retired = true
        // An unlinked database can reject writes; only drain existing owners in that case.
        if (file.exists()) clear()
        retirement = onIdle; finishRetirement()
    }
    private fun finishRetirement() { if (writers.isEmpty() && leases.isEmpty()) retirement?.let { retirement = null; it() } }
    internal fun withinBudget(): Boolean {
        fun pragma(name: String) = db.rawQuery("PRAGMA $name", null).use { it.moveToFirst(); it.getLong(0) }
        return (pragma("page_count")-pragma("freelist_count"))*pragma("page_size") + File(file.path+"-wal").length() < maxBytes
    }
    fun storageBytes(): Long = synchronized(lock) { listOf("", "-wal", "-shm", "-journal").sumOf { File(file.path+it).length() } }
    internal fun checkOpen() = check(!closed) { "File index is closed" }
    override fun close() = synchronized(lock) {
        if (!closed) { check(writers.isEmpty() && leases.isEmpty()); helper.close(); closed = true }
    }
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
internal fun visibleSql(alias: String = "") = "${alias}born_rev<=? AND (${alias}dead_rev IS NULL OR ${alias}dead_rev>?)"
/** Bound each query to direct children so Android cursor windows never rerun a recursive tree query. */
internal fun searchChildrenSql(accepted: String = "1") = """SELECT
    e.entry_key,e.path,e.name,e.kind,e.size_bytes,e.mtime_ms,e.parent_key,e.scan_state,e.listed_ms,e.listing_state,
    ($accepted) AS accepted
    FROM index_entries e WHERE e.parent_key=? AND ${visibleSql("e.")}
        AND (e.kind=${IndexKind.DIRECTORY.ordinal} OR ($accepted))""".trimIndent()
