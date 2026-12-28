package com.twig.app.ui.pane

import android.app.Application
import com.twig.app.Connections
import com.twig.app.DirectoryViewStore
import com.twig.app.Prefs
import com.twig.app.SortSpec
import com.twig.app.ui.pane.PaneViewModel.Companion.fileKey
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.app.ui.SortRules
import com.twig.app.ui.Thumbs

internal class PaneDirectoryViews(
    private val app: Application,
    private val expandable: (XFile) -> Boolean,
) {
    var sort = SortSpec.load(app)
    private var directoryViews = DirectoryViewStore.load(app)
    private var defaultGridMode = Prefs.thumbsGrid(app)
    private var groupThumbs = Prefs.groupListThumbs(app)
    private var thumbnails = Prefs.thumbs(app)
    // Only opaque directories need stored parent links; ordinary paths compute their own ancestors.
    private val directoryViewParents = HashMap<String, XFile>()

    fun directoryViewParent(dir: XFile): XFile? =
        if (dir.path.startsWith("/")) DirectoryViewStore.pathParent(dir)
        else directoryViewParents[fileKey(dir)]

    fun gridMode(dir: XFile?) =
        DirectoryViewStore.resolve(directoryViews, dir, parentOf = ::directoryViewParent).gridMode ?: defaultGridMode

    fun refresh(): Boolean {
        val nextSort = SortSpec.load(app)
        val nextViews = DirectoryViewStore.load(app)
        val nextGrid = Prefs.thumbsGrid(app)
        val nextGrouping = Prefs.groupListThumbs(app)
        val nextThumbs = Prefs.thumbs(app)
        if (sort == nextSort && directoryViews == nextViews && defaultGridMode == nextGrid &&
            groupThumbs == nextGrouping && thumbnails == nextThumbs) return false
        sort = nextSort
        directoryViews = nextViews
        defaultGridMode = nextGrid
        groupThumbs = nextGrouping
        thumbnails = nextThumbs
        return true
    }

    fun reload() {
        directoryViews = DirectoryViewStore.load(app)
        defaultGridMode = Prefs.thumbsGrid(app)
        groupThumbs = Prefs.groupListThumbs(app)
        thumbnails = Prefs.thumbs(app)
    }

    fun sortList(dir: XFile?, server: XFile?, list: List<XFile>): List<XFile> {
        if (dir != null && (!dir.path.startsWith("/") || dir.path == "/")) list.forEach {
            if (it.isDir && it.scheme == dir.scheme && !it.path.startsWith("/")) {
                directoryViewParents[fileKey(it)] = dir
            }
        }
        if (keepsServerOrder(server)) return list
        return sortFiles(dir, list)
    }

    /** Sort [list] with [dir]'s effective sort and view settings; null uses the defaults. */
    fun sortFiles(dir: XFile?, list: List<XFile>): List<XFile> {
        val view = DirectoryViewStore.resolve(directoryViews, dir, parentOf = ::directoryViewParent)
        val spec = view.sort ?: sort
        val cmp = spec.comparator { file ->
            if (file.scheme == "trash") (FsRegistry.of(file) as? com.twig.app.TrashFileSystem)?.deletedAt(file) ?: 0L
            else file.lastModified
        }
        val grid = view.gridMode ?: defaultGridMode
        val groupMedia = when (grid) {
            0 -> thumbnails && groupThumbs
            1 -> true // Media cells would otherwise be interleaved with full-width rows.
            2 -> groupThumbs
            else -> false
        }
        if (!groupMedia && grid != 2) {
            return SortRules.sorted(list, cmp, null)
        }
        // Grid "All files" mode: archives, like directories, render as full expandable rows;
        // wedged between cells they'd split the grid, so they cluster at the start of the file group;
        // in other modes an archive is a normal row and doesn't deserve its own group.
        val archivesFirst = grid == 2
        return SortRules.sorted(list, cmp) { f ->
            SortRules.groupOf(f.isDir, expandable(f), groupMedia && Thumbs.canThumb(f), archivesFirst, spec.filesFirst)
        }
    }

    /**
     * This directory's order is **decided by the server**, not re-sorted by the user's
     * chosen sort.
     *
     * A media server's "Continue Watching" comes back sorted by most-recently played,
     * its four "Latest" rows by most-recently added, and **a playlist's order is the
     * order the user arranged it in** — that order is the entire reason those
     * directories exist in the first place. Sorting them again by name/size would
     * push a half-watched item to the middle of the list, looking exactly like
     * "Continue Watching isn't updating"; playlists would just be shuffled.
     */
    fun keepsServerOrder(f: XFile?): Boolean {
        if (f == null) return false
        return runCatching {
            com.twig.fs.network.JellyfinFileSystem.keepsServerOrder(f.path) &&
                Connections.ofScheme(f.scheme)?.isMediaServer() == true
        }.getOrDefault(false)
    }
}
