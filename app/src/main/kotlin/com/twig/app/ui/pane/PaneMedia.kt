package com.twig.app.ui.pane

import com.twig.app.OpenFiles
import com.twig.app.SafFileSystem
import com.twig.app.SavedConnection
import com.twig.app.ui.pane.PaneViewModel.Companion.fileKey
import com.twig.app.ui.pane.PaneViewModel.FileNode
import com.twig.app.ui.pane.PaneViewModel.Node
import com.twig.app.ui.pane.PaneViewModel.TreeImages
import com.twig.core.XFile

internal class PaneMedia(
    private val siblings: (XFile) -> List<XFile>,
    private val schemeToConn: Map<String, SavedConnection>,
) {
    /** Image list of [file]'s directory + this file's index in it (used by the image viewer to page left/right). */
    fun imageSiblings(file: XFile): Pair<List<XFile>, Int> {
        // Match what's actually on screen: hidden files are also excluded from paging;
        // if the target itself isn't in the list (a hidden item opened from elsewhere), fall back to a single-image view.
        val images = siblings(file).filter { !it.isDir && OpenFiles.isImage(it) }
            .takeIf { l -> l.any { it.path == file.path } } ?: listOf(file)
        val idx = images.indexOfFirst { it.path == file.path }.coerceAtLeast(0)
        return images to idx
    }

    internal fun treeImages(rows: List<Node>, node: FileNode): TreeImages {
        val position = rows.indexOfFirst { it === node }.takeIf { it >= 0 }
            ?: rows.indexOfFirst { it.key == node.key && it.depth == node.depth }
        val parent = if (position >= 0) (position - 1 downTo 0).firstOrNull { rows[it].depth < node.depth } else null
        val end = if (parent != null) (parent + 1 until rows.size).firstOrNull { rows[it].depth <= rows[parent].depth } ?: rows.size else 0
        val siblings = if (parent != null) rows.subList(parent + 1, end).filterIsInstance<FileNode>()
            .filter { it.indexBrowse == node.indexBrowse && it.depth == node.depth && !it.file.isDir && OpenFiles.isImage(it.file) } else emptyList()
        val images = siblings.takeIf { list -> list.any { it.key == node.key } } ?: listOf(node)
        return TreeImages(images.map { if (it.key == node.key) node.file else it.file },
            images.indexOfFirst { it.key == node.key }.coerceAtLeast(0),
            parent?.let { rows[it].key }, images.associate { fileKey(it.file) to it.key }, node.indexBrowse)
    }

    /** Audio list of [file]'s directory (using the panel's current sort) + this file's index (used by the music play queue). */
    fun audioSiblings(file: XFile): Pair<List<XFile>, Int> {
        val audios = siblings(file).filter { !it.isDir && OpenFiles.isAudio(it) }
            .takeIf { l -> l.any { it.path == file.path } } ?: listOf(file)
        val idx = audios.indexOfFirst { it.path == file.path }.coerceAtLeast(0)
        return audios to idx
    }

    /** Persistent locations keep their identity; mounted archives/restic get session-only tracks. */
    fun trackFrom(file: XFile): com.twig.app.PlaylistTrack? = when {
        file.scheme == "file" ->
            com.twig.app.PlaylistTrack(
                kind = "local", path = file.path, size = file.size, lastModified = file.lastModified,
                displayName = file.displayName.orEmpty(),
            )
        schemeToConn.containsKey(file.scheme) ->
            com.twig.app.PlaylistTrack(
                kind = "conn", path = file.path, connLabel = schemeToConn[file.scheme]!!.label(),
                size = file.size, lastModified = file.lastModified,
                // ★ Must carry this: the trailing segment of a media server's path is the item id
                // (Emby's are pure numbers), so rebuilding the name from path alone yields "38", "40".
                displayName = file.displayName.orEmpty(),
            )
        // SAF: the document URI itself is a persistent authorization (takePersistableUriPermission),
        // valid across sessions, so it can land on "Now playing" too. ★ The name can only rely on
        // displayName — the URI doesn't carry a filename, and dropping that leaves the list as a
        // row of content://… URIs without even an extension (media3 needs it to identify the container).
        file.scheme == com.twig.app.SafFileSystem.SCHEME ->
            com.twig.app.PlaylistTrack(
                kind = "saf", path = file.path, size = file.size, lastModified = file.lastModified,
                displayName = file.displayName.orEmpty(),
            )
        else -> com.twig.app.PlaylistTrack.fromMounted(file)
    }
}
