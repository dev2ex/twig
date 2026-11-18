package com.twig.app.index

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

/** Three persistent tables. Paths live only on directories; leaves reference stable directory IDs. */
internal class FileIndexDatabase(context: Context, file: File) : SQLiteOpenHelper(context, file.absolutePath, null, 5) {
    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE index_directories (
            id INTEGER PRIMARY KEY AUTOINCREMENT, path TEXT NOT NULL UNIQUE, parent_id INTEGER REFERENCES index_directories(id),
            name TEXT NOT NULL, size_bytes INTEGER, mtime_ms INTEGER, present INTEGER NOT NULL DEFAULT 1,
            seen_run INTEGER NOT NULL DEFAULT 0, refresh_run INTEGER,
            listing_state INTEGER NOT NULL DEFAULT 0, scan_state INTEGER NOT NULL DEFAULT 0, listed_ms INTEGER,
            interrupted INTEGER NOT NULL DEFAULT 0, known_changed INTEGER NOT NULL DEFAULT 0,
            total_files INTEGER NOT NULL DEFAULT 0, total_dirs INTEGER NOT NULL DEFAULT 0,
            total_bytes INTEGER NOT NULL DEFAULT 0, unknown_sizes INTEGER NOT NULL DEFAULT 0,
            unsupported_entries INTEGER NOT NULL DEFAULT 0, skipped_dirs INTEGER NOT NULL DEFAULT 0,
            direct_leaves INTEGER NOT NULL DEFAULT 0, direct_bytes INTEGER NOT NULL DEFAULT 0,
            direct_unknown INTEGER NOT NULL DEFAULT 0, direct_dirs INTEGER NOT NULL DEFAULT 0)""")
        db.execSQL("CREATE INDEX index_directory_parent ON index_directories(parent_id,present)")
        db.execSQL("""CREATE TABLE index_entries (
            directory_id INTEGER NOT NULL REFERENCES index_directories(id) ON DELETE CASCADE,
            name TEXT NOT NULL, display_name TEXT, kind INTEGER NOT NULL CHECK(kind<>${IndexKind.DIRECTORY.ordinal}),
            size_bytes INTEGER, mtime_ms INTEGER, seen_run INTEGER NOT NULL, known_changed INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY(directory_id,name)) WITHOUT ROWID""")
        db.execSQL("""CREATE TABLE index_records (
            directory_id INTEGER PRIMARY KEY REFERENCES index_directories(id), run_id INTEGER NOT NULL,
            started_ms INTEGER NOT NULL, finished_ms INTEGER, trigger TEXT NOT NULL, state INTEGER NOT NULL,
            traversal_done INTEGER NOT NULL DEFAULT 0)""")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Disposable caches are rebuilt, never migrated.
        for (view in listOf("index_nodes", "index_staged_nodes")) db.execSQL("DROP VIEW IF EXISTS $view")
        for (table in listOf("index_staging_entries", "index_staging_directories", "index_staging", "index_entries",
            "index_records", "index_directory_versions", "index_directories", "index_attempts", "index_tombstones", "index_state")) {
            db.execSQL("DROP TABLE IF EXISTS $table")
        }
        onCreate(db)
    }
}

/** Projections reconstruct transient API paths; they are not stored views or extra tables. */
internal fun directoryRowsSql(where: String = "1") = """SELECT d.path AS entry_key,d.path AS path,d.name,
    ${IndexKind.DIRECTORY.ordinal} AS kind,d.size_bytes,d.mtime_ms,p.path AS parent_key,d.listing_state,
    d.scan_state,d.listed_ms,d.interrupted,d.known_changed,d.total_files,d.total_dirs,d.total_bytes,
    d.unknown_sizes,d.unsupported_entries,d.skipped_dirs,d.direct_leaves,d.direct_bytes,d.direct_unknown,d.direct_dirs
    FROM index_directories d LEFT JOIN index_directories p ON p.id=d.parent_id WHERE d.present=1 AND ($where)""".trimIndent()
internal fun entryRowsSql(where: String = "1") = """SELECT rtrim(d.path,'/') || '/' || e.name AS entry_key,
    rtrim(d.path,'/') || '/' || e.name AS path,COALESCE(e.display_name,e.name) AS name,e.kind,e.size_bytes,e.mtime_ms,
    d.path AS parent_key,0 AS listing_state,0 AS scan_state,NULL AS listed_ms,0 AS interrupted,e.known_changed,
    0 AS total_files,0 AS total_dirs,0 AS total_bytes,0 AS unknown_sizes,0 AS unsupported_entries,0 AS skipped_dirs,
    0 AS direct_leaves,0 AS direct_bytes,0 AS direct_unknown,0 AS direct_dirs
    FROM index_entries e JOIN index_directories d ON d.id=e.directory_id WHERE d.present=1 AND ($where)""".trimIndent()
internal fun searchChildrenSql(accepted: String = "1") = """SELECT e.entry_key,e.path,e.name,e.kind,e.size_bytes,e.mtime_ms,
    e.parent_key,e.scan_state,e.listed_ms,e.listing_state,($accepted) AS accepted FROM (
    ${directoryRowsSql("d.parent_id=(SELECT id FROM index_directories WHERE path=?)")}
    UNION ALL ${entryRowsSql("e.directory_id=(SELECT id FROM index_directories WHERE path=?)")}
    ) e WHERE e.kind=${IndexKind.DIRECTORY.ordinal} OR ($accepted)""".trimIndent()

internal inline fun <T> SQLiteDatabase.transaction(block: () -> T): T {
    beginTransaction()
    try { val result = block(); setTransactionSuccessful(); return result } finally { endTransaction() }
}
