package com.twig.app.share

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.twig.app.HistoryEntry
import com.twig.app.R
import com.twig.app.SafFileSystem
import com.twig.app.safReadablePath
import com.twig.core.FsRegistry
import com.twig.fs.local.LocalFileSystem
import org.json.JSONObject

/** Device-local display hints for Twig's own persisted tree grants. IDs stay opaque. */
internal object ShareTreeLabels {
    private const val PREFIX = "treeLabel."

    fun owns(ctx: Context, uri: Uri) = uri.authority == "${ctx.packageName}.documents"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(ShareStore.FILE, Context.MODE_PRIVATE)

    fun get(ctx: Context, id: String): HistoryEntry? {
        if (id == "all") return HistoryEntry("dir", ctx.getString(R.string.share_scope_all))
        val raw = prefs(ctx).getString(PREFIX + id, null) ?: return null
        return runCatching { HistoryEntry.fromJson(JSONObject(raw)) }.getOrNull()
    }

    fun forget(ctx: Context, tree: Uri) {
        if (owns(ctx, tree)) prefs(ctx).edit().remove(PREFIX + DocumentsContract.getTreeDocumentId(tree)).apply()
    }

    /** Run off the UI thread. A nested grant may require walking remote directories. */
    fun remember(ctx: Context, docs: ShareDocuments, tree: Uri): Boolean {
        val id = DocumentsContract.getTreeDocumentId(tree)
        if (id == "all") return false
        val location = runCatching {
            LocalFileSystem.withoutElevation {
                val file = requireNotNull(docs.resolve(id).file)
                val connLabel = ShareStore.connLabelOf(ctx, file.scheme)
                val path = when {
                    connLabel.isNotEmpty() || file.scheme == "file" -> file.path
                    file.scheme == SafFileSystem.SCHEME -> "saf:" + safReadablePath(file.path)
                    else -> "${FsRegistry.of(file).displayName} · ${file.path}"
                }
                docs.checkActive()
                HistoryEntry("dir", path, connLabel)
            }
        }.getOrNull() ?: return false
        prefs(ctx).edit().putString(PREFIX + id, location.toJson().toString()).apply()
        return true
    }
}
