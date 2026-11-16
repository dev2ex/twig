package com.twig.app.index

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.content.Context
import java.io.File

internal class FileIndexDatabase(context: Context, file: File) :
    SQLiteOpenHelper(context, file.absolutePath, null, 1) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE index_scopes (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                root_key TEXT NOT NULL UNIQUE,
                root_path TEXT NOT NULL,
                active_generation INTEGER,
                last_generation INTEGER NOT NULL DEFAULT 0,
                indexed_ms INTEGER,
                coverage_state INTEGER NOT NULL DEFAULT 0,
                policy_version INTEGER NOT NULL,
                known_changed INTEGER NOT NULL DEFAULT 0,
                pending_generation INTEGER,
                attempt_started_ms INTEGER NOT NULL,
                attempt_finished_ms INTEGER,
                attempt_trigger TEXT NOT NULL,
                attempt_state INTEGER NOT NULL,
                start_mutation_seq INTEGER NOT NULL DEFAULT 0,
                mutation_seq INTEGER NOT NULL DEFAULT 0
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE index_entries (
                scope_id INTEGER NOT NULL REFERENCES index_scopes(id) ON DELETE CASCADE,
                generation INTEGER NOT NULL,
                entry_key TEXT NOT NULL,
                parent_key TEXT,
                path TEXT NOT NULL,
                name TEXT NOT NULL,
                kind INTEGER NOT NULL,
                size_bytes INTEGER,
                mtime_ms INTEGER,
                depth INTEGER NOT NULL,
                listing_state INTEGER NOT NULL DEFAULT 0,
                subtree_state INTEGER NOT NULL DEFAULT 0,
                covered_ms INTEGER,
                PRIMARY KEY (scope_id, generation, entry_key)
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX index_entry_parent ON index_entries(scope_id, generation, parent_key)")
        db.execSQL("CREATE INDEX index_entry_depth ON index_entries(scope_id, generation, depth)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Unsupported file index schema: $oldVersion -> $newVersion")
    }
}

internal inline fun <T> SQLiteDatabase.transaction(block: () -> T): T {
    beginTransaction()
    try {
        val result = block()
        setTransactionSuccessful()
        return result
    } finally {
        endTransaction()
    }
}
