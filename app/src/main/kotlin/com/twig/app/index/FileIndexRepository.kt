package com.twig.app.index

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import java.io.Closeable
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One current tree per source. Scope ownership is in memory; SQLite stores only current observations. */
class FileIndexRepository internal constructor(context: Context, internal val file: File,
    private val maxBytes: Long, private val now: () -> Long,
) : Closeable {
    internal val lock = ReentrantLock()
    private val helper = FileIndexDatabase(context, file).apply { setWriteAheadLoggingEnabled(true) }
    internal val db: SQLiteDatabase = helper.writableDatabase
    private val writers = LinkedHashMap<Long, FileIndexWriter>()
    private val writerScopes = java.util.TreeMap<String, MutableSet<FileIndexWriter>>()

    private fun overlappingWriters(path: String): Set<FileIndexWriter> {
        if (writers.isEmpty()) return emptySet()
        val result = HashSet<FileIndexWriter>()
        var parent = path
        while (true) {
            writerScopes[parent]?.let(result::addAll)
            if (parent == "/") break
            parent = parentPath(parent)
        }
        val prefix = path.trimEnd('/') + "/"
        for ((scope, owners) in writerScopes.tailMap(prefix)) {
            if (!scope.startsWith(prefix)) break
            result.addAll(owners)
        }
        return result
    }

    private fun trackScope(writer: FileIndexWriter, root: String) {
        writerScopes.getOrPut(root) { HashSet() }.add(writer)
    }

    private fun removeWriter(writer: FileIndexWriter) {
        writers.remove(writer.jobId)
        for (scope in writer.scopeRoots) writerScopes[scope]?.let { owners ->
            owners.remove(writer)
            if (owners.isEmpty()) writerScopes.remove(scope)
        }
        writer.released.complete(Unit)
    }
    private val ids = object : LinkedHashMap<String, Long>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > 512
    }
    private var readers = 0
    @Volatile private var revision = 0L
    private var aliasRevision = -1L
    private var aliasTargets = emptyMap<String, String>()
    private var aliasScanTargets = emptyMap<String, String>()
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
                    arrayOf<Number>(IndexAttempt.INTERRUPTED.ordinal, now(), IndexAttempt.RUNNING.ordinal))
                val unfinished = db.rawQuery("SELECT id FROM index_directories WHERE refresh_run IS NOT NULL", null).use {
                    buildList { while (it.moveToNext()) add(it.getLong(0)) }
                }
                db.execSQL("UPDATE index_directories SET refresh_run=NULL,listing_state=?,interrupted=1 WHERE refresh_run IS NOT NULL",
                    arrayOf(IndexListing.PARTIAL.ordinal))
                recomputeAffected(unfinished + interrupted)
            }
        } catch (error: Exception) { helper.close(); throw error }
    }
    private var writing = false
    private fun <T> write(action: () -> T): T {
        if (writing) { aliasRevision = -1L; return action() }
        writing = true
        return try {
            db.transaction { aliasRevision = -1L; action() }.also { revision++ }
        } catch (error: Exception) {
            ids.clear(); aliasRevision = -1L; throw error
        } finally { writing = false }
    }

    internal fun hasIndexWithin(path: String): Boolean = lock.withLock {
        checkOpen()
        val scope = IndexPathScope(path)
        db.rawQuery("""SELECT 1 FROM index_directories WHERE present=1 AND ${scope.where("path")} AND
            (listing_state<>0 OR EXISTS(SELECT 1 FROM index_records WHERE directory_id=index_directories.id)) LIMIT 1""",
            scope.arguments).use { it.moveToFirst() }
    }

    /** Management reads retain incomplete observations and distinguish explicit scan roots. */
    internal fun browse(path: String?, checkpoint: () -> Unit = {}): List<IndexBrowserEntry> = lock.withLock {
        checkOpen()
        val actual = path?.let(::contentPath)
        val records = "d.id IN (SELECT directory_id FROM index_records)"
        val where = if (actual == null) records
            else "d.parent_id=(SELECT id FROM index_directories WHERE path=?)"
        val result = ArrayList<IndexBrowserEntry>()
        val projection = directoryRowsSql(
            "($where) AND d.rules_excluded=0",
            extraColumns = ", (SELECT COALESCE(finished_ms,started_ms) FROM index_records WHERE directory_id=c.id) AS indexed_ms",
        )
        db.rawQuery(projection + " ORDER BY d.path", actual?.let { arrayOf(it) }).use { c ->
            while (c.moveToNext()) {
                checkpoint()
                val directory = c.values().directory()
                val entry = directory.entry.let { e ->
                    if (actual == null || path == actual) e else {
                        val logical = path!!.trimEnd('/') + e.path.removePrefix(actual.trimEnd('/'))
                        e.copy(key=logical,path=logical)
                    }
                }
                val time=c.nullableLong(c.getColumnIndexOrThrow("indexed_ms"))
                result += IndexBrowserEntry(entry,directory.totals,time)
            }
        }
        if (actual != null) db.rawQuery(entryRowsSql("e.directory_id=(SELECT id FROM index_directories WHERE path=?)") + " ORDER BY e.name", arrayOf(actual)).use { c ->
            while(c.moveToNext()) {
                checkpoint()
                val entry = c.values().entry()
                val logical = path!!.trimEnd('/') + "/" + entry.path.substringAfterLast('/')
                result += IndexBrowserEntry(entry.copy(key=logical,path=logical))
            }
        }
        result
    }

    internal fun searchStored(path: String, nameLikes: List<String>, matchesName: (String) -> Boolean,
        checkpoint: () -> Unit, cancellation: CancellationSignal? = null,
        matchLimit: Int? = null, exactNameFilter: Boolean = false, foldAscii: Boolean = false,
        includeDirectories: Boolean = true, includeFiles: Boolean = true,
        visit: (IndexEntry) -> Boolean,
    ) = lock.withCheckpoint(checkpoint) {
        checkOpen()
        require(matchLimit == null || matchLimit > 0)
        val actual = contentPath(path)
        val scope = IndexPathScope(actual)
        // Keep SQLite on the path range; almost every directory has a NULL target_id.
        val storedScope = "${scope.where("d.path")} AND +d.target_id IS NULL"
        fun nameConditions(column: String): String {
            // SQLite LIKE folds ASCII. These are Kotlin ignoreCase's additional ASCII equivalents.
            val name = if (foldAscii)
                "replace(replace(replace(replace($column,'İ','i'),'ı','i'),'K','k'),'ſ','s')"
            else column
            return nameLikeConditions(name, nameLikes.size)
        }
        val directoryLikes = nameConditions("d.name")
        val directories = "$storedScope AND d.path<>?$directoryLikes"
        val leaves = storedScope + nameConditions("COALESCE(e.display_name,e.name)")
        val directoryArgs = scope.arguments + actual + nameLikes
        val leafArgs = scope.arguments + nameLikes
        var remaining = matchLimit
        var stopped = false
        fun consume(row: Cursor): Boolean {
            checkpoint()
            if (!matchesName(row.getString(2))) return true
            val entry = row.values().entry()
            val logical = relocateIndexPath(entry.path, actual, path)
            remaining = remaining?.minus(1)
            stopped = !visit(if (logical == entry.path) entry else entry.copy(key = logical, path = logical)) || remaining == 0
            return !stopped
        }
        fun read(sql: String, args: Array<String>, limit: Int?, bookmark: ((Cursor) -> Unit)? = null): Int {
            checkpoint()
            val query = if (limit == null) sql else "$sql LIMIT ?"
            val arguments = if (limit == null) args else args + limit.toString()
            return db.rawQueryWithFactory(null, query, arguments, "", cancellation).use { cursor ->
                while (cursor.moveToNext()) {
                    bookmark?.invoke(cursor)
                    if (!consume(cursor)) return@use 0
                }
                cursor.count
            }
        }
        if (matchLimit == null || exactNameFilter) {
            if (includeDirectories) read(directoryRowsSql(directories), directoryArgs, remaining)
            if (includeFiles && !stopped) read(entryRowsSql(leaves), leafArgs, remaining)
        } else {
            // A SQLiteCursor counts its candidate rows before yielding the first one. Bound
            // each cursor and resume from its last indexed key, even if Kotlin rejected the page.
            val batchSize = 128
            if (includeDirectories) {
                val sql = directoryRowsSql("d.path>=? AND d.path<? AND d.path<>? AND +d.target_id IS NULL$directoryLikes") +
                    " ORDER BY d.path"
                val (_, lower, upper) = scope.arguments
                var start = lower
                var after = actual
                do {
                    val count = read(sql, arrayOf(start, upper, after) + nameLikes, batchSize) {
                        start = it.getString(1)
                    }
                    after = start
                } while (count == batchSize)
            }
            if (includeFiles && !stopped) {
                var lastDirectory = "0"
                var lastName = ""
                val bookmark: (Cursor) -> Unit = {
                    lastDirectory = it.getString(it.columnCount - 2)
                    lastName = it.getString(it.columnCount - 1)
                }
                val keys = ",e.directory_id AS page_id,e.name AS page_name"
                val sameDirectory = entryRowsSql("$leaves AND e.directory_id=? AND e.name>?", keys, entriesFirst = true) +
                    " ORDER BY e.name"
                val laterDirectories = entryRowsSql("$leaves AND e.directory_id>?", keys, entriesFirst = true) +
                    " ORDER BY e.directory_id,e.name"
                while (!stopped) {
                    if (read(laterDirectories, leafArgs + lastDirectory, batchSize, bookmark) < batchSize) break
                    // Resume within the last directory using both columns of the primary key.
                    while (read(sameDirectory, leafArgs + lastDirectory + lastName, batchSize, bookmark) == batchSize) Unit
                }
            }
        }
    }

    /** Forget facts, preserve referenced identities, and invalidate ancestor summaries atomically. */
    internal fun forget(path: String) = lock.withLock {
        checkOpen()
        val actual = contentPath(path)
        overlappingWriters(actual).toList().forEach { it.close() }
        val scope = IndexPathScope(actual)
        val args = scope.arguments
        val rows = "SELECT id FROM index_directories WHERE ${scope.where("path")}"
        val parents=db.rawQuery("SELECT DISTINCT parent_id FROM index_directories WHERE (id IN ($rows) OR target_id IN ($rows)) AND parent_id IS NOT NULL AND parent_id NOT IN ($rows)",
            args + args + args).use { c -> buildList { while(c.moveToNext()) add(c.getLong(0)) } }
        write {
            db.execSQL("DELETE FROM index_entries WHERE directory_id IN ($rows)", args)
            db.execSQL("DELETE FROM index_records WHERE directory_id IN ($rows)", args)
            db.execSQL("""UPDATE index_directories SET target_id=NULL,
                listing_state=0,scan_state=0,total_files=0,total_dirs=0,total_bytes=0
                WHERE target_id IN ($rows)""",args)
            db.execSQL("UPDATE index_directories SET parent_id=NULL WHERE parent_id IN ($rows)",args)
            db.execSQL("DELETE FROM index_directories WHERE id IN ($rows)",args)
            ids.clear()
            recomputeAffected(parents)
        }
    }

    /** Import owns the scope only during local SQLite work; network I/O has already finished. */
    internal fun importPortable(input: File, root: String, replace: Boolean, validate: () -> Unit = {}) = lock.withLock {
        checkOpen()
        check(!retired)
        if (blockingWriter(root) != null)
            throw IndexImportException(com.twig.app.R.string.index_import_busy)
        if (!replace && hasIndexWithin(root)) throw IndexImportExistsException()
        PortableIndexImport(db, input).use { portable ->
            portable.validate(validate)
            val sourceState = portable.coverageState()
            try {
                write {
                    validate()
                    val rootId = intern(root)
                    portable.copy(root, rootId, ++nextRun, validate)
                    // Imported task success must describe the imported root's actual coverage,
                    // even when a server record incorrectly claims a complete attempt.
                    db.execSQL("UPDATE index_records SET state=? WHERE directory_id=?", arrayOf<Number>(sourceState.ordinal, rootId))
                    ids.clear()
                    recomputeAffected(listOf(rootId))
                    if (!withinBudget()) throw IndexImportException(com.twig.app.R.string.index_import_limit)
                    validate()
                }
            } catch (_: android.database.sqlite.SQLiteFullException) {
                throw IndexImportException(com.twig.app.R.string.index_import_limit)
            }
            sourceState
        }
    }

    internal fun apply(writer: FileIndexWriter, events: List<IndexWriteEvent>) = write {
        val entries = ArrayList<Pair<String, IndexEntry>>()
        for (event in events) when (event) {
            is IndexWriteEvent.Entry -> entries += event.parent to event.entry
            is IndexWriteEvent.Listed -> {
                if (entries.isNotEmpty()) { observe(writer, entries); entries.clear() }
                listed(writer, event.parent, event.state, event.time)
            }
        }
        if (entries.isNotEmpty()) observe(writer, entries)
    }
    private fun id(path: String): Long? = ids[path] ?: db.rawQuery("SELECT id FROM index_directories WHERE path=?", arrayOf(path)).use {
        if (it.moveToFirst()) it.getLong(0).also { value -> ids[path] = value } else null
    }
    private fun intern(path: String): Long = id(path) ?: db.insertOrThrow("index_directories", null, ContentValues().apply {
        put("path", path); put("name", path.substringAfterLast('/').ifEmpty { "/" }); put("present", 0)
    }).also { ids[path] = it }
    private fun row(path: String): ContentValues? = db.rawQuery("SELECT * FROM index_directories WHERE path=?", arrayOf(path)).use {
        if (it.moveToFirst()) it.values() else null
    }
    internal fun contentPath(path: String): String = lock.withLock {
        if (aliasRevision != revision) {
            aliasTargets = db.rawQuery("""SELECT d.path,t.path,d.is_link,d.excluded_from_parent FROM index_directories d INDEXED BY index_directory_target
                JOIN index_directories t ON t.id=d.target_id WHERE d.present=1 AND d.target_id IS NOT NULL""",null).use {
                val targets=LinkedHashMap<String,String>()
                val scans=LinkedHashMap<String,String>()
                while(it.moveToNext()) {
                    targets[it.getString(0)]=it.getString(1)
                    if(it.getInt(2)==0 && it.getInt(3)==0) scans[it.getString(0)]=it.getString(1)
                }
                aliasScanTargets=scans
                targets
            }
            aliasRevision = revision
        }
        var resolved = path
        var seen: HashSet<String>? = null
        repeat(aliasTargets.size + 1) { hop ->
            var parent = resolved
            var target: String? = null
            while (true) {
                target = aliasTargets[parent]
                if (target != null || parent == "/") break
                parent = parentPath(parent)
            }
            val replacement = target ?: return@withLock resolved
            if (hop > 0) {
                val visited = seen ?: hashSetOf(path).also { seen = it }
                if (!visited.add(resolved)) return@withLock path
            }
            resolved = (replacement.trimEnd('/') + resolved.removePrefix(parent)).ifEmpty { "/" }
        }
        path
    }

    private fun relatedScopes(path: String): Set<String> {
        contentPath(path) // Refresh the current alias map before walking its edges.
        val scopes = linkedSetOf(path)
        var changed: Boolean
        do {
            changed = false
            for ((alias,target) in aliasScanTargets) {
                if (scopes.any { indexContains(it,alias) } && scopes.add(target)) changed = true
            }
        } while (changed)
        return scopes
    }
    private fun blockingWriter(path: String, except: FileIndexWriter? = null, followAliases: Boolean = true): FileIndexWriter? {
        if (writers.isEmpty()) return null
        val scopes = if (followAliases) relatedScopes(path) else setOf(path)
        for (scope in scopes) {
            overlappingWriters(scope).firstOrNull { it !== except && !it.disabled }?.let { return it }
        }
        return null
    }

    /** A covered observer may still scan for UI results; it simply receives no database sink. */
    fun begin(root: IndexEntry, trigger: String, waitForOwner: Boolean = false): FileIndexWriter? = lock.withLock {
        checkOpen()
        require(root.kind == IndexKind.DIRECTORY || root.kind == IndexKind.DIRECTORY_SYMLINK && root.targetPath != null)
        if (retired) return@withLock null
        if (!withinBudget()) {
            if (waitForOwner) throw IndexStorageLimitException()
            return@withLock null
        }
        blockingWriter(root.key)?.let { owner ->
            if (waitForOwner) throw IndexScopeBusyException(owner.released)
            return@withLock null
        }
        val canonical = root.targetPath?.let { root.copy(key=it,path=it,name=it.substringAfterLast('/'),kind=IndexKind.DIRECTORY,targetPath=null) }
        if (canonical != null) {
            val writer = begin(canonical, trigger, waitForOwner) ?: return@withLock null
            try {
                write { directory(root, null, null) }
                return@withLock writer
            } catch (error: Exception) {
                writer.finish(IndexAttempt.FAILED)
                throw error
            }
        }
        checkOpen(); require(root.kind == IndexKind.DIRECTORY && root.key == root.path && root.path.startsWith('/') && trigger.isNotBlank())
        val writer = FileIndexWriter(this, ++nextRun, root.key)
        try {
            write {
                val rootId = directory(root, null, null)
                writer.observedDirectories.add(rootId)
                val values = ContentValues().apply {
                    put("run_id", writer.jobId); put("started_ms", now()); putNull("finished_ms"); put("trigger", trigger)
                    put("state", IndexAttempt.RUNNING.ordinal)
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
                    arrayOf<Number>(rootId, IndexScanState.INTERRUPTED.ordinal))
            }
            writers[writer.jobId] = writer
            trackScope(writer, root.key)
            writer
        } catch (error: android.database.sqlite.SQLiteException) {
            if (waitForOwner) throw error
            null
        }
    }
    private fun directory(entry: IndexEntry, parent: String?, seen: Long?): Long {
        val directoryId = intern(entry.key)
        val targetId = entry.targetPath?.let { target ->
            require(target != entry.key)
            val actual = intern(target)
            require(row(target)?.getAsLong("target_id") == null) { "Alias target must be canonical" }
            db.execSQL("UPDATE index_directories SET present=1 WHERE id=?", arrayOf(actual))
            actual
        }
        val values = ContentValues().apply {
            if (parent != null) {
                put("parent_id", intern(parent))
                entry.excludedFromParent?.let { put("excluded_from_parent", if (it) 1 else 0) }
                entry.excludedByRules?.let { put("rules_excluded", if (it) 1 else 0) }
            }
            if (seen != null) put("seen_run", seen)
            put("target_id", targetId)
            put("is_link", if (entry.kind == IndexKind.DIRECTORY_SYMLINK) 1 else 0)
            put("present", 1); put("name", entry.name); put("size_bytes", entry.sizeBytes); put("mtime_ms", entry.mtimeMs)
        }
        db.update("index_directories", values, "id=?", arrayOf(directoryId.toString()))
        return directoryId
    }
    private fun open(writer: FileIndexWriter, path: String): Long? {
        if (!writer.owns(path)) return null
        val directoryId = id(path) ?: error("Directory identity unavailable")
        require(directoryId in writer.observedDirectories) { "Listing parent was not observed" }
        require(directoryId !in writer.completedDirectories) { "Directory already listed" }
        if (writer.openDirectories.add(directoryId)) db.execSQL(
            "UPDATE index_directories SET refresh_run=?,listing_state=?,interrupted=1 WHERE id=?",
            arrayOf<Number>(writer.jobId, IndexListing.PARTIAL.ordinal, directoryId))
        return directoryId
    }
    internal fun observe(writer: FileIndexWriter, entries: List<Pair<String, IndexEntry>>) {
        if (writer.disabled || retired) return
        write {
            for ((parent, entry) in entries) {
                if (!writer.owns(parent)) continue
                val parentId = open(writer, parent) ?: continue
                require(entry.key == entry.path && parentPath(entry.path) == parent) { "Entry must be a direct source-path child" }
                if (entry.kind == IndexKind.DIRECTORY || entry.kind == IndexKind.DIRECTORY_SYMLINK && entry.targetPath != null) {
                    val target = entry.targetPath?.takeIf {
                        entry.kind == IndexKind.DIRECTORY && entry.excludedFromParent != true && entry.excludedByRules != true
                    }
                    if (target != null && !writer.owns(target)) {
                        if (blockingWriter(target, writer) != null) {
                            writer.conflicted = true
                            continue
                        }
                        writer.additionalRoots.add(target)
                        trackScope(writer, target)
                    }
                    db.delete("index_entries", "directory_id=? AND name=?", arrayOf(parentId.toString(), entry.path.substringAfterLast('/')))
                    writer.observedDirectories.add(directory(entry, parent, writer.jobId))
                    if (target != null) writer.observedDirectories.add(intern(target))
                } else {
                    val oldDirectory = row(entry.key)
                    if (oldDirectory?.getAsInteger("present") == 1 && !removeTree(writer, entry.key)) { writer.conflicted = true; continue }
                    db.insertWithOnConflict("index_entries", null, ContentValues().apply {
                        put("directory_id", parentId); put("name", entry.path.substringAfterLast('/'))
                        put("display_name", entry.name.takeIf { it != entry.path.substringAfterLast('/') })
                        put("kind", entry.kind.ordinal); put("size_bytes", entry.sizeBytes); put("mtime_ms", entry.mtimeMs)
                        put("seen_run", writer.jobId)
                    }, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) { "Unable to record indexed file" } }
                }
            }
        }
    }
    private fun removeTree(writer: FileIndexWriter, path: String): Boolean {
        if (blockingWriter(path, writer, followAliases = false) != null) return false
        val directoryId = id(path) ?: return true
        val subtree = db.rawQuery("""WITH RECURSIVE tree(id) AS (
            SELECT ? UNION SELECT d.id FROM index_directories d JOIN tree t ON d.parent_id=t.id WHERE d.present=1
            ) SELECT id FROM tree""", arrayOf(directoryId.toString())).use { c -> buildList { while(c.moveToNext()) add(c.getLong(0)) } }
        needsPrune = true
        for (child in subtree) {
            db.delete("index_entries", "directory_id=?", arrayOf(child.toString()))
            db.execSQL("UPDATE index_directories SET present=0,refresh_run=NULL,scan_state=?,listing_state=? WHERE id=?",
                arrayOf<Number>(IndexScanState.UNVISITED.ordinal, IndexListing.UNVISITED.ordinal, child))
            db.execSQL("UPDATE index_records SET state=?,finished_ms=? WHERE directory_id=?", arrayOf<Number>(IndexAttempt.INTERRUPTED.ordinal, now(), child))
        }
        return true
    }
    internal fun listed(writer: FileIndexWriter, path: String, listing: IndexListing, time: Long) {
        if (writer.disabled || retired || !writer.owns(path)) return
        require(listing != IndexListing.UNVISITED)
        write {
            val directoryId = open(writer, path) ?: return@write
            if (listing == IndexListing.COMPLETE) {
                db.delete("index_entries", "directory_id=? AND seen_run<>?", arrayOf(directoryId.toString(), writer.jobId.toString()))
                val missing = db.rawQuery("SELECT path FROM index_directories WHERE parent_id=? AND present=1 AND seen_run<>?",
                    arrayOf(directoryId.toString(), writer.jobId.toString())).use { c -> buildList { while(c.moveToNext()) add(c.getString(0)) } }
                for (child in missing) if (!removeTree(writer, child)) writer.conflicted = true
                val excluded = db.rawQuery("""SELECT path FROM index_directories WHERE parent_id=? AND present=1
                    AND (rules_excluded=1${if (writer.rootKey == "/") " OR excluded_from_parent=1" else ""})""",
                    arrayOf(directoryId.toString())).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
                for (child in excluded) pruneUnrecordedExcluded(writer, child)
            }
            db.execSQL("UPDATE index_directories SET refresh_run=NULL,listing_state=?,listed_ms=?,interrupted=? WHERE id=?",
                arrayOf<Number>(listing.ordinal, time, if (listing == IndexListing.PARTIAL) 1 else 0, directoryId))
            writer.openDirectories.remove(directoryId); writer.completedDirectories.add(directoryId)
            recompute(directoryId)
        }
    }

    /** Keep independently recorded scopes, their path spines and externally referenced alias targets. */
    private fun pruneUnrecordedExcluded(writer: FileIndexWriter, path: String) {
        if (blockingWriter(path, writer) != null) return
        // An exact independent record protects the entire subtree, regardless of its outcome.
        if (db.rawQuery("SELECT 1 FROM index_records WHERE directory_id=(SELECT id FROM index_directories WHERE path=?)",
                arrayOf(path)).use { it.moveToFirst() }) return
        val prefix = path + "/"
        val bounds = arrayOf<Any>(path, prefix, path + "0", writer.jobId)
        // Path ranges include independently scanned descendants whose parent links are not learned yet.
        val scope = """WITH RECURSIVE scope(id) AS (
            SELECT id FROM index_directories WHERE path=?1 OR (path>=?2 AND path<?3)
            ), referenced(path) AS (
                SELECT t.path FROM index_directories a JOIN index_directories t ON t.id=a.target_id
                    JOIN scope s ON s.id=t.id WHERE a.id NOT IN (SELECT id FROM scope)
            ), alias_owners(target,node,storage_excluded) AS (
                SELECT t.path,a.id,0 FROM index_directories a JOIN index_directories t ON t.id=a.target_id
                    JOIN scope s ON s.id=t.id WHERE a.present=1 AND a.is_link=0 AND a.id NOT IN (SELECT id FROM scope)
                UNION SELECT o.target,d.parent_id,MAX(o.storage_excluded,d.excluded_from_parent)
                    FROM alias_owners o JOIN index_directories d ON d.id=o.node
                    WHERE d.rules_excluded=0 AND d.parent_id IS NOT NULL
            ), roots(path) AS (
                SELECT d.path FROM index_records r JOIN index_directories d ON d.id=r.directory_id
                    JOIN scope s ON s.id=d.id
                UNION SELECT o.target FROM alias_owners o JOIN index_records r ON r.directory_id=o.node
                    JOIN index_directories d ON d.id=o.node WHERE r.run_id<>?4 AND
                    (d.path<>'/' OR o.storage_excluded=0)
            ), covered(id) AS (
                SELECT d.id FROM roots r JOIN index_directories d ON d.path=r.path
                UNION SELECT d.id FROM roots r JOIN index_directories d ON d.path>=r.path||'/' AND d.path<r.path||'0'
            ), spine(path) AS (
                SELECT path FROM roots UNION SELECT path FROM referenced
                UNION SELECT COALESCE(NULLIF(rtrim(rtrim(path,replace(path,'/','')),'/'),''),'/')
                    FROM spine WHERE path<>?1 AND path<>'/'
            ), kept(id) AS (
                SELECT id FROM covered UNION SELECT d.id FROM spine s JOIN index_directories d ON d.path=s.path
                UNION SELECT id FROM index_directories WHERE path=?1
                UNION SELECT ref.id FROM kept k JOIN index_directories d ON d.id=k.id
                    JOIN index_directories ref ON ref.id=d.parent_id OR ref.id=d.target_id
            )"""
        db.execSQL("$scope DELETE FROM index_entries WHERE directory_id IN (SELECT id FROM scope EXCEPT SELECT id FROM covered)", bounds)
        db.execSQL("""$scope UPDATE index_directories SET listing_state=${IndexListing.UNVISITED.ordinal},
            scan_state=${IndexScanState.UNVISITED.ordinal},listed_ms=NULL,refresh_run=NULL,interrupted=0,
            total_files=0,total_dirs=0,total_bytes=0,unknown_sizes=0,unsupported_entries=0,skipped_dirs=0,
            direct_leaves=0,direct_bytes=0,direct_unknown=0,direct_dirs=0,direct_files=0,direct_unsupported=0
            WHERE id IN (SELECT id FROM scope EXCEPT SELECT id FROM covered)""", bounds)
        db.execSQL("$scope DELETE FROM index_directories WHERE id IN (SELECT id FROM scope EXCEPT SELECT id FROM kept)", bounds)
        ids.clear()
    }
    internal fun finished(writer: FileIndexWriter, outcome: IndexAttempt) = lock.withLock {
        if (writers[writer.jobId] !== writer) return@withLock
        if (!writer.disabled && !retired) write {
            val rootId = id(writer.rootKey) ?: error("Scan root unavailable")
            for (directoryId in writer.openDirectories) {
                db.execSQL("UPDATE index_directories SET refresh_run=NULL,listing_state=?,interrupted=1 WHERE id=? AND refresh_run=?",
                    arrayOf<Number>(IndexListing.PARTIAL.ordinal, directoryId, writer.jobId))
            }
            if (writer.retainCompletedRoot) for (directoryId in writer.observedDirectories) if (directoryId !in writer.completedDirectories) {
                // Old complete rows are not evidence that this traversal visited a queued child.
                db.execSQL("""UPDATE index_directories SET interrupted=1 WHERE id=?
                    AND target_id IS NULL AND is_link=0""", arrayOf(directoryId))
            }
            val actual = if (writer.conflicted && outcome == IndexAttempt.COMPLETE) IndexAttempt.LIMITED else outcome
            if ((actual != IndexAttempt.COMPLETE && !writer.retainCompletedRoot) || writer.conflicted) {
                db.execSQL("UPDATE index_directories SET interrupted=1 WHERE id=?", arrayOf(rootId))
            }
            recomputeAffected(writer.observedDirectories.toList())
            val scan = IndexScanState.entries[checkNotNull(row(writer.rootKey)).getAsInteger("scan_state")]
            val result = when {
                !writer.conflicted && scan == IndexScanState.COMPLETE &&
                    (actual == IndexAttempt.COMPLETE || writer.retainCompletedRoot) -> IndexAttempt.COMPLETE
                actual != IndexAttempt.COMPLETE -> actual
                scan == IndexScanState.FAILED -> IndexAttempt.FAILED
                else -> IndexAttempt.LIMITED
            }
            db.execSQL("UPDATE index_records SET state=?,finished_ms=? WHERE directory_id=? AND run_id=?",
                arrayOf<Number>(result.ordinal, now(), rootId, writer.jobId))
            if (result == IndexAttempt.COMPLETE) removeRebuiltSubtaskRecords(writer.rootKey, writer)
        }
        removeWriter(writer)
        pruneAbsentDirectories()
        finishRetirement()
    }

    /** A fresh parent replaces covered descendant tasks, preserving independently excluded scopes. */
    private fun removeRebuiltSubtaskRecords(root: String, except: FileIndexWriter) {
        val current = row(root) ?: return
        if (current.getAsInteger("scan_state") != IndexScanState.COMPLETE.ordinal ||
            blockingWriter(root, except) != null) return
        val prefix = root.trimEnd('/') + "/"
        val end = prefix.dropLast(1) + "0"
        // Path ranges also protect independently scanned descendants with no learned parent edge.
        db.execSQL("""WITH excluded(path) AS (
            SELECT path FROM index_directories WHERE present=1 AND path<>? AND path>=? AND path<?
                AND (rules_excluded=1${if (root == "/") " OR excluded_from_parent=1" else ""})
            ), protected(id) AS (
                SELECT d.id FROM excluded e JOIN index_directories d ON d.path=e.path
                UNION SELECT d.id FROM excluded e JOIN index_directories d
                    ON d.path>=e.path||'/' AND d.path<e.path||'0'
            ) DELETE FROM index_records WHERE directory_id IN (
                SELECT id FROM index_directories WHERE path<>? AND path>=? AND path<?)
                AND directory_id NOT IN (SELECT id FROM protected)""",
            arrayOf(root, prefix, end, root, prefix, end))
    }

    private fun pruneAbsentDirectories() {
        if (!needsPrune || writers.isNotEmpty() || retired || !file.exists()) return
        runCatching {
            write {
                db.execSQL("UPDATE index_directories SET parent_id=NULL WHERE present=0")
                db.execSQL("""DELETE FROM index_directories WHERE present=0
                    AND id NOT IN (SELECT directory_id FROM index_records)
                    AND NOT EXISTS (SELECT 1 FROM index_directories child WHERE child.parent_id=index_directories.id OR child.target_id=index_directories.id)""")
            }
            ids.clear(); needsPrune = false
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
        recomputeAliases()
    }
    private fun recompute(directoryId: Long) {
        val current = db.rawQuery("SELECT * FROM index_directories WHERE id=? AND present=1", arrayOf(directoryId.toString())).use {
            if (it.moveToFirst()) it.values() else null
        } ?: return
        val files = db.rawQuery("""SELECT COUNT(*),COALESCE(SUM(CASE WHEN kind=${IndexKind.FILE.ordinal} THEN 1 ELSE 0 END),0),
            COALESCE(SUM(CASE WHEN kind=${IndexKind.FILE.ordinal} THEN COALESCE(size_bytes,0) ELSE 0 END),0),
            COALESCE(SUM(CASE WHEN kind=${IndexKind.FILE.ordinal} AND size_bytes IS NULL THEN 1 ELSE 0 END),0),
            COALESCE(SUM(CASE WHEN kind IN (${IndexKind.SPECIAL.ordinal},${IndexKind.UNSUPPORTED.ordinal}) THEN 1 ELSE 0 END),0) FROM index_entries WHERE directory_id=?""", arrayOf(directoryId.toString())).use {
            it.moveToFirst(); LongArray(5) { i -> it.getLong(i) }
        }
        val children = db.rawQuery("""SELECT COUNT(*),COALESCE(SUM(total_files),0),COALESCE(SUM(1+total_dirs),0),
            COALESCE(SUM(total_bytes),0),COALESCE(SUM(unknown_sizes),0),COALESCE(SUM(unsupported_entries),0),COALESCE(SUM(skipped_dirs),0),
            COALESCE(MAX(CASE WHEN scan_state NOT IN (${IndexScanState.COMPLETE.ordinal},${IndexScanState.FAILED.ordinal}) THEN 1 ELSE 0 END),0) FROM index_directories WHERE parent_id=? AND present=1 AND target_id IS NULL AND is_link=0 AND rules_excluded=0""", arrayOf(directoryId.toString())).use {
            it.moveToFirst(); LongArray(8) { i -> it.getLong(i) }
        }
        val unreadable = current.getAsInteger("listing_state") == IndexListing.UNREADABLE.ordinal
        val values = ContentValues().apply {
            put("total_files", files[1]+children[1]); put("total_dirs", children[2]); put("total_bytes", files[2]+children[3])
            put("unknown_sizes", files[3]+children[4]); put("unsupported_entries", files[4]+children[5]); put("skipped_dirs", children[6])
            put("direct_leaves", files[0]); put("direct_bytes", files[2]); put("direct_unknown", files[3]); put("direct_dirs", children[0])
            put("direct_files", files[1]); put("direct_unsupported", files[4])
            if (unreadable) { keySet().toList().forEach { put(it, 0L) }; put("skipped_dirs", 1L) }
            put("scan_state", when {
                unreadable -> IndexScanState.FAILED
                current.getAsInteger("interrupted") != 0 || current.getAsLong("refresh_run") != null -> IndexScanState.INTERRUPTED
                current.getAsInteger("listing_state") == IndexListing.UNVISITED.ordinal -> IndexScanState.UNVISITED
                current.getAsInteger("listing_state") == IndexListing.PARTIAL.ordinal || children[7] > 0 -> IndexScanState.INTERRUPTED
                else -> IndexScanState.COMPLETE
            }.ordinal)
        }
        db.update("index_directories", values, "id=?", arrayOf(directoryId.toString()))
    }

    /** Alias edges form a graph. Recount only alias ancestors, visiting each
     * actual directory once. Direct counters avoid reading file rows again. */
    private fun recomputeAliases() {
        if (!db.rawQuery("SELECT 1 FROM index_directories WHERE present=1 AND (target_id IS NOT NULL OR excluded_from_parent=1 OR rules_excluded=1) LIMIT 1", null).use { it.moveToFirst() }) return
        data class Recount(val id: Long, val path: String, val target: Long?)
        val affected = db.rawQuery("""WITH RECURSIVE edges(src,dst) AS (
            SELECT id,parent_id FROM index_directories WHERE present=1 AND parent_id IS NOT NULL
            UNION ALL SELECT target_id,id FROM index_directories WHERE present=1 AND target_id IS NOT NULL
            ), affected(id) AS (
            SELECT id FROM index_directories WHERE present=1 AND (target_id IS NOT NULL OR path='/')
            UNION SELECT e.dst FROM edges e JOIN affected a ON e.src=a.id
            ) SELECT d.id,d.path,d.target_id FROM index_directories d JOIN affected a ON a.id=d.id
            WHERE d.present=1""", null).use { c ->
            buildList { while (c.moveToNext()) add(Recount(c.getLong(0), c.getString(1), c.nullableLong(2))) }
        }
        for ((root, path, target) in affected) {
            val totals = graphTotals(root, excludeStorage = path == "/")
            val direct = db.rawQuery("""SELECT COUNT(*) FROM index_directories WHERE present=1 AND parent_id=?
                AND rules_excluded=0${if (path == "/") " AND excluded_from_parent=0" else ""}""",
                arrayOf((target ?: root).toString())).use { it.moveToFirst(); it.getInt(0) }
            db.update("index_directories", ContentValues().apply {
                put("total_files", totals.files); put("total_dirs", totals.directories); put("total_bytes", totals.knownBytes)
                put("unknown_sizes", totals.unknownSizeFiles); put("unsupported_entries", totals.unsupportedEntries)
                put("skipped_dirs", totals.skippedDirectories); put("scan_state", totals.scanState.ordinal)
                put("direct_dirs", direct)
            }, "id=?", arrayOf(root.toString()))
        }
    }

    /** SQLite deduplicates canonical IDs; no all-directory object graph is retained on the Java heap. */
    private fun graphEdges(excludeStorage: Boolean) = """d.present=1 AND d.is_link=0 AND d.rules_excluded=0
        ${if (excludeStorage) "AND d.excluded_from_parent=0" else ""}
        AND p.listing_state<>${IndexListing.UNREADABLE.ordinal}"""

    private val graphSums get() = """COUNT(*) AS nodes,
        COALESCE(SUM(CASE WHEN d.listing_state=${IndexListing.UNREADABLE.ordinal} THEN 0 ELSE d.direct_files END),0) AS files,
        COALESCE(SUM(CASE WHEN d.listing_state=${IndexListing.UNREADABLE.ordinal} THEN 0 ELSE d.direct_bytes END),0) AS bytes,
        COALESCE(SUM(CASE WHEN d.listing_state=${IndexListing.UNREADABLE.ordinal} THEN 0 ELSE d.direct_unknown END),0) AS unknown,
        COALESCE(SUM(CASE WHEN d.listing_state=${IndexListing.UNREADABLE.ordinal} THEN 0 ELSE d.direct_unsupported END),0) AS unsupported,
        COALESCE(SUM(CASE WHEN d.listing_state=${IndexListing.UNREADABLE.ordinal} THEN 1 ELSE 0 END),0) AS skipped,
        COALESCE(MAX(CASE WHEN d.listing_state=${IndexListing.UNREADABLE.ordinal} THEN 0
            WHEN d.listing_state<>${IndexListing.COMPLETE.ordinal} OR d.interrupted<>0 OR d.refresh_run IS NOT NULL THEN 1 ELSE 0 END),0) AS incomplete"""

    private fun graphSummary(c: Cursor, offset: Int, failed: Boolean) =
        IndexTotals(c.getLong(offset+1), (c.getLong(offset)-1).coerceAtLeast(0), c.getLong(offset+2),
            c.getLong(offset+3), c.getLong(offset+4),
            when { failed -> IndexScanState.FAILED; c.getInt(offset+6)!=0 -> IndexScanState.INTERRUPTED; else -> IndexScanState.COMPLETE },
            c.getLong(offset+5))

    private fun graphTotals(root: Long, excludeStorage: Boolean = false): IndexTotals {
        val failed = db.rawQuery("""SELECT c.listing_state FROM index_directories d
            JOIN index_directories c ON c.id=COALESCE(d.target_id,d.id) WHERE d.id=?""",
            arrayOf(root.toString())).use { it.moveToFirst() && it.getInt(0)==IndexListing.UNREADABLE.ordinal }
        return db.rawQuery("""WITH RECURSIVE walk(id) AS (
            SELECT COALESCE(target_id,id) FROM index_directories WHERE id=? AND present=1 AND is_link=0
            UNION SELECT COALESCE(d.target_id,d.id) FROM walk w
            JOIN index_directories p ON p.id=w.id JOIN index_directories d ON d.parent_id=w.id
            WHERE ${graphEdges(excludeStorage)}
            ) SELECT $graphSums FROM walk w JOIN index_directories d ON d.id=w.id WHERE d.present=1""",
            arrayOf(root.toString())).use { it.moveToFirst(); graphSummary(it, 0, failed) }
    }

    /** Assign shared contents to the first canonical sibling, then aliases, without a heap graph. */
    internal fun uniqueChildTotals(path: String, checkpoint: () -> Unit, excludeStorage: Boolean = false): Map<String, IndexTotals>? {
        val scope = IndexPathScope(path)
        val hasAliases = db.rawQuery("""SELECT 1 FROM index_directories WHERE present=1 AND (target_id IS NOT NULL OR rules_excluded=1 OR (CAST(? AS INTEGER)=1 AND excluded_from_parent=1))
            AND ${scope.where("path")} LIMIT 1""", arrayOf(if (excludeStorage) "1" else "0") + scope.arguments).use { it.moveToFirst() }
        if (!hasAliases) return null
        val root = id(path) ?: return null
        checkpoint()
        return db.rawQuery("""WITH RECURSIVE children AS (
            SELECT id,path,COALESCE(target_id,id) AS actual,is_link,
                (CASE WHEN target_id IS NULL THEN '0' ELSE '1' END)||path AS owner
            FROM index_directories WHERE present=1 AND parent_id=? AND rules_excluded=0
                ${if(excludeStorage) "AND excluded_from_parent=0" else ""}
            ), walk(owner,id) AS (
            SELECT owner,actual FROM children WHERE is_link=0 AND actual<>?
            UNION SELECT w.owner,COALESCE(d.target_id,d.id) FROM walk w
            JOIN index_directories p ON p.id=w.id JOIN index_directories d ON d.parent_id=w.id
            WHERE ${graphEdges(excludeStorage)} AND COALESCE(d.target_id,d.id)<>?
            ), assigned AS (SELECT id,MIN(owner) AS owner FROM walk GROUP BY id), summaries AS (
            SELECT a.owner,$graphSums FROM assigned a JOIN index_directories d ON d.id=a.id
            WHERE d.present=1 GROUP BY a.owner
            ) SELECT child.path,COALESCE(s.nodes,0),COALESCE(s.files,0),COALESCE(s.bytes,0),
                COALESCE(s.unknown,0),COALESCE(s.unsupported,0),COALESCE(s.skipped,0),
                COALESCE(s.incomplete,0),c.listing_state
            FROM children child JOIN index_directories c ON c.id=child.actual
            LEFT JOIN summaries s ON s.owner=child.owner ORDER BY c.total_bytes DESC,child.path LIMIT 2000""",
            arrayOf(root.toString(), root.toString(), root.toString())).use { c ->
            buildMap { while(c.moveToNext()) { checkpoint(); put(c.getString(0), graphSummary(c,1,c.getInt(8)==IndexListing.UNREADABLE.ordinal)) } }
        }
    }

    internal fun hasRootExclusions(): Boolean = db.rawQuery(
        "SELECT 1 FROM index_directories WHERE present=1 AND excluded_from_parent=1 LIMIT 1",null).use { it.moveToFirst() }

    internal fun directoryWithinRoot(key: String): IndexDirectory {
        val full = directory(key)
        val actual = contentPath(key)
        val root = id(actual) ?: return full
        val summary = graphTotals(root, excludeStorage=true)
        val direct = db.rawQuery("""SELECT COUNT(*) FROM index_directories WHERE present=1 AND parent_id=?
            AND rules_excluded=0 AND excluded_from_parent=0""", arrayOf(root.toString())).use { it.moveToFirst(); it.getInt(0) }
        return full.copy(totals=summary, scanState=summary.scanState, directDirectories=direct)
    }

    internal fun hasCompletedTaskCovering(path: String): Boolean = lock.withLock {
        var next = id(contentPath(path))
        var storageExcluded = false
        val seen = HashSet<Long>()
        while (next != null && seen.add(next)) {
            val node = db.rawQuery("""SELECT d.path,d.parent_id,d.rules_excluded,d.excluded_from_parent,
                (r.state=${IndexAttempt.COMPLETE.ordinal}),r.directory_id IS NOT NULL
                FROM index_directories d LEFT JOIN index_records r ON r.directory_id=d.id
                WHERE d.id=? AND d.present=1""", arrayOf(next.toString())).use { c ->
                if (!c.moveToFirst()) null else CoverageNode(c.getString(0), c.nullableLong(1), c.getInt(2)!=0, c.getInt(3)!=0, c.getInt(4)!=0, c.getInt(5)!=0)
            } ?: return@withLock false
            if (node.path == "/" && storageExcluded) return@withLock false
            // Recounted ancestor summaries can be incomplete because of a different branch.
            // The selected candidate is checked separately; task outcome proves provenance.
            if (node.hasRecord) return@withLock node.complete && !scanning(node.path)
            if (node.rulesExcluded) return@withLock false
            storageExcluded = storageExcluded || node.storageExcluded
            next = node.parent
        }
        false
    }
    private data class CoverageNode(val path: String, val parent: Long?, val rulesExcluded: Boolean,
        val storageExcluded: Boolean, val complete: Boolean, val hasRecord: Boolean)
    internal fun scanning(path: String): Boolean = lock.withLock {
        val actual = contentPath(path)
        blockingWriter(actual) != null
    }
    internal fun candidate(directoryKey: String): IndexCandidate? = lock.withLock {
        checkOpen()
        if (retired) return@withLock null
        val actual = contentPath(directoryKey)
        val current = row(actual)?.takeIf { it.getAsInteger("present") == 1 } ?: return@withLock null
        var scan = IndexScanState.entries[current.getAsInteger("scan_state")]
        if (scan == IndexScanState.FAILED) return@withLock null
        if (blockingWriter(actual) != null) scan = IndexScanState.INTERRUPTED
        val attempt = db.rawQuery("SELECT state FROM index_records WHERE directory_id=?", arrayOf(current.getAsLong("id").toString())).use {
            if (it.moveToFirst()) IndexAttempt.entries[it.getInt(0)]
            else if (scan == IndexScanState.COMPLETE) IndexAttempt.COMPLETE else IndexAttempt.LIMITED
        }
        IndexCandidate(directoryKey, directoryKey, revision, current.getAsLong("listed_ms"), scan, attempt)
    }

    internal fun published(writer: FileIndexWriter): Boolean = lock.withLock {
        if (closed || retired) return@withLock false
        db.rawQuery("""SELECT 1 FROM index_records r JOIN index_directories d ON d.id=r.directory_id
            WHERE d.path=? AND r.run_id=? AND r.state=${IndexAttempt.COMPLETE.ordinal}
              AND d.present=1 AND d.scan_state=${IndexScanState.COMPLETE.ordinal}""",
            arrayOf(writer.rootKey, writer.jobId.toString())).use { it.moveToFirst() }
    }

    internal fun acquire(candidate: IndexCandidate): FileIndexReader? = lock.withLock {
        checkOpen()
        if (retired || candidate.revision != revision) return@withLock null
        newReader(candidate)
    }
    internal fun acquireStored(path: String): FileIndexReader? = lock.withLock {
        checkOpen()
        if (retired) return@withLock null
        val current = row(contentPath(path))?.takeIf { it.getAsInteger("present") == 1 } ?: return@withLock null
        if (path == "/" && !db.rawQuery("SELECT 1 FROM index_records WHERE directory_id=?",
                arrayOf(current.getAsLong("id").toString())).use { it.moveToFirst() }) return@withLock null
        val scan = IndexScanState.entries[current.getAsInteger("scan_state")]
        val candidate = IndexCandidate(path,path,revision,current.getAsLong("listed_ms"),scan,
            if (scan == IndexScanState.COMPLETE) IndexAttempt.COMPLETE else IndexAttempt.LIMITED)
        newReader(candidate)
    }

    private fun newReader(candidate: IndexCandidate) = FileIndexReader(this, candidate).also { readers++ }

    internal fun validateRead(expected: Long) = lock.withLock {
        checkOpen()
        if (retired || expected != revision) throw IndexChangedException()
    }
    internal fun release() = lock.withLock { readers--; finishRetirement() }
    internal fun directory(key: String): IndexDirectory {
        val actual = contentPath(key)
        return db.rawQuery(directoryRowsSql("d.path=?"), arrayOf(actual)).use {
            check(it.moveToFirst()) { "Indexed directory unavailable" }
            it.values().directory().let { directory ->
                if (key == actual) directory else directory.copy(entry=directory.entry.copy(key=key,path=key,name=key.substringAfterLast('/')))
            }
        }
    }
    internal fun abandon(writer: FileIndexWriter) = lock.withLock {
        runCatching { finished(writer, IndexAttempt.INTERRUPTED) }
        removeWriter(writer); finishRetirement()
    }
    fun clear() = lock.withLock {
        checkOpen(); writers.values.forEach { it.disabled = true }; needsPrune = true
        write {
            db.delete("index_entries", null, null)
            db.execSQL("UPDATE index_directories SET present=0,refresh_run=NULL,scan_state=?", arrayOf(IndexScanState.UNVISITED.ordinal))
            db.execSQL("UPDATE index_records SET state=?,finished_ms=?", arrayOf<Number>(IndexAttempt.CANCELLED.ordinal, now()))
        }
    }
    internal fun retire(onIdle: () -> Unit) = lock.withLock {
        retired = true; writers.values.forEach { it.disabled = true }
        if (file.exists()) clear()
        retirement = onIdle; finishRetirement()
    }
    private fun finishRetirement() { if (writers.isEmpty() && readers == 0) retirement?.let { retirement = null; it() } }
    internal fun withinBudget(): Boolean {
        fun pragma(name: String) = db.rawQuery("PRAGMA $name", null).use { it.moveToFirst(); it.getLong(0) }
        return (pragma("page_count")-pragma("freelist_count"))*pragma("page_size") +
            File(file.path+"-wal").length() + File(file.path+"-journal").length() < maxBytes
    }
    internal fun checkOpen() = check(!closed) { "File index is closed" }
    override fun close() = lock.withLock { if (!closed) { check(writers.isEmpty() && readers == 0); helper.close(); closed = true } }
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
    getAsInteger("direct_leaves"), getAsLong("direct_bytes"), getAsInteger("direct_dirs"))

/** Wait for a stored query's coordinator without ignoring cancellation behind a writer. */
internal inline fun <T> ReentrantLock.withCheckpoint(checkpoint: () -> Unit, action: () -> T): T {
    checkpoint()
    while (!tryLock(25, TimeUnit.MILLISECONDS)) checkpoint()
    try {
        checkpoint()
        return action()
    } finally {
        unlock()
    }
}
