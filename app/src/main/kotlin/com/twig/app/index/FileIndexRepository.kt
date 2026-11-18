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
    private var aliasRevision = -1L
    private var aliasTargets = emptyMap<String, String>()
    private var aliasScanTargets = emptyMap<String, String>()
    private var mutation = 0L
    private var nextRun = 0L
    private var needsPrune = false
    private var closed = false
    @Volatile internal var retired = false
        private set
    private var retirement: (() -> Unit)? = null
    private var finishingBatch = false
    private val finishedChanges = HashSet<Long>()
    private val finishedBranches = ArrayList<FileIndexWriter>()

    /** Mixed scans share final ancestor recounting instead of repeating it for every live branch. */
    internal fun finishBatch(action: () -> Unit) = synchronized(lock) {
        check(!finishingBatch)
        finishingBatch = true
        try { action() } finally {
            finishingBatch = false
            try {
                if (finishedChanges.isNotEmpty()) write {
                    recomputeAffected(finishedChanges)
                    settle()
                    retainCompletedBranches(finishedBranches)
                }
            } finally { finishedChanges.clear(); finishedBranches.clear() }
            pruneAbsentDirectories()
            finishRetirement()
        }
    }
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
        db.transaction { aliasRevision = -1L; action() }.also { revision++ }
    } catch (error: Exception) { ids.clear(); aliasRevision = -1L; throw error }
    private fun id(path: String): Long? = ids[path] ?: db.rawQuery("SELECT id FROM index_directories WHERE path=?", arrayOf(path)).use {
        if (it.moveToFirst()) it.getLong(0).also { value -> ids[path] = value } else null
    }
    private fun intern(path: String): Long = id(path) ?: db.insertOrThrow("index_directories", null, ContentValues().apply {
        put("path", path); put("name", path.substringAfterLast('/').ifEmpty { "/" }); put("present", 0)
    }).also { ids[path] = it }
    private fun row(path: String): ContentValues? = db.rawQuery("SELECT * FROM index_directories WHERE path=?", arrayOf(path)).use {
        if (it.moveToFirst()) it.values() else null
    }
    internal fun contentPath(path: String): String = synchronized(lock) {
        if (aliasRevision != revision) {
            aliasTargets = db.rawQuery("""SELECT d.path,t.path,d.is_link,d.excluded_from_parent FROM index_directories d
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
        var parent = path
        while (true) {
            aliasTargets[parent]?.let { return@synchronized (it.trimEnd('/') + path.removePrefix(parent)).ifEmpty { "/" } }
            if (parent == "/") return@synchronized path
            parent = parentPath(parent)
        }
        @Suppress("UNREACHABLE_CODE") path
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
    private fun hasActiveBelow(path: String, except: FileIndexWriter? = null, followAliases: Boolean = true): Boolean {
        val scopes = if (followAliases) relatedScopes(path) else setOf(path)
        return writers.values.any { writer ->
            writer !== except && !writer.disabled && scopes.any { scope ->
                writer.owns(scope) || writer.scopeRoots.any { root -> indexContains(scope,root) }
            }
        }
    }
    /** A covered observer may still scan for UI results; it simply receives no database sink. */
    fun begin(root: IndexEntry, trigger: String, excludedRoots: Set<String> = emptySet()): FileIndexWriter? = synchronized(lock) {
        checkOpen()
        require(root.kind == IndexKind.DIRECTORY || root.kind == IndexKind.DIRECTORY_SYMLINK && root.targetPath != null)
        val canonical = root.targetPath?.let { root.copy(key=it,path=it,name=it.substringAfterLast('/'),kind=IndexKind.DIRECTORY,targetPath=null) }
        if (canonical != null) {
            val writer = begin(canonical, trigger, excludedRoots) ?: return@synchronized null
            try {
                write { directory(root, null, null, true) }
                return@synchronized writer
            } catch (error: Exception) {
                writer.finish(IndexAttempt.FAILED)
                throw error
            }
        }
        checkOpen(); require(root.kind == IndexKind.DIRECTORY && root.key == root.path && root.path.startsWith('/') && trigger.isNotBlank())
        if (retired || !withinBudget() || writers.values.any { it.owns(root.key) }) return@synchronized null
        val borrowed = writers.values.filter { !it.disabled }.flatMap { it.scopeRoots }.filterTo(HashSet()) { indexContains(root.key, it) }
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
            writers.values.filter { !it.disabled && it.scopeRoots.any { scope -> indexContains(scope, root.key) } }.forEach { it.borrowedRoots += root.key }
            writers[writer.jobId] = writer
            writer
        } catch (_: android.database.sqlite.SQLiteException) { null }
    }
    private fun directory(entry: IndexEntry, parent: String?, seen: Long?, metadata: Boolean): Long {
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
            if (metadata) {
                put("target_id", targetId)
                put("is_link", if(entry.kind == IndexKind.DIRECTORY_SYMLINK) 1 else 0)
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
                if (entry.kind == IndexKind.DIRECTORY || entry.kind == IndexKind.DIRECTORY_SYMLINK && entry.targetPath != null) {
                    val own = writer.owns(entry.key)
                    if (own) {
                        db.delete("index_entries", "directory_id=? AND name=?", arrayOf(parentId.toString(), entry.path.substringAfterLast('/')))
                        writer.observedDirectories += entry.key
                    }
                    directory(entry, parent, writer.jobId, own)
                    entry.targetPath?.takeIf { entry.kind == IndexKind.DIRECTORY && entry.excludedFromParent != true && entry.excludedByRules != true }?.let { target ->
                        if (!writer.owns(target) && writer.excludedRoots.none { indexContains(it,target) }) {
                            if (writers.values.any { it !== writer && it.owns(target) }) writer.borrowedRoots += target
                            else {
                                writer.borrowedRoots += writers.values.filter { it !== writer }.flatMap { it.scopeRoots }.filter { indexContains(target,it) }
                                writer.additionalRoots += target
                            }
                        }
                        if (writer.owns(target)) writer.observedDirectories += target
                    }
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
        if (writer.borrowedRoots.any { indexContains(path, it) || indexContains(it, path) } || hasActiveBelow(path, writer, false)) return false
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
        if (writer.disabled || retired || !writer.owns(path)) return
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
            if (writer.retainCompletedBranches) for (path in writer.observedDirectories - writer.completedDirectories) id(path)?.let {
                // Old complete rows are not evidence that this traversal visited a queued child.
                db.execSQL("""UPDATE index_directories SET interrupted=1 WHERE id=?
                    AND target_id IS NULL AND is_link=0""", arrayOf(it))
            }
            val actual = if (writer.conflicted && outcome == IndexAttempt.COMPLETE) IndexAttempt.LIMITED else outcome
            if ((actual != IndexAttempt.COMPLETE && !writer.retainCompletedBranches) || writer.conflicted) {
                db.execSQL("UPDATE index_directories SET interrupted=1 WHERE id=?", arrayOf(rootId))
            }
            val changed = writer.observedDirectories.mapNotNull(::id)
            if (finishingBatch) finishedChanges += changed else recomputeAffected(changed)
            db.execSQL("UPDATE index_records SET traversal_done=1,state=?,finished_ms=? WHERE directory_id=? AND run_id=?",
                arrayOf(if (actual == IndexAttempt.COMPLETE) IndexAttempt.RUNNING.ordinal else actual.ordinal,
                    if (actual == IndexAttempt.COMPLETE) null else now(), rootId, writer.jobId))
            if (!finishingBatch) settle(writer)
            if (writer.retainCompletedBranches && writer.startMutation == mutation) {
                if (finishingBatch) finishedBranches += writer else retainCompletedBranches(listOf(writer))
            }
        }
        writers.remove(writer.jobId)
        if (!finishingBatch) { pruneAbsentDirectories(); finishRetirement() }
    }

    /** Persist only maximal fully visited branches, even when the enclosing operation stopped. */
    private fun retainCompletedBranches(writers: List<FileIndexWriter>) {
        if (writers.isEmpty()) return
        val visited = HashMap<String, FileIndexWriter>()
        writers.forEach { writer -> writer.completedDirectories.forEach { visited[it] = writer } }
        val complete = db.rawQuery("""SELECT path,id FROM index_directories WHERE present=1
            AND scan_state=? AND known_changed=0""", arrayOf(IndexScanState.COMPLETE.ordinal.toString())).use { c ->
            buildMap { while (c.moveToNext()) if (c.getString(0) in visited) put(c.getString(0), c.getLong(1)) }
        }
        fun hasAncestor(path: String, roots: Set<String>): Boolean {
            var parent = path
            while (parent != "/") {
                parent = parentPath(parent)
                if (parent in roots) return true
            }
            return false
        }
        val roots = complete.keys.filterTo(HashSet()) { !hasAncestor(it, complete.keys) }
        if (roots.isEmpty()) return
        val recordIds = writers.map { checkNotNull(id(it.rootKey)) }.toSet()
        val records = db.rawQuery("SELECT directory_id,started_ms,trigger FROM index_records", null).use { c ->
            buildMap { while (c.moveToNext()) if (c.getLong(0) in recordIds) put(c.getLong(0), c.getLong(1) to c.getString(2)) }
        }
        for (path in roots) {
            val writer = visited.getValue(path)
            val record = records.getValue(checkNotNull(id(writer.rootKey)))
            val directoryId = complete.getValue(path)
            val values = ContentValues().apply {
                put("directory_id", directoryId); put("run_id", writer.jobId)
                put("started_ms", record.first); put("finished_ms", now()); put("trigger", record.second)
                put("state", IndexAttempt.COMPLETE.ordinal); put("traversal_done", 1)
            }
            db.insertWithOnConflict("index_records", null, values, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) }
        }
        val redundant = db.rawQuery("""SELECT d.path,r.directory_id FROM index_records r
            JOIN index_directories d ON d.id=r.directory_id WHERE r.state=?""",
            arrayOf(IndexAttempt.COMPLETE.ordinal.toString())).use { c ->
            buildList { while (c.moveToNext()) if (hasAncestor(c.getString(0), roots)) add(c.getLong(1)) }
        }
        redundant.forEach { db.delete("index_records", "directory_id=?", arrayOf(it.toString())) }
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
        recomputeAliases()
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
            COALESCE(MAX(known_changed),0) FROM index_directories WHERE parent_id=? AND present=1 AND target_id IS NULL AND is_link=0 AND rules_excluded=0""", arrayOf(directoryId.toString())).use {
            it.moveToFirst(); LongArray(9) { i -> it.getLong(i) }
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
            if (!unreadable && (files[5] > 0 || children[8] > 0)) put("known_changed", 1)
        }
        db.update("index_directories", values, "id=?", arrayOf(directoryId.toString()))
    }

    /** Alias edges form a graph. Recount only alias ancestors, visiting each
     * actual directory once. Direct counters avoid reading file rows again. */
    private fun recomputeAliases() {
        if (!db.rawQuery("SELECT 1 FROM index_directories WHERE present=1 AND (target_id IS NOT NULL OR excluded_from_parent=1 OR rules_excluded=1) LIMIT 1", null).use { it.moveToFirst() }) return
        val rows = aliasGraphRows()
        val children = rows.values.groupBy { it.parent }
        val reverse = rows.values.filter { it.target != null }.groupBy { it.target }
        val affected = HashSet<Long>()
        rows.values.firstOrNull { it.path == "/" }?.let { affected += it.id }
        val pending = ArrayDeque<Long>()
        rows.values.filter { it.target != null || it.rulesExcluded }.forEach { pending.add(it.id) }
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (!affected.add(id)) continue
            rows[id]?.parent?.let(pending::addLast)
            reverse[id].orEmpty().forEach { pending.addLast(it.id) }
        }
        for (root in affected) {
            val summary = graphTotals(root, rows, children, HashSet(), excludeStorage=rows[root]?.path == "/")
            val totals = summary.totals
            val row = rows.getValue(root)
            db.update("index_directories", ContentValues().apply {
                put("total_files", totals.files); put("total_dirs", totals.directories); put("total_bytes", totals.knownBytes)
                put("unknown_sizes", totals.unknownSizeFiles); put("unsupported_entries", totals.unsupportedEntries)
                put("skipped_dirs", totals.skippedDirectories); put("scan_state", totals.scanState.ordinal)
                put("known_changed", if (summary.changed) 1 else 0)
                put("direct_dirs", children[row.target ?: root].orEmpty().count { !it.rulesExcluded && (row.path != "/" || !it.excluded) })
            }, "id=?", arrayOf(root.toString()))
        }
    }

    private data class GraphDirectory(val id: Long, val path: String, val parent: Long?, val target: Long?,
        val listing: IndexListing, val interrupted: Boolean, val refreshing: Boolean, val changed: Boolean,
        val link: Boolean, val excluded: Boolean, val rulesExcluded: Boolean, val files: Long, val bytes: Long, val unknown: Long, val unsupported: Long)
    private data class GraphSummary(val totals: IndexTotals, val changed: Boolean)

    private fun aliasGraphRows(): Map<Long, GraphDirectory> = db.rawQuery("""SELECT id,path,parent_id,target_id,
        listing_state,interrupted,refresh_run,known_changed,is_link,direct_files,direct_bytes,direct_unknown,direct_unsupported,excluded_from_parent,rules_excluded
        FROM index_directories WHERE present=1""", null).use { c ->
        buildMap {
            while (c.moveToNext()) {
                val row = GraphDirectory(c.getLong(0), c.getString(1), c.nullableLong(2), c.nullableLong(3),
                    IndexListing.entries[c.getInt(4)], c.getInt(5) != 0, !c.isNull(6), c.getInt(7) != 0,
                    c.getInt(8) != 0, c.getInt(13) != 0, c.getInt(14) != 0, c.getLong(9), c.getLong(10), c.getLong(11), c.getLong(12))
                put(row.id, row)
            }
        }
    }

    private fun graphTotals(root: Long, rows: Map<Long, GraphDirectory>, children: Map<Long?, List<GraphDirectory>>,
        seen: MutableSet<Long>, checkpoint: () -> Unit = {}, excludeStorage: Boolean = false,
    ): GraphSummary {
        val queue = ArrayDeque<Long>().apply { add(root) }
        var count = 0L; var files = 0L; var bytes = 0L; var unknown = 0L; var unsupported = 0L; var skipped = 0L
        var incomplete = false; var changed = false
        while (queue.isNotEmpty()) {
            checkpoint()
            val row = rows[queue.removeFirst()] ?: continue
            if (row.link || row.id != root && (row.rulesExcluded || excludeStorage && row.excluded)) continue
            val actual = row.target ?: row.id
            if (!seen.add(actual)) continue
            val value = rows[actual] ?: continue
            count++
            if (value.listing == IndexListing.UNREADABLE) { skipped++; continue }
            changed = changed || value.changed
            incomplete = incomplete || value.listing != IndexListing.COMPLETE || value.interrupted || value.refreshing
            files += value.files; bytes += value.bytes; unknown += value.unknown; unsupported += value.unsupported
            children[actual].orEmpty().forEach { queue.addLast(it.id) }
        }
        val actual = rows[root]?.target ?: root
        val failed = rows[actual]?.listing == IndexListing.UNREADABLE
        return GraphSummary(IndexTotals(files, (count - 1).coerceAtLeast(0), bytes, unknown, unsupported,
            when { failed -> IndexScanState.FAILED; incomplete -> IndexScanState.INTERRUPTED; else -> IndexScanState.COMPLETE }, skipped), changed)
    }

    /** Allocate shared contents to one visible child, conserving the parent's byte total. */
    internal fun uniqueChildTotals(path: String, checkpoint: () -> Unit, excludeStorage: Boolean = false): Map<String, IndexTotals>? {
        val prefix = path.trimEnd('/') + "/"
        val hasAliases = db.rawQuery("""SELECT 1 FROM index_directories WHERE present=1 AND (target_id IS NOT NULL OR rules_excluded=1 OR (CAST(? AS INTEGER)=1 AND excluded_from_parent=1))
            AND (path=? OR substr(path,1,?)=?) LIMIT 1""", arrayOf(if(excludeStorage) "1" else "0", path, prefix.length.toString(), prefix)).use { it.moveToFirst() }
        if (!hasAliases) return null
        val rows = aliasGraphRows()
        val children = rows.values.groupBy { it.parent }
        val root = id(path) ?: return null
        val seen = hashSetOf(root)
        return buildMap {
            for (child in children[root].orEmpty().filter { !it.rulesExcluded && (!excludeStorage || !it.excluded) }.sortedWith(compareBy<GraphDirectory> { it.target != null }.thenBy { it.path })) {
                put(child.path, graphTotals(child.id, rows, children, seen, checkpoint, excludeStorage).totals)
            }
        }
    }

    internal fun hasRootExclusions(): Boolean = db.rawQuery(
        "SELECT 1 FROM index_directories WHERE present=1 AND excluded_from_parent=1 LIMIT 1",null).use { it.moveToFirst() }

    internal fun directoryWithinRoot(key: String, revision: Long): IndexDirectory {
        val full = directory(key, revision)
        val actual = contentPath(key)
        val root = id(actual) ?: return full
        val rows = aliasGraphRows()
        val children = rows.values.groupBy { it.parent }
        val summary = graphTotals(root, rows, children, HashSet(), excludeStorage=true)
        return full.copy(totals=summary.totals, scanState=summary.totals.scanState,
            directDirectories=children[root].orEmpty().count { !it.excluded && !it.rulesExcluded })
    }

    internal fun hasScanRecords(root: String): Boolean = synchronized(lock) {
        checkOpen()
        !retired && db.rawQuery("SELECT 1 FROM index_directories WHERE present=1 AND (path=? OR substr(path,1,?)=?) LIMIT 1",
            arrayOf(root, (root.trimEnd('/')+"/").length.toString(), root.trimEnd('/')+"/")).use { it.moveToFirst() }
    }
    internal fun completedTaskRoots(): Set<String> = db.rawQuery("""SELECT d.path FROM index_records r JOIN index_directories d ON d.id=r.directory_id
        WHERE r.state=? AND d.present=1 AND d.known_changed=0 AND d.scan_state=?""", arrayOf(IndexAttempt.COMPLETE.ordinal.toString(), IndexScanState.COMPLETE.ordinal.toString())).use {
        buildSet { while(it.moveToNext()) { val path = it.getString(0); if (!scanning(path)) add(path) } }
    }
    internal fun scanning(path: String): Boolean = synchronized(lock) {
        val actual = contentPath(path)
        hasActiveBelow(actual)
    }
    fun candidates(directoryKey: String, requireExactSizes: Boolean = false): List<IndexCandidate> = synchronized(lock) {
        checkOpen(); if (retired) return@synchronized emptyList()
        val actual = contentPath(directoryKey)
        val current = row(actual)?.takeIf { it.getAsInteger("present") == 1 } ?: return@synchronized emptyList()
        var scan = IndexScanState.entries[current.getAsInteger("scan_state")]
        if (scan == IndexScanState.FAILED) return@synchronized emptyList()
        if (scanning(actual)) scan = IndexScanState.INTERRUPTED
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
    internal fun validateRead(expected: Long) = synchronized(lock) {
        checkOpen()
        if (retired || expected != revision) throw IndexChangedException()
    }
    internal fun release(@Suppress("UNUSED_PARAMETER") candidate: IndexCandidate) = synchronized(lock) { readers--; finishRetirement() }
    internal fun directory(key: String, @Suppress("UNUSED_PARAMETER") revision: Long): IndexDirectory {
        val actual = contentPath(key)
        return db.rawQuery(directoryRowsSql("d.path=?"), arrayOf(actual)).use {
            check(it.moveToFirst()) { "Indexed directory unavailable" }
            it.values().directory().let { directory ->
                if (key == actual) directory else directory.copy(entry=directory.entry.copy(key=key,path=key,name=key.substringAfterLast('/')))
            }
        }
    }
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
