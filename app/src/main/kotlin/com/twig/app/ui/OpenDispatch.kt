package com.twig.app.ui

import android.content.Context
import android.content.Intent
import com.twig.app.Connections
import com.twig.app.MainActivity
import com.twig.app.OpenFiles
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.PlaylistStore
import com.twig.app.PlaylistTrack
import com.twig.app.ShareSourceFileSystem
import com.twig.app.SortSpec
import com.twig.app.sqlite.SqliteSession
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.fs.archive.Archives
import com.twig.app.ui.hex.HexViewerActivity
import com.twig.app.ui.player.MediaPlayerActivity
import com.twig.app.ui.player.MusicEngine
import com.twig.app.ui.player.MusicPlayerActivity

/**
 * Auto-dispatch an arbitrary [XFile] to the matching built-in viewer/player — the same
 * per-type rules a tap in the pane uses ([PaneFragment.open]) and "Open with Twig" uses
 * ([ViewIntentActivity]). Pulled out so a third entry point (desktop file shortcuts,
 * [OpenShortcutActivity]) doesn't grow its own copy of the type table.
 *
 * Every function here only needs a [Context] (never an Activity-specific API), so any
 * headless relay Activity can call straight into it.
 */
object OpenDispatch {

    internal enum class BuiltIn(val label: Int) {
        EPUB(R.string.epub),
        PDF(R.string.default_app_pdf),
        TEXT(R.string.settings_section_text),
        IMAGE(R.string.info_section_image),
        BUNDLE(R.string.install_title),
        AUDIO(R.string.info_track_audio),
        PLAYLIST(R.string.music_playlists),
        VIDEO(R.string.info_track_video),
        ARCHIVE(R.string.open_type_archive),
        SQLITE(R.string.open_type_sqlite),
    }

    internal fun builtIn(file: XFile): BuiltIn? = when {
        !file.isDir && file.extension == "epub" -> BuiltIn.EPUB
        OpenFiles.canViewPdf(file) -> BuiltIn.PDF
        OpenFiles.isText(file) -> BuiltIn.TEXT
        OpenFiles.isImage(file) -> BuiltIn.IMAGE
        OpenFiles.isApkBundle(file) -> BuiltIn.BUNDLE
        OpenFiles.isAudio(file) -> BuiltIn.AUDIO
        OpenFiles.isPlaylist(file) -> BuiltIn.PLAYLIST
        OpenFiles.isVideo(file) -> BuiltIn.VIDEO
        else -> null
    }

    private fun builtInForMime(mime: String?): BuiltIn? {
        val type = mime?.lowercase()
        if (type == "application/epub+zip") return BuiltIn.EPUB
        if (type == "application/pdf") return BuiltIn.PDF
        return when (type?.substringBefore('/')) {
            "text" -> BuiltIn.TEXT
            "image" -> BuiltIn.IMAGE
            "audio" -> BuiltIn.AUDIO
            "video" -> BuiltIn.VIDEO
            else -> null
        }
    }

    /** SQLite accepts an explicit MIME type. Other MIME types are used as a fallback. */
    fun open(ctx: Context, file: XFile, mime: String? = null) {
        val type = when {
            SqliteSession.recognizesMime(mime) || SqliteSession.recognizes(file) -> BuiltIn.SQLITE
            // Let the system installer handle APKs before checking archive formats.
            OpenFiles.isApk(file) -> {
                if (!OpenFiles.openWith(ctx, file)) HexViewerActivity.start(ctx, file)
                return
            }
            Archives.isArchive(file) -> BuiltIn.ARCHIVE
            else -> builtIn(file) ?: builtInForMime(mime)
        }
        when (type) {
            BuiltIn.SQLITE -> ctx.startActivity(MainActivity.mountIntent(ctx, file, OpenType.SQLITE))
            BuiltIn.ARCHIVE, BuiltIn.BUNDLE -> mountArchive(ctx, file)
            BuiltIn.EPUB -> EpubViewerActivity.start(ctx, file)
            BuiltIn.PDF -> PdfViewerActivity.start(ctx, file)
            BuiltIn.TEXT -> TextViewerActivity.start(ctx, file)
            BuiltIn.IMAGE -> openImage(ctx, file)
            BuiltIn.PLAYLIST -> openM3u(ctx, file)
            BuiltIn.AUDIO -> openAudio(ctx, file)
            BuiltIn.VIDEO -> MediaPlayerActivity.start(ctx, file)
            null -> HexViewerActivity.start(ctx, file)
        }
    }

