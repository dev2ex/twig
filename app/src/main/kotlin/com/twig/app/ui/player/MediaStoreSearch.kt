package com.twig.app.ui.player

import android.content.Context
import android.provider.MediaStore
import com.twig.core.XFile
import com.twig.app.ui.index.InstantIndexMatcher
import com.twig.app.ui.index.INSTANT_INDEX_LIMIT

/**
 * Reads the system media library ([MediaStore.Files]) for instant search.
 *
 * Why: the stored index only knows what a scan recorded, while the media library knows what
 * the system scanned — including files created after the last index run. Instant search
 * merges both and keeps one row per path, so a file present in both appears once.
 *
 * Limits worth knowing:
 * - On Android 10+ the Files table really covers media files and Downloads; other documents
 *   may never be scanned, so this is a supplement to the index, never a replacement.
 * - Reading needs storage access. Twig already requires it for browsing (legacy
 *   READ_EXTERNAL_STORAGE, MANAGE_EXTERNAL_STORAGE on Android 11+), so no new permission
 *   is requested here; a denied or missing provider simply contributes no rows.
 *
 * Every failure yields no rows: the media library must never fail the whole search.
 */
internal object MediaStoreSearch {

    /** Bounded candidates: the media library can hold hundreds of thousands of rows. */
    private const val CANDIDATE_LIMIT = 500

    private const val EXTERNAL_VOLUME = "external"
    private const val DIRECTORY_FORMAT = 0x3001 // MTP association object

    private val projection = arrayOf(
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.DATA,
        MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.DATE_MODIFIED,
    )

    /** Matching files, or recent files when [matcher] is null, newest added first. */
    fun search(ctx: Context, matcher: InstantIndexMatcher?, checkpoint: () -> Unit): List<XFile> {
        // Every keyword is a necessary substring, also for wildcard patterns, so SQL can
        // prefilter; the shared matcher still decides what a row really matches.
        val keywords = matcher?.nameQuery?.keywords.orEmpty()
        val nameSelection = keywords.joinToString(" AND ") {
            "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? ESCAPE '\\'"
        }
        val filesOnly = "(format IS NULL OR format != ?)"
        val selection = if (nameSelection.isEmpty()) filesOnly else "$filesOnly AND $nameSelection"
        val arguments = (listOf(DIRECTORY_FORMAT.toString()) + keywords.map(::likeArgument)).toTypedArray()
        val order = "${MediaStore.MediaColumns.DATE_ADDED} DESC"
        val cursor = try {
            ctx.contentResolver.query(MediaStore.Files.getContentUri(EXTERNAL_VOLUME),
                projection, selection, arguments, order)
        } catch (_: Exception) {
            return emptyList() // No permission, absent provider or an unsupported sort clause.
        } ?: return emptyList()
        val found = LinkedHashMap<String, XFile>()
        cursor.use { rows ->
            val nameColumn = rows.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val pathColumn = rows.getColumnIndex(MediaStore.MediaColumns.DATA)
            val sizeColumn = rows.getColumnIndex(MediaStore.MediaColumns.SIZE)
            val modifiedColumn = rows.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
            var candidates = 0
            while (candidates < CANDIDATE_LIMIT && found.size < INSTANT_INDEX_LIMIT && rows.moveToNext()) {
                candidates++
                checkpoint()
                val path = rows.getStringOrNull(pathColumn) ?: continue
                val name = rows.getStringOrNull(nameColumn) ?: path.substringAfterLast('/')
                if (path.isBlank() || name.isBlank() || matcher?.nameQuery?.matches?.invoke(name) == false) continue
                found.putIfAbsent(path, XFile("file", path, isDir = false,
                    size = rows.getLongOrZero(sizeColumn),
                    lastModified = rows.getLongOrZero(modifiedColumn) * 1000L,
                    canWrite = false))
            }
        }
        return found.values.toList()
    }

    private fun android.database.Cursor.getStringOrNull(index: Int): String? =
        if (index < 0 || isNull(index)) null else getString(index)

    private fun android.database.Cursor.getLongOrZero(index: Int): Long =
        if (index < 0 || isNull(index)) 0L else getLong(index)

    /** SQL LIKE folds ASCII only; the shared matcher verifies every accepted row anyway. */
    private fun likeArgument(keyword: String): String =
        "%" + keyword.take(256).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
}
