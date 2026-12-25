package com.twig.app.ui.pane

import android.app.Application
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.Favorite
import com.twig.app.HistoryEntry
import com.twig.app.HistoryStore
import com.twig.app.SavedConnection
import com.twig.core.XFile

internal class PaneHistory(
    private val app: Application,
    private val schemeToConn: Map<String, SavedConnection>,
    private val schemeToRestic: Map<String, XFile>,
    private val favoriteFrom: (XFile) -> Favorite?,
) {
    fun noteHistory(dir: XFile, kind: String) {
        val e = when {
            dir.scheme == "file" -> HistoryEntry(kind, dir.path)
            schemeToConn.containsKey(dir.scheme) ->
                HistoryEntry(kind, dir.path, schemeToConn[dir.scheme]!!.label())
            schemeToRestic.containsKey(dir.scheme) && kind == "dir" -> {
                val fav = favoriteFrom(dir) ?: return
                HistoryEntry("restic", fav.path, repoPath = fav.repoPath,
                    repoConnLabel = fav.repoConnLabel, snapshotLabel = fav.snapshotLabel)
            }
            else -> return // Other session-only sources have no persisted locator.
        }
        HistoryStore.add(app, e)
    }

    fun destination(e: HistoryEntry): XFile? {
        val scheme = if (e.connLabel.isEmpty()) {
            "file"
        } else {
            val conn = ConnectionStore.all(app).firstOrNull { it.label() == e.connLabel }
                ?: return null
            Connections.schemeOf(conn)
        }
        return XFile(scheme, e.path, isDir = true)
    }
}
