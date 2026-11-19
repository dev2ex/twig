package com.twig.app.index

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.twig.app.R
import java.io.Closeable
import java.io.File

internal class IndexImportException(val messageRes: Int) : java.io.IOException()
internal class IndexImportExistsException : java.io.IOException()

/** The downloaded file is private and immutable for this attachment's lifetime. */
internal class PortableIndexImport(private val db: SQLiteDatabase, input: File) : Closeable {
    init { db.execSQL("ATTACH DATABASE ? AS portable", arrayOf(input.absolutePath)) }

    private fun scalar(sql: String): Long = db.rawQuery(sql, null).use { it.moveToFirst(); it.getLong(0) }
    private fun rejectIf(sql: String) {
        if (scalar(sql) != 0L) throw IndexImportException(R.string.index_import_invalid)
    }

    fun validate(checkCancelled: () -> Unit) {
        checkCancelled()
        if (scalar("PRAGMA portable.application_id") != 1415006535L || scalar("PRAGMA portable.user_version") != 9L)
            throw IndexImportException(R.string.index_import_invalid)
        rejectIf("""SELECT 3-COUNT(*) FROM portable.sqlite_master WHERE type='table'
            AND name IN ('index_directories','index_entries','index_records')""")
        db.rawQuery("PRAGMA portable.quick_check", null).use {
            if (!it.moveToFirst() || it.getString(0) != "ok") throw IndexImportException(R.string.index_import_invalid)
        }
        db.rawQuery("PRAGMA portable.foreign_key_check", null).use {
            if (it.moveToFirst()) throw IndexImportException(R.string.index_import_invalid)
        }
        // Require normalized virtual paths and direct parent relationships. Increasing path
        // length makes cycles impossible without retaining a directory graph on the heap.
        rejectIf("""SELECT COUNT(*) FROM portable.index_directories d LEFT JOIN portable.index_directories p ON p.id=d.parent_id
            WHERE typeof(d.path)<>'text' OR substr(d.path,1,1)<>'/' OR instr(d.path,'//')>0
            OR instr(d.path,char(0))>0 OR d.path GLOB '*/./*' OR d.path GLOB '*/../*'
            OR d.path GLOB '*/.' OR d.path GLOB '*/..' OR (d.path<>'/' AND substr(d.path,-1)='/')
            OR d.present<>1 OR d.target_id IS NOT NULL OR d.is_link<>0 OR d.excluded_from_parent<>0
            OR d.refresh_run IS NOT NULL OR d.known_changed<>0 OR d.interrupted NOT IN (0,1)
            OR d.listing_state NOT BETWEEN 0 AND 3 OR d.scan_state NOT BETWEEN 0 AND 3
            OR d.rules_excluded NOT IN (0,1) OR d.size_bytes<0 OR d.mtime_ms<0 OR d.listed_ms<0
            OR min(d.total_files,d.total_dirs,d.total_bytes,d.unknown_sizes,d.unsupported_entries,d.skipped_dirs,
                d.direct_leaves,d.direct_bytes,d.direct_unknown,d.direct_dirs,d.direct_files,d.direct_unsupported)<0
            OR (d.path='/' AND (d.parent_id IS NOT NULL OR d.name<>'/'))
            OR (d.path<>'/' AND (p.id IS NULL OR d.name IN ('','.','..') OR instr(d.name,'/')>0
                OR instr(d.name,char(0))>0 OR d.path<>rtrim(p.path,'/')||'/'||d.name))""")
        rejectIf("SELECT ABS(COUNT(*)-1) FROM portable.index_directories WHERE path='/'")
        rejectIf("""SELECT COUNT(*) FROM portable.index_entries e LEFT JOIN portable.index_directories d ON d.id=e.directory_id
            WHERE d.id IS NULL""")
        rejectIf("""SELECT COUNT(*) FROM portable.index_entries WHERE name IN ('','.','..') OR instr(name,'/')>0
            OR instr(name,char(0))>0 OR kind NOT IN (0,2,3,4,5) OR known_changed<>0
            OR size_bytes<0 OR mtime_ms<0""")
        rejectIf("""SELECT COUNT(*) FROM portable.index_records r LEFT JOIN portable.index_directories d ON d.id=r.directory_id
            WHERE d.id IS NULL OR d.path<>'/' OR r.traversal_done<>1 OR r.state NOT IN (1,4) OR r.finished_ms IS NULL""")
        rejectIf("SELECT ABS(COUNT(*)-1) FROM portable.index_records")
        checkCancelled()
    }

    /** The task record alone cannot make an interrupted root reusable. */
    fun coverageState(): IndexAttempt = db.rawQuery("""SELECT r.state,d.scan_state,d.interrupted
        FROM portable.index_records r JOIN portable.index_directories d ON d.id=r.directory_id""", null).use {
        check(it.moveToFirst())
        if (it.getInt(0) == IndexAttempt.COMPLETE.ordinal && it.getInt(1) == IndexScanState.COMPLETE.ordinal && it.getInt(2) == 0)
            IndexAttempt.COMPLETE else IndexAttempt.LIMITED
    }

