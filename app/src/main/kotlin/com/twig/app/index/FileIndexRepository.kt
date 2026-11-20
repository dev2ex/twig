package com.twig.app.index

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.Closeable
import java.io.File

// Keep intrinsic invalidation separate from flags inherited through ordinary child edges.
private const val CHANGE_SELF = 1
private const val CHANGE_FILES = 2
private const val CHANGE_CHILDREN = 4
private const val CHANGE_INTRINSIC = CHANGE_SELF or CHANGE_FILES

/** One current tree per source. Scope ownership is in memory; SQLite stores only current observations. */
class FileIndexRepository internal constructor(context: Context, internal val file: File,
    private val maxBytes: Long, private val now: () -> Long,
) : Closeable {
    internal val lock = Any()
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
    }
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
    private val finishedRoots = ArrayList<FileIndexWriter>()
    private val finishedRebuilds = HashSet<String>()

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
                    removeRebuiltSubtaskRecords(finishedRebuilds)
                    retainCompletedRoot(finishedRoots)
                }
            } finally { finishedChanges.clear(); finishedRoots.clear(); finishedRebuilds.clear() }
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

    internal fun hasIndexWithin(path: String): Boolean = synchronized(lock) {
        checkOpen()
        db.rawQuery("""SELECT 1 FROM index_directories WHERE present=1 AND
            (path=? OR substr(path,1,length(?))=?) AND
            (listing_state<>0 OR EXISTS(SELECT 1 FROM index_records WHERE directory_id=index_directories.id)) LIMIT 1""",
            arrayOf(path, path.trimEnd('/') + "/", path.trimEnd('/') + "/")).use { it.moveToFirst() }
    }

    /** Management reads retain incomplete observations and distinguish explicit scan roots. */
    internal fun browse(path: String?, checkpoint: () -> Unit = {}): List<IndexBrowserEntry> = synchronized(lock) {
        checkOpen()
        val actual = path?.let(::contentPath)
        val records = "d.id IN (SELECT directory_id FROM index_records)"
        val where = if (actual == null) records
            else "d.parent_id=(SELECT id FROM index_directories WHERE path=?)"
        val result = ArrayList<IndexBrowserEntry>()
        val projection=directoryRowsSql("($where) AND d.rules_excluded=0").replace("c.path AS content_path", "c.path AS content_path," +
            "(SELECT COALESCE(finished_ms,started_ms) FROM index_records WHERE directory_id=c.id) AS indexed_ms")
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

    internal fun searchStored(path: String, like: String, checkpoint: () -> Unit, visit: (IndexEntry) -> Boolean) = synchronized(lock) {
        val actual = contentPath(path)
        val prefix = actual.trimEnd('/') + "/"
        val scope = "(d.path=? OR substr(d.path,1,?)=?)"
        val args = arrayOf(actual,prefix.length.toString(),prefix,like)
        val query = directoryRowsSql("$scope AND d.path<>? AND d.name LIKE ? ESCAPE '\\'")
        db.rawQuery(query, arrayOf(actual,prefix.length.toString(),prefix,actual,like)).use { c ->
            while(c.moveToNext()) { checkpoint(); if (!visit(c.values().entry())) return@synchronized }
        }
        db.rawQuery(entryRowsSql("$scope AND COALESCE(e.display_name,e.name) LIKE ? ESCAPE '\\'"),args).use { c ->
            while(c.moveToNext()) { checkpoint(); if (!visit(c.values().entry())) return@synchronized }
        }
    }

    /** Forget facts, preserve referenced identities, and invalidate ancestor summaries atomically. */
    internal fun forget(path: String) = synchronized(lock) {
        checkOpen()
        val actual = contentPath(path)
        overlappingWriters(actual).toList().forEach { it.close() }
        mutation++
        val prefix = actual.trimEnd('/') + "/"
        val args = arrayOf(actual,prefix.length.toString(),prefix)
        val scope = "SELECT id FROM index_directories WHERE path=? OR substr(path,1,?)=?"
        val parents=db.rawQuery("SELECT DISTINCT parent_id FROM index_directories WHERE (id IN ($scope) OR target_id IN ($scope)) AND parent_id IS NOT NULL AND parent_id NOT IN ($scope)",
            args + args + args).use { c -> buildList { while(c.moveToNext()) add(c.getLong(0)) } }
        write {
            db.execSQL("DELETE FROM index_entries WHERE directory_id IN ($scope)", args)
            db.execSQL("DELETE FROM index_records WHERE directory_id IN ($scope)", args)
            db.execSQL("""UPDATE index_directories SET target_id=NULL,known_changed=$CHANGE_SELF,
                listing_state=0,scan_state=0,total_files=0,total_dirs=0,total_bytes=0
                WHERE target_id IN ($scope)""",args)
            db.execSQL("UPDATE index_directories SET parent_id=NULL WHERE parent_id IN ($scope)",args)
            db.execSQL("DELETE FROM index_directories WHERE id IN ($scope)",args)
            ids.clear()
            db.execSQL("UPDATE index_directories SET known_changed=known_changed|$CHANGE_SELF WHERE present=1")
            recomputeAffected(parents)
        }
    }

    /** Import owns the scope only during local SQLite work; network I/O has already finished. */
    internal fun importPortable(input: File, root: String, replace: Boolean, validate: () -> Unit = {}) = synchronized(lock) {
        checkOpen()
        check(!retired)
        if (hasActiveBelow(root) || overlappingWriters(root).any { !it.disabled })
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
                    db.execSQL("UPDATE index_records SET state=? WHERE directory_id=?", arrayOf(sourceState.ordinal, rootId))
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
    internal fun contentPath(path: String): String = synchronized(lock) {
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
            val replacement = target ?: return@synchronized resolved
            if (hop > 0) {
                val visited = seen ?: hashSetOf(path).also { seen = it }
                if (!visited.add(resolved)) return@synchronized path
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
    private fun hasActiveBelow(path: String, except: FileIndexWriter? = null, followAliases: Boolean = true): Boolean {
        if (writers.isEmpty()) return false
        val scopes = if (followAliases) relatedScopes(path) else setOf(path)
        return scopes.any { scope -> overlappingWriters(scope).any { writer ->
            writer !== except && !writer.disabled &&
                (writer.owns(scope) || writer.scopeRoots.any { root -> indexContains(scope,root) })
        } }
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
        val overlaps = overlappingWriters(root.key)
        if (retired || !withinBudget() || overlaps.any { it.owns(root.key) }) return@synchronized null
        val borrowed = overlaps.filter { !it.disabled }.flatMap { it.scopeRoots }.filterTo(HashSet()) { indexContains(root.key, it) }
        val writer = FileIndexWriter(this, ++nextRun, root.key, mutation, excludedRoots + borrowed, borrowed)
        try {
            write {
                val rootId = directory(root, null, null, true)
                writer.observedDirectories.add(rootId)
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
            overlaps.filter { !it.disabled && it.scopeRoots.any { scope -> indexContains(scope, root.key) } }.forEach { it.borrowedRoots += root.key }
            writers[writer.jobId] = writer
            trackScope(writer, root.key)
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
        val directoryId = id(path) ?: error("Directory identity unavailable")
        require(directoryId in writer.observedDirectories) { "Listing parent was not observed" }
        require(directoryId !in writer.completedDirectories) { "Directory already listed" }
        if (writer.openDirectories.add(directoryId)) db.execSQL(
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
                    }
                    val childId = directory(entry, parent, writer.jobId, own)
                    if (own) writer.observedDirectories.add(childId)
                    entry.targetPath?.takeIf { entry.kind == IndexKind.DIRECTORY && entry.excludedFromParent != true && entry.excludedByRules != true }?.let { target ->
                        if (!writer.owns(target) && writer.excludedRoots.none { indexContains(it,target) }) {
                            val owners = overlappingWriters(target)
                            if (owners.any { it !== writer && it.owns(target) }) writer.borrowedRoots += target
                            else {
                                writer.borrowedRoots += owners.filter { it !== writer }.flatMap { it.scopeRoots }.filter { indexContains(target,it) }
                                writer.additionalRoots += target
                                trackScope(writer, target)
                            }
                        }
                        if (writer.owns(target)) writer.observedDirectories.add(intern(target))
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
                val excluded = db.rawQuery("""SELECT path FROM index_directories WHERE parent_id=? AND present=1
                    AND (rules_excluded=1${if (writer.rootKey == "/") " OR excluded_from_parent=1" else ""})""",
                    arrayOf(directoryId.toString())).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
                for (child in excluded) pruneUnrecordedExcluded(writer, child)
            }
            db.execSQL("UPDATE index_directories SET refresh_run=NULL,listing_state=?,listed_ms=?,interrupted=?,known_changed=? WHERE id=?",
                arrayOf(listing.ordinal, time, if (listing == IndexListing.PARTIAL) 1 else 0,
                    if (writer.startMutation == mutation) 0 else 1, directoryId))
            writer.openDirectories.remove(directoryId); writer.completedDirectories.add(directoryId)
            recompute(directoryId)
        }
    }

    /** Keep independently recorded scopes, their path spines and externally referenced alias targets. */
    private fun pruneUnrecordedExcluded(writer: FileIndexWriter, path: String) {
        if (hasActiveBelow(path, writer) || writer.borrowedRoots.any { indexContains(path, it) || indexContains(it, path) }) return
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
            scan_state=${IndexScanState.UNVISITED.ordinal},listed_ms=NULL,refresh_run=NULL,interrupted=0,known_changed=0,
            total_files=0,total_dirs=0,total_bytes=0,unknown_sizes=0,unsupported_entries=0,skipped_dirs=0,
            direct_leaves=0,direct_bytes=0,direct_unknown=0,direct_dirs=0,direct_files=0,direct_unsupported=0
            WHERE id IN (SELECT id FROM scope EXCEPT SELECT id FROM covered)""", bounds)
        db.execSQL("$scope DELETE FROM index_directories WHERE id IN (SELECT id FROM scope EXCEPT SELECT id FROM kept)", bounds)
        ids.clear()
    }
    internal fun finished(writer: FileIndexWriter, outcome: IndexAttempt) = synchronized(lock) {
        if (writers[writer.jobId] !== writer) return@synchronized
        if (!writer.disabled && !retired) write {
            val rootId = id(writer.rootKey) ?: error("Scan root unavailable")
            for (directoryId in writer.openDirectories) {
                db.execSQL("UPDATE index_directories SET refresh_run=NULL,listing_state=?,interrupted=1 WHERE id=? AND refresh_run=?",
                    arrayOf(IndexListing.PARTIAL.ordinal, directoryId, writer.jobId))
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
            if (writer.startMutation == mutation) {
                // BFS listings can inherit old child invalidations before those children refresh.
                // Reset only this writer's finished listings before the final bottom-up recount.
                for (ids in writer.completedDirectories.asSequence().chunked(400)) {
                    db.execSQL("UPDATE index_directories SET known_changed=0 WHERE known_changed<>0 AND id IN (${ids.joinToString(",") { "?" }})",
                        ids.toTypedArray())
                }
            }
            val changed = writer.observedDirectories.toList()
            if (finishingBatch) finishedChanges += changed else recomputeAffected(changed)
            db.execSQL("UPDATE index_records SET traversal_done=1,state=?,finished_ms=? WHERE directory_id=? AND run_id=?",
                arrayOf(if (actual == IndexAttempt.COMPLETE) IndexAttempt.RUNNING.ordinal else actual.ordinal,
                    if (actual == IndexAttempt.COMPLETE) null else now(), rootId, writer.jobId))
            if (!finishingBatch) settle(writer)
            if (actual == IndexAttempt.COMPLETE && writer.startMutation == mutation &&
                writer.excludedRoots.isEmpty() && writer.borrowedRoots.isEmpty()) {
                if (finishingBatch) finishedRebuilds += writer.rootKey
                else removeRebuiltSubtaskRecords(setOf(writer.rootKey), writer)
            }
            if (writer.retainCompletedRoot && actual != IndexAttempt.COMPLETE && writer.startMutation == mutation) {
                if (finishingBatch) finishedRoots += writer else retainCompletedRoot(listOf(writer))
            }
        }
        removeWriter(writer)
        if (!finishingBatch) { pruneAbsentDirectories(); finishRetirement() }
    }

    /** A fresh parent replaces covered descendant tasks, preserving independently excluded scopes. */
    private fun removeRebuiltSubtaskRecords(roots: Set<String>, except: FileIndexWriter? = null) {
        for (root in roots) {
            val current = row(root) ?: continue
            if (current.getAsInteger("scan_state") != IndexScanState.COMPLETE.ordinal ||
                current.getAsInteger("known_changed") != 0 || hasActiveBelow(root, except)) continue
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
    }

    /** A stopped operation may publish a finished writer root, never promote its descendants. */
    private fun retainCompletedRoot(writers: List<FileIndexWriter>) {
        for (writer in writers) {
            val current = row(writer.rootKey) ?: continue
            if (current.getAsInteger("scan_state") != IndexScanState.COMPLETE.ordinal ||
                current.getAsInteger("known_changed") != 0 || hasActiveBelow(writer.rootKey, writer)) continue
            db.execSQL("""UPDATE index_records SET state=?,finished_ms=?,traversal_done=1
                WHERE directory_id=? AND run_id=?""",
                arrayOf(IndexAttempt.COMPLETE.ordinal, now(), current.getAsLong("id"), writer.jobId))
            if (writer.excludedRoots.isEmpty() && writer.borrowedRoots.isEmpty())
                removeRebuiltSubtaskRecords(setOf(writer.rootKey), writer)
        }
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
            put("known_changed", if (unreadable) 0 else
                (current.getAsInteger("known_changed") and CHANGE_SELF) or
                    (if (files[5] > 0) CHANGE_FILES else 0) or
                    (if (children[8] > 0) CHANGE_CHILDREN else 0))
        }
        db.update("index_directories", values, "id=?", arrayOf(directoryId.toString()))
    }

    /** Alias edges form a graph. Recount only alias ancestors, visiting each
     * actual directory once. Direct counters avoid reading file rows again. */
    private fun recomputeAliases() {
        if (!db.rawQuery("SELECT 1 FROM index_directories WHERE present=1 AND (target_id IS NOT NULL OR excluded_from_parent=1 OR rules_excluded=1) LIMIT 1", null).use { it.moveToFirst() }) return
        data class Recount(val id: Long, val path: String, val target: Long?, val changes: Int)
        val affected = db.rawQuery("""WITH RECURSIVE edges(src,dst) AS (
            SELECT id,parent_id FROM index_directories WHERE present=1 AND parent_id IS NOT NULL
            UNION ALL SELECT target_id,id FROM index_directories WHERE present=1 AND target_id IS NOT NULL
            ), affected(id) AS (
            SELECT id FROM index_directories WHERE present=1 AND (target_id IS NOT NULL OR path='/')
            UNION SELECT e.dst FROM edges e JOIN affected a ON e.src=a.id
            ) SELECT d.id,d.path,d.target_id,d.known_changed FROM index_directories d JOIN affected a ON a.id=d.id
            WHERE d.present=1""", null).use { c ->
            buildList { while (c.moveToNext()) add(Recount(c.getLong(0), c.getString(1), c.nullableLong(2), c.getInt(3))) }
        }
        for ((root, path, target, changes) in affected) {
            val summary = graphTotals(root, excludeStorage = path == "/")
            val totals = summary.totals
            val direct = db.rawQuery("""SELECT COUNT(*) FROM index_directories WHERE present=1 AND parent_id=?
                AND rules_excluded=0${if (path == "/") " AND excluded_from_parent=0" else ""}""",
                arrayOf((target ?: root).toString())).use { it.moveToFirst(); it.getInt(0) }
            db.update("index_directories", ContentValues().apply {
                put("total_files", totals.files); put("total_dirs", totals.directories); put("total_bytes", totals.knownBytes)
                put("unknown_sizes", totals.unknownSizeFiles); put("unsupported_entries", totals.unsupportedEntries)
                put("skipped_dirs", totals.skippedDirectories); put("scan_state", totals.scanState.ordinal)
                put("known_changed", (if (target == null) changes and CHANGE_INTRINSIC else 0) or
                    (if (summary.changed) CHANGE_CHILDREN else 0))
                put("direct_dirs", direct)
            }, "id=?", arrayOf(root.toString()))
        }
    }

    private data class GraphSummary(val totals: IndexTotals, val changed: Boolean)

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
            WHEN d.listing_state<>${IndexListing.COMPLETE.ordinal} OR d.interrupted<>0 OR d.refresh_run IS NOT NULL THEN 1 ELSE 0 END),0) AS incomplete,
        COALESCE(MAX(CASE WHEN d.listing_state=${IndexListing.UNREADABLE.ordinal} THEN 0
            ELSE (d.known_changed & $CHANGE_INTRINSIC) END),0) AS changed"""

    private fun graphSummary(c: Cursor, offset: Int, failed: Boolean): GraphSummary = GraphSummary(
        IndexTotals(c.getLong(offset+1), (c.getLong(offset)-1).coerceAtLeast(0), c.getLong(offset+2),
            c.getLong(offset+3), c.getLong(offset+4),
            when { failed -> IndexScanState.FAILED; c.getInt(offset+6)!=0 -> IndexScanState.INTERRUPTED; else -> IndexScanState.COMPLETE },
            c.getLong(offset+5)), c.getInt(offset+7)!=0)

    private fun graphTotals(root: Long, excludeStorage: Boolean = false): GraphSummary {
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
        val prefix = path.trimEnd('/') + "/"
        val hasAliases = db.rawQuery("""SELECT 1 FROM index_directories WHERE present=1 AND (target_id IS NOT NULL OR rules_excluded=1 OR (CAST(? AS INTEGER)=1 AND excluded_from_parent=1))
            AND (path=? OR substr(path,1,?)=?) LIMIT 1""", arrayOf(if(excludeStorage) "1" else "0", path, prefix.length.toString(), prefix)).use { it.moveToFirst() }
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
                COALESCE(s.incomplete,0),COALESCE(s.changed,0),c.listing_state
            FROM children child JOIN index_directories c ON c.id=child.actual
            LEFT JOIN summaries s ON s.owner=child.owner ORDER BY c.total_bytes DESC,child.path LIMIT 2000""",
            arrayOf(root.toString(), root.toString(), root.toString())).use { c ->
            buildMap { while(c.moveToNext()) { checkpoint(); put(c.getString(0), graphSummary(c,1,c.getInt(9)==IndexListing.UNREADABLE.ordinal).totals) } }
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
        return full.copy(totals=summary.totals, scanState=summary.totals.scanState, directDirectories=direct)
    }

    internal fun hasCompletedTaskCovering(path: String): Boolean = synchronized(lock) {
        var next = id(contentPath(path))
        var storageExcluded = false
        val seen = HashSet<Long>()
        while (next != null && seen.add(next)) {
            val node = db.rawQuery("""SELECT d.path,d.parent_id,d.rules_excluded,d.excluded_from_parent,
                (r.state=${IndexAttempt.COMPLETE.ordinal}),r.directory_id IS NOT NULL
                FROM index_directories d LEFT JOIN index_records r ON r.directory_id=d.id
                WHERE d.id=? AND d.present=1""", arrayOf(next.toString())).use { c ->
                if (!c.moveToFirst()) null else CoverageNode(c.getString(0), c.nullableLong(1), c.getInt(2)!=0, c.getInt(3)!=0, c.getInt(4)!=0, c.getInt(5)!=0)
            } ?: return@synchronized false
            if (node.path == "/" && storageExcluded) return@synchronized false
            // Recounted ancestor summaries can be incomplete because of a different branch.
            // The selected candidate is checked separately; task outcome proves provenance.
            if (node.hasRecord) return@synchronized node.complete && !scanning(node.path)
            if (node.rulesExcluded) return@synchronized false
            storageExcluded = storageExcluded || node.storageExcluded
            next = node.parent
        }
        false
    }
    private data class CoverageNode(val path: String, val parent: Long?, val rulesExcluded: Boolean,
        val storageExcluded: Boolean, val complete: Boolean, val hasRecord: Boolean)
    internal fun scanning(path: String): Boolean = synchronized(lock) {
        val actual = contentPath(path)
        hasActiveBelow(actual)
    }
    fun candidates(directoryKey: String): List<IndexCandidate> = synchronized(lock) {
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
        listOf(candidate)
    }
    fun acquire(candidate: IndexCandidate): FileIndexReader? = synchronized(lock) {
        checkOpen()
        val fresh = candidates(candidate.directoryKey).singleOrNull() ?: return@synchronized null
        if (fresh.revision != candidate.revision) return@synchronized null
        readers++; FileIndexReader(this, fresh)
    }
    internal fun acquireStored(path: String): FileIndexReader? = synchronized(lock) {
        checkOpen()
        if (retired) return@synchronized null
        val current = row(contentPath(path))?.takeIf { it.getAsInteger("present") == 1 } ?: return@synchronized null
        if (path == "/" && !db.rawQuery("SELECT 1 FROM index_records WHERE directory_id=?",
                arrayOf(current.getAsLong("id").toString())).use { it.moveToFirst() }) return@synchronized null
        val scan = IndexScanState.entries[current.getAsInteger("scan_state")]
        val candidate = IndexCandidate(path,path,revision,current.getAsLong("listed_ms"),scan,
            current.getAsInteger("known_changed") != 0,
            if (scan == IndexScanState.COMPLETE) IndexAttempt.COMPLETE else IndexAttempt.LIMITED,current.getAsLong("listed_ms"))
        readers++
        FileIndexReader(this,candidate)
    }

    internal fun validateRead(expected: Long) = synchronized(lock) {
        checkOpen()
        if (retired || expected != revision) throw IndexChangedException()
    }
    internal fun release() = synchronized(lock) { readers--; finishRetirement() }
    internal fun directory(key: String): IndexDirectory {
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
        removeWriter(writer); finishRetirement()
    }
    fun markChanged() = synchronized(lock) {
        checkOpen(); mutation++
        write {
            // Source invalidation is deliberately conservative; no path/version bookkeeping is needed.
            db.execSQL("UPDATE index_entries SET known_changed=1 WHERE known_changed=0")
            db.execSQL("UPDATE index_directories SET known_changed=known_changed|$CHANGE_SELF WHERE present=1 AND (known_changed&$CHANGE_SELF)=0")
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
        return (pragma("page_count")-pragma("freelist_count"))*pragma("page_size") +
            File(file.path+"-wal").length() + File(file.path+"-journal").length() < maxBytes
    }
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
