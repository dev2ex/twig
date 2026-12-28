package com.twig.app.ui.pane

import android.content.Intent
import androidx.lifecycle.lifecycleScope
import com.twig.app.AppsFileSystem
import com.twig.app.OpenFiles
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.sqlite.SqliteSession
import com.twig.core.XFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.twig.app.ui.ApkBundleInstall
import com.twig.app.ui.DefaultApps
import com.twig.app.ui.ImageViewerActivity
import com.twig.app.ui.MenuAct
import com.twig.app.ui.OpenDispatch
import com.twig.app.ui.OpenType
import com.twig.app.ui.EpubViewerActivity
import com.twig.app.ui.PdfViewerActivity
import com.twig.app.ui.TextViewerActivity
import com.twig.app.ui.compare.DiffActivity
import com.twig.app.ui.player.MediaPlayerActivity
import com.twig.app.ui.player.MusicEngine
import com.twig.app.ui.player.MusicPlayerActivity
import com.twig.app.ui.item
import com.twig.app.ui.index.loadOpenTarget
import com.twig.app.ui.showActionMenu
import com.twig.app.ui.index.withFileOpeningFeedback

internal class PaneFileOpener(
    private val pane: PaneFragment,
    private val currentAdapter: () -> FileAdapter?,
    private val scrollToCurrent: (Boolean) -> Unit,
) {
    private val adapter get() = currentAdapter()!!
    val returningTreeImage get() = awaitingImageResult && awaitingTreeImages != null

    fun open(
        file: XFile,
        treeNode: PaneViewModel.FileNode? = null,
        revealImageOnReturn: Boolean = true,
        fromIndex: Boolean = false,
    ) {
        if (pane.host?.onPickFile(file) == true) return // Picker mode: tap selects, doesn't open.
        if (file.scheme.startsWith("git")) return openGitEntry(file)
        pane.viewModel.noteChangedIn(XFile(file.scheme, file.parentPath, isDir = true))
        if (DefaultApps.launchSaved(pane.requireContext(), file)) return
        // Probe extensionless files that are not already recognized by name.
        if (com.twig.app.FileSniff.applies(file) && !OpenFiles.isText(file) && file.scheme != AppsFileSystem.SCHEME &&
            com.twig.app.Prefs.sniffTypes(pane.requireContext())
        ) return openSniffed(file, treeNode, revealImageOnReturn, fromIndex)
        // Installed app rows launch the app or show its system details.
        if (file.scheme == AppsFileSystem.SCHEME) {
            pane.fileActions.launchApp(file, fallbackToInfo = true)
            return
        }
        when (OpenDispatch.builtIn(file)) {
            OpenDispatch.BuiltIn.EPUB -> EpubViewerActivity.start(pane.requireContext(), file)
            OpenDispatch.BuiltIn.PDF -> PdfViewerActivity.start(pane.requireContext(), file)
            OpenDispatch.BuiltIn.TEXT -> TextViewerActivity.start(pane.requireContext(), file)
            OpenDispatch.BuiltIn.IMAGE -> {
                val origin = treeNode?.let(pane.viewModel::imageOrigin)
                val (images, index) = origin?.let { it.images to it.startIndex } ?: pane.viewModel.imageSiblings(file)
                openImages(images, index, origin, revealImageOnReturn)
            }
            // xapk/apks/apkm: base + splits in one zip, which the system installer cannot
            // take. Streamed into a PackageInstaller session instead, see ApkBundleInstall.
            OpenDispatch.BuiltIn.BUNDLE -> ApkBundleInstall.start(pane.requireContext(), file)
            OpenDispatch.BuiltIn.AUDIO -> openAudio(file)
            OpenDispatch.BuiltIn.PLAYLIST -> openM3u(file, fromIndex)
            OpenDispatch.BuiltIn.VIDEO -> MediaPlayerActivity.start(pane.requireContext(), file)
            // No built-in viewer: pop the system resolver directly (with "Just once / Always"); if nothing can open it, fall back to the Open as menu.
            else -> if (!OpenFiles.openWith(pane.requireContext(), file)) showOpenAsMenu(file, revealImageOnReturn = revealImageOnReturn)
        }
    }

    /**
     * Extensionless file: sniff its head (one small read, off the main thread) and open it with
     * the built-in viewer for what it turned out to be; anything unrecognised takes the same
     * route as an unknown extension. Images and audio open on their own when the sibling
     * lists, which are built by extension, do not contain the file.
     */
    private fun openSniffed(
        file: XFile,
        treeNode: PaneViewModel.FileNode?,
        revealImageOnReturn: Boolean,
        fromIndex: Boolean,
    ) {
        val ctx = pane.requireContext()
        val wasKnown = com.twig.app.FileSniff.cached(file) != null
        pane.viewLifecycleOwner.lifecycleScope.launch {
            suspend fun sniff() = withContext(Dispatchers.IO) { com.twig.app.FileSniff.sniff(file) }
            val ext = if (fromIndex && !wasKnown) withFileOpeningFeedback(ctx, file) { sniff() } else sniff()
            if (fromIndex && com.twig.app.secure.Secrets.locked(ctx)) return@launch
            // Tapped before its bind-time sniff finished (or the row was never re-bound since):
            // now that the type is known, redraw it so the icon says what the file is.
            if (!wasKnown && ext != null && currentAdapter() != null) {
                val i = adapter.currentList.indexOfFirst {
                    it is PaneViewModel.FileNode && it.file.scheme == file.scheme && it.file.path == file.path
                }
                if (i >= 0) adapter.notifyItemChanged(i)
            }
            val typed = ext?.let { com.twig.app.FileSniff.typedTwin(file, it) }
            when (typed?.let(OpenDispatch::builtIn)) {
                OpenDispatch.BuiltIn.EPUB -> EpubViewerActivity.start(ctx, file)
                OpenDispatch.BuiltIn.PDF -> PdfViewerActivity.start(ctx, file)
                OpenDispatch.BuiltIn.TEXT -> TextViewerActivity.start(ctx, file)
                OpenDispatch.BuiltIn.IMAGE -> {
                    openImages(listOf(file), 0, treeNode?.let(pane.viewModel::imageOrigin), revealImageOnReturn)
                }
                OpenDispatch.BuiltIn.AUDIO -> openAudio(file)
                OpenDispatch.BuiltIn.VIDEO -> MediaPlayerActivity.start(ctx, file, asVideo = true)
                else -> if (!OpenFiles.openWith(ctx, file)) showOpenAsMenu(file, revealImageOnReturn = revealImageOnReturn)
            }
        }
    }

    /**
     * Open the tapped track, optionally queuing same-directory audio in pane order.
     * Mounted archives/restic use a temporary queue; unsupported sources use MediaPlayerActivity.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun openAudio(file: XFile) {
        val self = pane.viewModel.trackFrom(file)
        if (self == null) { MediaPlayerActivity.start(pane.requireContext(), file); return }
        val ctx = pane.requireContext()
        val tracks = if (Prefs.playFolderMusic(ctx)) {
            val (siblings, _) = pane.viewModel.audioSiblings(file)
            siblings.mapNotNull { pane.viewModel.trackFrom(it) }.ifEmpty { listOf(self) }
        } else listOf(self)
        val startIndex = tracks.indexOfFirst { it.id == self.id }.coerceAtLeast(0)
        val dirName = pane.viewModel.parentLabel(file)
        val now = com.twig.app.PlaylistStore.setNow(ctx, dirName, tracks)
        MusicEngine.play(ctx, now, startIndex, autoPlay = true)
        pane.startActivity(android.content.Intent(ctx, MusicPlayerActivity::class.java))
    }

    /**
     * Open m3u/m3u8 playlist: parse in the background (relative paths resolve against the m3u's directory and same source),
     * load its tracks into "Now playing" and play from the start. Mounted archive/restic entries make the queue temporary. Unsupported entries are skipped.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun openM3u(file: XFile, fromIndex: Boolean) {
        val ctx = pane.requireContext()
        val name = file.name.substringBeforeLast('.').ifEmpty { file.name }
        pane.viewLifecycleOwner.lifecycleScope.launch {
            suspend fun loadTracks() = loadOpenTarget { com.twig.app.M3uPlaylist.tracks(ctx, file) }
            val result = if (fromIndex) withFileOpeningFeedback(ctx, file) { loadTracks() } else loadTracks()
            if (fromIndex && com.twig.app.secure.Secrets.locked(ctx)) return@launch
            val tracks = result.getOrDefault(emptyList())
            if (tracks.isEmpty()) { pane.toast(pane.getString(R.string.music_no_playable)); return@launch }
            val now = com.twig.app.PlaylistStore.setNow(ctx, name, tracks)
            MusicEngine.play(ctx, now, 0, autoPlay = true)
            pane.startActivity(android.content.Intent(ctx, MusicPlayerActivity::class.java))
        }
    }

    /** git virtual entries: files inside a change/commit → two-column diff; everything else (commit info, etc.) → text viewer. */
    private fun openGitEntry(file: XFile) {
        val p = file.path
        val diffable = !p.endsWith("/") && !p.endsWith("#info") &&
            (
                (p.startsWith("/changes/") && p.removePrefix("/changes/").contains('/')) ||
                    (p.startsWith("/history/") && p.removePrefix("/history/").contains('/'))
                )
        if (diffable) {
            DiffActivity.start(pane.requireContext(), file.scheme, p, file.name)
        } else {
            TextViewerActivity.start(pane.requireContext(), file)
        }
    }

    fun showOpenAsMenu(
        file: XFile,
        sourceNode: PaneViewModel.FileNode? = null,
        revealImageOnReturn: Boolean = true,
    ) {
        val context = pane.requireContext()
        val node = sourceNode ?: pane.viewModel.state.value.rows.filterIsInstance<PaneViewModel.FileNode>()
            .firstOrNull { it.file.scheme == file.scheme && it.file.path == file.path }
        val actions = ArrayList<MenuAct>()
        for (type in OpenType.entries) {
            actions.item(pane.getString(type.label), type.icon) {
                type.open(context, file,
                    image = {
                        awaitingImageResult = true
                        this.revealImageOnReturn = revealImageOnReturn
                        ImageViewerActivity.start(context, listOf(file), 0, selection = adapter.selectedItems(), asImage = true)
                    },
                    tree = {
                        when {
                            it == OpenType.SQLITE && file.scheme != "trash" -> {
                                if (node == null) pane.mountFile(file, it, parent = null)
                                else pane.viewModel.openAsSqlite(node)
                            }
                            it == OpenType.ARCHIVE && node != null && file.scheme != "trash" ->
                                pane.viewModel.openAsArchive(node)
                            it == OpenType.ARCHIVE -> openExternal(file, OpenFiles.archiveMime(file.extension))
                            else -> openExternal(file, SqliteSession.MIME_TYPE)
                        }
                    },
                    external = { openExternal(file, it) },
                )
            }
        }
        showActionMenu(context, pane.getString(R.string.open_as), actions)
    }

    fun openExternal(file: XFile, mime: String? = null) {
        if (!OpenFiles.openWith(pane.requireContext(), file, forceChooser = true, mime = mime)) {
            pane.toast(pane.getString(R.string.open_no_app))
        }
    }

    /** Slideshow: the viewer itself recursively scans this directory (including subdirectories) for images and plays as it scans — see
     * [ImageViewerActivity.startSlideshow]; we don't pre-collect the whole tree here, to avoid stalling on large directories / deep network paths before the first image shows. */
    fun startSlideshow(dir: XFile, indexNode: PaneViewModel.FileNode? = null) {
        awaitingTreeImages = indexNode?.let { PaneViewModel.TreeImages(emptyList(), 0, it.key, emptyMap()) }
        awaitingIndexedMapImage = pane.treemap.mapMode && pane.treemap.mapLibrary != null
        awaitingImageResult = true
        ImageViewerActivity.startSlideshow(pane.requireContext(), dir)
    }

    /** This pane just launched an image viewer; pick up its result on return (both panes hit onResume, don't steal the other pane's). */
    private fun openImages(
        images: List<XFile>,
        index: Int,
        origin: PaneViewModel.TreeImages?,
        revealImageOnReturn: Boolean,
    ) {
        awaitingTreeImages = origin.takeIf { revealImageOnReturn }
        awaitingIndexedMapImage = pane.treemap.mapMode && pane.treemap.mapLibrary != null
        awaitingImageResult = true
        this.revealImageOnReturn = revealImageOnReturn
        ImageViewerActivity.start(pane.requireContext(), images, index, selection = adapter.selectedItems())
    }

    private var revealImageOnReturn = true
    private var awaitingImageResult = false
    private var awaitingTreeImages: PaneViewModel.TreeImages? = null
    private var awaitingIndexedMapImage = false

    /**
     * Apply the viewer's updated pane checks, including an empty selection after the last image is unchecked.
     * A null selection means checks were disabled (e.g. slideshow); deletions still request a refresh.
     */
    fun takeImageViewerResult() {
        if (!awaitingImageResult || currentAdapter() == null) return
        awaitingImageResult = false
        val origin = awaitingTreeImages.also { awaitingTreeImages = null }
        val indexedMap = awaitingIndexedMapImage.also { awaitingIndexedMapImage = false }
        val revealImage = revealImageOnReturn.also { revealImageOnReturn = true }
        val r = ImageViewerActivity.takeResult() ?: return
        if (indexedMap) {
            if (r.changed) pane.viewModel.reloadIndexBrowser()
            return
        }
        if (origin != null) {
            r.selection?.let { adapter.setSelection(it) }
            scrollToCurrent(true)
            if (!pane.viewModel.revealTreeImage(r.currentImage, origin)) scrollToCurrent(false)
            if (r.changed) {
                if (origin.indexed) pane.viewModel.reloadIndexBrowser() else pane.viewModel.refresh()
            }
            return
        }
        r.selection?.let { adapter.setSelection(it) }
        if (r.changed) pane.viewModel.refresh()
        if (!revealImage) return
        r.currentImage?.let { file ->
            if (pane.treemap.mapMode) pane.treemap.exitTreemap()
            scrollToCurrent(true)
            if (!pane.viewModel.revealViewedFile(file)) scrollToCurrent(false)
        }
    }
}
