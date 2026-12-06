package com.twig.app.sqlite

import android.content.Context
import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.CancellationSignal
import android.os.Build
import com.twig.app.ShareSourceFileSystem
import com.twig.app.R
import com.twig.core.FsRegistry
import com.twig.core.XFile
import java.io.Closeable
import java.io.File
import java.util.UUID
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** Schema and bounded results are independent of the tree, for future query/edit screens. */
data class SqliteColumn(val name: String, val type: String, val notNull: Boolean,
    val defaultValue: String?, val primaryKey: Int, val hidden: Int = 0)

/** Stable key candidates for ordering and explicit row edits. */
data class SqliteIdentity(val rowId: String?, val primaryKey: List<String>)
data class SqliteTable(val name: String, val ddl: String, val columns: List<SqliteColumn>,
    val identity: SqliteIdentity, val isView: Boolean = false) {
    val visibleColumns = columns.filter { it.hidden != 1 }
}
data class SqliteCell(val kind: Char, val text: String, val length: Long = text.codePointCount(0, text.length).toLong(),
    val matched: Boolean = false) {
    val truncated get() = (kind == 't' && length > text.codePointCount(0, text.length)) || (kind == 'b' && length > text.length / 2)
    companion object {
        fun text(value: String) = SqliteCell('t', value)
        fun decode(encoded: String, search: Boolean = false): SqliteCell {
            val value = if (search) encoded.substring(1) else encoded
            val kind = value.first()
            val cell = if (kind == 't' || kind == 'b') {
                val sep = value.indexOf(':')
                SqliteCell(kind, value.substring(sep + 1), value.substring(1, sep).toLong())
            } else SqliteCell(kind, value.substring(1))
            return if (search) cell.copy(matched = encoded.first() == '1') else cell
        }
    }
}
data class SqlitePage(val offset: Int, val rows: List<List<SqliteCell>>, val rowKeys: List<List<Any?>> = emptyList())
data class SqliteSort(val column: String, val descending: Boolean = false)
data class SqliteFilter(val column: String, val values: List<SqliteCell> = emptyList(), val condition: SqliteCondition? = null)
data class SqliteFilterOption(val value: SqliteCell, val count: Long)

/**
 * One browsing lease. Connections/cursors never escape a read; original databases are
 * opened read-only, with a non-destructive corruption handler. Remote/SAF sources use
 * a private, disposable snapshot, including any WAL. Explicit row edits use a separate writable connection.
 */