    fun copy(root: String, rootId: Long, run: Long, checkCancelled: () -> Unit) {
        val prefix = root.trimEnd('/')
        val scope = "id IN (SELECT id FROM import_scope)"
        db.execSQL("CREATE TEMP TABLE import_scope(id INTEGER PRIMARY KEY)")
        db.execSQL("CREATE TEMP TABLE import_map(old_id INTEGER PRIMARY KEY,new_id INTEGER NOT NULL)")
        try {
            db.execSQL("""INSERT INTO import_scope SELECT id FROM main.index_directories WHERE path=?
                OR substr(path,1,length(?))=?""", arrayOf(root, "$prefix/", "$prefix/"))
            db.execSQL("DELETE FROM main.index_entries WHERE directory_id IN (SELECT id FROM import_scope)")
            db.execSQL("DELETE FROM main.index_records WHERE directory_id IN (SELECT id FROM import_scope)")
            // Preserve IDs for mapped paths and any old paths still referenced outside the scope.
            db.execSQL("""UPDATE main.index_directories SET present=0,refresh_run=NULL,target_id=NULL,
                listing_state=0,scan_state=0,known_changed=0 WHERE $scope""")
            db.execSQL("""INSERT OR IGNORE INTO main.index_directories(path,name,present)
                SELECT CASE WHEN path='/' THEN ? ELSE ?||path END,name,0 FROM portable.index_directories""", arrayOf(root,prefix))
            db.execSQL("""INSERT INTO import_map SELECT p.id,d.id FROM portable.index_directories p
                JOIN main.index_directories d ON d.path=CASE WHEN p.path='/' THEN ? ELSE ?||p.path END""", arrayOf(root,prefix))
            val columns = listOf("is_link", "rules_excluded", "size_bytes", "mtime_ms", "present", "listing_state", "scan_state",
                "listed_ms", "interrupted", "total_files", "total_dirs", "total_bytes", "unknown_sizes", "unsupported_entries",
                "skipped_dirs", "direct_leaves", "direct_bytes", "direct_unknown", "direct_dirs", "direct_files", "direct_unsupported")
            db.rawQuery("""SELECT p.*,m.new_id,pm.new_id AS new_parent FROM portable.index_directories p
                JOIN import_map m ON m.old_id=p.id LEFT JOIN import_map pm ON pm.old_id=p.parent_id""", null).use { cursor ->
                val indexes = columns.map { cursor.getColumnIndexOrThrow(it) }
                val newId = cursor.getColumnIndexOrThrow("new_id")
                val newParent = cursor.getColumnIndexOrThrow("new_parent")
                val name = cursor.getColumnIndexOrThrow("name")
                while (cursor.moveToNext()) {
                    checkCancelled()
                    val values = ContentValues()
                    for ((i, column) in columns.withIndex()) {
                        if (cursor.isNull(indexes[i])) values.putNull(column) else values.put(column,cursor.getLong(indexes[i]))
                    }
                    values.put("seen_run",run)
                    if (cursor.getLong(newId) != rootId) {
                        values.put("parent_id",cursor.getLong(newParent)); values.put("name",cursor.getString(name))
                    }
                    db.update("main.index_directories",values,"id=?",arrayOf(cursor.getLong(newId).toString()))
                }
            }
            checkCancelled()
            db.execSQL("""INSERT INTO main.index_entries(directory_id,name,display_name,kind,size_bytes,mtime_ms,seen_run,known_changed)
                SELECT m.new_id,e.name,e.display_name,e.kind,e.size_bytes,e.mtime_ms,?,0
                FROM portable.index_entries e JOIN import_map m ON m.old_id=e.directory_id""", arrayOf(run))
            db.execSQL("""INSERT INTO main.index_records(directory_id,run_id,started_ms,finished_ms,trigger,state,traversal_done)
                SELECT m.new_id,?,r.started_ms,r.finished_ms,'import',r.state,r.traversal_done
                FROM portable.index_records r JOIN import_map m ON m.old_id=r.directory_id""", arrayOf(run))
            checkCancelled()
            db.execSQL("UPDATE main.index_directories SET parent_id=NULL WHERE present=0 AND $scope")
            db.execSQL("""DELETE FROM main.index_directories WHERE present=0 AND $scope
                AND NOT EXISTS(SELECT 1 FROM main.index_directories child
                    WHERE child.parent_id=index_directories.id OR child.target_id=index_directories.id)""")
        } finally {
            db.execSQL("DROP TABLE import_map")
            db.execSQL("DROP TABLE import_scope")
        }
    }

    override fun close() { db.execSQL("DETACH DATABASE portable") }
}