    /** Local images also bring along siblings in the same directory, sorted by the pane's order, so swiping left/right pages through them; non-local sources just show this one. */
    private fun openImage(ctx: Context, file: XFile) {
        val siblings = localSiblings(ctx, file) { OpenFiles.isImage(it) }
        val index = siblings.indexOfFirst { it.path == file.path }.coerceAtLeast(0)
        // No file tree to sync selection with here, so don't show the "Select" entry.
        ImageViewerActivity.start(ctx, siblings.ifEmpty { listOf(file) }, index, allowSelect = false)
    }

    /**
     * Audio always goes into the music player (cover / lyrics / waveform / background
     * playback are all there): local sources bring along same-directory siblings into
     * "Now playing" for prev/next; other sources queue just this one track.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun openAudio(ctx: Context, file: XFile) {
        val siblings = if (Prefs.playFolderMusic(ctx)) {
            localSiblings(ctx, file) { OpenFiles.isAudio(it) }.ifEmpty { listOf(file) }
        } else listOf(file)
        val tracks = siblings.map { trackOf(it) }
        val startIndex = siblings.indexOfFirst { it.path == file.path }.coerceAtLeast(0)
        val listName = if (file.scheme == "file") {
            file.parentPath.trimEnd('/').substringAfterLast('/').ifEmpty { "/" }
        } else file.name
        val now = PlaylistStore.setNow(ctx, listName, tracks)
        MusicEngine.play(ctx, now, startIndex, autoPlay = true)
        ctx.startActivity(Intent(ctx, MusicPlayerActivity::class.java))
    }

    /**
     * Track descriptor for the playlist store — "local" (plain path), "share" (content:// from
     * another app, carried by [ShareSourceFileSystem]), or "conn" (a saved server connection;
     * needs [Connections.ofScheme] for the label the playlist persists it under). By the time
     * this runs the source is already connected (dispatch happens after that), so the lookup
     * resolves.
     */
    private fun trackOf(f: XFile) = PlaylistTrack(
        kind = when (f.scheme) {
            "file" -> "local"
            ShareSourceFileSystem.SCHEME -> "share"
            else -> "conn"
        },
        path = f.path,
        connLabel = if (f.scheme != "file" && f.scheme != ShareSourceFileSystem.SCHEME) {
            Connections.ofScheme(f.scheme)?.label().orEmpty()
        } else {
            ""
        },
        size = f.size, lastModified = f.lastModified,
        displayName = if (f.scheme == "file") "" else f.name,
    )

    /**
     * Local m3u/m3u8 files can refer to saved servers as well as local paths. Parse on a
     * worker because restoring a connection and listing track metadata may use the network.
     * The relay Activity can finish before this completes, so work isn't tied to its lifecycle.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun openM3u(ctx: Context, file: XFile) {
        if (file.scheme != "file") { TextViewerActivity.start(ctx, file); return }
        Thread {
            val tracks = runCatching { com.twig.app.M3uPlaylist.tracks(ctx, file) }.getOrDefault(emptyList())
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (tracks.isEmpty()) {
                    android.widget.Toast.makeText(ctx, com.twig.app.R.string.music_no_playable, android.widget.Toast.LENGTH_SHORT).show()
                    TextViewerActivity.start(ctx, file)
                } else {
                    val name = file.name.substringBeforeLast('.').ifEmpty { file.name }
                    MusicEngine.play(ctx, PlaylistStore.setNow(ctx, name, tracks), 0, autoPlay = true)
                    ctx.startActivity(Intent(ctx, MusicPlayerActivity::class.java))
                }
            }
        }.apply { name = "twig-m3u"; isDaemon = true }.start()
    }

    /** Archive: return to the main screen and mount it as a single row in the current pane, expanding in place (same path as tapping an archive in the tree). */
    private fun mountArchive(ctx: Context, file: XFile) {
        ctx.startActivity(MainActivity.mountIntent(ctx, file))
    }

    /**
     * Same-kind files in the same directory (using the pane's current sort);
     * non-local sources return an empty list — a file reached from outside the tree
     * (content:// share-in, a desktop shortcut) is just an isolated entry, with no
     * "same directory" concept worth paying a network listing for.
     */
    private fun localSiblings(ctx: Context, file: XFile, keep: (XFile) -> Boolean): List<XFile> {
        if (file.scheme != "file") return emptyList()
        val dir = XFile("file", file.parentPath, isDir = true)
        val kids = runCatching { FsRegistry.of(dir).list(dir) }.getOrDefault(emptyList())
        val showHidden = Prefs.showHidden(ctx)
        return SortSpec.load(ctx)
            .sort(kids.filter { !it.isDir && keep(it) && (showHidden || !it.name.startsWith(".")) })
    }
}
