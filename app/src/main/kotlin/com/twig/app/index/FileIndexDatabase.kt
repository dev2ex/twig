package com.twig.app.index

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

internal const val PORTABLE_INDEX_APPLICATION_ID = 1415006535L
internal const val FILE_INDEX_SCHEMA_VERSION = 11

/** Three persistent tables. Paths live only on directories; leaves reference stable directory IDs. */
internal class FileIndexDatabase(context: Context, file: File) : SQLiteOpenHelper(context, file.absolutePath, null, FILE_INDEX_SCHEMA_VERSION) {
    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE index_directories (
            id INTEGER PRIMARY KEY AUTOINCREMENT, path TEXT NOT NULL UNIQUE, parent_id INTEGER REFERENCES index_directories(id),
            target_id INTEGER REFERENCES index_directories(id),
            is_link INTEGER NOT NULL DEFAULT 0,
            excluded_from_parent INTEGER NOT NULL DEFAULT 0,
            rules_excluded INTEGER NOT NULL DEFAULT 0,
            name TEXT NOT NULL, size_bytes INTEGER, mtime_ms INTEGER, present INTEGER NOT NULL DEFAULT 1,
            seen_run INTEGER NOT NULL DEFAULT 0, refresh_run INTEGER,
            listing_state INTEGER NOT NULL DEFAULT 0, scan_state INTEGER NOT NULL DEFAULT 0, listed_ms INTEGER,
            interrupted INTEGER NOT NULL DEFAULT 0,
            total_files INTEGER NOT NULL DEFAULT 0, total_dirs INTEGER NOT NULL DEFAULT 0,
            total_bytes INTEGER NOT NULL DEFAULT 0, unknown_sizes INTEGER NOT NULL DEFAULT 0,
            unsupported_entries INTEGER NOT NULL DEFAULT 0, skipped_dirs INTEGER NOT NULL DEFAULT 0,
            direct_leaves INTEGER NOT NULL DEFAULT 0, direct_bytes INTEGER NOT NULL DEFAULT 0,
            direct_unknown INTEGER NOT NULL DEFAULT 0, direct_dirs INTEGER NOT NULL DEFAULT 0,
            direct_files INTEGER NOT NULL DEFAULT 0, direct_unsupported INTEGER NOT NULL DEFAULT 0)""")
        db.execSQL("CREATE INDEX index_directory_parent ON index_directories(parent_id,present)")
        db.execSQL("CREATE INDEX index_directory_target ON index_directories(target_id)")
        db.execSQL("""CREATE TABLE index_entries (
            directory_id INTEGER NOT NULL REFERENCES index_directories(id) ON DELETE CASCADE,
            name TEXT NOT NULL, display_name TEXT, kind INTEGER NOT NULL CHECK(kind<>${IndexKind.DIRECTORY.ordinal}),
            size_bytes INTEGER, mtime_ms INTEGER, seen_run INTEGER NOT NULL,
            PRIMARY KEY(directory_id,name)) WITHOUT ROWID""")
        db.execSQL("""CREATE TABLE index_records (
            directory_id INTEGER PRIMARY KEY REFERENCES index_directories(id), run_id INTEGER NOT NULL,
            started_ms INTEGER NOT NULL, finished_ms INTEGER, trigger TEXT NOT NULL, state INTEGER NOT NULL)""")

        // Keep these inspection views in sync with tools/twig-index/src/schema.sql.
        db.execSQL("""CREATE VIEW index_files AS
            SELECT d.path AS directory_path, e.name,
                CASE e.kind
                    WHEN 0 THEN 'file'
                    WHEN 2 THEN 'symlink'
                    WHEN 3 THEN 'special'
                    WHEN 4 THEN 'unsupported'
                    WHEN 5 THEN 'directory_symlink'
                    ELSE 'unknown'
                END AS kind,
                e.size_bytes,
                strftime('%Y-%m-%dT%H:%M:%fZ', e.mtime_ms / 1000.0, 'unixepoch') AS modified_at_utc,
                e.directory_id
            FROM index_entries e
            JOIN index_directories d ON d.id = e.directory_id""")
        db.execSQL("""CREATE VIEW index_folders AS
            SELECT d.path, p.path AS parent_path, t.path AS target_path,
                CASE d.listing_state
                    WHEN 0 THEN 'unvisited'
                    WHEN 1 THEN 'complete'
                    WHEN 2 THEN 'partial'
                    WHEN 3 THEN 'unreadable'
                    ELSE 'unknown'
                END AS listing_state,
                CASE d.scan_state
                    WHEN 0 THEN 'unvisited'
                    WHEN 1 THEN 'complete'
                    WHEN 2 THEN 'interrupted'
                    WHEN 3 THEN 'failed'
                    ELSE 'unknown'
                END AS scan_state,
                d.total_files, d.total_dirs, d.total_bytes,
                d.present, d.is_link, d.excluded_from_parent, d.rules_excluded,
                d.id AS directory_id, d.parent_id, d.target_id
            FROM index_directories d
            LEFT JOIN index_directories p ON p.id = d.parent_id
            LEFT JOIN index_directories t ON t.id = d.target_id""")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // This is a disposable cache; no records are migrated.
        db.execSQL("DROP VIEW IF EXISTS index_files")
        db.execSQL("DROP VIEW IF EXISTS index_folders")
        for (table in listOf("index_entries", "index_records", "index_directories")) db.execSQL("DROP TABLE IF EXISTS $table")
        onCreate(db)
    }
}

/** Projections reconstruct transient API paths; they are separate from the inspection views. */
internal fun directoryRowsSql(where: String = "1", extraColumns: String = "") = """SELECT d.path AS entry_key,d.path AS path,d.name,
    CASE WHEN d.is_link=1 THEN ${IndexKind.DIRECTORY_SYMLINK.ordinal} ELSE ${IndexKind.DIRECTORY.ordinal} END AS kind,
    d.size_bytes,d.mtime_ms,p.path AS parent_key,
    c.listing_state,c.scan_state,c.listed_ms,c.interrupted,c.total_files,c.total_dirs,c.total_bytes,
    c.unknown_sizes,c.unsupported_entries,c.skipped_dirs,c.direct_leaves,c.direct_bytes,c.direct_dirs,
    c.path AS content_path$extraColumns
    FROM index_directories d LEFT JOIN index_directories p ON p.id=d.parent_id
    JOIN index_directories c ON c.id=COALESCE(d.target_id,d.id) WHERE d.present=1 AND ($where)""".trimIndent()
internal fun entryRowsSql(where: String = "1", extraColumns: String = "", entriesFirst: Boolean = false) = """SELECT rtrim(d.path,'/') || '/' || e.name AS entry_key,
    rtrim(d.path,'/') || '/' || e.name AS path,COALESCE(e.display_name,e.name) AS name,e.kind,e.size_bytes,e.mtime_ms,
    d.path AS parent_key,0 AS listing_state,0 AS scan_state,NULL AS listed_ms,0 AS interrupted,
    0 AS total_files,0 AS total_dirs,0 AS total_bytes,0 AS unknown_sizes,0 AS unsupported_entries,0 AS skipped_dirs,
    0 AS direct_leaves,0 AS direct_bytes,0 AS direct_dirs,d.path AS content_path$extraColumns
    FROM index_entries e ${if (entriesFirst) "CROSS JOIN" else "JOIN"} index_directories d ON d.id=e.directory_id WHERE d.present=1 AND ($where)""".trimIndent()
internal fun nameLikeConditions(column: String, count: Int): String = " AND $column LIKE ? ESCAPE '\\'".repeat(count)

internal fun searchChildrenSql(accepted: String = "1", excludeStorage: Boolean = false, nameLikeCount: Int = 0) = """SELECT e.entry_key,e.path,e.name,e.kind,e.size_bytes,e.mtime_ms,
    e.parent_key,e.scan_state,e.listed_ms,e.listing_state,($accepted) AS accepted,e.content_path FROM (
    ${directoryRowsSql("d.parent_id=(SELECT id FROM index_directories WHERE path=?) AND d.rules_excluded=0${if (excludeStorage) " AND d.excluded_from_parent=0" else ""}")}
    UNION ALL ${entryRowsSql("e.directory_id=(SELECT id FROM index_directories WHERE path=?)" + nameLikeConditions("COALESCE(e.display_name,e.name)", nameLikeCount))}
    ) e WHERE e.kind=${IndexKind.DIRECTORY.ordinal} OR ($accepted)""".trimIndent()

internal inline fun <T> SQLiteDatabase.transaction(block: () -> T): T {
    beginTransaction()
    try { val result = block(); setTransactionSuccessful(); return result } finally { endTransaction() }
}

/** SQLite BINARY path order places all descendants between the slash and its successor. */
internal class IndexPathScope(root: String) {
    private val prefix = root.trimEnd('/') + "/"
    val arguments = arrayOf(root, prefix, prefix.dropLast(1) + "0")
    fun where(column: String) = "($column=? OR ($column>=? AND $column<?))"
}

internal fun relocateIndexPath(path: String, actual: String, logical: String): String =
    if (actual == logical) path else logical.trimEnd('/') + path.removePrefix(actual.trimEnd('/'))
