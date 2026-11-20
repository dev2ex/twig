package com.twig.app.index

/** Inspect completed task roots without exposing a production-wide coverage snapshot API. */
internal fun FileIndexRepository.completedTaskRoots(): Set<String> = db.rawQuery("""SELECT d.path FROM index_records r JOIN index_directories d ON d.id=r.directory_id
        WHERE r.state=? AND d.present=1 AND d.known_changed=0 AND d.scan_state=?""", arrayOf(IndexAttempt.COMPLETE.ordinal.toString(), IndexScanState.COMPLETE.ordinal.toString())).use {
        buildSet { while(it.moveToNext()) { val path = it.getString(0); if (!scanning(path)) add(path) } }
    }
