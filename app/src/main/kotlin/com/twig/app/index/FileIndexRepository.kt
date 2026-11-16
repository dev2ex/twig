package com.twig.app.index

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.Closeable
import java.io.File

/**
 * One source's private observations. All methods perform blocking database I/O and
 * belong on workers. A store owns the sole repository for each source; its monitor
 * serializes short writes, never the filesystem traversal. No transaction spans a scan.
 */
class FileIndexRepository internal constructor(
    context: Context,
    internal val file: File,
    private val maxBytes: Long,
    private val now: () -> Long,
) : Closeable {
    internal val lock = Any()
    private val helper = FileIndexDatabase(context, file).apply { setWriteAheadLoggingEnabled(true) }
    internal val db: SQLiteDatabase = helper.writableDatabase
    private var closed = false
    @Volatile internal var retired = false
        private set
    private var retirement: (() -> Unit)? = null
    private var sequence = 0L
    private val writers = HashMap<Long, FileIndexWriter>()
    private val leases = HashMap<Pair<Long, Long>, Int>()
    private val removing = HashSet<Long>()

    init {
        require(maxBytes > 0)
        try {
            db.setMaximumSize(maxBytes.coerceAtLeast(file.length()))
            db.transaction {
                // Only open once per source/process. An interrupted staging generation
                // never affects the previous active version.
                db.execSQL("UPDATE index_scopes SET attempt_state=?, attempt_finished_ms=?, pending_generation=NULL WHERE pending_generation IS NOT NULL",
                    arrayOf(IndexAttempt.INTERRUPTED.ordinal, now()))
                db.execSQL("DELETE FROM index_entries WHERE NOT EXISTS (SELECT 1 FROM index_scopes s WHERE s.id=scope_id AND s.active_generation=generation)")
            }
            db.rawQuery("SELECT COALESCE(MAX(MAX(mutation_seq,last_generation)),0) FROM index_scopes", null).use {
                it.moveToFirst(); sequence = it.getLong(0)
            }
        } catch (e: Exception) {
            helper.close()
            throw e
        }
    }

    /** null means another producer already owns this scope, or optional indexing is unavailable. */
    fun begin(root: IndexEntry, trigger: String, policyVersion: Int = 2): FileIndexWriter? = synchronized(lock) {
        checkOpen()
        if (retired) return@synchronized null
        require(root.kind == IndexKind.DIRECTORY)
        require(trigger.isNotBlank())
        try {
            val old = scope(root.key)
            if (old != null && (old.first in writers || old.first in removing)) return@synchronized null
            if (!withinBudget()) return@synchronized null
            if (old != null) prune(old.first)
            lateinit var writer: FileIndexWriter
            db.transaction {
                if (old == null) {
                    db.insertOrThrow("index_scopes", null, ContentValues().apply {
                        put("root_key", root.key); put("root_path", root.path)
                        put("policy_version", policyVersion); put("attempt_started_ms", now())
                        put("attempt_trigger", trigger); put("attempt_state", IndexAttempt.RUNNING.ordinal)
                    })
                }
                val (scopeId, _) = scope(root.key)!!
                val generation = ++sequence
                db.execSQL("""UPDATE index_scopes SET root_path=?, last_generation=?, pending_generation=?,
                    attempt_started_ms=?, attempt_finished_ms=NULL, attempt_trigger=?, attempt_state=?,
                    start_mutation_seq=mutation_seq WHERE id=?""".trimIndent(),
                    arrayOf(root.path, generation, generation, now(), trigger, IndexAttempt.RUNNING.ordinal, scopeId))
                writer = FileIndexWriter(this, scopeId, generation, root.key, policyVersion)
                insert(scopeId, generation, root, null, 0)
            }
            writers[writer.scopeId] = writer
            writer
        } catch (e: android.database.sqlite.SQLiteException) {
            null // Index storage is optional; the original operation must continue.
        }
    }

    private fun scope(key: String): Pair<Long, Long>? = db.rawQuery(
        "SELECT id,last_generation FROM index_scopes WHERE root_key=?", arrayOf(key),
    ).use { if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else null }

    internal fun insert(scope: Long, generation: Long, entry: IndexEntry, parent: String?, depth: Int) {
        db.insertOrThrow("index_entries", null, ContentValues().apply {
            put("scope_id", scope); put("generation", generation); put("entry_key", entry.key)
            if (parent == null) putNull("parent_key") else put("parent_key", parent)
            put("path", entry.path); put("name", entry.name); put("kind", entry.kind.ordinal)
            if (entry.sizeBytes == null) putNull("size_bytes") else put("size_bytes", entry.sizeBytes)
            if (entry.mtimeMs == null) putNull("mtime_ms") else put("mtime_ms", entry.mtimeMs)
            put("depth", depth)
        })
    }

    /**
     * Supply the changed entry plus its learned ancestors. Membership also catches
     * renamed/deleted indexed descendants. No lexical path ancestry is assumed.
     * Directory moves/deletions must also include affected scope roots. When
     * those relationships are unknown, invalidate the whole source.
     */
    fun markChanged(keys: Set<String>? = null) = synchronized(lock) {
        checkOpen()
        val seq = ++sequence
        db.transaction {
            if (keys == null) {
                db.execSQL("UPDATE index_scopes SET known_changed=1, mutation_seq=?", arrayOf(seq))
            } else {
                for (key in keys) db.execSQL("""UPDATE index_scopes SET known_changed=1, mutation_seq=?
                    WHERE root_key=? OR EXISTS (SELECT 1 FROM index_entries e
                        WHERE e.scope_id=index_scopes.id AND e.generation=index_scopes.active_generation AND e.entry_key=?)
                        OR EXISTS (SELECT 1 FROM index_entries e WHERE e.scope_id=index_scopes.id
                            AND e.generation=index_scopes.pending_generation AND e.entry_key=?)""".trimIndent(),
                    arrayOf(seq, key, key, key))
            }
        }
    }

    /** Exact key lookup across stored scopes; no backend calls and no URI/path splitting. */
    fun candidates(directoryKey: String, requireExactSizes: Boolean = false): List<IndexCandidate> = synchronized(lock) {
        checkOpen()
        if (retired) return@synchronized emptyList()
        val result = ArrayList<IndexCandidate>()
        db.rawQuery("""SELECT s.id,s.root_key,s.root_path,s.active_generation,e.depth,e.covered_ms,
            e.subtree_state,s.known_changed,s.attempt_state,s.attempt_finished_ms,s.active_generation
            FROM index_scopes s JOIN index_entries e ON e.scope_id=s.id AND e.generation=s.active_generation
            WHERE e.entry_key=? AND e.kind=? AND s.policy_version=2""".trimIndent(),
            arrayOf(directoryKey, IndexKind.DIRECTORY.ordinal.toString())).use { c ->
            while (c.moveToNext()) if (c.getLong(0) !in removing) result += IndexCandidate(
                c.getLong(0), c.getString(1), c.getString(2), c.getLong(3), directoryKey,
                c.getInt(4), c.nullableLong(5), IndexCoverage.entries[c.getInt(6)], c.getInt(7) != 0,
                IndexAttempt.entries[c.getInt(8)], c.nullableLong(9), c.getLong(10),
            )
        }
        val adequate = result.associateWith { candidate ->
            candidate.coverage == IndexCoverage.COMPLETE && (!requireExactSizes ||
                totals(candidate).exact)
        }
        result.sortedWith(compareByDescending<IndexCandidate> { adequate[it] == true }
            .thenBy { it.knownChanged }
            .thenByDescending { it.coveredMs ?: Long.MIN_VALUE }
            .thenByDescending { it.sequence }
            // Greater depth means a more distant supplying scope.
            .thenBy { it.distance }.thenBy { it.scopeId })
    }

    /** Candidates are short-lived hints; acquisition rechecks the active generation atomically. */
    fun acquire(candidate: IndexCandidate): FileIndexReader? = synchronized(lock) {
        checkOpen()
        if (retired || candidate.scopeId in removing) return@synchronized null
        val current = candidates(candidate.directoryKey).firstOrNull {
            it.scopeId == candidate.scopeId && it.generation == candidate.generation
        } ?: return@synchronized null
        val key = current.scopeId to current.generation
        leases[key] = (leases[key] ?: 0) + 1
        FileIndexReader(this, current)
    }

    internal fun release(candidate: IndexCandidate) = synchronized(lock) {
        val key = candidate.scopeId to candidate.generation
        val count = leases.getValue(key) - 1
        if (count == 0) leases.remove(key) else leases[key] = count
        prune(candidate.scopeId)
    }

    internal fun finished(writer: FileIndexWriter, outcome: IndexAttempt) = synchronized(lock) {
        if (writers[writer.scopeId] !== writer) return@synchronized
        db.transaction {
            val args = arrayOf(writer.scopeId.toString(), writer.generation.toString())
            val coverage = db.rawQuery("SELECT subtree_state,covered_ms FROM index_entries WHERE scope_id=? AND generation=? AND parent_key IS NULL", args).use {
                check(it.moveToFirst()); IndexCoverage.entries[it.getInt(0)] to it.nullableLong(1)
            }
            val oldComplete = db.rawQuery("SELECT coverage_state FROM index_scopes WHERE id=?", arrayOf(writer.scopeId.toString())).use {
                it.moveToFirst(); it.getInt(0) == IndexCoverage.COMPLETE.ordinal
            }
            val successful = outcome == IndexAttempt.COMPLETE && coverage.first == IndexCoverage.COMPLETE
            val activate = successful || (!oldComplete && outcome in setOf(IndexAttempt.PARTIAL, IndexAttempt.LIMITED, IndexAttempt.COMPLETE))
            if (activate) {
                db.execSQL("""UPDATE index_scopes SET active_generation=?, indexed_ms=?, coverage_state=?,
                    policy_version=?, known_changed=(mutation_seq>start_mutation_seq) WHERE id=?""".trimIndent(),
                    arrayOf(writer.generation, coverage.second, coverage.first.ordinal, writer.policyVersion, writer.scopeId))
            }
            val actual = if (outcome == IndexAttempt.COMPLETE && !successful) IndexAttempt.PARTIAL else outcome
            db.execSQL("UPDATE index_scopes SET pending_generation=NULL, attempt_state=?, attempt_finished_ms=? WHERE id=?",
                arrayOf(actual.ordinal, now(), writer.scopeId))
        }
        writers.remove(writer.scopeId)
        prune(writer.scopeId)
    }

    internal fun abandon(writer: FileIndexWriter) {
        writers.remove(writer.scopeId)
        finishRetirement()
    }

    internal fun prune(scopeId: Long) {
        if (scopeId in writers) return
        if (scopeId in removing && leases.keys.none { it.first == scopeId }) {
            db.delete("index_scopes", "id=?", arrayOf(scopeId.toString()))
            removing.remove(scopeId)
            finishRetirement()
            return
        }
        val pinned = leases.keys.filter { it.first == scopeId }.map { it.second }
        val clause = if (pinned.isEmpty()) "" else " AND generation NOT IN (${pinned.joinToString(",") { "?" }})"
        db.execSQL("""DELETE FROM index_entries WHERE scope_id=? AND generation NOT IN
            (SELECT active_generation FROM index_scopes WHERE id=? AND active_generation IS NOT NULL)$clause""".trimIndent(),
            (listOf(scopeId, scopeId) + pinned).toTypedArray())
        finishRetirement()
    }

    internal fun retire(onIdle: () -> Unit) = synchronized(lock) {
        checkOpen()
        if (retired) return@synchronized
        retired = true
        clear()
        retirement = onIdle
        finishRetirement()
    }

    private fun finishRetirement() {
        if (writers.isEmpty() && leases.isEmpty()) {
            val action = retirement ?: return
            retirement = null
            action()
        }
    }

    /** Deferred until the producer and generation leases finish. Hidden from new readers immediately. */
    fun removeScope(scopeId: Long) = synchronized(lock) {
        checkOpen()
        removing += scopeId
        prune(scopeId)
    }

    fun clear() = synchronized(lock) {
        checkOpen()
        val scopes = db.rawQuery("SELECT id FROM index_scopes", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getLong(0)) }
        }
        scopes.forEach(::removeScope)
    }

    internal fun withinBudget(): Boolean {
        fun pragma(name: String) = db.rawQuery("PRAGMA $name", null).use { it.moveToFirst(); it.getLong(0) }
        // Freed pages can be reused even if the database's allocated file has
        // reached its cap. Long readers may hold WAL pages; count those too.
        val used = (pragma("page_count") - pragma("freelist_count")) * pragma("page_size")
        return used + File(file.path + "-wal").length() < maxBytes
    }

    fun storageBytes(): Long = synchronized(lock) {
        listOf(file, File(file.path + "-journal"), File(file.path + "-wal"), File(file.path + "-shm"))
            .sumOf { if (it.exists()) it.length() else 0L }
    }

    internal fun totals(candidate: IndexCandidate): IndexTotals {
        val prefix = subtreeSql(candidate)
        return db.rawQuery("""$prefix SELECT
            COALESCE(SUM(CASE WHEN kind=${IndexKind.FILE.ordinal} THEN 1 ELSE 0 END),0),
            COALESCE(SUM(CASE WHEN kind=${IndexKind.DIRECTORY.ordinal} THEN 1 ELSE 0 END),0),
            COALESCE(SUM(CASE WHEN kind=${IndexKind.FILE.ordinal} THEN size_bytes ELSE 0 END),0),
            COALESCE(SUM(CASE WHEN kind=${IndexKind.FILE.ordinal} AND size_bytes IS NULL THEN 1 ELSE 0 END),0),
            COALESCE(SUM(CASE WHEN kind IN (${IndexKind.SPECIAL.ordinal},${IndexKind.UNSUPPORTED.ordinal}) THEN 1 ELSE 0 END),0)
            FROM selected WHERE entry_key<>?""".trimIndent(),
            subtreeArgs(candidate) + candidate.directoryKey).use {
            it.moveToFirst()
            IndexTotals(it.getLong(0), it.getLong(1), it.getLong(2), it.getLong(3), it.getLong(4), candidate.coverage)
        }
    }

    internal fun checkOpen() = check(!closed) { "File index repository is closed" }

    override fun close() = synchronized(lock) {
        if (closed) return@synchronized
        check(writers.isEmpty() && leases.isEmpty()) { "File index repository still has producers or readers" }
        helper.close()
        closed = true
    }
}

internal fun Cursor.nullableLong(column: Int): Long? = if (isNull(column)) null else getLong(column)

/**
 * Generation-bound; UNION also protects against a damaged parent cycle.
 * CROSS JOIN keeps each queued parent outside the indexed child lookup. SQLite's
 * older planner otherwise scans the entire generation once per parent (quadratic).
 */
internal fun subtreeSql(@Suppress("UNUSED_PARAMETER") candidate: IndexCandidate) = """WITH RECURSIVE selected AS (
    SELECT * FROM index_entries WHERE scope_id=? AND generation=? AND entry_key=?
    UNION
    SELECT e.* FROM selected p CROSS JOIN index_entries e
    WHERE e.scope_id=? AND e.generation=? AND e.parent_key=p.entry_key
)""".trimIndent()

internal fun subtreeArgs(candidate: IndexCandidate) = arrayOf(
    candidate.scopeId.toString(), candidate.generation.toString(), candidate.directoryKey,
    candidate.scopeId.toString(), candidate.generation.toString(),
)
