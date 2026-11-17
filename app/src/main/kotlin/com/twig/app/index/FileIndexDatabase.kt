package com.twig.app.index

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.content.Context
import java.io.File

internal class FileIndexDatabase(context: Context, file: File) :
    SQLiteOpenHelper(context, file.absolutePath, null, 3) {
    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE index_state (id INTEGER PRIMARY KEY, revision INTEGER NOT NULL, mutation_seq INTEGER NOT NULL)")
        db.execSQL("INSERT INTO index_state VALUES (1,0,0)")
        db.execSQL("""CREATE TABLE index_entries (
            entry_key TEXT NOT NULL, born_rev INTEGER NOT NULL, dead_rev INTEGER,
            parent_key TEXT, path TEXT NOT NULL, name TEXT NOT NULL, kind INTEGER NOT NULL,
            size_bytes INTEGER, mtime_ms INTEGER, metadata_rev INTEGER NOT NULL,
            listing_rev INTEGER NOT NULL DEFAULT 0, listing_state INTEGER NOT NULL DEFAULT 0,
            scan_state INTEGER NOT NULL DEFAULT 0, listed_ms INTEGER, interrupted INTEGER NOT NULL DEFAULT 0,
            known_changed INTEGER NOT NULL DEFAULT 0,
            total_files INTEGER NOT NULL DEFAULT 0, total_dirs INTEGER NOT NULL DEFAULT 0,
            total_bytes INTEGER NOT NULL DEFAULT 0, unknown_sizes INTEGER NOT NULL DEFAULT 0,
            unsupported_entries INTEGER NOT NULL DEFAULT 0, skipped_dirs INTEGER NOT NULL DEFAULT 0,
            direct_leaves INTEGER NOT NULL DEFAULT 0, direct_bytes INTEGER NOT NULL DEFAULT 0,
            direct_unknown INTEGER NOT NULL DEFAULT 0, direct_dirs INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY(entry_key,born_rev))""".trimIndent())
        db.execSQL("CREATE UNIQUE INDEX index_entry_current ON index_entries(entry_key) WHERE dead_rev IS NULL")
        db.execSQL("CREATE INDEX index_entry_parent ON index_entries(parent_key,born_rev,dead_rev)")
        db.execSQL("""CREATE TABLE index_attempts (
            id INTEGER PRIMARY KEY AUTOINCREMENT, root_key TEXT NOT NULL UNIQUE,
            start_revision INTEGER NOT NULL, start_mutation INTEGER NOT NULL,
            started_ms INTEGER NOT NULL, finished_ms INTEGER, trigger TEXT NOT NULL, state INTEGER NOT NULL)""")
        db.execSQL("""CREATE TABLE index_staging (
            job_id INTEGER NOT NULL REFERENCES index_attempts(id) ON DELETE CASCADE,
            entry_key TEXT NOT NULL, parent_key TEXT, path TEXT NOT NULL, name TEXT NOT NULL,
            kind INTEGER NOT NULL, size_bytes INTEGER, mtime_ms INTEGER, depth INTEGER NOT NULL,
            listing_state INTEGER NOT NULL DEFAULT 0, listed_ms INTEGER,
            PRIMARY KEY(job_id,entry_key))""")
        db.execSQL("CREATE INDEX index_stage_parent ON index_staging(job_id,parent_key)")
        db.execSQL("CREATE TABLE index_tombstones (entry_key TEXT PRIMARY KEY, revision INTEGER NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Unsupported file index schema: $oldVersion -> $newVersion")
    }
}

internal inline fun <T> SQLiteDatabase.transaction(block: () -> T): T {
    beginTransaction()
    try { val result = block(); setTransactionSuccessful(); return result }
    finally { endTransaction() }
}
