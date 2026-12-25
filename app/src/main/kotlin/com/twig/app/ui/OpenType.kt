package com.twig.app.ui

import android.content.Context
import com.twig.app.R
import com.twig.core.XFile
import com.twig.app.ui.hex.HexViewerActivity
import com.twig.app.ui.player.MediaPlayerActivity

/** IDs are persisted in launcher shortcuts. */
internal enum class OpenType(val id: String, val label: Int, val icon: Int) {
    TEXT("text", R.string.settings_section_text, R.drawable.ic_file_doc),
    IMAGE("image", R.string.info_section_image, R.drawable.ic_file_image),
    VIDEO("video", R.string.info_track_video, R.drawable.ic_file_video),
    AUDIO("audio", R.string.open_type_audio, R.drawable.ic_file_audio),
    ARCHIVE("archive", R.string.open_type_archive, R.drawable.ic_file_archive),
    HEX("hex", R.string.open_type_hex, R.drawable.ic_file),
    WEBPAGE("webpage", R.string.open_type_webpage, R.drawable.ic_website),
    MARKDOWN("markdown", R.string.open_type_markdown, R.drawable.ic_file_doc),
    SQLITE("sqlite", R.string.open_type_sqlite, R.drawable.ic_sqlite_database),
    ANY("any", R.string.open_type_any, R.drawable.ic_open_with);

    fun open(
        context: Context,
        file: XFile,
        image: () -> Unit,
        tree: (OpenType) -> Unit,
        external: (String) -> Unit,
    ) {
        when (this) {
            TEXT -> TextViewerActivity.start(context, file, preview = false)
            IMAGE -> image()
            VIDEO -> MediaPlayerActivity.startAsMedia(context, file, video = true)
            AUDIO -> MediaPlayerActivity.startAsMedia(context, file, video = false)
            ARCHIVE, SQLITE -> tree(this)
            HEX -> HexViewerActivity.start(context, file)
            WEBPAGE -> TextViewerActivity.start(context, file, previewFormat = "html")
            MARKDOWN -> TextViewerActivity.start(context, file, previewFormat = "md")
            ANY -> external("*/*")
        }
    }
}