class SqliteSession private constructor(private val path: File, private val temporary: File?,
    private val readFailure: String) : Closeable {
    private var closed = false
    private val lock = ReentrantReadWriteLock()

    private fun <T> read(signal: CancellationSignal, block: (SQLiteDatabase) -> T): T = lock.read {
        check(!closed)
        signal.throwIfCanceled()
        val mode = if (temporary == null) SQLiteDatabase.OPEN_READONLY else SQLiteDatabase.OPEN_READWRITE
        SQLiteDatabase.openDatabase(path.path, null, mode or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            { /* Browsing must never delete a corrupt source or its journal. */ }).use { db ->
            // Older SQLite versions need a writable private copy to recover a copied WAL.
            // SQL remains read-only; checkpoint/recovery may only change disposable files.
            if (temporary != null) db.rawQuery("PRAGMA query_only=ON", null, signal).use { it.moveToFirst() }
            block(db)
        }
    }

    internal fun executeQuery(context: Context, sql: String, signal: CancellationSignal): SqliteQueryResult =
        read(signal) { SqliteQueryResult.create(context, it, sql, signal) }

    fun tables(signal: CancellationSignal): List<SqliteTable> = read(signal) { db ->
        val schemas = db.rawQuery("SELECT name, sql, type FROM sqlite_master WHERE type IN ('table','view') " +
            "AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\' ORDER BY type, name COLLATE NOCASE", null, signal).use { c ->
            buildList {
                while (c.moveToNext()) add(Triple(c.getString(0), c.getString(1).orEmpty(), c.getString(2) == "view"))
            }
        }
        schemas.map { (name, ddl, isView) ->
            signal.throwIfCanceled()
            fun columns(pragma: String) = db.rawQuery("PRAGMA $pragma(${quote(name)})", null, signal).use { c ->
                buildList {
                    while (c.moveToNext()) add(SqliteColumn(c.getString(1), c.getString(2).orEmpty(),
                        c.getInt(3) != 0, if (c.isNull(4)) null else c.getString(4), c.getInt(5),
                        if (c.columnCount > 6) c.getInt(6) else 0))
                }
            }
            val cols = try {
                columns("table_xinfo").ifEmpty { columns("table_info") }
            } catch (e: SQLiteException) {
                if (!isView) throw e
                // A view can outlive a dependency. Keep its DDL and the rest of the database browsable.
                emptyList()
            }
            if (isView) return@map SqliteTable(name, ddl, cols, SqliteIdentity(null, emptyList()), isView = true)
            val rowId = listOf("_rowid_", "rowid", "oid").firstOrNull { candidate ->
                cols.none { it.name.equals(candidate, true) } && runCatching {
                    // Unquoted: unknown double-quoted identifiers may become string literals.
                    db.rawQuery("SELECT $candidate FROM ${quote(name)} LIMIT 0", null, signal).use { p -> p.count }
                }.isSuccess
            }
            SqliteTable(name, ddl, cols, SqliteIdentity(rowId,
                cols.filter { it.primaryKey > 0 }.sortedBy { it.primaryKey }.map { it.name }))
        }
    }

    fun count(table: SqliteTable, signal: CancellationSignal, query: String? = null, filters: List<SqliteFilter> = emptyList()): Long = read(signal) { db ->
        val selection = selection(table, query, filters)
        db.rawQuery("SELECT count(*) FROM ${quote(table.name)}${selection.first}", selection.second, signal)
            .use { it.moveToFirst(); it.getLong(0) }
    }

    fun page(table: SqliteTable, offset: Int, signal: CancellationSignal, query: String? = null, sort: SqliteSort? = null, filters: List<SqliteFilter> = emptyList()): SqlitePage = read(signal) { db ->
        val selection = selection(table, query, filters)
        val projection = table.visibleColumns.joinToString(",") { projection(it, PREVIEW_CHARS, PREVIEW_BYTES, query) }
        val rowKeys = ArrayList<List<Any?>>()
        val keys = if (canEdit(table)) editKeys(table) else emptyList()
        val identityProjection = keys.joinToString("") { key ->
            val name = quote(key)
            ", CASE WHEN length(CAST($name AS BLOB)) <= 256 THEN $name END"
        }
        db.rawQuery("SELECT $projection$identityProjection FROM ${quote(table.name)}${selection.first}${order(table, sort)} LIMIT ${pageSize(table)} OFFSET $offset",
            selection.second, signal).use { c ->
            SqlitePage(offset, buildList {
                while (c.moveToNext()) {
                    signal.throwIfCanceled()
                    if (keys.isNotEmpty()) rowKeys.add(List(keys.size) { typedValue(c, table.visibleColumns.size + it) })
                    add(List(table.visibleColumns.size) { SqliteCell.decode(c.getString(it), query != null) })
                }
            }, rowKeys)
        }
    }

    private fun editKeys(table: SqliteTable): List<String> =
        table.identity.rowId?.let(::listOf) ?: table.identity.primaryKey

    internal fun canInsert(table: SqliteTable): Boolean =
        !table.isView && temporary == null && path.canWrite() &&
            table.ddl.startsWith("CREATE TABLE", ignoreCase = true)

    internal fun canEdit(table: SqliteTable): Boolean = canInsert(table) && editKeys(table).isNotEmpty()

    internal fun automaticPrimaryKey(table: SqliteTable, signal: CancellationSignal): String? {
        val candidate = table.columns.singleOrNull { it.primaryKey > 0 }
            ?.takeIf { it.type.equals("INTEGER", true) } ?: return null
        return read(signal) { db ->
            db.rawQuery("PRAGMA index_list(${quote(table.name)})", null, signal).use { cursor ->
                // An INTEGER PRIMARY KEY backed by a separate index is not a rowid alias.
                while (cursor.moveToNext()) if (cursor.getString(3) == "pk") return@read null
            }
            candidate.name
        }
    }

    private fun keyPredicate(table: SqliteTable) = editKeys(table).joinToString(" AND ") { "${quote(it)} IS ?" }

    private fun typedValue(cursor: Cursor, index: Int): Any? = when (cursor.getType(index)) {
        Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
        Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
        Cursor.FIELD_TYPE_STRING -> cursor.getString(index)
        Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(index)
        else -> null
    }

    internal fun editValues(table: SqliteTable, key: List<Any?>, preview: List<SqliteCell>,
        signal: CancellationSignal): List<Any?> =
        read(signal) { db -> readEditValues(db, table, key, signal, preview) }

    private fun readEditValues(db: SQLiteDatabase, table: SqliteTable, key: List<Any?>,
        signal: CancellationSignal, expectedPreview: List<SqliteCell>? = null): List<Any?> {
        require(key.size == editKeys(table).size && key.none { it == null })
        val visible = table.visibleColumns
        val columns = visible.joinToString(",") { quote(it.name) }
        val previews = if (expectedPreview == null) "" else visible.joinToString(",", prefix = ",") {
            projection(it, PREVIEW_CHARS, PREVIEW_BYTES, null)
        }
        return db.rawQueryWithFactory({ _, driver, editTable, query ->
            key.forEachIndexed { index, value -> DatabaseUtils.bindObjectToProgram(query, index + 1, value) }
            SQLiteCursor(driver, editTable, query)
        }, "SELECT $columns$previews FROM ${quote(table.name)} WHERE ${keyPredicate(table)} LIMIT 2",
            null, table.name, signal).use { cursor ->
            check(cursor.moveToFirst()) { readFailure }
            if (expectedPreview != null) {
                check(expectedPreview.indices.all {
                    SqliteCell.decode(cursor.getString(visible.size + it)) == expectedPreview[it].copy(matched = false)
                }) { readFailure }
            }
            val values = List(visible.size) { typedValue(cursor, it) }
            check(!cursor.moveToNext()) { readFailure }
            values
        }
    }

    internal fun saveEdit(table: SqliteTable, key: List<Any?>, original: List<Any?>,
        changes: Map<Int, Any?>, signal: CancellationSignal) {
        if (changes.isEmpty()) return
        writeRow(table, signal) { db ->
            checkOriginal(db, table, key, original, signal)
            val assignments = writableNames(table, changes).joinToString(",") { "$it = ?" }
            executeRowWrite(db,
                "UPDATE OR ABORT ${quote(table.name)} SET $assignments WHERE ${keyPredicate(table)}",
                changes.values + key)
        }
    }

    internal fun deleteRow(table: SqliteTable, key: List<Any?>, original: List<Any?>,
        signal: CancellationSignal) = writeRow(table, signal) { db ->
        checkOriginal(db, table, key, original, signal)
        executeRowWrite(db, "DELETE FROM ${quote(table.name)} WHERE ${keyPredicate(table)}", key)
    }

    internal fun insertRow(table: SqliteTable, values: Map<Int, Any?>, signal: CancellationSignal) =
        writeRow(table, signal) { db ->
            val names = writableNames(table, values)
            val target = quote(table.name)
            val sql = if (names.isEmpty()) "INSERT OR ABORT INTO $target DEFAULT VALUES" else
                "INSERT OR ABORT INTO $target (${names.joinToString(",")}) VALUES (${names.joinToString(",") { "?" }})"
            executeRowWrite(db, sql, values.values)
        }

    private fun writableNames(table: SqliteTable, values: Map<Int, Any?>) = values.keys.map {
        val column = table.visibleColumns[it]
        require(column.hidden == 0)
        quote(column.name)
    }

    private fun checkOriginal(db: SQLiteDatabase, table: SqliteTable, key: List<Any?>,
        original: List<Any?>, signal: CancellationSignal) {
        check(canEdit(table)) { readFailure }
        val current = readEditValues(db, table, key, signal)
        check(current.size == original.size && current.indices.all {
            java.util.Objects.deepEquals(current[it], original[it])
        }) { readFailure }
    }

    private fun executeRowWrite(db: SQLiteDatabase, sql: String, values: Collection<Any?>) {
        db.compileStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> DatabaseUtils.bindObjectToProgram(statement, index + 1, value) }
            check(statement.executeUpdateDelete() == 1) { readFailure }
        }
    }

    private fun writeRow(table: SqliteTable, signal: CancellationSignal, block: (SQLiteDatabase) -> Unit) {
        check(canInsert(table)) { readFailure }
        writeTransaction(signal) { db ->
            val ddl = db.rawQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name = ?",
                arrayOf(table.name), signal).use { if (it.moveToFirst()) it.getString(0) else null }
            check(ddl == table.ddl) { readFailure }
            block(db)
        }
    }

    internal fun executeWrite(context: Context, sql: String, signal: CancellationSignal): Int {
        val statement = SqliteSql.statement(context, sql, allowWrites = true)
        require(statement.writes) { context.getString(R.string.sqlite_sql_unsupported) }
        return writeTransaction(signal) { db ->
            db.compileStatement(statement.sql).use { it.executeUpdateDelete() }
        }
    }

    private fun <T> writeTransaction(signal: CancellationSignal, block: (SQLiteDatabase) -> T): T = lock.read {
        check(!closed && temporary == null && path.canWrite()) { readFailure }
        signal.throwIfCanceled()
        SQLiteDatabase.openDatabase(path.path, null,
            SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            { /* Never delete a corrupt database. */ }).use { db ->
            db.setForeignKeyConstraintsEnabled(true)
            db.beginTransaction()
            try {
                val result = block(db)
                signal.throwIfCanceled()
                db.setTransactionSuccessful()
                result
            } finally {
                db.endTransaction()
            }
        }
    }

    /** Bounded detail read; the UI reports truncation explicitly rather than risking CursorWindow/OOM. */
    fun cell(table: SqliteTable, row: Int, column: Int, signal: CancellationSignal, query: String? = null, sort: SqliteSort? = null, filters: List<SqliteFilter> = emptyList()): SqliteCell = read(signal) { db ->
        val selection = selection(table, query, filters)
        val projection = projection(table.visibleColumns[column], 65536, 32768, query)
        db.rawQuery("SELECT $projection FROM ${quote(table.name)}${selection.first}${order(table, sort)} LIMIT 1 OFFSET $row", selection.second, signal).use {
            check(it.moveToFirst())
            SqliteCell.decode(it.getString(0), query != null)
        }
    }

    /** Read one bounded BLOB range; row offsets use the same filter/order as the grid. */
    fun blob(table: SqliteTable, row: Int, column: Int, offset: Long, length: Int,
        expectedSize: Long, signal: CancellationSignal, query: String? = null, sort: SqliteSort? = null, filters: List<SqliteFilter> = emptyList()): ByteArray = read(signal) { db ->
        val selection = selection(table, query, filters)
        require(row >= 0 && offset >= 0 && length in 0..65536 && expectedSize >= 0)
        require(offset <= expectedSize && length.toLong() <= expectedSize - offset)
        val name = quote(table.visibleColumns[column].name)
        db.rawQuery("SELECT typeof($name), length($name), substr($name,${offset + 1},$length) " +
            "FROM ${quote(table.name)}${selection.first}${order(table, sort)} LIMIT 1 OFFSET $row",
            selection.second, signal).use { cursor ->
            check(cursor.moveToFirst()) { "BLOB row no longer exists" }
            check(cursor.getString(0) == "blob" && cursor.getLong(1) == expectedSize) { "BLOB value changed" }
            (cursor.getBlob(2) ?: ByteArray(0)).also { check(it.size == length) { "BLOB range changed" } }
        }
    }

    /** Candidate counts ignore this column's filter, retaining search and all other columns. */
    fun filterOptions(table: SqliteTable, column: String, signal: CancellationSignal,
        query: String? = null, filters: List<SqliteFilter> = emptyList()): List<SqliteFilterOption> = read(signal) { db ->
        val spec = table.visibleColumns.single { it.name == column }
        require(!spec.type.contains("BLOB", ignoreCase = true))
        val selection = selection(table, query, filters.filterNot { it.column == column })
        val name = quote(column)
        // Bound each value before it crosses CursorWindow, preserving full embedded-NUL text.
        db.rawQuery("SELECT typeof($name), CASE WHEN length(CAST($name AS BLOB)) <= 262144 " +
            "THEN $name ELSE substr($name,1,65536) END, length(CAST($name AS BLOB)), count(*) " +
            "FROM ${quote(table.name)}" + selection.first +
            (if (selection.first.isEmpty()) " WHERE " else " AND ") +
            "typeof($name) != 'blob' GROUP BY $name ORDER BY count(*) DESC, $name LIMIT 10",
            selection.second, signal).use { cursor ->
            buildList { while (cursor.moveToNext()) {
                signal.throwIfCanceled()
                val value = when (cursor.getString(0)) {
                    "null" -> SqliteCell('n', "")
                    "integer" -> SqliteCell('i', cursor.getLong(1).toString())
                    "real" -> SqliteCell('r', cursor.getDouble(1).toString())
                    else -> SqliteCell.text(cursor.getString(1)).let {
                        if (cursor.getLong(2) > 262144) it.copy(length = it.length + 1) else it
                    }
                }
                add(SqliteFilterOption(value, cursor.getLong(3)))
            } }
        }
    }

    override fun close(): Unit = lock.write {
        closed = true
        temporary?.let { dir -> synchronized(activeSnapshots) {
            dir.deleteRecursively()
            activeSnapshots.remove(dir)
        } }
    }

    fun exportCsv(table: SqliteTable, selected: Set<String>, signal: CancellationSignal,
        output: java.io.OutputStream, query: String? = null, progress: (Long) -> Unit = {}, sort: SqliteSort? = null, filters: List<SqliteFilter> = emptyList()) = read(signal) { db ->
        val selection = selection(table, query, filters)
        val columns = table.visibleColumns.filter { it.name in selected }
        require(columns.isNotEmpty() && columns.size == selected.size)
        SqliteCsv.write(db, table, columns, selection.first + order(table, sort), selection.second, signal, output, progress, readFailure)
    }

    companion object {
        const val PAGE_SIZE = 100
        const val PREVIEW_CHARS = 256
        const val PREVIEW_BYTES = 32
        /** A wide table must not multiply the eight-page cache into hundreds of MB. */
        fun pageSize(table: SqliteTable) = (4096 / table.visibleColumns.size.coerceAtLeast(1)).coerceIn(1, PAGE_SIZE)
        private val activeSnapshots = HashSet<File>()
        const val MIME_TYPE = "application/vnd.sqlite3"
        private val extensions = setOf("db", "db3", "sqlite", "sqlite3", "s3db")
        private val mimeTypes = setOf(MIME_TYPE, "application/x-sqlite3", "application/x-sqlite",
            "application/sqlite3", "application/sqlite")
        fun recognizesExtension(extension: String) = extension in extensions
        fun recognizesMime(mime: String?) = mime?.lowercase() in mimeTypes
        fun recognizes(file: XFile) = !file.isDir && file.scheme != "trash" &&
            recognizesExtension(file.extension)
        fun quote(name: String) = "\"${name.replace("\"", "\"\"")}\""
        private fun selection(table: SqliteTable, query: String?, filters: List<SqliteFilter>): Pair<String, Array<String>?> {
            val args = arguments(query)?.toMutableList() ?: mutableListOf()
            val terms = mutableListOf<String>()
            where(table, query).takeIf { it.isNotEmpty() }?.let { terms.add(it.removePrefix(" WHERE ")) }
            for (filter in filters) {
                require(table.visibleColumns.any { it.name == filter.column })
                val name = quote(filter.column)
                if (filter.condition != null) {
                    require(filter.values.isEmpty())
                    terms.add(filter.condition.predicate(name, args))
                    continue
                }
                require(filter.values.isNotEmpty())
                terms.add(filter.values.joinToString(" OR ", "(", ")") { value ->
                    require(!value.truncated && value.kind in "ntir")
                    if (value.kind == 'n') "$name IS NULL"
                    else if (value.kind == 'r' && value.text in setOf("Infinity", "-Infinity"))
                        "$name IS (${if (value.text.startsWith('-')) "-" else ""}1e999)"
                    else {
                        args.add(value.text)
                        val type = when (value.kind) { 'i' -> "INTEGER"; 'r' -> "REAL"; else -> "TEXT" }
                        val kind = if (value.kind == 't') "typeof($name) = 'text'"
                            else "typeof($name) IN ('integer','real')"
                        "($kind AND $name IS CAST(?${args.size} AS $type))"
                    }
                })
            }
            return (if (terms.isEmpty()) "" else " WHERE " + terms.joinToString(" AND ")) to
                args.takeIf { it.isNotEmpty() }?.toTypedArray()
        }
        private fun arguments(query: String?) = query?.let { arrayOf(if ('%' in it) it else "%$it%") }
        private fun where(table: SqliteTable, query: String?): String {
            if (query == null) return ""
            // Reuse one bound parameter and group ORs to stay below old SQLite variable/depth limits.
            val groups = table.visibleColumns.filterNot { it.type.contains("BLOB", ignoreCase = true) }
                .map(::match)
                .chunked(64).joinToString(" OR ") { "(" + it.joinToString(" OR ") + ")" }
            // Keep the bound parameter valid even when all columns are excluded.
            return " WHERE (" + groups.ifEmpty { "?1 IS NULL" } + ")"
        }
        private fun match(column: SqliteColumn): String {
            if (column.type.contains("BLOB", ignoreCase = true)) return "0"
            val name = quote(column.name)
            return "(typeof($name) != 'blob' AND CAST($name AS TEXT) LIKE ?1)"
        }
        private fun projection(column: SqliteColumn, chars: Int, bytes: Int, query: String?): String {
            val value = preview(column.name, chars, bytes)
            // Evaluate against the full value, even when its matching text is outside the preview.
            return if (query == null) value else "(CASE WHEN ${match(column)} THEN '1' ELSE '0' END)||($value)"
        }
        private fun order(table: SqliteTable, sort: SqliteSort?): String {
            val keys = table.identity.rowId?.let { listOf(it) } ?: table.identity.primaryKey
            if (sort != null) require(table.visibleColumns.any { it.name == sort.column })
            val terms = buildList {
                if (sort != null) add(quote(sort.column) + if (sort.descending) " DESC" else " ASC")
                addAll(keys.filterNot { it.equals(sort?.column, ignoreCase = true) }.map(::quote))
            }
            return if (terms.isEmpty()) "" else " ORDER BY " + terms.joinToString(",")
        }
        private fun preview(name: String, chars: Int, bytes: Int): String {
            val c = quote(name)
            return "CASE typeof($c) WHEN 'null' THEN 'n' WHEN 'blob' THEN 'b'||length($c)||':'||hex(substr($c,1,$bytes)) " +
                "WHEN 'text' THEN 't'||length($c)||':'||substr($c,1,$chars) " +
                "WHEN 'integer' THEN 'i'||$c ELSE 'r'||$c END"
        }

        internal fun supportsSqlWrites(file: XFile): Boolean {
            if (file.scheme != "file") return false
            val path = File(file.path)
            return path.isFile && path.canRead() && path.canWrite() &&
                (Build.VERSION.SDK_INT >= 28 || !File(file.path + "-wal").exists())
        }

        fun open(context: Context, file: XFile, signal: CancellationSignal, parent: XFile? = null): SqliteSession {
            // Reject misleading suffixes before opening SQLite or materializing a remote source.
            signal.throwIfCanceled()
            val direct = file.scheme == "file" && File(file.path).canRead()
            val header = ByteArray(16)
            (if (direct) File(file.path).inputStream() else FsRegistry.of(file).openInput(file)).use { input ->
                var offset = 0
                while (offset < header.size) {
                    signal.throwIfCanceled()
                    val read = input.read(header, offset, header.size - offset)
                    if (read < 0) break
                    if (read > 0) offset += read
                }
            }
            signal.throwIfCanceled()
            check(header.contentEquals("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII))) {
                context.getString(R.string.sqlite_open_failed)
            }
            if (file.scheme == "file" && File(file.path).canRead() &&
                (Build.VERSION.SDK_INT >= 28 || !File(file.path + "-wal").exists())) {
                return SqliteSession(File(file.path), null, context.getString(R.string.sqlite_read_failed))
            }
            val fs = FsRegistry.of(file)
            val dir = synchronized(activeSnapshots) {
                val root = File(context.cacheDir, "sqlite").apply { mkdirs() }
                // A previous process may have died without releasing its leases.
                root.listFiles()?.filter { it !in activeSnapshots }?.forEach { it.deleteRecursively() }
                File(root, UUID.randomUUID().toString()).apply { check(mkdirs()); activeSnapshots.add(this) }
            }
            try {
                // Listing failure is unknown, never evidence that a required WAL is absent.
                // The tree supplies the real containing directory for opaque SAF identifiers.
                // ACTION_VIEW grants a single detached content URI. Snapshot the granted bytes
                // without guessing sibling URIs or assuming access to its live directory.
                val detached = file.scheme == ShareSourceFileSystem.SCHEME
                val directory = if (detached) null else {
                    parent ?: fs.parentOf(file) ?: error(context.getString(R.string.sqlite_open_failed))
                }
                val siblings = directory?.let(fs::list).orEmpty()
                val wal = siblings.firstOrNull { it.name == file.name + "-wal" }
                val journal = siblings.firstOrNull { it.name == file.name + "-journal" && it.size != 0L }
                check(journal == null) { context.getString(R.string.sqlite_journal_active) }
                val sources = listOfNotNull(siblings.firstOrNull { it.path == file.path } ?: file, wal)
                for ((index, source) in sources.withIndex()) {
                    val target = File(dir, if (index == 0) "database" else "database-wal")
                    fs.openInput(source).use { input -> target.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            signal.throwIfCanceled()
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                        }
                    } }
                    check(source.size <= 0 || target.length() == source.size) { context.getString(R.string.sqlite_source_changed) }
                }
                if (directory != null) {
                    val after = fs.list(directory)
                    for (source in sources) {
                        val latest = after.firstOrNull { it.path == source.path }
                        check(latest != null && latest.size == source.size && latest.lastModified == source.lastModified) {
                            context.getString(R.string.sqlite_source_changed)
                        }
                    }
                    check(after.any { it.name == file.name + "-wal" } == (wal != null)) {
                        context.getString(R.string.sqlite_source_changed)
                    }
                    check(after.none { it.name == file.name + "-journal" && it.size != 0L }) {
                        context.getString(R.string.sqlite_source_changed)
                    }
                }
                return SqliteSession(File(dir, "database"), dir, context.getString(R.string.sqlite_read_failed))
            } catch (e: Throwable) {
                synchronized(activeSnapshots) { dir.deleteRecursively(); activeSnapshots.remove(dir) }
                throw e
            }
        }
    }
}
