package com.twig.app.ui

import android.app.Application
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.twig.app.index.outermostRoots
import com.twig.app.index.toFile
import com.twig.app.sqlite.SqliteSession
import com.twig.app.ShareSourceFileSystem
import com.twig.app.AndroidDataAccess
import com.twig.app.AppsFileSystem
import com.twig.app.CompareSession
import com.twig.app.CompareStore
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.DirectoryViewStore
import com.twig.app.Favorite
import com.twig.app.FavoritesStore
import com.twig.app.WebsiteStore
import com.twig.app.inSavedItemOrder
import com.twig.app.Format
import com.twig.app.GitFileSystem
import com.twig.app.HistoryEntry
import com.twig.app.HistoryStore
import com.twig.app.OpenFiles
import com.twig.app.XFileGitFs
import com.twig.git.GitRepo
import com.twig.app.Prefs
import com.twig.app.PrivateSpace
import com.twig.app.R
import com.twig.app.SafFileSystem
import com.twig.app.SavedConnection
import com.twig.app.SortSpec
import com.twig.app.StorageVolumes
import com.twig.core.FsException
import com.twig.core.FsRegistry
import com.twig.core.StorageSpaceSource
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import com.twig.fs.archive.ArchiveFileSystem
import com.twig.fs.archive.ArchivePasswordException
import com.twig.fs.archive.Archives
import com.twig.fs.network.DavConfig
import com.twig.fs.network.FtpConfig
import com.twig.fs.network.FtpFileSystem
import com.twig.fs.network.SftpConfig
import com.twig.fs.network.SftpFileSystem
import com.twig.fs.network.WebDavFileSystem
import com.twig.fs.restic.ResticFileSystem
import com.twig.fs.restic.ResticRepo
import com.twig.fs.zstd.NativeZstd
import com.twig.fs.smb.SmbConfig
import com.twig.fs.smb.SmbFileSystem
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Live state for one recursive directory scan (properties card directory fileKey -> this object). */
private class DirScanState(
    var stat: DirStat = DirStat(),
    var scanning: Boolean = true,
    var job: kotlinx.coroutines.Job? = null,
)

/** Live state for one recursive wildcard search (owner directory fileKey -> this object). */
private class SearchState(
    val pattern: String,
    var index: com.twig.app.index.IndexSelection? = null,
    var truncated: Boolean = false,
    var failed: Boolean = false,
    val filter: com.twig.app.index.IndexFilter = com.twig.app.index.IndexFilter(),
    val sizeInput: Pair<String, String>? = null,
    var libraries: Map<String,com.twig.app.index.FileIndexSource> = emptyMap(),
    var scanning: Boolean = true,
    val results: MutableList<XFile> = mutableListOf(),
    var job: kotlinx.coroutines.Job? = null,
) {
    val searchTerms = searchNameTerms(pattern)
    val deletedPaths = SearchDeletedPaths()
}

private class SearchDeletedPaths {
    private val entries = HashSet<Pair<String, String>>()
    private val directories = HashSet<Pair<String, String>>()

    fun add(files: List<XFile>) {
        for (file in files) {
            val key = file.scheme to file.path.trimEnd('/')
            entries.add(key)
            if (file.isDir && !file.isSymbolicLink && file.scheme != SafFileSystem.SCHEME) {
                directories.add(key)
            }
        }
    }

    fun contains(file: XFile): Boolean {
        if (entries.isEmpty()) return false
        val path = file.path.trimEnd('/')
        if (file.scheme to path in entries) return true
        if (directories.isEmpty()) return false
        var slash = path.lastIndexOf('/')
        while (slash >= 0) {
            if (file.scheme to path.substring(0, slash) in directories) return true
            slash = path.lastIndexOf('/', slash - 1)
        }
        return false
    }
}

/**
 * The X-plore-style "whole tree" model: top-level nodes are internal storage / root
 * / LAN / FTP / documents tree (SAF). SMB/FTP servers are tree nodes under their
 * LAN/FTP group (expand to connect); archives are expandable file nodes.
 * We never "enter" directories — everything is expanded/collapsed in place in the
 * same tree.
 *
 * [currentDir] = the most recently clicked directory node, the target for new
 * folder / paste (copy/move); its row is bordered to highlight it.
 */
class PaneViewModel(app: Application) : AndroidViewModel(app) {

    var paneIndex: Int = 0

    private fun rootVisible(id: String) = Prefs.rootItemVisible(getApplication(), paneIndex, id)

    fun refreshRootItems() {
        rebuild()
        if (currentKey != null && state.value.rows.none { it.key == currentKey }) {
            currentKey = null
            currentDir = null
            rebuild()
        }
    }

    // ---- Node types ----

    sealed interface Node {
        val key: String
        val depth: Int
        val reordering: Boolean get() = false
        val sortId: String get() = key.substringAfter(':')
    }

    /** Real file/directory (also including the storage top-level nodes, SAF tree roots, archives). */
    data class FileNode(
        val file: XFile,
        override val depth: Int,
        val expandable: Boolean,
        val expanded: Boolean,
        /** Top-level node display name (e.g. "Internal storage"); null for regular nodes, which use file.name. */
        val label: String? = null,
        /** Capacity text for storage nodes. */
        val capacity: String? = null,
        val loading: Boolean = false,
        /**
         * The same file can appear in two places on the tree — an archive a different
         * App opened with Twig is pinned at the top of the tree ([externalMount]),
         * while its **original row in storage** is also still there. The row key is
         * the only way DiffUtil identifies rows, and two rows with the same key get
         * confused (symptom: one of them expands empty). The external mount subtree
         * carries this prefix as a whole, so it is fully separate from the original
         * location. A storage volume reached below / also gets its own row prefix,
         * while its children retain ordinary keys (only one branch stays open).
         */
        val keyPrefix: String = "",
        val directoryCount: DirectoryCounts.Count? = null,
        /** Effective view of the containing directory; -1 uses the adapter default for virtual rows. */
        val gridMode: Int = -1,
        /** Synthetic children are independent of the directory's visible file count. */
        val hasVirtualChildren: Boolean = false,
        val usage: Usage? = null,
        /** This row itself was opened with the keep-branch gesture. */
        val keptOpen: Boolean = false,
        val indexLibrary: com.twig.app.index.FileIndexSource? = null,
        val indexBrowse: Boolean = false,
        val indexRecords: Boolean = false,
        val indexEntry: com.twig.app.index.IndexBrowserEntry? = null,
        val sourceConnection: SavedConnection? = null,
        val sourceIcon: Int? = null,
        val searchTerms: List<String> = emptyList(),
        override val reordering: Boolean = false,
        val searchGroupKey: String? = null,
    ) : Node {
        override val key: String = keyPrefix + fileKey(file)
        override val sortId: String get() = file.path
    }

    /** A heading for saved items or document trees. */
    data class GroupNode(
        val id: String,
        val label: String,
        val expanded: Boolean,
        val sortable: Boolean = false,
    ) : Node {
        override val depth: Int get() = 0
        override val key: String get() = "g:$id"
    }

    /** Saved server (expanding it connects); [info] holds any supplemental info gained after connecting (e.g. SMB version). */
    data class ServerNode(
        val conn: SavedConnection,
        val expanded: Boolean,
        val connecting: Boolean,
        val info: String? = null,
        override val reordering: Boolean = false,
    ) : Node {
        override val depth: Int get() = 1
        override val key: String get() = "s:${conn.label()}"
    }

    data class WebsiteNode(val site: com.twig.app.Website, override val reordering: Boolean = false) : Node {
        override val depth: Int get() = 1
        override val key: String get() = "website:${site.id}"
    }

    /** Per-group action item, e.g. "Add server…". */
    data class ActionNode(val id: String, val label: String, override val depth: Int = 1, val informational: Boolean = false) : Node {
        override val key: String get() = "a:$id"
    }

    /**
     * Favorite item (expand to connect / unlock on demand and jump straight to that directory).
     * [conn] is the *current* saved config for the connection this favorite lives on
     * (only the conn/restic kinds have one) — display pulls the up-to-date alias /
     * protocol type from it, not from the [Favorite.label] frozen at creation time
     * (renaming a connection updates the favorite accordingly).
     */
    data class FavoriteNode(
        val fav: Favorite,
        val conn: SavedConnection?,
        override val depth: Int,
        val expanded: Boolean,
        val connecting: Boolean,
        override val reordering: Boolean = false,
    ) : Node {
        override val key: String get() = "fav:${fav.id}"
    }

    /**
     * Compare favorite (reference to a directory on each side). Unlike [FavoriteNode],
     * this is not an expandable real directory — tapping it jumps straight to
     * [CompareActivity] for a fresh scan, and the long-press menu is a different one
     * (see `PaneFragment.compareFavMenu`).
     */
    data class CompareNode(
        val session: CompareSession,
        override val depth: Int,
        override val reordering: Boolean = false,
    ) : Node {
        override val key: String get() = "cmp:${session.id}"
    }

    /**
     * Properties card (opened from the long-press menu's "Properties"): pinned
     * directly below the corresponding row, with its left edge aligned to the file
     * icon; one tab per information group, plus a "Hashes" tab for files (computed
     * automatically for local files, requires a tap for network ones).
     * [details] being null means the basic fields are loading; individual sections can
     * keep loading after those fields appear. The ✕ button or selecting the
     * menu item again closes it; folding the owning directory clears it.
     * Directories also get [dirStat]: recursive file/directory count + total size,
     * refreshed as the scan progresses (a spinner shows during [scanning]).
     */
    data class InfoNode(
        val file: XFile,
        override val depth: Int,
        val details: com.twig.app.FileInfo.Details?,
        val tab: Int = 0,
        val hashRows: List<Pair<String, String>>? = null,
        val hashing: Boolean = false,
        val dirStat: DirStat? = null,
        val scanning: Boolean = false,
        val selection: Boolean = false,
        val expandableFile: Boolean = false,
        val sqlite: Boolean = false,
    ) : Node {
        override val key: String get() = if (selection) "info:selection" else "info:${fileKey(file)}"
    }

    /**
     * Virtual directory of recursive wildcard search results, pinned directly under
     * the searched directory's row (independent of whether that directory is itself
     * expanded). Name shows the live match count as "Search results (N)", and the
     * rows fill as scanning progresses — children are plain [FileNode] entries
     * (pinned one level down, reuse the regular copy/delete/properties/expand path).
     * This is not a regular directory: tapping this row collapses and removes the
     * virtual directory from the tree (discarding any results already gathered),
     * and re-runs the search when needed. The long-press menu shows statistics
     * ([matchedFiles] / [matchedDirs] counted separately).
     */
    data class SearchNode(
        val root: XFile,
        override val depth: Int,
        val pattern: String,
        val scanning: Boolean,
        val matchedFiles: Int,
        val matchedDirs: Int,
        val index: com.twig.app.index.IndexSelection? = null,
        val truncated: Boolean = false,
        val failed: Boolean = false,
        val filter: com.twig.app.index.IndexFilter = com.twig.app.index.IndexFilter(),
        val sizeInput: Pair<String, String>? = null,
    ) : Node {
        override val key: String get() = "search:${fileKey(root)}"
    }

    /** A restic backup repository detected inside a directory (needs a password to unlock; once unlocked, children are snapshots). */
    data class ResticNode(
        val repoDir: XFile,
        override val depth: Int,
        val expanded: Boolean,
        val unlocked: Boolean,
        /** Unlocking is in progress (scrypt + reading snapshot list; can take tens of seconds on a remote repo) — row shows a spinner. */
        val connecting: Boolean = false,
    ) : Node {
        override val key: String get() = "restic:${fileKey(repoDir)}"
    }

    data class State(
        val rows: List<Node> = emptyList(),
        val currentDir: XFile? = null,
        /** Most recently selected (clicked expand/collapse) node key, used for the highlight box around the tree and restoring position. */
        val currentKey: String? = null,
        /** Retained across asynchronous refreshes until the UI acknowledges it. */
        val error: String? = null,
        /**
         * Expanding this encrypted archive needs a password (UI uses this to show a
         * password dialog); [error] being non-null at the same time means the
         * previous password was wrong. This is "one-shot" — the next [rebuild] clears it.
         */
        val passwordFor: XFile? = null,
        /**
         * Expanding this row would materialize a nested archive to local cache first
         * (see [archiveTarget]'s needLocal test) and it's either large enough or of
         * unknown size to be worth asking about (see [materializeConfirmNeeded]) — the UI
         * shows a "this needs downloading, continue?" dialog instead of silently
         * expanding. One-shot, same as [passwordFor].
         */
        val confirmMaterialize: XFile? = null,
        /**
         * In the middle of restoring the last position (progressively expanding, the
         * row count keeps changing). The UI uses it to tell "this version of the rows
         * is not the final one", repeatedly anchoring the scroll to the target row
         * during restore, and only stopping when it becomes false.
         */
        val restoring: Boolean = false,
        /** Preferred target row when restoring position (the file last opened); when it doesn't resolve, the UI falls back to [currentKey]. */
        val scrollKey: String? = null,
        val dataAccessFor: XFile? = null,
        val openAsFallback: Pair<XFile, String>? = null,
    )

    // ---- State ----
    //
    // ★ **The threading rule is one thing only: every collection below is written only on the main thread.**
    //
    // The `withContext(io)` blocks are only responsible for "fetching the data";
    // they produce plain-data [Listing] / [Restored] / [RevealPlan] and the main
    // thread's applyListing / applyRestored / applyReveal puts them into the tables.
    // Write new async paths in the same shape — never modify any of the tables below
    // inside an IO block.
    //
    // Why this rule: restoring position, connecting to servers, and detecting
    // git/restic repos used to modify these tables directly on IO, while
    // refresh()/refreshLocal()/toggleFile() can run as **independent concurrent
    // coroutines**. Two IO threads modifying the same table at the same time would,
    // in the best case, drop updates; in the worst case, read a half-modified state
    // (children has a new list, keyFile is still behind). After moving the writes to
    // a single thread, every rebuild() sees a consistent snapshot, and the
    // concurrent containers are just belt-and-braces rather than the only line of
    // defense.
    //
    // We still keep the concurrent containers below because **reads** are still
    // cross-thread (the IO side reads children/gitInfo to decide "do I need to
    // re-list", see planReveal) — keeping them is less hassle than going back to
    // bare HashMap.
    //
    // Exceptions: serverScheme / schemeToConn / serverInfo / resticScheme /
    // schemeToRestic are written by schemeForConn / schemeForRestic on IO. They
    // are **caches of a deterministic function** (the scheme is computed by
    // Connections.schemeOf(conn)), concurrent writes write the same value and are
    // idempotent; and connSchemeBlocking is a public entry point PaneFragment calls
    // directly on IO, so moving it back to the main thread would mean changing the
    // public contract, which isn't worth it.

    // ---- (1) Cross-thread ----

    /** Order matters ([expandedDescriptors] stores the restore order by it), so it's a synchronized LinkedHashSet.
     *  Single-element add/remove/contains are directly safe; **iteration / removeAll{} must synchronize on expanded yourself**. */
    private val expanded: MutableSet<String> =
        java.util.Collections.synchronizedSet(LinkedHashSet())
    private val children = ConcurrentHashMap<String, List<XFile>>()
    /** Expandable-node key -> the XFile needed to re-list it (server's root for servers). */
    private val keyFile = ConcurrentHashMap<String, XFile>()
    /** Server key -> registered scheme (marker that we're connected). */
    private val serverScheme = ConcurrentHashMap<String, String>()
    /** Supplemental info gathered after connecting (label -> e.g. "SMB3"). */
    private val serverInfo = ConcurrentHashMap<String, String>()
    /** Directory detected as a git repo (dirKey -> registered virtual fs scheme + display name). */
    private val gitInfo = ConcurrentHashMap<String, Pair<String, String>>()
    /** Reverse lookup (let "Last position" recover the host directory from a git scheme). */
    private val schemeToGitHost = ConcurrentHashMap<String, XFile>()
    /**
     * "Cheap" git schemes (local direct read / remote SSH runs the git command):
     * status()/log() themselves don't cache, they read the live state on every call;
     * the root nodes for these always force a fresh pull on every expand and don't
     * use the [children] cache. SMB/WebDAV etc. without a git command fall back to
     * [XFileGitFs] parsing the .git objects, which makes every file fetch costly,
     * so they don't qualify — keep the cache and rely on the manual "Refresh" menu
     * item for updates.
     */
    private val cheapGitSchemes: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Directory keys identified as a restic repository. */
    private val resticRepos: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** restic node key -> registered restic scheme (unlocked). */
    private val resticScheme = ConcurrentHashMap<String, String>()
    /** Reverse lookup (let "Favorites" recover the source from a dynamic scheme). */
    private val schemeToConn = ConcurrentHashMap<String, SavedConnection>()
    private val schemeToRestic = ConcurrentHashMap<String, XFile>()

    // ---- (2) Main-thread-only ----

    /**
     * Branches the user opened **from the row's icon** (see [toggleKeepingOpen]).
     *
     * The icon is the "keep this branch" gesture: the accordion folds every other
     * branch away when a new node is expanded, but a branch opened this way survives
     * that — expanding another node must not fold it away. It only goes away when the
     * user collapses that node or an ancestor (icon or row), or clears the tree.
     *
     * Only consulted in accordion mode (see [allowMultipleExpandedNodes]); with
     * multiple branches allowed, nothing folds in the first place.
     */
    // Freeze the clicked occurrence's ancestors: aliases share file keys, but have different parents.
    private val keptOpen = HashMap<String, Set<String>>()

    // Remember rendered parent links even while rows are hidden, including virtual/opaque paths.
    private val expansionParents = HashMap<String, String>()

    /** Archive handed in by an external App, pinned at the top of the tree temporarily (see [mountExternal]); only one at a time. */
    private var externalMount: XFile? = null
    private var mountedSqliteParent: Pair<XFile, XFile>? = null

    /** Row label for [externalMount]; a located directory names itself by its full path, an archive by its file name. */
    private var externalLabel: String? = null

    /**
     * What the tree looked like before the terminal mounted a directory on top of it. The mount is
     * meant to be **temporary** — you came from the terminal to look at one directory and you go
     * back to the terminal — so leaving it behind, along with a current directory that points into
     * it, would quietly change what the next paste targets.
     */
    private class MountSnapshot(val mount: XFile?, val label: String?, val dir: XFile?, val key: String?)

    private var locateRestore: MountSnapshot? = null
    private var pinnedRestore: MountSnapshot? = null
    private var pinnedExpanded: Set<String> = emptySet()
    private class PendingPin(val key: String, val restore: MountSnapshot, val firstPin: Boolean) {
        var job: Job? = null
    }
    private var pendingPin: PendingPin? = null
    private val connecting = HashSet<String>()
    /** Node key currently asynchronously loading children (used to show the loading spinner). */
    private val loadingKeys = HashSet<String>()
    /** Visible row showing progress while a recent location is connected and listed. */
    private var revealLoadingKey: String? = null
    private var revealingPath = false
    private var revealSequence = 0

    /**
     * Key of the row "claimed" by the current tap (see [claimExpand] / [stillExpanding]).
     *
     * Expansion is asynchronous and the final step is the row's own [accordionExpand] —
     * and the accordion only keeps one chain open. So when you **tap open a slow
     * directory, get tired of waiting and tap open another**, the first one's
     * completion collapses the second one instead (the user sees "the directory I
     * just opened closed itself, and what popped up is the one from before"). The
     * default rule is **the later tap wins**: each tap calls [claimExpand] to claim, and
     * when an in-flight completion lands and sees it's no longer the one, it only
     * caches the children (instant expand next time), without expanding, without
     * changing the current directory, and without surfacing any error.
     *
     * We don't cancel that coroutine: `listChildren` is blocking IO and cancel
     * can't interrupt it; meanwhile `runCatching` catches `CancellationException`
     * too and would surface it to the user as a "listing failed" error — the user
     * gave up on it themselves, but they would get an error toast anyway. (Since
     * `mine` ends up false for an abandoned key, that failure branch never actually
     * calls [emitFailure] regardless of what — or whether — it throws.)
     *
     * One case *can* stop early: materializing a nested archive to the local cache
     * (see [localArchive]) is our own streaming copy loop, not one opaque blocking
     * call, so it polls [abandoned] between chunks and aborts instead of downloading
     * an abandoned huge archive to completion in the background after the row that
     * asked for it has already collapsed or been superseded.
     */
    // In multiple-branch mode, other visible, non-abandoned requests may also land;
    // pendingExpand still tracks the latest tap for accordion mode and navigation.
    private var pendingExpand: String? = null

    /**
     * Rows whose request has been abandoned but is **still in flight** (see [claimExpand]).
     *
     * Since the request can't be cancelled, it still sits in [loadingKeys] /
     * [connecting] — those tables' semantics are now "is anything in flight", and
     * **the spinner and "Connecting..." label are decided via this table as
     * well**: the user no longer cares about them, and keeping the spinner turning
     * / the "Connecting..." label visible would make them think the UI is stuck
     * (most visible on slow-to-connect sources like SFTP).
     *
     * Conversely, the in-flight status is still useful: if the user taps that row
     * back before the completion lands, just re-claim and put the spinner back —
     * **don't re-issue the request** (see the `-> Unit` branch inside `toggleFile`/
     * `toggleServer`).
     *
     * ★ Backed by a concurrent set (not a plain `HashSet`) even though it's written
     * from the main thread: [localArchive]'s copy loop reads it from the IO thread to
     * bail out of materializing an abandoned nested archive early (see there) — the
     * one case where the in-flight work *can* cooperatively stop instead of running
     * to completion in the background.
     */
    private val abandoned: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Apk default: a tap installs it directly, not expand it as an archive; once the user picks "Open as archive" we record it here and only from that node onward is browsing the archive contents allowed. */
    private val forcedArchive = HashSet<String>()
    private val forcedArchiveSchemes = ConcurrentHashMap<String, String>()
    private val pendingArchiveFallback = HashMap<String, String>()
    private val forcedSqlite = HashSet<String>()
    private val pendingSqliteFallback = HashSet<String>()
    private val pendingSqliteSql = HashMap<String, String>()
    private val pendingSqliteSearch = HashMap<String, Pair<String, String?>>()
    private val sqliteTreeState = lazy { SqliteTree(getApplication(), viewModelScope, { io }, ::rebuild) }
    private val sqliteTree by sqliteTreeState

    fun isSqlite(file: XFile, key: String = fileKey(file)): Boolean =
        key in forcedSqlite || (!forcedArchiveSchemes.containsKey(fileKey(file)) &&
            SqliteSession.recognizes(file))

    fun sqliteCommand(node: SqliteNode, command: SqliteCommand) {
        if (command == SqliteCommand.TOGGLE) closeAllInfo()
        currentKey = node.tableKey
        sqliteTree.command(node, command)
    }

    fun sqlitePage(node: SqliteDataNode, offset: Int) = sqliteTree.page(node.owner, node.state.table.name, offset, node.state.query, node.state.execution)
    suspend fun sqliteFilterOptions(node: SqliteDataNode, column: Int) = sqliteTree.filterOptions(node, column)
    fun sqliteFilter(node: SqliteDataNode, column: Int, values: List<com.twig.app.sqlite.SqliteCell>,
        condition: com.twig.app.sqlite.SqliteCondition? = null) = sqliteTree.filter(node, column, values, condition)
    fun sqliteSort(node: SqliteDataNode, column: Int) = sqliteTree.sort(node, column)
    internal fun canInsertSqliteRow(node: SqliteNode) = sqliteTree.canInsertRow(node)
    internal suspend fun sqliteNewRowEditor(node: SqliteNode) = sqliteTree.newRowEditor(node)
    internal suspend fun sqliteRowEditor(node: SqliteDataNode, row: Int) = sqliteTree.rowEditor(node, row)
    suspend fun sqliteCell(node: SqliteDataNode, row: Int, column: Int) = sqliteTree.cell(node, row, column)
    fun sqliteBlobReader(node: SqliteDataNode, row: Int, column: Int, size: Long) =
        sqliteTree.blobReader(node, row, column, size)

    fun sqliteCsvWriter(node: SqliteNode, columns: Set<String>) = sqliteTree.csvWriter(node, columns)

    internal fun hasSqliteVirtualSelection(): Boolean {
        val state = state.value
        return when (state.rows.firstOrNull { it.key == state.currentKey }) {
            is SqliteNode, is SqliteSearchNode, is SqliteQueryNode -> true
            else -> false
        }
    }

    /** Resolve SQLite rows for address-bar display without changing the current directory. */
    internal fun sqlitePathTarget(state: State = this.state.value): FileNode? {
        return when (val selected = state.rows.firstOrNull { it.key == state.currentKey }) {
            is FileNode -> selected.takeIf { isSqlite(it.file, it.key) }
            is SqliteNode -> sqliteOwnerRow(state.rows, selected.owner)
            is SqliteSearchNode -> sqliteOwnerRow(state.rows, selected.owner)
            is SqliteQueryNode -> sqliteOwnerRow(state.rows, selected.owner)
            else -> null
        }
    }

    private fun sqliteOwnerRow(rows: List<Node>, key: String): FileNode? =
        rows.firstOrNull { it.key == key } as? FileNode

    fun sqliteSearchTarget(): FileNode? = sqlitePathTarget()?.takeIf { sqliteTree.canSearch(it.key) }

    fun startSqliteSql(node: FileNode, sql: String) {
        if (sql.isBlank()) return
        pendingSqliteSearch.remove(node.key)
        if (node.key !in expanded) {
            pendingSqliteSql[node.key] = sql
            toggleSqlite(node)
        } else sqliteTree.execute(node.key, sql)
        if (node.key in expanded) currentKey = "${node.key}/sqlite-query"
        rebuild()
    }

    internal suspend fun executeSqliteWrite(node: FileNode, sql: String): Int {
        val count = sqliteTree.executeWrite(node.key, node.file, sql)
        if (currentKey?.let { it == "${node.key}/sqlite-query" || it.startsWith("${node.key}/query:") } == true) {
            currentKey = node.key
            rebuild()
        }
        return count
    }

    fun closeSqliteQuery(node: SqliteQueryNode) {
        sqliteTree.closeQuery(node.owner, node.id)
        if (currentKey == node.key || currentKey?.startsWith("${node.owner}/query:") == true) currentKey = node.owner
        rebuild()
    }

    fun startSqliteSearch(node: FileNode, query: String, table: String? = null) {
        if (query.isEmpty()) return
        pendingSqliteSql.remove(node.key)
        if (node.key !in expanded) {
            pendingSqliteSearch[node.key] = query to table
            toggleSqlite(node)
        } else sqliteTree.search(node.key, query, table)
        if (node.key in expanded) currentKey = "${node.key}/sqlite-search"
        rebuild()
    }

    fun closeSqliteSearch(node: SqliteSearchNode) {
        sqliteTree.closeSearch(node.owner)
        if (currentKey == node.key || currentKey?.startsWith("${node.owner}/search:") == true) currentKey = node.owner
        rebuild()
    }

    fun openAsSqlite(node: FileNode, offerExternalFallback: Boolean = true) {
        if (node.reordering || loadingKeys.contains(node.key)) return
        if (collapseBranch(node.key)) {
            sqliteTree.close(node.key)
            leaveArchiveTarget(node)
        }
        forcedSqlite.add(node.key)
        if (offerExternalFallback) pendingSqliteFallback.add(node.key)
        else pendingSqliteFallback.remove(node.key)
        toggleFile(node.copy(expandable = true))
    }

    private fun toggleSqlite(node: FileNode) {
        closeAllInfo()
        val key = node.key
        currentKey = key
        claimExpand(key)
        if (collapseBranch(key)) {
            sqliteTree.close(key)
        } else {
            if (key !in confirmedMaterialize && node.file.scheme != "file" &&
                (node.file.size <= 0 || node.file.size >= materializeConfirmBytes)) {
                _state.value = _state.value.copy(confirmMaterialize = node.file)
                return
            }
            accordionExpand(key)
            val fallback = if (pendingSqliteFallback.remove(key)) {
                { requestOpenAsFallback(node.file, SqliteSession.MIME_TYPE) }
            } else null
            val parent = parentRow(node.file)?.let { mountRoots[it.first] ?: it.second }
                ?: mountedSqliteParent?.takeIf { key.startsWith(EXTERNAL_KEY_PREFIX) && fileKey(it.first) == fileKey(node.file) }?.second
            sqliteTree.open(key, node.file, parent, onOpenFailure = fallback)
            pendingSqliteSearch.remove(key)?.let { (query, table) -> sqliteTree.search(key, query, table) }
            pendingSqliteSql.remove(key)?.let { sqliteTree.execute(key, it) }
        }
        rebuild()
    }
    /** Row keys the user already said "yes, download it" to (see [State.confirmMaterialize]) — don't ask again for the same row this session. */
    private val confirmedMaterialize = HashSet<String>()
    /** File key (fileKey) for which the properties card is open; the card content is cached and dropped when closed/folded. */
    private val infoOpen = LinkedHashSet<String>()
    private data class SelectionInfo(val anchor: String, val targets: List<XFile>, val scan: DirScanState)
    private var selectionInfo: SelectionInfo? = null
    private val infoCache = HashMap<String, com.twig.app.FileInfo.Details>()
    private val infoLoads = HashMap<String, kotlinx.coroutines.Job>()
    /** Currently selected tab on the card, already-computed hashes, keys currently computing. */
    private val infoTab = HashMap<String, Int>()
    private val requestedInfoTab = HashMap<String, Int>()
    private val hashCache = HashMap<String, List<Pair<String, String>>>()
    private val hashing = HashSet<String>()
    /** Recursive stats for a directory properties card: directory fileKey -> live state (the card closing/folding cancels — see [rebuild]). */
    private val dirScan = HashMap<String, DirScanState>()
    /** Recursive wildcard search: searched directory fileKey -> live state. See [SearchNode]. */
    private val searchState = HashMap<String, SearchState>()
    /** Directory keys that have already had their auxiliary rows (properties card / search results) attached in this rebuild, to avoid duplicates when one directory appears in two places. */
    private val attachedKeys = HashSet<String>()
    private val storageShortcutKeys = HashSet<String>()

    val selection = PaneSelection()

    var currentDir: XFile? = null
    /** Most recently selected node key (any type: directory / server / group / favorite / restic). */
    private var currentKey: String? = null
        private set

    // ---- Intermediate state for restoring the last position ----
    private var restoring = false
    /** Preferred target row to scroll to ("Go to containing folder" wants to land on that file); null means locate by current directory. */
    private var scrollKey: String? = null
    /** Current directory descriptor not yet resolved to an XFile: network locations need the corresponding server to connect first (serverScheme built) before they can be resolved. */
    private var pendingCurrentDesc: String? = null

    /**
     * Dispatcher for blocking IO. **Only exists for testability** — in production this
     * is always [Dispatchers.IO].
     *
     * Tests swap it for a controlled dispatcher so `advanceUntilIdle()` can reach
     * those `withContext` blocks; otherwise they'd run on a real thread pool that
     * virtual time cannot govern, the test would keep asserting before the IO is
     * done, and the test would be flaky.
     *
     * Made it a writable field rather than a constructor parameter: `by viewModels()`
     * goes through `AndroidViewModelFactory`, which reflectively looks for the
     * `(Application)` constructor; adding a parameter means relying on
     * `@JvmOverloads` to catch it — if that doesn't catch it, it explodes at
     * **runtime**, and a test that just `new`s the VM would never catch it.
     * This hatchback is only for tests; don't touch it from production code.
     */
    @androidx.annotation.VisibleForTesting
    internal var io: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO

    private var sort = SortSpec.load(getApplication())
    private var directoryViews = DirectoryViewStore.load(getApplication())
    private var defaultGridMode = Prefs.thumbsGrid(getApplication())
    // Only opaque directories need stored parent links; ordinary paths compute their own ancestors.
    private val directoryViewParents = HashMap<String, XFile>()

    fun directoryViewParent(dir: XFile): XFile? =
        if (dir.path.startsWith("/")) DirectoryViewStore.pathParent(dir)
        else directoryViewParents[fileKey(dir)]

    /** Scan totals belong to this pane's visible branch, never to saved sort preferences. */
    data class Usage(val bytes: Long, val fraction: Float)
    private data class UsageBranch(
        val anchor: String,
        val ancestors: Set<String>,
        val entries: MutableMap<String, Usage>,
    )
    private val usageBranches = ArrayList<UsageBranch>()

    internal fun retainUsage(analysis: UsageAnalysis, root: TreemapEntry, page: TreemapEntry? = null) {
        if (analysis.library != null) return
        fun matches(row: Node): Boolean {
            val file = when (row) {
                is FileNode -> row.file.takeUnless { row.indexBrowse }
                else -> mountRoots[row.key] ?: keyFile[row.key]
            }
            return file != null && analysis.isRoot(file)
        }
        val visible = state.value.rows
        val anchor = visible.firstOrNull { it.key == currentKey && matches(it) }
            ?: visible.firstOrNull(::matches) ?: return
        val prefix = (anchor as? FileNode)?.keyPrefix.orEmpty()
        val existing = usageBranches.firstOrNull { it.anchor == anchor.key }
        val entries = if (page != null && existing != null) existing.entries else
            object : LinkedHashMap<String, Usage>(256, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Usage>?) = size > 8192
            }
        val updated = HashSet<String>()
        val layer = page ?: root
        val pending = ArrayDeque<Pair<TreemapEntry, String>>().apply {
            add(layer to if (layer === root) anchor.key else prefix + fileKey(layer.file))
        }
        while (pending.isNotEmpty()) {
            val (entry, key) = pending.removeLast()
            if (entry.aggregated > 0) continue
            updated += key
            entries[key] = Usage(entry.size, analysis.fraction(entry.file, entry.size))
            entry.children?.forEach { pending.add(it to (prefix + fileKey(it.file))) }
        }
        // New pages extend this analysis, retaining its original denominator and siblings.
        entries[anchor.key] = Usage(analysis.totalBytes, 0f)
        usageBranches.forEach { branch -> if (branch !== existing) branch.entries.keys.removeAll(updated) }
        usageBranches.removeAll { it.anchor == anchor.key || it.entries.isEmpty() }
        usageBranches.add(UsageBranch(anchor.key, ancestorKeysOf(anchor.key), entries))
        rebuild()
    }

    private fun usageOf(key: String): Usage? =
        usageBranches.firstNotNullOfOrNull { it.entries[key] }

    private fun pruneUsage() {
        if (usageBranches.isEmpty()) return
        val collapsed = state.value.rows.filter { row ->
            when (row) {
                is FileNode -> row.expanded
                is GroupNode -> row.expanded
                is FavoriteNode -> row.expanded
                is ServerNode -> row.expanded
                else -> false
            } && row.key !in expanded
        }.mapTo(HashSet()) { it.key }
        if (collapsed.isEmpty()) return
        usageBranches.removeAll { branch ->
            branch.anchor in collapsed || branch.ancestors.any { it in collapsed }
        }
    }

    /** Whether to show hidden files; refreshed at the top of every [rebuild]. */
    private var showHidden = Prefs.showHidden(getApplication())

    /** Children are written already in the current sort order; virtual nodes (servers, favorites, ...) are unaffected. */
    private fun putChildren(key: String, list: List<XFile>) {
        selectParentOfRemovedNode(key, list)
        children[key] = sortList(key, list)
        rememberCounts(key, list)
    }

    /** A successful listing can prove the selected row (or its ancestor) was removed. */
    private fun selectParentOfRemovedNode(parentKey: String, fresh: List<XFile>): Boolean {
        val selectedKey = currentKey ?: return false
        val ancestors = ancestorKeysOf(selectedKey)
        if (parentKey !in ancestors) return false
        val cached = children[parentKey] ?: return false
        val present = fresh.mapTo(HashSet()) { Triple(it.scheme, it.path, it.isDir) }
        val removed = cached.filter { Triple(it.scheme, it.path, it.isDir) !in present }
        if (removed.isEmpty()) return false
        val branch = ancestors + selectedKey
        val affected = state.value.rows.any { row -> row is FileNode && row.key in branch &&
            removed.any { it.scheme == row.file.scheme && it.path == row.file.path } }
        if (!affected) return false
        // Use the actual tree parent: favorite/server roots and opaque SAF paths
        // cannot be reconstructed by trimming a filesystem path.
        currentKey = parentKey
        currentDir = mountRoots[parentKey] ?: keyFile[parentKey]?.takeIf { it.isDir }
        scrollKey = null
        return true
    }

    private fun rememberCounts(key: String, list: List<XFile>) {
        keyFile[key]?.let { file ->
            DirectoryCounts.remember(file, list)
        }
    }

    /** Change the sort: re-sort all cached children and rebuild. */
    fun setSort(spec: SortSpec) {
        sort = spec
        resortAll()
    }

    fun refreshSortAndView() {
        val nextSort = SortSpec.load(getApplication())
        val nextViews = DirectoryViewStore.load(getApplication())
        val nextGrid = Prefs.thumbsGrid(getApplication())
        if (sort == nextSort && directoryViews == nextViews && defaultGridMode == nextGrid) return
        sort = nextSort
        directoryViews = nextViews
        defaultGridMode = nextGrid
        resortCached()
    }

    private var trashPresenceLoaded = false
    private var trashRefresh: kotlinx.coroutines.Job? = null
    private var trashRelistPending = false
    private val trashRoot = XFile("trash", "/", isDir = true, canWrite = false)
    private val trashRootKey = fileKey(trashRoot)

    internal fun refreshTrashOnResume(sibling: PaneViewModel? = null) {
        if (!Prefs.trashEnabled(getApplication())) return
        if (sibling == null) {
            refreshTrashRoot()
            return
        }
        val listing = viewModelScope.async(io) { readTrashRoot() }
        refreshTrashRoot(load = { listing.await() })
        sibling.refreshTrashRoot(load = { listing.await() })
    }

    private fun readTrashRoot(): Listing? = runCatching { listChildren(trashRoot) }.getOrNull()

    /** Probe even a hidden/collapsed root so a new deletion can make it visible again. */
    private fun refreshTrashRoot(
        relistExpanded: Boolean = false,
        load: suspend () -> Listing? = { withContext(io) { readTrashRoot() } },
    ) {
        if (!Prefs.trashEnabled(getApplication())) return
        trashRelistPending = trashRelistPending || relistExpanded
        trashRefresh?.cancel()
        trashRefresh = viewModelScope.launch {
            val listing = load() ?: return@launch
            if (!Prefs.trashEnabled(getApplication())) return@launch
            val relist = trashRelistPending
            val targets = if (relist) _state.value.rows.filterIsInstance<FileNode>().filter {
                it.file.scheme == "trash" && it.key != trashRootKey && it.key in expanded
            } else emptyList()
            val fresh = if (targets.isEmpty()) emptyList() else withContext(io) {
                targets.mapNotNull { row ->
                    ensureActive()
                    runCatching { row.key to listChildren(row.file, row.key) }.getOrNull()
                }
            }
            if (!Prefs.trashEnabled(getApplication())) return@launch
            val wasVisible = showsTrashRoot()
            val previous = children[trashRootKey]
            val previousNotices = trashNotices
            val previousSelection = currentKey
            trashRelistPending = false
            trashPresenceLoaded = true
            if (relist) {
                children.keys.filter { it.startsWith("f:trash:") && it != trashRootKey && it !in expanded }
                    .forEach { children.remove(it) }
            }
            putTrashListing(trashRootKey, listing)
            var nestedChanged = false
            for ((key, childrenListing) in fresh) {
                if (key !in expanded) continue
                val cached = children[key]
                putTrashListing(key, childrenListing)
                if (cached != children[key]) nestedChanged = true
            }
            if (!showsTrashRoot()) {
                synchronized(expanded) { expanded.removeAll { it.startsWith("f:trash:") } }
                if (currentDir?.scheme == "trash") { currentDir = null; currentKey = null }
            }
            if (nestedChanged || wasVisible != showsTrashRoot() || previousSelection != currentKey ||
                (trashRootKey in expanded && (previous != children[trashRootKey] || previousNotices != trashNotices))) {
                rebuild()
            }
        }
    }

    private fun putTrashListing(key: String, listing: Listing) {
        val cached = children[key]
        putListing(key, listing)
        if (cached.isNullOrEmpty() || cached == children[key]) return
        val present = listing.children.mapTo(HashSet()) { it.path }
        for (removed in cached) {
            if (!removed.isDir || removed.path in present) continue
            val removedKey = fileKey(removed)
            clearExpansionBelow(removedKey)
            children.keys.filter { it == removedKey || it.startsWith(removedKey.trimEnd('/') + "/") }
                .forEach { children.remove(it) }
        }
    }

    private fun showsTrashRoot(): Boolean =
        !trashPresenceLoaded || children[trashRootKey]?.isNotEmpty() != false || trashNotices.isNotEmpty()

    fun refreshTrash() = refreshTrashRoot(relistExpanded = true)

    /** Re-sort cached children after display settings change. */
    fun resortAll() {
        directoryViews = DirectoryViewStore.load(getApplication())
        defaultGridMode = Prefs.thumbsGrid(getApplication())
        resortCached()
    }

    private fun resortCached() {
        // children may be modified concurrently from IO threads; pull, null-check, then write back — no !!
        for (k in children.keys.toList()) children[k]?.let { children[k] = sortList(k, it) }
        for (k in indexChildren.keys.toList()) indexChildren[k]?.let { indexChildren[k] = sortIndexRows(k, it) }
        rebuild()
    }

    /**
     * Files that can produce a thumbnail are grouped right after directories, with
     * the tree list and the grid treated alike — when thumbnails are on, image and
     * text rows mixed together are hard to scan; grouping them feels more like a
     * gallery. In grid mode this grouping still happens even with thumbnails off
     * (cells show large icons then), otherwise cells and full-width rows mixed
     * together would be even messier. When both are off (tree list + no thumbnails)
     * we keep the original sort, matching the long-standing behavior. Compact list
     * always keeps that sort and uses icon-sized thumbnails.
     */
    private fun sortList(key: String, list: List<XFile>): List<XFile> {
        val dir = mountRoots[key] ?: keyFile[key]
        if (dir != null && (!dir.path.startsWith("/") || dir.path == "/")) list.forEach {
            if (it.isDir && it.scheme == dir.scheme && !it.path.startsWith("/")) {
                directoryViewParents[fileKey(it)] = dir
            }
        }
        if (keepsServerOrder(key)) return list
        val app = getApplication<Application>()
        val view = DirectoryViewStore.resolve(directoryViews, dir, parentOf = ::directoryViewParent)
        val spec = view.sort ?: sort
        val cmp = spec.comparator { file ->
            if (file.scheme == "trash") (FsRegistry.of(file) as? com.twig.app.TrashFileSystem)?.deletedAt(file) ?: 0L
            else file.lastModified
        }
        val grid = view.gridMode ?: defaultGridMode
        // Compact rows preserve the selected sort even with thumbnails enabled.
        if (grid == 3 || (!Prefs.thumbs(app) && grid == 0)) return SortRules.sorted(list, cmp, null)
        // Grid "All files" mode: archives, like directories, render as full expandable rows;
        // wedged between cells they'd split the grid, so they cluster at the start of the file group;
        // in other modes an archive is a normal row and doesn't deserve its own group.
        val archivesFirst = grid == 2
        return SortRules.sorted(list, cmp) { f ->
            SortRules.groupOf(f.isDir, expandableArchive(f) || isSqlite(f), Thumbs.canThumb(f), archivesFirst, spec.filesFirst)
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
    private fun keepsServerOrder(key: String): Boolean {
        val f = keyFile[key] ?: return false
        return runCatching {
            com.twig.fs.network.JellyfinFileSystem.keepsServerOrder(f.path) &&
                Connections.ofScheme(f.scheme)?.isMediaServer() == true
        }.getOrDefault(false)
    }

    /**
     * Hidden files (names starting with '.') are filtered by preference. Filtering
     * happens only at **render** time — the [children] cache always holds the full
     * set — so flipping the switch back on doesn't require re-listing, which saves
     * a network round-trip on remote sources.
     */
    private fun visible(list: List<XFile>?): List<XFile> {
        val l = list ?: return emptyList()
        return if (showHidden) l else l.filter { it.scheme == "trash" || !it.name.startsWith(".") }
    }

    /**
     * Whether an archive renders as an expandable full row (same judgment as in [addFile]).
     * Apks and apk bundles are not expanded by default (a tap goes to install), unless the user
     * manually picked "Open as archive".
     */
    internal fun expandableArchive(f: XFile, key: String = fileKey(f)): Boolean =
        !f.isDir && f.scheme != "trash" && archiveSchemeFor(f) != null &&
            (!OpenFiles.isInstallable(f) || forcedArchive.contains(key))

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /**
     * First assembly. When [descriptors] is non-empty, restore the previous expansions
     * (local directory + network location + groups/servers, with the network ones
     * reconnecting via the saved connections). With no saved expansions, open internal
     * storage when remembering locations, or just the non-empty Favorites group otherwise.
     * [currentDesc] restores the current directory.
     */
    fun bootstrap(descriptors: List<String> = emptyList(), currentDesc: String? = null) {
        if (_state.value.rows.isNotEmpty()) return
        if (descriptors.isEmpty()) {
            if (!Prefs.rememberLocation(getApplication())) {
                if (FavoritesStore.all(getApplication()).isNotEmpty()) expanded.add("g:fav")
                rebuild()
                return
            }
            rebuild()
            (state.value.rows.firstOrNull { it is FileNode && (it as FileNode).label != null } as? FileNode)
                ?.let { toggleFile(it) }
            return
        }
        val parsed = descriptors.sortedBy { it }.map { it.split('\t') }
        // Expand groups first (to build the tree structure); pure in-memory, no IO needed.
        parsed.filter { it.getOrNull(0) == "group" }.forEach { expanded.add("g:${it[1]}") }
        // Mark servers/local directories as "loading" before rendering the first
        // skeleton: every root node is visible immediately, and locations that
        // aren't connected/listed yet show a spinner instead of leaving the whole
        // tree blank until restore completes.
        // Network directories ("conn") sit under the server row, and that row's
        // spinner covers them, so they don't need their own pre-mark.
        for (p in parsed) when (p.getOrNull(0)) {
            "server" -> if (connFor(p[1]) != null) connecting.add("s:${p[1]}")
            "file", "nestedfile" -> loadingKeys.add(TreeKeys.keyOfDescriptor(p.joinToString("\t"), ::sessionSchemeOf)!!)
            "apps" -> loadingKeys.add(fileKey(XFile(AppsFileSystem.SCHEME, p[1], isDir = true)))
            "fav" -> if (FavoritesStore.contains(getApplication(), p[1])) connecting.add("fav:${p[1]}")
        }
        restoring = true
        pendingCurrentDesc = currentDesc
        resolvePending() // Local positions resolve immediately; network ones retry inside the loop once the server is up.
        rebuild()
        viewModelScope.launch {
            // Start independent local reads together. Fetch network locations in the
            // original order because they share connection and listing state.
            val locations = parsed.withIndex().filter { it.value[0] != "group" }
            val localReads = locations.filter { it.value[0] in LOCAL_DESCRIPTORS }
                .associate { (index, p) -> index to async(io) { fetchRestored(p) } }
            try {
                for ((index, p) in locations) {
                    if (!restoring) return@launch
                    val localRead = localReads[index]
                    val fetched = if (localRead != null) localRead.await()
                        else withContext(io) { fetchRestored(p) }
                    if (!restoring) return@launch // A collapse-all action abandoned this restoration.
                    fetched?.let {
                        if (p[0] == "apps" && !it.file.isDir) forcedArchive.add(it.key)
                        applyRestored(it)
                    }
                    when (p[0]) {
                        "server" -> connecting.remove("s:${p[1]}")
                        "file", "nestedfile" -> loadingKeys.remove(TreeKeys.keyOfDescriptor(p.joinToString("\t"), ::sessionSchemeOf)!!)
                        "apps" -> loadingKeys.remove(fileKey(XFile(AppsFileSystem.SCHEME, p[1], isDir = true)))
                        "fav" -> connecting.remove("fav:${p[1]}")
                        else -> Unit
                    }
                    resolvePending()
                    scheduleRebuild()
                }
            } finally {
                // Abandoned restoration: the fetches that are still running are of no use.
                localReads.values.forEach { it.cancel() }
            }
            upgradeContainerKey()
            restoring = false
            refreshRootItems() // Final rows also discard a location whose source was hidden during restoration.
        }
    }

    /** Descriptors that point at a local directory: they can be listed side by side. */
    private val LOCAL_DESCRIPTORS = setOf("file", "nestedfile", "apps")

    /**
     * One restore location, read on IO. The table writes happen on the main thread — see the
     * class header comment for the threading rule.
     */
    private fun fetchRestored(p: List<String>): Restored? = runCatching {
        when (p[0]) {
            "server" -> fetchServer(p[1])
            "file", "nestedfile" -> fetchDir(
                XFile("file", p[1], isDir = true),
                TreeKeys.keyOfDescriptor(p.joinToString("\t"), ::sessionSchemeOf)!!,
            )
            // A saved app entry can be an APK explicitly opened as an archive.
            "apps" -> FsRegistry.of(AppsFileSystem.SCHEME).stat(p[1])?.let { fetchDir(it) }
            "conn" -> connFor(p[1])?.let { fetchDir(XFile(schemeForConn(it), p[2], isDir = true)) }
            "fav" -> fetchFavoriteById(p[1])
            else -> null
        }
    }.getOrNull()

    /**
     * Rebuild the rows, at most once per frame.
     *
     * ★ Restoring a saved tree applied one location after another, and every rebuild walks
     * the whole tree and re-diffs the whole list, so a tree with many expanded locations
     * paid for that once per location. The locations now arrive together (they are fetched
     * concurrently), and one rebuild per frame is enough to show them.
     */
    private fun scheduleRebuild() {
        if (rebuildScheduled) return
        rebuildScheduled = true
        rebuildHandler.post {
            rebuildScheduled = false
            rebuild()
        }
    }

    /**
     * Reconcile the highlight-box key at the end of restore.
     *
     * Favorites/servers **don't have a row of their own for their root directory** —
     * children sit directly under the `fav:`/`s:` row (see [addFavorite]/[addServer]),
     * so when last parked at a favorite's root, the highlight box frames the `fav:`
     * row. But the saved state can only store "which directory" (see [currentDescriptor]
     * and [currentDir]); the "reached via favorite" fact is dropped there. During
     * restore, [resolvePending] sets the key by `fileKey`, and that points to **a
     * row that doesn't exist**, showing up as "no green box after reopen, at the
     * position reached from the favorite".
     *
     * ★ This step must come **after** the restore loop: [containerKeyFor] looks up
     * [keyFile], and `fav:`/`s:` entries only land there once [restoreFavorite]/
     * [restoreServer] have run. Putting it into [resolvePending] is not enough —
     * for local paths that call already succeeds at the very start of the loop and
     * clears pendingCurrentDesc, at which point keyFile is still empty.
     *
     * [up] already dealt with the same class of problem using [containerKeyFor] (see
     * its comment); this was the missing twin.
     */
    private fun upgradeContainerKey() {
        val cur = currentDir ?: return
        // The user tapped a different row during restore (currentKey is no longer the
        // one we derived from currentDir) — don't overwrite their choice.
        if (currentKey != fileKey(cur)) return
        containerKeyFor(cur)?.let { currentKey = it }
    }

    /**
     * Try to resolve the not-yet-resolved "current directory" descriptor into an XFile.
     * Network descriptors depend on [serverScheme] (the server has to be connected
     * first), so it's called repeatedly during restore rather than once at the start
     * of bootstrap.
     */
    private fun resolvePending() {
        val d = pendingCurrentDesc ?: return
        descToXFile(d)?.let {
            currentDir = it
            currentKey = TreeKeys.keyOfDescriptor(d, ::sessionSchemeOf) ?: fileKey(it)
            pendingCurrentDesc = null
        }
    }

    /**
     * One payload fetched by the IO phase, waiting to be merged into the tree. See
     * [applyRestored].
     *
     * The reason this type exists is to separate "fetch" from "write": the
     * restore/locate chain used to mutate [children] / [keyFile] / [expanded]
     * directly inside `withContext(io)`; now IO only produces Restored, and the
     * actual table writes happen back on the main thread.
     */
    private class Restored(
        val key: String,
        val file: XFile,
        val listing: Listing,
        /** Snapshot list also fetched for a restic favorite (mounted on the `restic:` node). */
        val extra: Pair<String, List<XFile>>? = null,
    )

    /** Merge [Restored] into the tree. **Main thread only.** */
    /**
     * Merge a "connected and the root is ready" result into the table.
     *
     * ★ [expand] must be turn-offable: a connection that's been abandoned
     * ([landExpand] answers false) still needs the table write (the connection is
     * already built and its children are already fetched, so the next tap expands
     * instantly), but it **must not enter [expanded]** — that `expanded.add` skips
     * [accordionExpand], so that server would **open a second path of its own**
     * alongside the one the user already opened, and the tree would show two
     * unrelated paths open at the same time.
     */
    private fun applyRestored(r: Restored, expand: Boolean = true) {
        keyFile[r.key] = r.file
        putListing(r.key, r.listing)
        r.extra?.let { (k, v) -> children[k] = sortList(k, v) }
        if (expand) expanded.add(r.key)
    }

    private fun fetchServer(label: String): Restored? {
        val conn = connFor(label) ?: return null
        val root = XFile(schemeForConn(conn), "/", isDir = true)
        return Restored("s:$label", root, listChildren(root)) // via listChildren so git/restic get detected
    }

    private fun fetchDir(dir: XFile, key: String = fileKey(dir)): Restored =
        Restored(key, dir, listChildren(dir)) // via listChildren so git/restic get detected

    /** Reconnect / unlock the directory a favorite points at (a restic favorite without a stored password fails — it stays folded, same as a manual expand). */
    private fun fetchFavoriteById(id: String): Restored? {
        val fav = FavoritesStore.all(getApplication()).firstOrNull { it.id == id } ?: return null
        return resolveFavorite(fav, password = null)
    }

    private fun connFor(label: String): SavedConnection? =
        ConnectionStore.all(getApplication()).firstOrNull { it.label() == label }

    private fun descToXFile(d: String): XFile? = TreeKeys.dirOfDescriptor(d, ::sessionSchemeOf)

    /**
     * Connection label -> scheme registered in this session. Returns null when the
     * connection was deleted, or when that server isn't connected yet this session
     * — descriptor resolution uses this to decide "this one cannot be restored".
     */
    private fun sessionSchemeOf(label: String): String? =
        if (connFor(label) == null) null else serverScheme["s:$label"]

    /** Descriptors of saved-last positions (local / apps / network / group / server / favorite; restic repository nodes themselves, and SAF, are skipped). */
    fun expandedDescriptors(): List<String> = expandedSnapshot().mapNotNull { key ->
        // Browsing sessions are temporary; restoring a database as a directory would misread its path.
        if (keyFile[key]?.let { isSqlite(it, key) } == true) return@mapNotNull null
        TreeKeys.descriptorOf(key) { scheme -> schemeToConn[scheme]?.label() }
    }

    /**
     * Current directory descriptor; when not yet resolved (user exited before the network server connected), keep it as-is. Persistable sources are only local, the apps tree and connected servers; everything else (zip/restic/saf/git) returns null.
     */
    fun currentDescriptor(): String? {
        val cur = currentDir ?: return pendingCurrentDesc
        return when {
            cur.scheme == "file" -> if (currentKey?.startsWith(TreeKeys.NESTED_STORAGE_PREFIX) == true)
                "nestedfile\t${cur.path}" else "file\t${cur.path}"
            cur.scheme == AppsFileSystem.SCHEME -> "apps\t${cur.path}"
            schemeToConn.containsKey(cur.scheme) -> "conn\t${schemeToConn[cur.scheme]!!.label()}\t${cur.path}"
            else -> pendingCurrentDesc
        }
    }

    /**
     * The children-cache bucket key for the layer [file] is in. For a normal directory
     * row that's [fileKey], but **favorites / servers / restic repositories don't have
     * a row of their own for their root directory** — children sit directly under the
     * `fav:`/`s:`/`restic:` row (see [addFavorite]/[addServer]), and [children] is
     * stored under that key. So looking up `f:scheme:parentPath` directly misses, and
     * an image opened from a favorite used to come back as a single file showing 1/1
     * with no pagination. When the lookup misses, fall back to the `f:` form (the
     * caller treats a miss as "single image").
     */
    private fun siblingsKey(file: XFile): String {
        val fk = "f:${file.scheme}:${file.parentPath}"
        if (children.containsKey(fk)) return fk
        // ★ `parentPath` is split on '/', while a **SAF path is a whole document URI**
        // (the '/' inside child and parent document ids are encoded as %2F) — what
        // we get out is not a parent directory at all, so "what other images / audio
        // are in the same directory" finds nothing: only one image can be viewed,
        // music can't build a play queue. Ask the tree directly: who contains this
        // row (same idea as [upTarget]).
        parentRow(file)?.let { return it.first }
        // The favorite/server root path may have a trailing slash (whatever was stored);
        // parentPath never does.
        val parent = file.parentPath.trimEnd('/').ifEmpty { "/" }
        return keyFile.entries.firstOrNull { (k, v) ->
            k != fk && v.scheme == file.scheme &&
                v.path.trimEnd('/').ifEmpty { "/" } == parent && children.containsKey(k)
        }?.key ?: fk
    }

    /** Full cached listing, independent of hidden-file display and row placement. */
    internal fun portableIndexFile(directory: XFile): XFile? {
        if (Connections.ofScheme(directory.scheme)?.type !in com.twig.app.index.FileIndexes.hierarchicalTypes ||
            directory.isSymbolicLink) return null
        val path = directory.path.trimEnd('/') + "/.twigindex.db"
        val direct = children[fileKey(directory)]
        val listing = direct ?: keyFile.entries.firstNotNullOfOrNull { (key, file) ->
            if (file.scheme == directory.scheme && file.path.trimEnd('/') == directory.path.trimEnd('/')) children[key] else null
        } ?: return null
        return listing.firstOrNull { it.path == path && !it.isDir && !it.isSymbolicLink }
    }

    /** One pass over cached listings for an operation's ancestry, including hidden and mounted rows. */
    fun sourceParents(): Map<String, XFile> {
        val result = HashMap<String, XFile>()
        for ((key, entries) in children) {
            val parent = mountRoots[key] ?: keyFile[key] ?: continue
            if (!parent.isDir) continue
            for (child in entries) {
                if (child.scheme != parent.scheme || child.toUri() == parent.toUri()) continue
                if (key in expanded) result[child.toUri()] = parent else result.putIfAbsent(child.toUri(), parent)
            }
        }
        return result
    }

    /** A UI-thread snapshot of the real containing directory, including opaque paths. */
    fun renameParent(file: XFile): XFile? = parentRow(file)?.second

    /**
     * [file]'s parent directory's **name as displayed in the tree**, used as the
     * title of ad-hoc lists like "now playing".
     *
     * ★ We can't take the last segment of `file.parentPath`: the last segment of a
     * media server's path is the item id (Emby uses pure numbers), so the list would
     * be called "40". The tree row's `XFile` carries a `displayName` (the album
     * name) — use it directly; only fall back to the trailing path segment when
     * nothing is found (e.g. the directory was never expanded).
     */
    fun parentLabel(file: XFile): String {
        keyFile[siblingsKey(file)]?.takeIf { it.isDir }?.let { return it.name }
        return file.parentPath.trimEnd('/').substringAfterLast('/').ifEmpty { "/" }
    }

    /** Image list of [file]'s directory + this file's index in it (used by the image viewer to page left/right). */
    fun imageSiblings(file: XFile): Pair<List<XFile>, Int> {
        // Match what's actually on screen: hidden files are also excluded from paging;
        // if the target itself isn't in the list (a hidden item opened from elsewhere), fall back to a single-image view.
        val images = visible(children[siblingsKey(file)]).filter { !it.isDir && OpenFiles.isImage(it) }
            .takeIf { l -> l.any { it.path == file.path } } ?: listOf(file)
        val idx = images.indexOfFirst { it.path == file.path }.coerceAtLeast(0)
        return images to idx
    }

    /** Keep viewer paging and return navigation tied to the exact tree occurrence, including search results. */
    internal data class TreeImages(val images: List<XFile>, val startIndex: Int,
        val owner: String?, val rowKeys: Map<String, String>, val indexed: Boolean = true)

    internal fun treeImages(node: FileNode): TreeImages {
        val rows = state.value.rows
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

    internal fun imageOrigin(node: FileNode): TreeImages? {
        val origin = treeImages(node)
        return origin.takeIf { node.indexBrowse || state.value.rows.any { it.key == origin.owner && it is SearchNode } }
    }

    internal fun revealTreeImage(file: XFile?, origin: TreeImages): Boolean {
        val rows = state.value.rows
        val key = file?.let { origin.rowKeys[fileKey(it)] }
        val row = rows.filterIsInstance<FileNode>().firstOrNull { it.key == key && it.indexBrowse == origin.indexed }
        val owner = rows.firstOrNull { it.key == origin.owner }
        if (!origin.indexed && owner !is SearchNode) return false
        if (row == null && owner == null && !(origin.indexed && indexReloading)) return false
        currentKey = owner?.key ?: origin.owner ?: row?.key
        if (owner != null) currentDir = when (owner) {
            is FileNode -> if (origin.indexed) owner.file.copy(canWrite=false) else owner.file
            is SearchNode -> owner.root.takeUnless { origin.indexed }
            else -> null
        }
        scrollKey = key ?: owner?.key ?: origin.owner
        rebuild()
        return true
    }

    /** Return from a viewer without rebuilding an already-visible branch, including opaque and mounted sources. */
    fun revealViewedFile(file: XFile): Boolean {
        val row = _state.value.rows.filterIsInstance<FileNode>().firstOrNull {
            val parentKey = expansionParents[it.key]
            !it.indexBrowse && it.file.scheme == file.scheme && it.file.path == file.path &&
                parentKey != null && parentKey in expanded &&
                (mountRoots[parentKey] ?: keyFile[parentKey])?.isDir == true
        }
        val parentKey = row?.let { expansionParents[it.key] }
        if (row != null && parentKey != null) {
            currentKey = parentKey
            currentDir = mountRoots[parentKey] ?: keyFile[parentKey]
            scrollKey = row.key
            rebuild()
            return true
        }
        if (!MusicDialogs.canLocate(file)) return false
        revealPath(XFile(file.scheme, file.parentPath, isDir = true), focus = file)
        return true
    }

    /** Audio list of [file]'s directory (using the panel's current sort) + this file's index (used by the music play queue). */
    fun audioSiblings(file: XFile): Pair<List<XFile>, Int> {
        val audios = visible(children[siblingsKey(file)]).filter { !it.isDir && OpenFiles.isAudio(it) }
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

    // ---- Interaction ----

    data class PathSegment(val key: String, val file: XFile, val label: String)

    /** Find the open directory in the selected row's branch, including mounted roots. */
    internal fun openDirectoryRow(rows: List<Node> = state.value.rows): Node? {
        val dir = currentDir ?: return null
        val index = rows.indexOfFirst { it.key == currentKey }
        if (index < 0) return null
        var depth = rows[index].depth + 1
        for (i in index downTo 0) {
            val row = rows[i]
            if (row.depth >= depth) continue
            val file = mountRoots[row.key] ?: keyFile[row.key]
            if (file?.scheme == dir.scheme && file.path == dir.path) {
                return row.takeIf { it.key in expanded }
            }
            depth = row.depth
            if (depth == 0) break
        }
        return null
    }

    var pathBarExpanded = false
    private var pathTrail = emptyList<PathSegment>()

    /** Use tree identities, including mount roots, rather than splitting opaque backend paths. */
    fun pathSegments(sqlite: FileNode? = sqlitePathTarget()): List<PathSegment> {
        val selected = sqlite?.key ?: currentKey
        if (selected == null || (currentDir == null && sqlite == null)) {
            pathTrail = emptyList()
            return pathTrail
        }
        val keys = ancestorKeysOf(selected) + selected
        val chain = state.value.rows.filter { it.key in keys }.mapNotNull { node ->
            val file = sqlite?.file?.takeIf { node.key == sqlite.key }
                ?: mountRoots[node.key] ?: keyFile[node.key]?.takeIf { it.isDir }
                ?: return@mapNotNull null
            val label = when (node) {
                is FileNode -> node.label ?: node.file.name
                is ServerNode -> node.conn.displayLabel()
                is FavoriteNode -> com.twig.app.favoriteDisplayName(node.fav, node.conn)
                else -> file.name
            }
            PathSegment(node.key, file, label)
        }
        if (chain.isEmpty() || chain.last().key != selected) return emptyList()
        // Selecting a parent retains the trail; a different branch replaces it.
        pathTrail = if (chain.size <= pathTrail.size &&
            chain.indices.all { chain[it].key == pathTrail[it].key &&
                chain[it].file.scheme == pathTrail[it].file.scheme &&
                chain[it].file.path == pathTrail[it].file.path }) {
            chain + pathTrail.drop(chain.size)
        } else chain
        return pathTrail
    }

    /** Show this directory's direct children, collapsing descendants while retaining the path trail. */
    fun selectPathSegment(key: String) {
        if (pendingPin?.key == key) return
        val index = pathTrail.indexOfFirst { it.key == key }
        if (index < 0) return
        closeAllInfo()
        pathTrail.take(index).forEach { expanded.add(it.key) }
        rebuild()
        val node = state.value.rows.firstOrNull { it.key == key } ?: return
        if (node is FileNode && isSqlite(node.file, key)) {
            if (key in expanded) highlightNode(node) else toggleSqlite(node)
            return
        }
        val file = mountRoots[key] ?: keyFile[key]?.takeIf { it.isDir } ?: return
        clearExpansionBelow(key, includeRoot = false)
        if (key !in expanded && node is FileNode) {
            toggleFile(node)
        } else {
            claimExpand(key)
            currentKey = key
            currentDir = file
            accordionExpand(key)
            rebuild()
            relistQuietly(key, file)
        }
    }

    /** Move the selection frame without opening a leaf in a launcher configuration. */
    fun highlightNode(node: Node) {
        currentKey = node.key
        rebuild()
    }

    fun toggle(node: Node) {
        when (node) {
            is FileNode -> toggleFile(node)
            is SqliteQueryNode -> { closeAllInfo(); currentKey = node.key; sqliteTree.toggleQuery(node); rebuild() }
            is SqliteSearchNode -> closeSqliteSearch(node)
            is SqliteNode -> sqliteCommand(node, if (node is SqliteInfoNode) SqliteCommand.CLOSE else SqliteCommand.TOGGLE)
            is GroupNode -> {
                if (node.id == "index") { toggleIndexRoot(node); return }
                closeAllInfo()
                currentKey = node.key
                currentDir = null // Group heading (LAN/FTP/...) isn't a real directory; clear it so copy/new don't pick up the previously-selected directory.
                if (!collapseBranch(node.key)) accordionExpand(node.key)
                rebuild()
            }
            is ServerNode -> toggleServer(node)
            is ResticNode -> if (node.unlocked) toggleRestic(node) // Unlocked — Fragment shows password prompt if needed.
            is FavoriteNode -> Unit // Handled by Fragment (may need password).
            is CompareNode -> Unit // Handled by Fragment (jumps to compare page).
            is WebsiteNode -> Unit // Handled by Fragment (opens the website).
            is ActionNode -> Unit // Handled by Fragment.
            is InfoNode -> { // The ✕ button
                if (node.selection) {
                    closeSelectionInfo()
                    rebuild()
                    return
                }
                val key = fileKey(node.file)
                infoOpen.remove(key)
                stopDirScan(key)
                rebuild()
            }
            is SearchNode -> closeSearch(node) // Tapping the virtual directory row itself: collapse and remove.
        }
    }

    /**
     * Toggle a node **from its row icon** — the "keep this branch" gesture.
     *
     * The branch it opens is protected from the accordion (see [keptOpen]): expanding
     * another node afterwards must not fold it away. Collapsing it again (with the
     * icon or with the row) drops the protection — the icon is a toggle like the row,
     * only the *consequence* of opening differs.
     */
    fun toggleKeepingOpen(node: Node) {
        val key = node.key
        if (pendingPin?.key == key) return
        val wasOpen = synchronized(expanded) { expanded.contains(key) }
        if (wasOpen) keptOpen.remove(key) else keptOpen[key] = ancestorKeysOf(node)
        toggle(node)
    }

    /**
     * The protected branches plus their ancestor chains.
     *
     * The ancestors matter: a protected node whose parent was folded away is not
     * visible at all, so keeping the node alone would preserve a state nobody can
     * see (and it would come back expanded when its parent is opened again).
     */
    private fun keptOpenKeys(): Set<String> {
        if (keptOpen.isEmpty()) return emptySet()
        val keep = HashSet<String>()
        for ((key, ancestors) in keptOpen) {
            keep.add(key)
            keep.addAll(ancestors)
        }
        return keep
    }

    fun expandGroup(id: String) {
        closeAllInfo()
        expanded.add("g:$id")
        rebuild()
    }

    /**
     * The currently "green-highlighted" file/directory (non-file nodes like
     * servers/groups return null), used as the default target for copy/delete/
     * rename when nothing is checked.
     * Root nodes like internal storage and removable volumes are excluded, so a
     * whole storage volume cannot be wiped by accident.
     */
    fun currentSelection(): XFile? = currentKey?.let { k ->
        keyFile[k]?.takeIf {
            fileKey(it) == k.removePrefix(TreeKeys.NESTED_STORAGE_PREFIX) && it.path != "/" &&
                !(
                    it.scheme == "file" &&
                        (
                            StorageVolumes.isInternalRoot(it.path) ||
                                it.path == PrivateSpace.directory(getApplication()).path ||
                                StorageVolumes.isVolumeRoot(it.path) // A whole SD card / USB stick shouldn't be the default target either.
                            )
                    )
        }
    }

    /** Include mounted archive rows as file sources without changing the pane directory. */
    internal fun currentReadSelection(): XFile? = currentSelection() ?: currentKey?.let { key ->
        if (mountRoots.containsKey(key)) keyFile[key]?.takeUnless { it.isDir } else null
    }

    /** Get (creating if needed) the registered scheme for a connection; blocking IO, returns null on failure. */
    fun connSchemeBlocking(conn: SavedConnection): String? =
        runCatching { schemeForConn(conn) }.getOrNull()

    /** Rebuild the tree only (groups re-read saved connections / SAF grants), without re-listing directories. */
    fun refreshTree() = rebuild()

    fun dismissDataAccessRequest() { _state.value = _state.value.copy(dataAccessFor = null) }

    fun dismissError() { _state.value = _state.value.copy(error = null) }

    fun dismissOpenAsFallback() { _state.value = _state.value.copy(openAsFallback = null) }

    private fun requestOpenAsFallback(file: XFile, mime: String) {
        _state.value = _state.value.copy(openAsFallback = file to mime)
    }

    fun revealGrantedDataFolder(file: XFile) {
        // Cached parent listings may predate this grant (and must not keep hiding the new entry).
        val root = file.path.substringBefore("/Android/data") + "/Android/data"
        children.keys.filter { it.startsWith("f:file:$root") }.forEach { children.remove(it) }
        DirectoryCounts.invalidate(XFile("file", root, true))
        revealPath(file)
    }

    /**
     * When non-null the tree only keeps this one root — used by the picker's
     * "Pick a script on this server": other sources (local / other servers) don't
     * appear on the tree at all, so they can't be selected, which is better than
     * letting them be selected and then failing.
     */
    var lockRoot: XFile? = null

    /** Display name of the [lockRoot] row (server name). */
    var lockLabel: String? = null

    /**
     * Mount an archive that an external App opened "with Twig" ([ViewIntentActivity]):
     * it becomes a row at the top of the tree, expanded in place; the expansion logic
     * is exactly the same as expanding an archive already in the tree (via [listChildren]
     * → `ArchiveFileSystem.rootOf`).
     * Only keep the most recent one — external entries don't belong to any real
     * directory, keeping a history would just pile up at the top.
     */
    fun mountExternal(archive: XFile) {
        cancelPendingPin()
        mountAt(archive, null)
    }

    internal fun mountPinnedArchive(file: XFile) {
        cancelPendingPin()
        rememberPinnedTree()
        currentDir = null
        mountAt(file, null)
    }

    internal fun mountTypedFile(file: XFile, type: OpenType, parent: XFile?) {
        cancelPendingPin()
        mountedSqliteParent = parent?.let { file to it }
        externalMount = file
        externalLabel = null
        rebuild()
        val key = EXTERNAL_KEY_PREFIX + fileKey(file)
        val node = state.value.rows.filterIsInstance<FileNode>().firstOrNull { it.key == key } ?: return
        if (type == OpenType.SQLITE) {
            openAsSqlite(node, offerExternalFallback = file.scheme != ShareSourceFileSystem.SCHEME)
        } else openAsArchive(node)
    }

    /**
     * Mount [dir] on top of the tree for a terminal session's "Locate current directory", remembering
     * what was there so [unmountLocated] can put it back. Same pinned node an externally opened
     * archive gets — including its own key prefix, so the subtree cannot collide with the same
     * directory's ordinary row further down.
     */
    fun mountLocated(dir: XFile, label: String?) {
        cancelPendingPin()
        if (locateRestore == null) {
            locateRestore = MountSnapshot(externalMount, externalLabel, currentDir, currentKey)
        }
        mountAt(dir, label)
    }

    /** Undo [mountLocated]; false when no such mount is up. */
    fun unmountLocated(): Boolean {
        val snap = locateRestore ?: return false
        locateRestore = null
        // Only when nothing else was mounted: an archive that was pinned before keeps its expansion.
        if (snap.mount == null) expanded.removeAll { it.startsWith(EXTERNAL_KEY_PREFIX) }
        externalMount = snap.mount
        externalLabel = snap.label
        currentDir = snap.dir
        currentKey = snap.key
        rebuild()
        return true
    }

    /** Temporary directory supplied by the other pane; its Back action stays in the file manager. */
    fun mountPinnedDirectory(dir: XFile, label: String?, focus: XFile? = null, connection: SavedConnection? = null) {
        if (!dir.isDir) return
        val key = EXTERNAL_KEY_PREFIX + fileKey(dir)
        if (pendingPin?.key == key && pendingExpand == key) return
        cancelPendingPin()
        val snapshot = MountSnapshot(externalMount, externalLabel, currentDir, currentKey)
        val firstPin = pinnedRestore == null
        rememberPinnedTree(snapshot)
        val request = PendingPin(key, snapshot, firstPin)
        pendingPin = request
        mountAt(dir, label, focus, connection, request)
    }

    private fun rememberPinnedTree(snapshot: MountSnapshot = MountSnapshot(externalMount, externalLabel, currentDir, currentKey)) {
        if (pinnedRestore == null) {
            pinnedRestore = snapshot
            pinnedExpanded = expanded.toSet()
        }
    }

    private fun cancelPendingPin() {
        val request = pendingPin ?: return
        pendingPin = null
        request.job?.cancel()
        val key = request.key
        loadingKeys.remove(key)
        abandoned.remove(key)
        if (pendingExpand == key) pendingExpand = null
        externalMount = request.restore.mount
        externalLabel = request.restore.label
        if (currentKey == key) {
            currentKey = request.restore.key
            currentDir = request.restore.dir
        }
        if (request.firstPin) {
            pinnedRestore = null
            pinnedExpanded = emptySet()
        }
    }

    fun unmountPinnedEntry(): Boolean {
        if (pendingPin != null) {
            cancelPendingPin()
            rebuild()
            return true
        }
        val snap = pinnedRestore ?: return false
        pinnedRestore = null
        pendingExpand?.takeIf { it.startsWith(EXTERNAL_KEY_PREFIX) }?.let {
            abandoned.add(it)
            pendingExpand = null
        }
        expanded.clear()
        expanded.addAll(pinnedExpanded)
        pinnedExpanded = emptySet()
        externalMount = snap.mount
        externalLabel = snap.label
        currentDir = snap.dir
        currentKey = snap.key
        snap.mount?.let { expanded.add(EXTERNAL_KEY_PREFIX + fileKey(it)) }
        rebuild()
        return true
    }

    private fun mountAt(archive: XFile, label: String?, focus: XFile? = null,
        connection: SavedConnection? = null, pin: PendingPin? = null,
    ) {
        val key = EXTERNAL_KEY_PREFIX + fileKey(archive)
        externalMount = archive
        externalLabel = label
        keyFile[key] = archive
        currentKey = key
        if (pin == null) {
            // Re-opening an archive must read its current contents.
            children.remove(key)
            expanded.add(key)
        } else {
            // Until the listing succeeds the selected row cannot be a write target.
            currentDir = null
        }
        claimExpand(key)
        loadingKeys.add(key)
        rebuild()
        val job = viewModelScope.launch {
            val r = runCatching {
                withContext(io) {
                    connection?.let { schemeForConn(it, recheck = true) }
                    listChildren(archive, key)
                }
            }
            if (pin != null && pendingPin !== pin) return@launch
            pin?.job = null
            val mine = landExpand(key, independentLoads = pin == null)
            if (pin != null) {
                val selected = mine && currentKey == key
                if (!selected || r.isFailure) {
                    cancelPendingPin()
                    rebuild()
                    if (selected) r.exceptionOrNull()?.let { emitFailure(it, archive) }
                    return@launch
                }
                pendingPin = null
            }
            r.fold(
                {
                    putListing(key, it)
                    if (mine) {
                        // An externally-opened archive can also act as a destination directory; a mounted
                        // directory simply is one.
                        (it.mountRoot ?: archive.takeIf { f -> f.isDir })?.let { root ->
                            if (currentKey == key) currentDir = root
                        }
                        if (it.mountRoot != null) {
                            noteChangedIn(XFile(archive.scheme, archive.parentPath, isDir = true))
                        }
                        accordionExpand(key)
                        if (currentKey == key) focus?.let { file -> scrollKey = EXTERNAL_KEY_PREFIX + fileKey(file) }
                    }
                    rebuild()
                },
                { expanded.remove(key); rebuild(); if (mine) emitFailure(it, archive) },
            )
        }
        pin?.job = job
    }

    /** Whether this scheme is a connected server (used by the treemap to decide whether "show on the other side" is possible). */
    fun isConnScheme(s: String): Boolean = schemeToConn.containsKey(s)

    /** The connection backing this scheme (used by the path bar's server-name / type icon); null for non-server sources. */
    fun connOf(s: String): SavedConnection? = schemeToConn[s]

    /**
     * Progressively expand and locate [target] in the tree (used by the treemap's
     * "show on the other side"):
     * for local, pick a root based on whether it's under internal storage or root;
     * for a server, expand the group and server node first, then drill down.
     * Other sources (inside archives / restic / etc.) aren't supported.
     * [focus] is the file in [target] that should scroll into view ("Go to containing
     * folder" gives one when arriving from the music player / a desktop shortcut);
     * the highlight still frames the directory itself; the list just scrolls to that row.
     * With [openGit], expand and select the Git virtual node inside that directory
     * (the "Last position" entry for a git item).
     */
    fun revealPath(target: XFile, focus: XFile? = null, openGit: Boolean = false) {
        val request = ++revealSequence
        val conn = if (target.scheme == "file") null else
            schemeToConn[target.scheme]
                ?: ConnectionStore.all(getApplication()).firstOrNull { Connections.schemeOf(it) == target.scheme }
        // Reuse the other-pane pin when the normal source is hidden, without
        // changing the user's root visibility choices.
        if (lockRoot == null) {
            val internal = StorageVolumes.internalRoots(getApplication()).firstOrNull { target.path == it || target.path.startsWith("$it/") }
            val privatePath = PrivateSpace.directory(getApplication()).path
            val root = when {
                target.scheme != "file" -> conn?.let { groupIdFor(it) }
                internal != null -> "internal"
                rootVisible("private") && (target.path == privatePath || target.path.startsWith("$privatePath/")) -> null
                else -> "root"
            }
            if (root != null && !rootVisible(root)) {
                revealLoadingKey = null
                revealingPath = false
                mountPinnedDirectory(target, Format.pathLabel(target), focus, conn)
                return
            }
        }
        val cancelledPinKey = pendingPin?.key
        cancelPendingPin()
        revealingPath = true
        revealLoadingKey = conn?.let { c ->
            val visibleDir = _state.value.rows.filterIsInstance<FileNode>()
                .filter { !it.indexBrowse && it.key != cancelledPinKey && it.file.scheme == target.scheme && it.file.isDir &&
                    (target.path == it.file.path || target.path.startsWith(it.file.path.trimEnd('/') + "/")) }
                .maxByOrNull { it.file.path.length }
            visibleDir?.key ?: "s:${c.label()}".also { expanded.add("g:${groupIdFor(c)}") }
        }
        revealLoadingKey?.let { claimExpand(it) }
        rebuild()
        viewModelScope.launch {
            val r = runCatching { withContext(io) { planReveal(target, openGit) } }
            if (request != revealSequence) return@launch
            revealLoadingKey = null
            revealingPath = false
            r.fold(
                { plan ->
                    applyReveal(plan)   // Main-thread table write
                    currentDir = plan.gitKey?.let { keyFile[it] } ?: target
                    currentKey = plan.gitKey ?: if (conn != null && target.path == "/") "s:${conn.label()}" else fileKey(target)
                    scrollKey = plan.gitKey ?: focus?.let { fileKey(it) }
                    rebuild()
                },
                { rebuild(); emitError(it.message) },
            )
        }
    }

    /**
     * The "plan" for locating: which keys to keep expanded, which directories to
     * list now, which the git virtual root is.
     * The IO phase only produces this — it never touches any VM state; the merge
     * is in [applyReveal].
     */
    private class RevealPlan(
        val keep: Set<String>,
        /** In order from root to target; already-cached entries carry only XFile, ones that need listing carry [Restored]. */
        val expand: List<Pair<String, XFile>>,
        val fetched: List<Restored>,
        val gitKey: String?,
    )

    /** Main thread: merge [RevealPlan], folding other branches only in accordion mode. */
    private fun applyReveal(plan: RevealPlan) {
        // Locating is also an "expand" — it has to be claimed: otherwise an in-flight
        // expand completing right now would accordionExpand itself, folding up the
        // very chain we just located (see pendingExpand).
        plan.expand.lastOrNull()?.first?.let { claimExpand(it) }
        plan.fetched.forEach { applyRestored(it) }
        plan.expand.forEach { (key, x) ->
            keyFile[key] = x
            expanded.add(key)
        }
        // Fold up every other currently-expanded branch (other root / other server / etc.).
        // The branches opened from a row icon survive this fold as well (see [keptOpen]).
        if (!allowMultipleExpandedNodes()) {
            val keep = plan.keep + keptOpenKeys()
            foldOutside(keep)
        }
    }

    /** IO: compute the reveal plan (connecting and listing on demand), without writing any VM state. */
    private fun planReveal(target: XFile, openGit: Boolean): RevealPlan {
        // Accordion rule: after locating the same side keeps only this one expanded chain, all others fold up (matches accordionExpand).
        val keep = HashSet<String>()
        val chain = ArrayList<String>()
        val expand = ArrayList<Pair<String, XFile>>()
        val fetched = ArrayList<Restored>()
        if (target.scheme == "file") {
            val internal = StorageVolumes.internalRoots(getApplication()).firstOrNull { target.path == it || target.path.startsWith("$it/") }
            val privatePath = PrivateSpace.directory(getApplication()).path
            val root = when {
                rootVisible("private") && (target.path == privatePath || target.path.startsWith("$privatePath/")) -> privatePath
                rootVisible("internal") && internal != null -> internal
                else -> "/"
            }
            var p = target.path
            while (true) {
                chain.add(0, p)
                if (p == root || p == "/" || p.isEmpty()) break
                p = XFile("file", p, isDir = true).parentPath
            }
            if (chain.firstOrNull() != root) chain.add(0, root)
        } else {
            // The first time this session, the scheme isn't in schemeToConn yet — the scheme is
            // generated deterministically from the connection (Connections.schemeOf); look up
            // the saved connection by it and register the connection on the spot instead of
            // throwing an error.
            val conn = schemeToConn[target.scheme]
                ?: ConnectionStore.all(getApplication()).firstOrNull { Connections.schemeOf(it) == target.scheme }
                    ?.also { schemeForConn(it) }
                ?: throw FsException(str(R.string.err_reveal_unsupported))
            val group = when {
                conn.type == "smb" -> "lan"
                conn.type == "nfs" -> "nfs"
                conn.type == "webdav" -> "dav"
                conn.isMediaServer() -> "media" // Jellyfin and Emby share one group.
                else -> conn.type
            }
            keep.add("g:$group")
            expand.add("g:$group" to XFile(target.scheme, "/", isDir = true))
            val sKey = "s:${conn.label()}"
            if (!children.containsKey(sKey)) {
                fetchServer(conn.label())?.let { fetched.add(it) }
            }
            keep.add(sKey)
            expand.add(sKey to XFile(target.scheme, "/", isDir = true))
            var p = target.path // Children of a server root hang under the server node — the chain itself does not contain "/".
            while (p != "/" && p.isNotEmpty()) {
                chain.add(0, p)
                p = XFile(target.scheme, p, isDir = true).parentPath
            }
        }
        for (d in chain) {
            val x = XFile(target.scheme, d, isDir = true)
            val key = fileKey(x)
            keep.add(key)
            if (!children.containsKey(key)) fetched.add(fetchDir(x)) else expand.add(key to x)
        }
        // A freshly fetched repository has not yet been merged into gitInfo (that happens
        // in applyReveal), so also inspect the listings gathered during this plan.
        var gitKey: String? = null
        if (openGit) {
            val hostKey = fileKey(target)
            val gitScheme = gitInfo[hostKey]?.first
                ?: fetched.firstNotNullOfOrNull { it.listing.git?.takeIf { g -> g.dirKey == hostKey }?.scheme }
            gitScheme?.let { s ->
                val root = XFile(s, "/", isDir = true)
                val gk = fileKey(root)
                if (children.containsKey(gk)) expand.add(gk to root) else fetched.add(fetchDir(root))
                keep.add(gk)
                gitKey = gk
            }
        }
        return RevealPlan(keep, expand, fetched, gitKey)
    }

    // ---- Go to path (jump under a root) ----

    internal data class PathEditTarget(val key: String, val root: XFile, val path: String)

    /** Follow the visible branch, including favorites and mounted archive roots. */
    internal fun pathEditTarget(): PathEditTarget? {
        val dir = currentDir ?: return null
        val key = currentKey ?: return null
        if (!supportsGoto(dir, connOf(dir.scheme)) || !dir.path.startsWith("/")) return null
        val branch = ancestorKeysOf(key) + key
        return _state.value.rows.firstNotNullOfOrNull { row ->
            if (row.key !in branch) return@firstNotNullOfOrNull null
            val root = mountRoots[row.key] ?: keyFile[row.key] ?: return@firstNotNullOfOrNull null
            root.takeIf { it.isDir && it.scheme == dir.scheme &&
                (dir.path == it.path || dir.path.startsWith(it.path.trimEnd('/') + "/")) }
                ?.let { PathEditTarget(row.key, it, dir.path) }
        }
    }

    /**
     * Expand and locate by a path typed by the user, starting from one **root row**
     * (storage root / server root / document-tree root / favorite). A trailing
     * directory becomes the current directory; a trailing file leaves the highlight on
     * its directory and scrolls the list to that row (same split as [revealPath]'s
     * `focus`).
     *
     * ★ Why descend **by name** instead of joining a path and handing it to
     * [revealPath]: that one reconstructs every level by cutting the target path on
     * '/', which only holds for local paths and connected servers. **A SAF path is a
     * whole document URI** (the '/'s inside the child's and the parent's document id
     * are encoded as %2F), so a joined path is not any row in the tree (the same
     * lesson as [siblingsKey]); a media server's path is a chain of item ids, while
     * the user only ever has names. Descending costs one `list` per level — exactly
     * what [planReveal] pays as well, since it has to list every level anyway to hang
     * the children.
     *
     * [rootKey] is that row's key: `s:<label>` for a server, `fav:<id>` for a
     * favorite, `f:…` for a storage/document-tree root — which is also the bucket the
     * children hang on (see [siblingsKey]), so it must come from the row, not be
     * recomputed here. [root] may be null for a server that has not been connected in
     * this session; it is connected inside the IO phase (see [fetchServer]).
     */
    fun revealUnder(rootKey: String, root: XFile?, path: String) {
        val segs = relativeSegments(root, path)
        viewModelScope.launch {
            // Ancestors read the current rows, so it has to happen on the main thread.
            // The row was long-pressed, hence visible, hence its ancestors are expanded.
            // ★ A server is the exception: it may never have been opened this session,
            // so its group is named explicitly rather than read off the rows — landing
            // folds away everything outside this chain, the group row included.
            val chain = ancestorKeysOf(rootKey) + rootKey + setOfNotNull(serverGroupKey(rootKey))
            val r = runCatching { withContext(io) { planDescend(rootKey, root, segs) } }
            r.fold(
                { plan ->
                    applyDescend(chain, plan)
                    currentDir = plan.target
                    currentKey = plan.targetKey
                    scrollKey = plan.focus?.let { plan.keyPrefix + fileKey(it) }
                    rebuild()
                },
                { rebuild(); emitError(it.message) },
            )
        }
    }

    /**
     * Split the typed path into segments to descend through.
     *
     * An absolute path pasted from elsewhere is the common case, so when it really
     * sits under this root, that prefix is cut off first. This only applies when the
     * root's own path is slash-shaped — a SAF document URI or a media server's item
     * ids are matched by name only.
     */
    private fun relativeSegments(root: XFile?, path: String): List<String> {
        var rel = path.trim()
        val rp = root?.path.orEmpty()
        if (rp.startsWith("/") && rp != "/" && rel.startsWith("/")) {
            rel = when {
                rel == rp -> ""
                rel.startsWith("$rp/") -> rel.removePrefix("$rp/")
                else -> rel // not under this root: descending by name reports which segment is missing
            }
        }
        return rel.split('/', '\\').map { it.trim() }.filter { it.isNotEmpty() && it != "." }
    }

    /** The chain [revealUnder] has to land: which rows to expand, what was fetched, where we stopped. */
    private class DescendPlan(
        val expand: List<Pair<String, XFile>>,
        val fetched: List<Restored>,
        val target: XFile,
        /** Key of the row the highlight lands on — the root's own key when nothing was descended. */
        val targetKey: String,
        val focus: XFile?,
        val keyPrefix: String,
    )

    /** IO: descend from [root] segment by segment, producing the plan; touches no VM state. */
    private fun planDescend(rootKey: String, root: XFile?, segs: List<String>, matchPaths: Boolean = false): DescendPlan {
        val keyPrefix = if (rootKey.startsWith(EXTERNAL_KEY_PREFIX)) EXTERNAL_KEY_PREFIX else ""
        val expand = ArrayList<Pair<String, XFile>>()
        val fetched = ArrayList<Restored>()
        // Cached children are used as they are (same as planReveal); otherwise list now.
        fun kidsOf(key: String, dir: XFile): List<XFile> {
            // An archive row still represents its host file, even while descending
            // through the mounted filesystem's root underneath that row.
            val rowFile = if (mountRoots.containsKey(key)) keyFile[key] ?: dir else dir
            children[key]?.let { expand.add(key to rowFile); return it }
            val r = Restored(key, rowFile, listChildren(dir))
            fetched.add(r)
            return r.listing.children
        }
        var key = rootKey
        var dir: XFile
        var kids: List<XFile>
        if (root == null) {
            // Server not connected in this session: connect by label, same as planReveal's lookup
            val r = fetchServer(rootKey.removePrefix("s:")) ?: throw FsException(str(R.string.err_conn_deleted))
            fetched.add(r); dir = r.file; kids = r.listing.children
        } else {
            dir = root; kids = kidsOf(key, dir)
        }
        var focus: XFile? = null
        for ((i, s) in segs.withIndex()) {
            val hit = (if (matchPaths) kids.firstOrNull { it.path.trimEnd('/').substringAfterLast('/') == s }
                else kids.firstOrNull { it.name == s } ?: kids.firstOrNull { it.name.equals(s, ignoreCase = true) })
                ?: throw FsException(str(R.string.err_goto_missing, s))
            if (!hit.isDir) {
                // A file is only allowed as the last segment: stop on its directory and
                // scroll to it. Descending *into* an archive is a mount, not a listing.
                if (i != segs.lastIndex) throw FsException(str(R.string.err_goto_not_dir, s))
                focus = hit
                break
            }
            dir = hit
            key = keyPrefix + fileKey(hit)
            kids = kidsOf(key, dir)
        }
        return DescendPlan(expand, fetched, dir, key, focus, keyPrefix)
    }

    /** Group row a server row belongs to; null for any other kind of root. */
    private fun serverGroupKey(rootKey: String): String? {
        val label = rootKey.removePrefix("s:").takeIf { it != rootKey } ?: return null
        return connFor(label)?.let { "g:${groupIdFor(it)}" }
    }

    /** Main thread: land a [DescendPlan], folding other branches only in accordion mode. */
    private fun applyDescend(rootChain: Set<String>, plan: DescendPlan) {
        // Same as applyReveal: claim the expansion, or a slower one still in flight
        // lands later and accordions this whole chain shut (see pendingExpand).
        claimExpand(plan.targetKey)
        plan.fetched.forEach { applyRestored(it) }
        plan.expand.forEach { (k, x) -> keyFile[k] = x; expanded.add(k) }
        expanded.addAll(rootChain) // the way down to the root has to stay open too
        val keep = rootChain + plan.expand.map { it.first } + plan.fetched.map { it.key } + keptOpenKeys()
        if (!allowMultipleExpandedNodes()) foldOutside(keep)
    }

    // ---- Recent locations (see [HistoryStore]: records directories, not files) ----

    /** Put a directory in Recent after a file is opened or one of its rows is acted on. */
    fun noteChangedIn(dir: XFile) {
        noteHistory(dir, "dir")
    }

    private fun noteHistory(dir: XFile, kind: String) {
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
        HistoryStore.add(getApplication(), e)
    }

    /**
     * Jump to a recent location. The connection might not have been opened this session
     * yet — look up the saved connection by label, derive the deterministic scheme via
     * [Connections.schemeOf], and hand it to [revealPath], which connects on demand
     * (it handles that itself). Restic restores its repository chain and then descends by
     * snapshot/path identity; unlock/listing errors go to [onResult]. Returns false when the connection has been deleted,
     * so the UI can show a hint.
     */
    fun revealHistory(
        e: HistoryEntry,
        password: String? = null,
        onResult: (Boolean, String?) -> Unit = { _, _ -> },
    ): Boolean {
        if (e.kind == "restic") {
            if (e.repoConnLabel.isNotEmpty() && connFor(e.repoConnLabel) == null) return false
            revealResticHistory(e, password, onResult)
            return true
        }
        val scheme = if (e.connLabel.isEmpty()) {
            "file"
        } else {
            val conn = ConnectionStore.all(getApplication()).firstOrNull { it.label() == e.connLabel }
                ?: return false
            Connections.schemeOf(conn)
        }
        revealPath(XFile(scheme, e.path, isDir = true), openGit = e.kind == "git")
        return true
    }

    /** Whether a recent repository needs an unlock prompt before starting any network IO. */
    fun resticHistoryNeedsPassword(e: HistoryEntry): Boolean {
        val repoScheme = if (e.repoConnLabel.isEmpty()) "file" else
            connFor(e.repoConnLabel)?.let { Connections.schemeOf(it) } ?: return false
        return !resticScheme.containsKey("restic:${fileKey(XFile(repoScheme, e.repoPath, true))}") &&
            Prefs.resticPassword(getApplication(), e.repoPath) == null
    }

    private fun revealResticHistory(e: HistoryEntry, password: String?, onResult: (Boolean, String?) -> Unit) {
        cancelPendingPin()
        val request = ++revealSequence
        revealingPath = false
        val repoScheme = if (e.repoConnLabel.isEmpty()) "file" else Connections.schemeOf(connFor(e.repoConnLabel)!!)
        val repoDir = XFile(repoScheme, e.repoPath, true)
        val nodeKey = "restic:${fileKey(repoDir)}"
        revealLoadingKey = if (_state.value.rows.any { it.key == nodeKey }) nodeKey else
            if (e.repoConnLabel.isNotEmpty()) "s:${e.repoConnLabel}" else fileKey(repoDir)
        if (e.repoConnLabel.isNotEmpty()) connFor(e.repoConnLabel)?.let { expanded.add("g:${groupIdFor(it)}") }
        val loadingKey = revealLoadingKey!!
        claimExpand(loadingKey)
        rebuild()
        viewModelScope.launch {
            val result = runCatching {
                withContext(io) {
                    val repositoryPlan = planReveal(repoDir, false)
                    val (_, scheme) = resticLocationScheme(e.resticFavorite(), password)
                    val root = XFile(scheme, "/", true)
                    val descend = planDescend(nodeKey, root, e.path.trim('/').split('/').filter { it.isNotEmpty() }, matchPaths = true)
                    repositoryPlan to descend
                }
            }
            if (request != revealSequence) return@launch
            revealLoadingKey = null
            if (!landExpand(loadingKey, independentLoads = false)) { rebuild(); return@launch }
            result.fold(
                { (repositoryPlan, descend) ->
                    applyReveal(repositoryPlan)
                    applyDescend(repositoryPlan.keep + nodeKey, descend)
                    currentDir = descend.target
                    currentKey = descend.targetKey
                    scrollKey = descend.targetKey
                    rebuild()
                    if (_state.value.rows.none { it.key == descend.targetKey }) {
                        mountPinnedDirectory(descend.target, Format.pathLabel(descend.target))
                    }
                    onResult(true, null)
                },
                { rebuild(); onResult(false, it.message) },
            )
        }
    }

    /**
     * Called after editing/deleting a server: drop that connection's cache and collapsed
     * nodes so the next expansion reconnects with the **new** configuration.
     *
     * ★ The scheme must be removed from [FsRegistry] too. The scheme is generated
     * deterministically from the connection label, so changing just the password or
     * host key keeps the same scheme; clearing only these VM tables is not enough —
     * the "reuse if already registered" check at the start of [Connections.ensure]
     * will hand back the **old** instance, and the change appears to have no effect
     * until the app is restarted. Also tear down the old connection so its socket
     * isn't left dangling.
     */
    fun forgetServer(label: String) {
        val key = "s:$label"
        val scheme = serverScheme.remove(key)
        if (scheme != null) {
            schemeToConn.remove(scheme)
            Connections.drop(scheme)
        }
        serverInfo.remove(label)
        children.remove(key)
        expanded.remove(key)
        keyFile.remove(key)
        rebuild()
    }

    /**
     * Called when a document-tree grant is revoked: clear what this row left behind in
     * the tree (cached children, expansion state, green highlight) and re-list — same
     * pattern as [forgetServer]. If we don't, re-granting the same tree later will
     * expand into this stale list. The row itself doesn't need removal: the SAF group
     * reads `persistedUriPermissions` fresh every time.
     */
    fun forgetSaf(file: XFile) {
        val key = fileKey(file)
        children.remove(key)
        expanded.remove(key)
        keyFile.remove(key)
        if (currentKey == key) {
            currentKey = null
            currentDir = null
        }
        rebuild()
    }

    /** Collapse every branch and abandon pending expansions without discarding cached listings. */
    fun collapseAll() {
        cancelPendingPin()
        usageBranches.clear()
        pendingSqliteSearch.clear()
        pendingSqliteSql.clear()
        abandoned.addAll(loadingKeys)
        abandoned.addAll(connecting)
        pendingExpand = null
        revealSequence++
        revealLoadingKey = null
        revealingPath = false
        restoring = false
        pendingCurrentDesc = null
        expanded.clear()
        keptOpen.clear()
        searchState.values.forEach { it.job?.cancel() }
        searchState.clear()
        closeAllInfo()
        currentKey = null
        currentDir = null
        rebuild()
    }

    /**
     * Collapse the current directory and move "current directory" up one level.
     * Server/favorite roots are not standalone [FileNode] rows (their children hang
     * directly under the [ServerNode]/[FavoriteNode] row — see [addServer]/
     * [addFavorite]), so when `parentPath` walks up to one of those we collapse the
     * container node itself instead; one level further collapses its containing
     * [GroupNode], walking all the way back to the top of the tree. We no longer
     * short-circuit by clearing `currentDir` at the first source-side root.
     */
    fun up() {
        val key = currentKey ?: return
        val sqlite = sqlitePathTarget()
        if (sqlite != null) {
            upFromSqlite(key, sqlite)
            return
        }
        when {
            key.startsWith("g:") -> {
                clearExpansionBelow(key)
                currentKey = null
                currentDir = null
            }
            key.startsWith("index:") -> {
                val parent = expansionParents[key]
                clearExpansionBelow(key)
                currentKey = parent
                currentDir = parent?.let { keyFile[it] }
            }
            key.startsWith("s:") -> {
                clearExpansionBelow(key)
                val conn = serverScheme[key]?.let { schemeToConn[it] }
                currentKey = conn?.let { "g:${groupIdFor(it)}" }
                currentDir = null
            }
            key.startsWith("fav:") -> {
                clearExpansionBelow(key)
                currentKey = "g:fav"
                currentDir = null
            }
            else -> {
                val cur = currentDir ?: return
                clearExpansionBelow(key)
                val up = upTarget(key, cur)
                val parent = up?.second
                currentDir = parent // When landing on a group row there is no "current directory" — same as the g:/s: branches.
                currentKey = when {
                    up == null -> null
                    parent == null -> up.first
                    else -> up.first ?: containerKeyFor(parent) ?: fileKey(parent)
                }
            }
        }
        closeAllInfo()
        rebuild()
    }

    private fun upFromSqlite(key: String, database: FileNode) {
        if (key != database.key) {
            closeAllInfo()
            currentKey = database.key
            scrollKey = database.key
            rebuild()
            return
        }

        // Follow this row's visible branch first. The same file may also appear under a favorite
        // or a temporary mount, and currentDir can belong to a different open branch.
        val ancestors = ancestorKeysOf(database)
        val rows = state.value.rows
        val parent = rows.asReversed().firstNotNullOfOrNull { row ->
            val listed = row.key in ancestors && children[row.key]?.any {
                it.scheme == database.file.scheme && it.path == database.file.path
            } == true
            if (listed) {
                (mountRoots[row.key] ?: keyFile[row.key])?.takeIf { it.isDir }?.let { row.key to it }
            } else null
        } ?: parentRow(database.file)?.takeIf { (parentKey, _) -> rows.any { it.key == parentKey } }
            ?.let { (parentKey, file) -> parentKey to (mountRoots[parentKey] ?: file) }

        if (parent != null) {
            clearExpansionBelow(database.key)
            closeAllInfo()
            currentKey = parent.first
            currentDir = parent.second
            scrollKey = parent.first
            rebuild()
        } else {
            val directory = mountedSqliteParent?.takeIf { fileKey(it.first) == fileKey(database.file) }?.second
                ?: runCatching { FsRegistry.of(database.file).parentOf(database.file) }.getOrNull()
                ?: return
            clearExpansionBelow(database.key)
            closeAllInfo()
            rebuild()
            revealPath(directory)
        }
    }

    /**
     * Where "Up" should land: the key of the row that becomes current in the tree
     * (returns null when only a string fallback is available) and the directory to
     * use as `currentDir`; null at the very top.
     *
     * Two spots used to drop the green highlight entirely:
     * - The **archive root** has `"/"` as its path (it IS the archive's own root),
     *   and the old code treated that as "we're at the top" and cleared everything.
     *   But it is not at the top of the tree — it hangs off a host file, so its
     *   parent should be the **directory containing the host file**, matching what
     *   collapsing an archive inside the tree does (see [toggleFile]).
     * - **SAF's path is a full document URI**, and `parentPath` splits it on `/` —
     *   not an actual parent directory. So `currentKey` ends up pointing at a row
     *   that doesn't exist — on screen, the green highlight just disappears.
     *
     * So ask the tree first: **whoever contains it is its parent**. That holds for
     * every source; string fallback is only for "ancestor never expanded" cases.
     */
    private fun upTarget(key: String, cur: XFile): Pair<String?, XFile?>? {
        if (mountRoots[key]?.let { it.scheme == cur.scheme && it.path == cur.path } == true) {
            val host = keyFile[key] ?: return null
            parentRow(host)?.let { return it } // The parent directory of the host file's row in the tree.
            val dir = runCatching { FsRegistry.of(host).parentOf(host) }.getOrNull() ?: return null
            return null to dir
        }
        parentRow(cur)?.let { return it }
        // Nothing in the tree contains it — so it is either the top-level row (no
        // parent), or a row hanging **directly under a group** (SAF grant roots do
        // this; like server roots, fall back to its containing group title).
        (_state.value.rows.firstOrNull { it.key == key } as? FileNode)?.let { row ->
            if (row.depth == 0) return null
            groupRowAbove(key)?.let { return it to null }
        }
        if (cur.path == "/" || cur.path.isEmpty()) return null
        return null to cur.copy(path = cur.parentPath)
    }

    /** The nearest group row above [key] in the tree (only meaningful when it is not a top-level root — see [upTarget]). */
    private fun groupRowAbove(key: String): String? {
        val rows = _state.value.rows
        val i = rows.indexOfFirst { it.key == key }
        if (i < 0) return null
        for (j in i - 1 downTo 0) if (rows[j] is GroupNode) return rows[j].key
        return null
    }

    /** Of the expanded directories, who contains [file] — return that row's key and XFile. */
    private fun parentRow(file: XFile): Pair<String, XFile>? {
        val parents = children.entries.filter { (_, list) ->
            list.any { it.scheme == file.scheme && it.path == file.path }
        }
        // A storage directory can have a cached listing in both tree locations.
        // Up must follow the visible branch, not a collapsed shortcut's old cache.
        val k = (parents.firstOrNull { it.key in expanded } ?: parents.firstOrNull())?.key ?: return null
        return keyFile[k]?.let { k to it }
    }

    /** The group id the server lives in (lan/dav/sftp/ftp) — matches the mapping used by [revealPath]. */
    private fun groupIdFor(conn: SavedConnection): String = when {
        conn.type == "smb" -> "lan"
        conn.type == "nfs" -> "nfs"
        conn.type == "webdav" -> "dav"
        conn.isMediaServer() -> "media" // Jellyfin and Emby share one group.
        else -> conn.type
    }

    /** Whether [x] is exactly the root of some expanded server/favorite — if so, return that node's key ("s:.." / "fav:.."),
     *  used by [up] to fall back to the container node itself rather than a fileKey that was never really expanded. */
    private fun containerKeyFor(x: XFile): String? = keyFile.entries.firstOrNull { (k, v) ->
        (k.startsWith("s:") || k.startsWith("fav:")) && v.scheme == x.scheme && v.path == x.path
    }?.key

    /** Re-read watched local directories after filesystem events. */
    fun refreshLocal() {
        refreshTrashRoot()
        refreshQuietly(localRefreshTargets())
    }

    private var propertiesIndexPolicy = com.twig.app.index.ScanExclusionSettings.propertiesUseIndex(getApplication())

    /**
     * onResume also checks the current directory on any backend, including server/favorite roots.
     *
     * ★ Expanded **local** directories are only re-read when [reReadExpanded] is set.
     * Every expanded local directory already has a file watcher, so re-listing all of them
     * on every resume meant reading the whole visible tree again (one stat per file) just
     * to find nothing — that read is what made "coming back from a file" feel slow.
     * Events that arrive while the app sits in the background are remembered by the pane
     * and replayed here, so a change made in another app still shows up.
     */
    fun refreshOnResume(reReadExpanded: Boolean = false, checkTrashRoot: Boolean = true) {
        reloadIndexBrowser(clearBeforeRead = true)
        val policy = com.twig.app.index.ScanExclusionSettings.propertiesUseIndex(getApplication())
        if (policy != propertiesIndexPolicy) {
            propertiesIndexPolicy = policy
            _state.value.rows.filterIsInstance<InfoNode>().filter { it.selection || it.file.isDir }
                .distinctBy { if (it.selection) "selection" else fileKey(it.file) }.forEach { updateInfoStats(it) }
        }
        if (checkTrashRoot) refreshTrashRoot()
        val targets = LinkedHashMap<String, XFile>()
        if (reReadExpanded) localRefreshTargets().forEach { (key, file) -> targets[key] = file }
        expandedSnapshot().forEach { key ->
            keyFile[key]?.takeIf { it.scheme == "trash" && it.isDir }?.let { targets[key] = it }
        }
        currentDir?.let { dir ->
            keyFile.forEach { (key, file) ->
                if (!key.startsWith("index:") && file.scheme == dir.scheme && file.path == dir.path && file.isDir) targets[key] = file
            }
            // Archive rows keep the host file in keyFile, while currentDir is the mounted root.
            currentKey?.takeIf { mountRoots[it] == dir }?.let { key -> targets[key] = dir }
        }
        targets.remove(trashRootKey) // The root probe already lists it, even when collapsed.
        refreshQuietly(targets.toList(), expandedOnly = false)
    }

    private fun localRefreshTargets(): List<Pair<String, XFile>> =
        expandedSnapshot().filterNot { it.startsWith("index:") }.mapNotNull { key ->
            keyFile[key]?.takeIf { it.scheme == "file" && it.isDir }?.let { key to it }
        }

    private val quietRefreshing = HashSet<String>()

    /** Keep cached rows visible while reading; publish only changes and never alter navigation. */
    private fun relistQuietly(key: String, dir: XFile) = refreshQuietly(listOf(key to dir))

    private fun refreshQuietly(targets: List<Pair<String, XFile>>, expandedOnly: Boolean = true) {
        val requests = targets.distinctBy { it.first }.mapNotNull { (key, dir) ->
            val cached = children[key] ?: return@mapNotNull null
            if (!quietRefreshing.add(key)) return@mapNotNull null
            Triple(key, dir, cached)
        }
        if (requests.isEmpty()) return
        viewModelScope.launch {
            try {
                val fresh = withContext(io) {
                    requests.mapNotNull { (key, dir, cached) ->
                        runCatching { Triple(key, cached, listChildren(dir, key)) }.getOrNull()
                    }
                }
                var changed = false
                for ((key, cached, listing) in fresh) {
                    if (expandedOnly && key !in expanded) continue
                    // A mutation, explicit refresh or navigation may have replaced this cache meanwhile.
                    if (children[key] !== cached) continue
                    val accessChanged = listing.dataRootAccess?.let { (path, readable) ->
                        (path in readableDataRoots) != readable
                    } == true
                    val noticesChanged = listing.trashNotices?.let { it != trashNotices } == true
                    val sorted = sortList(key, applyListing(listing))
                    rememberCounts(key, sorted)
                    if ((accessChanged || noticesChanged) && key in expanded) changed = true
                    if (cached == sorted) continue
                    if (selectParentOfRemovedNode(key, sorted)) changed = true
                    children[key] = sorted
                    if (key in expanded) changed = true
                }
                if (changed) rebuild()
            } finally {
                requests.forEach { quietRefreshing.remove(it.first) }
            }
        }
    }

    /**
     * Clear [dir]'s own children cache (whether expanded or not). [refresh] only
     * re-lists "currently expanded" directories — so if you create a directory on a
     * collapsed one (long-press menu, no need to open it first) and it was previously
     * expanded then collapsed, the cache holds the stale list, refresh doesn't touch
     * it, and the next expansion shows the pre-creation state (only a full app
     * restart rebuilds everything and "seems to fix it"). Clearing here guarantees the
     * next expansion re-fetches.
     */
    fun invalidate(dir: XFile) {
        DirectoryCounts.invalidate(dir)
        keyFile.entries.filter { it.value.scheme == dir.scheme && it.value.path == dir.path }
            .forEach { children.remove(it.key) }
        children.remove(fileKey(dir))
    }

    private val storageAccess = HashMap<String, XFile>()
    private var documentAccessGeneration = 0

    private fun storageRoot(path: String): XFile = storageAccess[path] ?: XFile("file", path, true,
        canWrite = AndroidDataAccess.instance?.route(path)?.writable() ?: true)

    /** Grants are global: drop obsolete listing permissions in both resident panes. */
    fun refreshDocumentAccess() {
        val generation = ++documentAccessGeneration
        val targets = expandedSnapshot().mapNotNull { key ->
            keyFile[key]?.takeIf { it.isDir && it.scheme in setOf("file", "saf") }?.let { key to it }
        }
        val roots = StorageVolumes.cached(getApplication()).map { XFile("file", it.path, true) }
        val selected = currentDir
        viewModelScope.launch {
            val fresh = HashMap<String, Listing>()
            val metadata = HashMap<XFile, XFile>()
            withContext(io) {
                for (file in (roots + listOfNotNull(selected)).distinct()) {
                    if (file.scheme !in setOf("file", "saf")) continue
                    metadata[file] = runCatching { FsRegistry.of(file).stat(file.path) }.getOrNull()
                        ?: file.copy(canRead = false, canWrite = false, accessProbe = null)
                }
                for ((key, file) in targets) runCatching { fresh[key] = listChildren(file) }
            }
            if (generation != documentAccessGeneration) return@launch
            for (root in roots) metadata[root]?.let { storageAccess[root.path] = it }
            for ((key, file) in targets) {
                DirectoryCounts.invalidate(file)
                children.remove(key)
                fresh[key]?.let { putListing(key, it) }
            }
            if (currentDir == selected) selected?.let { metadata[it]?.let { updated -> currentDir = updated } }
            rebuild()
        }
    }

    /** Refresh after a mutation: re-list every expanded directory. */
    fun refresh() {
        reloadIndexBrowser()
        refreshTrashRoot()
        val targets = expandedSnapshot().filterNot { it == trashRootKey || it == pendingPin?.key || it.startsWith("index:") }
            .mapNotNull { key -> keyFile[key]?.let { key to it } }
        val (databases, directories) = targets.partition { (key, file) -> isSqlite(file, key) }
        databases.forEach { (key, file) -> sqliteTree.refresh(key, file) }
        viewModelScope.launch {
            val fresh = HashMap<String, Listing>()
            withContext(io) {
                for ((k, f) in directories) runCatching { fresh[k] = listChildren(f) }
            }
            for ((k, l) in fresh) putListing(k, l)
            rebuild()
        }
    }

    // ---- Expansion logic ----

    /**
     * Claim this tap. In accordion mode earlier in-flight expansions are abandoned;
     * multiple-branch mode lets visible requests finish independently. See [pendingExpand].
     *
     * **Every "open this row" entry point must call this**, including the synchronous
     * branch that just expands from cache: synchronous expansion also calls
     * [accordionExpand], and without claiming, a slower one can still collapse it
     * after the fact.
     */
    private fun claimExpand(key: String) {
        if (pendingPin?.let { it.key != key } == true) cancelPendingPin()
        if (!allowMultipleExpandedNodes()) {
            abandoned.addAll(loadingKeys.filter { it != key })
            abandoned.addAll(connecting.filter { it != key })
            pendingExpand?.takeIf { it != key }?.let { abandoned.add(it) }
        }
        abandoned.remove(key) // Tapping back on a row we just abandoned: the spinner is reinstated, and the landing counts again.
        pendingExpand = key
    }

    /** Asynchronous expansion lands: clear the spinner and answer "does this still count?" (see [pendingExpand]). */
    private fun landExpand(key: String, independentLoads: Boolean = true): Boolean {
        // Independent loads may finish in any order. A hidden row (its parent was
        // folded) must not reopen itself when its listing finally arrives.
        val independent = key !in abandoned &&
            state.value.rows.any { it.key == key }
        loadingKeys.remove(key)
        connecting.remove(key)
        abandoned.remove(key)
        val latest = pendingExpand == key
        if (latest) pendingExpand = null
        return if (independentLoads && allowMultipleExpandedNodes()) independent else latest
    }

    /** Should this row show a spinner? Real work is in flight and the user hasn't abandoned it yet (see [abandoned]). */
    private fun busy(key: String): Boolean =
        revealLoadingKey == key || (key !in abandoned && (loadingKeys.contains(key) || connecting.contains(key)))

    private fun allowMultipleExpandedNodes(): Boolean = Prefs.allowMultipleExpandedNodes(getApplication())

    /** Explicit folding forgets the entire subtree's expansion, in either tree mode. */
    private fun collapseBranch(key: String): Boolean {
        if (key !in expanded) return false
        clearExpansionBelow(key)
        return true
    }

    private fun clearExpansionBelow(key: String, includeRoot: Boolean = true) {
        Thumbs.cancelPending(descendantFilesByKey(key))
        SizeProbes.cancelPending(descendantFilesByKey(key))
        val folded = HashSet<String>()
        val candidates = expandedSnapshot() + keptOpen.keys + loadingKeys + connecting
        for (candidate in candidates) {
            if (key in keptOpen[candidate].orEmpty()) {
                folded.add(candidate)
                continue
            }
            var parent: String? = if (includeRoot) candidate else expansionParents[candidate]
            val visited = HashSet<String>()
            while (parent != null && visited.add(parent)) {
                if (parent == key) {
                    folded.add(candidate)
                    break
                }
                parent = expansionParents[parent]
            }
        }
        expanded.removeAll(folded)
        keptOpen.keys.removeAll(folded)
        abandoned.addAll(folded.filter { it in loadingKeys || it in connecting })
        if (pendingExpand in folded) pendingExpand = null
    }

    /** Expand a branch, retaining other branches when the setting permits it. */
    private fun accordionExpand(key: String) {
        if (!allowMultipleExpandedNodes()) {
            val ancestors = ancestorKeysOf(key)
            // The accordion folds every branch that isn't on the way to the node just
            // opened — except the ones the user opened from the row icon (see
            // [keptOpen]): expanding another node must not fold those away.
            val keep = HashSet(ancestors).apply { add(key); addAll(keptOpenKeys()) }
            // Iterating a synchronizedSet must be guarded by the set itself.
            foldOutside(keep)
        }
        expanded.add(key)
    }

    private fun foldOutside(keep: Set<String>) {
        synchronized(expanded) { expanded.removeAll { it !in keep } }
        // Index searches render even when their owners are collapsed. Keep the
        // attachment only when the active or pinned branch runs through it.
        searchState.keys.filter { it.startsWith("f:index:") && "search:$it" !in keep }
            .forEach { searchState.remove(it)?.job?.cancel() }
    }

    /** Snapshot of [expanded]; anywhere we iterate it, take a snapshot first — don't iterate directly (see field comments). */
    private fun expandedSnapshot(): List<String> = synchronized(expanded) { expanded.toList() }

    /** Use the clicked row occurrence when aliases share a key in the visible tree. */
    private fun ancestorKeysOf(node: Node): Set<String> {
        val rows = state.value.rows
        val index = rows.indexOfFirst { it === node }
        if (index < 0) return ancestorKeysOf(node.key)
        val ancestors = HashSet<String>()
        var depth = node.depth
        for (i in index - 1 downTo 0) {
            if (rows[i].depth < depth) {
                ancestors.add(rows[i].key)
                depth = rows[i].depth
                if (depth == 0) break
            }
        }
        return ancestors
    }

    private fun ancestorKeysOf(key: String): Set<String> =
        TreeKeys.ancestorKeys(_state.value.rows.map { TreeKeys.Row(it.key, it.depth) }, key)

    /**
     * Long-press menu "Properties": toggle the info card under this file's row. Multiple
     * cards can stay open at once, independently; first open reads asynchronously
     * (EXIF / media info / app info may involve IO).
     */
    fun toggleInfo(n: FileNode) {
        if (n.indexBrowse) toggleIndexInfo(n) else toggleInfo(n.file)
    }

    /** Build a Basic-only card using private libraries, including disconnected sources. */
    internal fun indexInfo(node: FileNode?): com.twig.app.FileInfo.Details {
        val runtime = com.twig.app.index.FileIndexes.runtime(getApplication())
        val available = runtime.libraries().map { it.source }
        val libraries = node?.indexLibrary?.let { source ->
            check(source in available) { str(R.string.index_read_failed) }
            listOf(source)
        } ?: available
        var file = node?.file ?: indexSearchRoot
        var totals: com.twig.app.index.IndexTotals? = null
        var directCounts: Pair<Long, Long>? = if (node == null) libraries.size.toLong() to 0L else null
        if (node != null && !file.isDir) {
            val library = checkNotNull(node.indexLibrary)
            val row = runtime.browseLibrary(library, file.copy(path=file.parentPath, isDir=true), false)
                .firstOrNull { it.entry.path == file.path }
            checkNotNull(row) { str(R.string.index_read_failed) }
            file = row.entry.toFile(file.scheme)
        } else {
            val parts = libraries.flatMap { library ->
                val directory = if (node != null)
                    runtime.openStoredRead(library, file)?.use { it.directory() } else null
                if (directory != null) {
                    file = directory.entry.toFile(file.scheme)
                    directCounts = directory.directDirectories.toLong() to directory.directLeaves.toLong()
                }
                if (directory != null && node?.indexRecords != true) {
                    listOf(directory.totals)
                } else if (node == null || node.indexRecords || file.path == "/") {
                    runtime.browseLibrary(library, file, true).outermostRoots().mapNotNull { row -> row.totals?.let { total ->
                        total.copy(directories=total.directories + if (row.entry.path == "/") 0 else 1)
                    } }
                } else error(str(R.string.index_read_failed))
            }
            totals = com.twig.app.index.IndexTotals(
                parts.sumOf { it.files }, parts.sumOf { it.directories }, parts.sumOf { it.knownBytes },
                parts.sumOf { it.unknownSizeFiles }, parts.sumOf { it.unsupportedEntries },
                if (parts.all { it.exact }) com.twig.app.index.IndexScanState.COMPLETE else com.twig.app.index.IndexScanState.INTERRUPTED,
                parts.sumOf { it.skippedDirectories })
        }
        return com.twig.app.FileInfo.stored(getApplication(), file,
            node?.label ?: node?.file?.name ?: str(R.string.index_title), totals, directCounts)
    }

    fun toggleIndexInfo(node: FileNode?) {
        val anchor = node?.let(::indexAnchor) ?: indexSearchRoot
        val key = fileKey(anchor)
        if (!infoOpen.remove(key)) {
            infoOpen.add(key)
            val job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                try {
                    val details = withContext(io) { indexInfo(node) }
                    if (key in infoOpen) { infoCache[key] = details; rebuild() }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    if (key in infoOpen) {
                        infoCache[key] = com.twig.app.FileInfo.Details(emptyList(), str(R.string.index_read_failed))
                        rebuild()
                    }
                } finally { if (infoLoads[key] === coroutineContext[kotlinx.coroutines.Job]) infoLoads.remove(key) }
            }
            infoLoads[key]?.cancel()
            infoLoads[key] = job
            job.start()
        } else infoLoads.remove(key)?.cancel()
        rebuild()
    }

    /** Open or focus properties; shortcut page indices refer to the final section list. */
    fun showInfo(file: XFile, tab: Int = 0) {
        val key = fileKey(file)
        requestedInfoTab[key] = tab
        if (file.isDir && tab != 0 && dirScan[key]?.scanning == true) stopDirScan(key)
        if (key !in infoOpen) toggleInfo(file, tab)
        if (key !in infoLoads) applyRequestedInfoTab(key, file)
    }

    private fun applyRequestedInfoTab(key: String, file: XFile) {
        val requested = requestedInfoTab.remove(key) ?: return
        val details = infoCache[key] ?: return
        val last = com.twig.app.FileInfo.tabs(getApplication(), file, details).lastIndex.coerceAtLeast(0)
        selectInfoTab(InfoNode(file, 0, details), requested.coerceIn(0, last))
    }

    /** Snapshot the selection and attach its aggregate properties above the first selected row. */
    fun toggleSelectionInfo(targets: List<XFile>, anchorKey: String? = null) {
        val selectedKeys = targets.mapTo(HashSet()) { fileKey(it) }
        val anchor = _state.value.rows.filterIsInstance<FileNode>()
            .firstOrNull { fileKey(it.file) in selectedKeys && (anchorKey == null || it.key == anchorKey) } ?: return
        val previous = selectionInfo
        closeSelectionInfo()
        if (previous?.targets == targets && previous.anchor == anchor.key) {
            rebuild()
            return
        }
        val scan = DirScanState()
        selectionInfo = SelectionInfo(anchor.key, targets.toList(), scan)
        rebuild()
        scan.job = viewModelScope.launch {
            val start = android.os.SystemClock.elapsedRealtime()
            try {
                selectionStats(getApplication(), targets, io).collect {
                    scan.stat = it
                    rebuild()
                }
                val left = DIR_SCAN_MIN_SPIN_MS - (android.os.SystemClock.elapsedRealtime() - start)
                if (left > 0) kotlinx.coroutines.delay(left)
            } finally {
                scan.scanning = false
                rebuild()
            }
        }
    }

    private fun closeSelectionInfo() {
        selectionInfo?.scan?.job?.cancel()
        selectionInfo = null
    }

    /**
     * Drop the properties card of the current selection. The refresh button clears the
     * selection itself, so the card describing it would be a snapshot of nothing.
     */
    fun clearSelectionInfo() {
        if (selectionInfo == null) return
        closeSelectionInfo()
        rebuild()
    }

    /** The next rebuild discards card caches and cancels their loading and directory scans. */
    private fun closeAllInfo() {
        infoOpen.clear()
        closeSelectionInfo()
        if (sqliteTreeState.isInitialized()) sqliteTree.closeProperties()
    }

    /** Same as above but takes a file directly (favorite rows have no matching [FileNode]; the menu's "Properties" entry uses this). */
    fun toggleInfo(file: XFile) = toggleInfo(file, 0)

    private fun toggleInfo(file: XFile, initialTab: Int) {
        val key = fileKey(file)
        if (!infoOpen.remove(key)) {
            infoOpen.add(key)
            if (file.isDir && initialTab == 0) startDirScan(key, file)
            if (!infoCache.containsKey(key)) {
                val job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    try {
                        val initial = withContext(io) {
                            runCatching { com.twig.app.FileInfo.initial(getApplication(), file) }
                                .getOrElse { com.twig.app.FileInfo.Details(emptyList(), it.message ?: str(R.string.info_failed)) }
                        }
                        publishInfo(key, file, initial)
                        if (initial.sections.isEmpty()) return@launch
                        val d = try {
                            kotlinx.coroutines.runInterruptible(io) { com.twig.app.FileInfo.load(getApplication(), file) }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Preserve basic fields and finish any loading placeholder on failure.
                            initial.copy(sections = initial.sections.map { it.copy(loading = false) })
                        }
                        publishInfo(key, file, d)
                    } finally {
                        if (infoLoads[key] === coroutineContext[kotlinx.coroutines.Job]) {
                            infoLoads.remove(key)
                            if (key in infoOpen) applyRequestedInfoTab(key, file)
                        }
                    }
                }
                infoLoads[key] = job
                job.start()
            }
        } else {
            stopDirScan(key)
        }
        rebuild()
    }

    private fun publishInfo(key: String, file: XFile, details: com.twig.app.FileInfo.Details) {
        if (key !in infoOpen) return
        val previous = infoCache[key]
        val selected = infoTab[key] ?: 0
        if (previous != null) {
            com.twig.app.FileInfo.tabs(getApplication(), file, previous).getOrNull(selected)?.title?.let { title ->
                infoTab[key] = com.twig.app.FileInfo.tabs(getApplication(), file, details)
                    .indexOfFirst { it.title == title }.coerceAtLeast(0)
            }
        }
        infoCache[key] = details
        rebuild()
    }

    internal suspend fun saveUnixField(file: XFile, field: com.twig.app.FileInfo.UnixField, value: Long): Boolean {
        if (field != com.twig.app.FileInfo.UnixField.PERMISSIONS && value !in 0..com.twig.app.UnixFiles.MAX_OWNERSHIP_ID) return false
        val (section, saved) = withContext(io) {
            val fs = FsRegistry.of(file)
            val source = fs as? com.twig.core.UnixMetadataSource ?: return@withContext null to false
            val writer = fs as? com.twig.core.UnixMetadataWrite ?: return@withContext null to false
            val current = source.unixMetadata(file, includeContext = false) ?: return@withContext null to false
            if (field !in com.twig.app.FileInfo.unixEdits(file, current)) return@withContext null to false
            val requested = when (field) {
                com.twig.app.FileInfo.UnixField.PERMISSIONS ->
                    com.twig.core.TransferAttributes(mode = (current.mode and 0xE00) or (value.toInt() and 0x1FF))
                com.twig.app.FileInfo.UnixField.UID -> com.twig.core.TransferAttributes(uid = value)
                com.twig.app.FileInfo.UnixField.GID -> com.twig.core.TransferAttributes(gid = value)
            }
            fun matches(attributes: com.twig.core.UnixMetadata): Boolean =
                (requested.mode == null || attributes.mode and 0xFFF == requested.mode) &&
                    (requested.uid == null || attributes.uid == requested.uid) &&
                    (requested.gid == null || attributes.gid == requested.gid)
            if (!matches(current)) writer.applyMetadata(file, requested)
            val updated = source.unixMetadata(file) ?: return@withContext null to false
            val section = com.twig.app.FileInfo.unixSection(getApplication(), file, updated)
            section to (!updated.isSymbolicLink && matches(updated))
        }
        if (section != null) {
            val key = fileKey(file)
            infoCache[key]?.let { details ->
                publishInfo(key, file, details.copy(sections = details.sections.map {
                    if (it.title == section.title) section else it
                }))
            }
            parentRow(file)?.let { refreshQuietly(listOf(it)) }
        }
        return saved
    }

    /**
     * Recursive stats for a directory's properties card (file count / dir count /
     * total size): scan begins when the Basic tab is selected, refreshing along the way.
     * Leaving Basic cancels unfinished work; completed stats remain until the card closes.
     * Closing the card (toggling via [toggleInfo] again / ✕) or collapsing the
     * directory (clean-up inside [rebuild]) cancels it — scanning large trees,
     * especially on network sources, is expensive and shouldn't keep running
     * when the card is no longer visible.
     */

    private fun startDirScan(key: String, dir: XFile, forceLive: Boolean = false,
        selection: com.twig.app.index.IndexSelection? = null,
    ) {
        dirScan.remove(key)?.job?.cancel()
        val st = DirScanState()
        dirScan[key] = st
        st.job = viewModelScope.launch {
            val t0 = android.os.SystemClock.elapsedRealtime()
            try {
                directoryStats(getApplication(), dir, io, forceLive, selection).collect {
                    st.stat = it
                    rebuild()
                }
                // If the scan finishes too quickly, keep the spinner a bit longer (see
                // DIR_SCAN_MIN_SPIN_MS): the numbers are already final, this half-second
                // only affects when the spinner stops.
                val left = DIR_SCAN_MIN_SPIN_MS - (android.os.SystemClock.elapsedRealtime() - t0)
                if (left > 0) kotlinx.coroutines.delay(left)
            } finally {
                st.scanning = false
                rebuild()
            }
        }
    }

    fun updateInfoStats(node: InfoNode, forceLive: Boolean = false, selected: com.twig.app.index.IndexSelection? = null) {
        if (node.file.scheme == "index") return
        if (node.selection) {
            val info = selectionInfo ?: return
            info.scan.job?.cancel()
            info.scan.stat = DirStat()
            info.scan.scanning = true
            info.scan.job = viewModelScope.launch {
                try {
                    selectionStats(getApplication(), info.targets, io, forceLive).collect { info.scan.stat = it; rebuild() }
                } finally {
                    info.scan.scanning = false
                    rebuild()
                }
            }
        } else if (fileKey(node.file) in infoOpen) {
            startDirScan(fileKey(node.file), node.file, forceLive, selected)
        }
        rebuild()
    }

    private fun stopDirScan(key: String) {
        dirScan.remove(key)?.job?.cancel()
    }

    /** For unit tests only: count of in-flight directory-recursive stat scans (must drop to zero after the card is closed/collapsed). */
    internal fun activeDirScans(): Int = dirScan.count { it.value.job?.isActive == true } +
        if (selectionInfo?.scan?.job?.isActive == true) 1 else 0

    /**
     * Switch the properties card's tab. Switching to Hash auto-starts computation
     * for local files; network files wait for the user
     * to tap "Compute" (a whole-file read — bandwidth/time is up to the user).
     */
    fun selectInfoTab(n: InfoNode, idx: Int) {
        if (n.selection || n.file.scheme == "index") return // Aggregate properties have only the Basic tab, with no single-file hash.
        val key = fileKey(n.file)
        requestedInfoTab.remove(key) // A manual tab choice supersedes a pending shortcut.
        infoTab[key] = idx
        if (n.file.isDir) {
            if (idx == 0 && key !in dirScan) startDirScan(key, n.file)
            else if (idx != 0 && dirScan[key]?.scanning == true) stopDirScan(key)
        }
        val page = com.twig.app.FileInfo.tabs(getApplication(), n.file, n.details, n.selection).getOrNull(idx)
        val isHash = page != null && page.section == null
        if (isHash && n.file.scheme == "file" && !hashCache.containsKey(key) && !hashing.contains(key)) {
            startHash(key, n.file)
        }
        rebuild()
    }

    /** Manual "compute hash" button on the Hash tab (network files). */
    fun computeHash(n: InfoNode) {
        if (n.selection || n.file.scheme == "index") return
        val key = fileKey(n.file)
        if (!hashCache.containsKey(key) && !hashing.contains(key)) startHash(key, n.file)
        rebuild()
    }

    private fun startHash(key: String, file: XFile) {
        hashing.add(key)
        viewModelScope.launch {
            val r = runCatching {
                withContext(io) { com.twig.app.FileInfo.hashes(file) }
            }
            hashing.remove(key)
            if (infoOpen.contains(key)) {
                hashCache[key] = r.getOrElse { listOf(str(R.string.err_hash_failed) to (it.message ?: str(R.string.err_hash_read_error))) }
                rebuild()
            }
        }
    }

    /**
     * Kick off a recursive wildcard search: results hang as a virtual directory under
     * [root]'s row, streamed in and rebuilt every ~250ms (throttled to avoid having
     * many hits trigger a full tree rebuild one by one). Re-issuing against the same
     * directory cancels the previous job and starts over with a clean slate.
     * [root] must currently have a visible [FileNode] row in the tree (otherwise the
     * virtual directory has nowhere to hang); otherwise this call is silently dropped —
     * [rebuild]'s cleanup logic also cancels the job and discards state when the row
     * becomes invisible.
     *
     * The highlight frame ([CurrentDirFrame] frames the currentKey row + its direct
     * children) moves to the search virtual directory itself ([SearchNode.key]) rather
     * than staying on the searched directory — otherwise the frame would enclose
     * "directory + search-results virtual-directory title row" and skip the result list
     * one level below (see the fallback in [closeSearch]).
     */
    fun startSearch(root: XFile, pattern: String, forceLive: Boolean = false,
        selection: com.twig.app.index.IndexSelection? = null,
        filter: com.twig.app.index.IndexFilter = com.twig.app.index.IndexFilter(),
        sizeInput: Pair<String, String>? = null,
    ) {
        val key = fileKey(root)
        if (!hasSearchAnchor(key)) return
        searchState.remove(key)?.job?.cancel()
        val st = SearchState(pattern, filter = filter, sizeInput = sizeInput)
        searchState[key] = st
        currentDir = root
        currentKey = "search:$key"
        rebuild()
        var lastUi = 0L
        st.job = viewModelScope.launch {
            try {
                searchFiles(getApplication(), root, pattern, forceLive, selection, filter).collect { event ->
                    when (event) {
                        is FileSearchEvent.Source -> { st.index = event.selection }
                        is FileSearchEvent.Hit -> if (!st.deletedPaths.contains(event.file)) {
                            st.results.add(event.file)
                        }
                        is FileSearchEvent.Missing -> st.results.removeAll { it.path in event.paths }
                        is FileSearchEvent.Finished -> st.truncated = event.truncated
                        FileSearchEvent.Failed -> { st.results.clear(); st.index = null; st.failed = true }
                    }
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastUi > 250 || event is FileSearchEvent.Source) {
                        rebuild()
                        // A slow render must not make the very next hit trigger another render.
                        lastUi = android.os.SystemClock.elapsedRealtime()
                    }
                }
            } finally {
                st.scanning = false
                rebuild()
            }
        }
    }

    internal fun removeDeletedSearchResults(files: List<XFile>) {
        if (files.isEmpty() || searchState.isEmpty()) return
        val deleted = SearchDeletedPaths().apply { add(files) }
        var changed = false
        for ((key, search) in searchState) {
            if (key.startsWith("f:${indexSearchRoot.scheme}:")) continue
            if (search.scanning) search.deletedPaths.add(files)
            if (search.results.removeAll(deleted::contains)) changed = true
        }
        if (changed) rebuild()
    }

    /**
     * Does the tree have a place to hang this search's results?
     *
     * ★ Don't just check "is there a row whose key equals `fileKey(root)`": **server
     * and favorite rows have keys `s:<label>` / `fav:…`**, and their attached rows
     * hang on the directory `keyFile[that key]` points at (see [addServer] /
     * [addFavorite]). Checking only the former would mean **a search issued at a
     * server root is silently dropped** — symptom: "I tap search and nothing happens".
     */
    private fun hasSearchAnchor(key: String): Boolean {
        val rows = _state.value.rows
        if (rows.any { it.key == key }) return true
        return rows.any { row -> keyFile[row.key]?.let { fileKey(it) == key } == true }
    }

    /**
     * Tap on the search virtual-directory row itself: cancel any in-flight scan and
     * remove it from the tree (results are not kept — the search must be re-issued).
     * If the highlight frame is currently on this search node, fall back to the
     * searched directory itself (rather than pointing at a key that no longer exists).
     */
    /**
     * For search results hung under a server/favorite row, look up by the directory
     * that row points at.
     *
     * ★ Search-result keys are `fileKey(directory)` (see [addAttachments]), **not**
     * the row's own `s:<label>` / `fav:<id>` — using the row's key returns nothing.
     */
    private fun searchDirKey(rowKey: String): String? = keyFile[rowKey]?.let { fileKey(it) }

    private fun hasSearchUnder(rowKey: String) =
        searchDirKey(rowKey)?.let { searchState.containsKey(it) } == true

    /** When collapsing a server/favorite row, also remove its attached search results (the attached-row render ignores expansion state). */
    private fun dropSearchUnder(rowKey: String) {
        searchDirKey(rowKey)?.let { searchState.remove(it)?.job?.cancel() }
    }

    private fun closeSearch(node: SearchNode) {
        val rootKey = fileKey(node.root)
        searchState.remove(rootKey)?.job?.cancel()
        if (currentKey == node.key) currentKey = if(node.root.scheme=="index") node.root.path.takeUnless { it=="/" } ?: "g:index" else rootKey
        rebuild()
    }

    fun openAsArchive(node: FileNode) {
        val file = node.file
        val key = node.key
        viewModelScope.launch {
            val detected = withContext(io) { com.twig.app.FileSniff.archiveExtension(file) }
            val live = state.value.rows.filterIsInstance<FileNode>().firstOrNull { it.key == key }
                ?: return@launch
            val named = Archives.schemeFor(file)
            val detectedScheme = detected?.let { Archives.schemeFor(com.twig.app.FileSniff.typedTwin(file, it)) }
            val scheme = detectedScheme ?: named
            val extension = if (detected != null && detectedScheme != named) detected else file.extension
            val mime = OpenFiles.archiveMime(extension)
            if (scheme == null || runCatching { FsRegistry.of(scheme) }.isFailure) {
                requestOpenAsFallback(file, mime)
                return@launch
            }
            if (live.reordering || loadingKeys.contains(key)) return@launch
            val previousScheme = archiveSchemeFor(file)
            val wasSqlite = isSqlite(file, key)
            if (scheme != named) forcedArchiveSchemes[fileKey(file)] = scheme
            else forcedArchiveSchemes.remove(fileKey(file))
            forcedSqlite.remove(key)
            pendingSqliteFallback.remove(key)
            sqliteTree.close(key)
            forcedArchive.add(key)
            if (previousScheme != scheme || wasSqlite) {
                if (collapseBranch(key)) leaveArchiveTarget(live)
                children.remove(key)
                mountRoots.remove(key)
            }
            if (key in expanded) return@launch
            if (!children.containsKey(key)) pendingArchiveFallback[key] = mime
            toggleFile(live.copy(expandable = true))
        }
    }

    /**
     * Long-press menu "Refresh": drop this node's child cache and re-fetch (git root
     * nodes also clear the status/log/diff cache).
     * Applies to any expandable node, not just git — the user can manually refresh a
     * directory / archive contents at any time.
     */
    fun refreshNode(n: FileNode) {
        if (!n.expandable) return
        if (isSqlite(n.file, n.key)) {
            if (n.key in expanded) sqliteTree.refresh(n.key, n.file) else sqliteTree.close(n.key)
            rebuild()
            return
        }
        val key = n.key
        children.remove(key)
        // Even while collapsed, drop the git cache: a manual refresh is the only
        // refresh path for SMB/WebDAV repositories, logCache has no TTL, so if we
        // don't clear on "refresh" while collapsed, the next expansion still shows
        // the old state.
        val isExpanded = expanded.contains(key)
        if (isExpanded) loadingKeys.add(key)
        rebuild()
        viewModelScope.launch {
            val r = runCatching {
                withContext(io) {
                    // Run invalidate right before the request fires (not before the
                    // main-thread rebuild above): clearing too early makes rebuild
                    // render with the empty cache, flashing the "registered-at-load
                    // time" branch name before the new one lands.
                    (FsRegistry.of(n.file) as? GitFileSystem)?.invalidate()
                    if (isExpanded) listChildren(n.file, key) else null
                }
            }
            loadingKeys.remove(key)
            r.fold(
                { it?.let { l -> putListing(key, l) }; rebuild() }, // Rebuild even when collapsed: the header may have updated with the invalidate.
                { rebuild(); emitFailure(it, n.file) },
            )
        }
    }

    private val indexSearchRoot = XFile("index", "/", true, canWrite=false)
    private var indexSources = emptyList<FileNode>()
    private var indexEpoch = 0L
    private val indexChildren = HashMap<String,List<com.twig.app.index.IndexBrowserEntry>>()

    private fun loadIndexSources(): List<FileNode> {
        val libraries = com.twig.app.index.FileIndexes.runtime(getApplication()).libraries()
        return libraries.zip(indexLibraryLabels(getApplication(), libraries)).map { (library, label) ->
            val connection = library.connection
            FileNode(library.root,1,true,false,
                label=label,keyPrefix="index:source:${library.source.id}:",indexLibrary=library.source,
                indexBrowse=true,indexRecords=true,sourceConnection=connection,
                sourceIcon=connection?.type?.let(FileIcons::sourceIconOfType) ?: R.drawable.ic_storage_root)
        }
    }

    private fun toggleIndexRoot(node: GroupNode) {
        currentKey = node.key; currentDir = null
        if (collapseIndexBranch(node.key, indexSearchRoot)) return
        claimExpand(node.key)
        accordionExpand(node.key)
        rebuild()
        val epoch = ++indexEpoch
        viewModelScope.launch {
            try {
                val sources = withContext(io) { loadIndexSources() }
                if (epoch != indexEpoch) return@launch
                indexSources = sources
                rebuild()
            } catch(e: Exception) { if(e is kotlinx.coroutines.CancellationException) throw e; emitError(e.message) }
        }
    }

    private var indexReload: kotlinx.coroutines.Job? = null
    private var indexReloading = false

    /** Keep same-session rows stable; foreground re-entry discards them before reauthorization. */
    fun reloadIndexBrowser(clearBeforeRead: Boolean = false) {
        val opened=state.value.rows.filterIsInstance<FileNode>().filter { it.indexBrowse && it.key in expanded }
        val epoch=++indexEpoch
        indexReload?.cancel()
        if (clearBeforeRead) indexChildren.clear()
        if (!indexBranchOpen()) {
            indexReloading = false
            return
        }
        indexReloading = true
        rebuild()
        indexReload = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val fresh=withContext(io) {
                    val reloadContext = kotlin.coroutines.coroutineContext
                    reloadContext.ensureActive()
                    val sources=loadIndexSources()
                    val listings=HashMap<String,List<com.twig.app.index.IndexBrowserEntry>>()
                    opened.filter { node -> node.file.scheme=="file" || sources.any { it.file.scheme==node.file.scheme } }.forEach { node ->
                        try {
                            reloadContext.ensureActive()
                            listings[node.key]=com.twig.app.index.FileIndexes.runtime(getApplication()).browseLibrary(checkNotNull(node.indexLibrary),node.file,node.indexRecords) {
                                reloadContext.ensureActive()
                            }
                        } catch(e: Exception) { if(e is kotlinx.coroutines.CancellationException) throw e }
                    }
                    sources to listings
                }
                if(epoch != indexEpoch) return@launch
                indexSources=fresh.first
                indexChildren.clear()
                fresh.second.forEach { (key, rows) -> indexChildren[key] = sortIndexRows(key, rows) }
                rebuild()
            } catch(e: Exception) { if(e is kotlinx.coroutines.CancellationException) throw e; emitError(e.message) }
            finally {
                if (indexReload === coroutineContext[kotlinx.coroutines.Job]) {
                    indexReloading = false
                    rebuild()
                }
            }
        }
        indexReload?.start()
    }

    /** Reuse ordinary sorting and overrides, while retaining stored totals and record timestamps. */
    private fun sortIndexRows(key: String, rows: List<com.twig.app.index.IndexBrowserEntry>): List<com.twig.app.index.IndexBrowserEntry> {
        val root = keyFile[key] ?: return rows
        val byPath = rows.associateBy { it.entry.path }
        val files = rows.map { row ->
            val file = row.entry.toFile(root.scheme)
            row.indexedMs?.let { file.copy(lastModified=it) } ?: file
        }
        return sortList(key, files).map { byPath.getValue(it.path) }
    }

    private fun addIndexedFile(rows: MutableList<Node>, node: FileNode) {
        val key = node.key
        val exp = key in expanded
        val anchor = indexAnchor(node)
        val readOnlyFile = if (node.file.canWrite) node.file.copy(canWrite = false) else node.file
        keyFile[key] = readOnlyFile
        rows += node.copy(file = readOnlyFile, expanded = exp || fileKey(anchor) in searchState, loading = key in loadingKeys)
        addAttachments(rows, anchor, node.depth)
        if (exp) {
            val children = indexChildren[key].orEmpty().map { row ->
                val file = row.entry.toFile(node.file.scheme)
                FileNode(file,node.depth+1,file.isDir && !file.isSymbolicLink,false,
                    label=if(node.indexRecords) file.path else null,
                    keyPrefix=if(node.indexRecords) "index:scope:${node.indexLibrary?.id}:${fileKey(file)}:" else node.keyPrefix,
                    indexLibrary=node.indexLibrary,sourceConnection=node.sourceConnection,indexBrowse=true,indexEntry=row)
            }
            children.forEach { addIndexedFile(rows, it) }
        }
    }

    private fun toggleIndexedFile(node: FileNode) {
        if(!node.expandable) return
        currentKey=node.key; currentDir=null
        if (collapseIndexBranch(node.key, indexAnchor(node))) return
        claimExpand(node.key)
        if(!loadingKeys.add(node.key)) { rebuild(); return }
        rebuild()
        val epoch = indexEpoch
        viewModelScope.launch {
            try {
                val result=withContext(io) {
                    val root=node.file
                    com.twig.app.index.FileIndexes.runtime(getApplication()).browseLibrary(checkNotNull(node.indexLibrary),root,node.indexRecords) to root
                }
                if (epoch != indexEpoch) return@launch
                indexChildren[node.key]=sortIndexRows(node.key,result.first)
                val mine=landExpand(node.key)
                if(mine) { accordionExpand(node.key); if(currentKey==node.key) currentDir=result.second.copy(canWrite=false) }
                rebuild()
            } catch(e: Exception) {
                landExpand(node.key); rebuild()
                if(e is kotlinx.coroutines.CancellationException) throw e
                emitError(e.message)
            } finally { loadingKeys.remove(node.key); rebuild() }
        }
    }

    internal fun resolveIndexRoot(node: FileNode): XFile {
        node.sourceConnection?.let { schemeForConn(it) }
        return node.file
    }

    private fun indexAnchor(node: FileNode) = XFile("index",node.key,true,displayName=node.label ?: node.file.name,canWrite=false)

    private fun indexBranchOpen() = "g:index" in expanded || fileKey(indexSearchRoot) in searchState

    private fun collapseIndexBranch(rowKey: String, searchAnchor: XFile): Boolean {
        val collapsed = collapseBranch(rowKey)
        val search = searchState.remove(fileKey(searchAnchor))
        if (!collapsed && search == null) return false
        search?.job?.cancel()
        keptOpen.remove(rowKey)
        rebuild()
        return true
    }

    internal fun indexSearchNode(root: XFile): FileNode? = state.value.rows.filterIsInstance<FileNode>().firstOrNull { it.key==root.path && it.indexBrowse }

    fun isIndexBrowsing(): Boolean = when (val selected = state.value.rows.firstOrNull { it.key == currentKey }) {
        is GroupNode -> selected.id == "index"
        is FileNode -> selected.indexBrowse
        is SearchNode -> selected.root.scheme == "index"
        else -> false
    }

    /** The action strip follows the selected index scope, including its result heading. */
    fun indexSearchTarget(): Node? {
        val rows = state.value.rows
        val selected = rows.firstOrNull { it.key == currentKey }
        return when (selected) {
            is GroupNode -> selected.takeIf { it.id == "index" }
            is FileNode -> selected.takeIf { it.indexBrowse && it.file.isDir }
            is SearchNode -> if (selected.root.scheme == "index") {
                indexSearchNode(selected.root) ?: rows.filterIsInstance<GroupNode>().firstOrNull { it.id == "index" }
            } else null
            else -> null
        }
    }

    /** Search the stored facts only, across all current libraries or one directory. */
    fun startIndexSearch(
        node: FileNode?,
        pattern: String,
        filter: com.twig.app.index.IndexFilter = com.twig.app.index.IndexFilter(),
        sizeInput: Pair<String, String>? = null,
    ) {
        val root=node?.let(::indexAnchor) ?: indexSearchRoot
        val key=fileKey(root)
        searchState.remove(key)?.job?.cancel()
        val search=SearchState(pattern, filter = filter, sizeInput = sizeInput)
        searchState[key]=search
        currentKey="search:$key"; currentDir=null
        rebuild()
        search.job=viewModelScope.launch {
            val libraries=HashMap<String,com.twig.app.index.FileIndexSource>()
            try {
                val (targets, hits) = withContext(io) {
                    val scanContext = kotlin.coroutines.coroutineContext
                    val found=ArrayList<XFile>()
                    val runtime=com.twig.app.index.FileIndexes.runtime(getApplication())
                    val query = IndexNameQuery(pattern)
                    val targets=if(node==null) loadIndexSources() else listOf(node)
                    for(target in targets) {
                        val library=checkNotNull(target.indexLibrary)
                        runtime.searchStored(library, target.file, query, { scanContext.ensureActive() }) { file ->
                            if (filter.accepts(file) && libraries.putIfAbsent(fileKey(file), library) == null) {
                                found += file
                            }
                            found.size<5000
                        }
                        if(found.size>=5000) break
                    }
                    targets to found
                }
                if (node == null) indexSources = targets
                search.libraries=libraries
                search.results.addAll(hits); search.truncated=hits.size>=5000
            } catch(e: Exception) {
                if(e is kotlinx.coroutines.CancellationException) throw e
                search.failed=true; emitError(e.message)
            } finally { search.scanning=false; rebuild() }
        }
    }

    fun deleteIndex(node: FileNode, exclude: Boolean = false, onFinished: (() -> Unit)? = null) {
        if (!node.indexBrowse || node.indexRecords || !node.file.isDir) return
        val library = node.indexLibrary ?: return
        indexEpoch++
        viewModelScope.launch {
            try {
                withContext(io) {
                    val runtime = com.twig.app.index.FileIndexes.runtime(getApplication())
                    runtime.deleteStored(node.file, exclude, library)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                emitError(e.message)
            } finally {
                reloadIndexBrowser()
                onFinished?.invoke()
            }
        }
    }

    private fun leaveArchiveTarget(node: FileNode) {
        if (mountRoots.containsKey(node.key)) {
            runCatching { FsRegistry.of(node.file).parentOf(node.file) }.getOrNull()
                ?.let { currentDir = it }
        }
    }

    private fun toggleFile(n: FileNode) {
        if (pendingPin?.key == n.key) return
        if (!n.expandable || n.reordering) return
        if (n.indexBrowse) { toggleIndexedFile(n); return }
        closeAllInfo()
        if (isSqlite(n.file, n.key)) { toggleSqlite(n); return }
        if (n.file.isDir) currentDir = n.file
        val key = n.key
        currentKey = key
        claimExpand(key)
        // When expanding (not collapsing) a Git virtual root, record the host
        // directory in recent locations — Git-view subnodes (Changes / History / a
        // particular commit) share the scheme but have paths other than "/", so we
        // don't double-record.
        if (key !in expanded && n.file.path == "/" && n.file.scheme.startsWith("git")) {
            schemeToGitHost[n.file.scheme]?.let { noteHistory(it, "git") }
        }
        // Local/SSH git (where status()/log() don't cache by themselves) — every node
        // (root / Changes / History / a particular commit) is forcibly re-fetched on
        // expansion, bypassing the children cache. Without this special case, only
        // the root would re-fetch along the expansion chain, while subnodes (e.g.
        // "History") would still hit their own children cache — appearing "not
        // refreshed".
        // (Remote git over SMB/WebDAV via XFileGitFs is too expensive to do this; see
        // the cheapGitSchemes comment.)
        val freshGit = n.file.scheme in cheapGitSchemes
        // Media server "Continue watching" / "Latest" content is always changing (just
        // watched half of it, just added to library); re-fetch on every expansion —
        // otherwise "come back after finishing an episode, Continue Watching is still
        // showing the old list".
        val freshMedia = runCatching {
            com.twig.fs.network.JellyfinFileSystem.isLiveDir(n.file.path) &&
                Connections.ofScheme(n.file.scheme)?.isMediaServer() == true
        }.getOrDefault(false)
        when {
            collapseBranch(key) -> {
                // When collapsing this directory, also remove the search virtual
                // directory hanging under it (it doesn't naturally disappear from
                // rows — its render ignores exp, see addFile — so it would sit
                // lonely under a collapsed directory).
                searchState.remove(key)?.job?.cancel()
                // Collapsing an archive: paste target must not stay inside the
                // archive — fall back to the containing directory.
                leaveArchiveTarget(n)
                rebuild()
            }
            searchState.containsKey(key) -> {
                // This directory itself isn't actually expanded — the chevron just
                // looks "expanded" because a search result hangs there (see addFile).
                // Tapping this row should behave like the chevron suggests — treat it
                // as "collapse": only close the search, don't fall into the
                // expansion branch and really expand it, listing files/dirs this
                // directory never asked for.
                searchState.remove(key)?.job?.cancel()
                rebuild()
            }
            children.containsKey(key) && !freshGit && !freshMedia -> {
                mountRoots[key]?.let {
                    currentDir = it // Archive: current directory becomes the archive root.
                    noteChangedIn(XFile(n.file.scheme, n.file.parentPath, isDir = true))
                }
                accordionExpand(key); rebuild()
                // Every directory may have changed while collapsed, including remote ones.
                if (n.file.isDir) relistQuietly(key, n.file)
            }
            // This row is already being fetched (common after "abandon then tap
            // back"): claimExpand above has reclaimed it and the spinner is
            // reinstated — sending another request is just a duplicate. Same
            // pattern as the connecting branch in toggleServer.
            loadingKeys.contains(key) -> rebuild()
            materializeConfirmNeeded(n.file, key) != null -> {
                _state.value = _state.value.copy(confirmMaterialize = n.file)
            }
            else -> {
                loadingKeys.add(key); rebuild() // Show the spinner first.
                viewModelScope.launch {
                    val r = runCatching {
                        withContext(io) {
                            // Run invalidate right before the request fires, not on
                            // the main thread earlier: clearing there makes the
                            // rebuild above render the Git node's title with an
                            // empty cache — flashing the "registered at load"
                            // branch name for a frame before the new one lands.
                            if (freshGit) (FsRegistry.of(n.file) as? GitFileSystem)?.invalidate()
                            listChildren(n.file, key)
                        }
                    }
                    // Meanwhile the user opened something else; this expansion is
                    // abandoned: children are still cached (so a future tap
                    // expands instantly), but no auto-expand, no currentDir move,
                    // no error dialog (see pendingExpand).
                    val mine = landExpand(key)
                    val fallback = pendingArchiveFallback.remove(key)
                    r.fold(
                        {
                            putListing(key, it)
                            if (mine) {
                                // Expanding an archive = select the archive root, so
                                // it can be a copy/new-folder target just like an
                                // expanded directory. The archive's row in the tree
                                // is the host file (isDir=false), so the
                                // `if (isDir)` line above doesn't cover it.
                                it.mountRoot?.let { root ->
                                    if (currentKey == key) currentDir = root
                                    noteChangedIn(XFile(n.file.scheme, n.file.parentPath, isDir = true))
                                }
                                accordionExpand(key)
                            }
                            rebuild()
                        },
                        {
                            // Keep the authorization action reachable even when Android hides data's contents.
                            val keepOpen = mine && AndroidDataAccess.isRoot(n.file)
                            if (keepOpen) accordionExpand(key)
                            rebuild()
                            if (mine && !keepOpen) {
                                if (fallback != null && it !is ArchivePasswordException && !AndroidDataAccess.supports(n.file)) {
                                    requestOpenAsFallback(n.file, fallback)
                                } else emitFailure(it, n.file)
                            }
                        },
                    )
                    // The branch didn't end up open (abandoned or failed): an icon
                    // protection for it would be a promise nobody can keep (see [keptOpen]).
                    if (!synchronized(expanded) { expanded.contains(key) }) keptOpen.remove(key)
                }
            }
        }
    }

    private fun toggleServer(n: ServerNode) {
        if (isSortingGroup(groupIdFor(n.conn))) return
        closeAllInfo()
        val key = n.key
        currentKey = key
        claimExpand(key) // Connecting a server is the slowest expansion — the "later tap wins" rule applies (see pendingExpand).
        when {
            collapseBranch(key) -> {
                // When collapsing a server, also drop any search results hanging under
                // it (attached-row rendering ignores expansion state — see
                // addServer/addAttachments), same as toggleFile for a regular
                // directory — otherwise the server collapses but a pile of search
                // results stay orphaned under it.
                dropSearchUnder(key)
                currentDir = keyFile[key] ?: currentDir // After collapse, highlight stays on the server row and target syncs to its root; don't keep the previous directory.
                rebuild()
            }
            hasSearchUnder(key) -> {
                // Server isn't expanded, only search results hang under it: treat
                // the tap as "collapse" — only close the search, don't fall into
                // the branch below and actually expand the whole server (same rule
                // as the toggleFile one).
                dropSearchUnder(key); rebuild()
            }
            children.containsKey(key) -> {
                currentDir = keyFile[key] ?: currentDir
                accordionExpand(key); rebuild()
                keyFile[key]?.let { relistQuietly(key, it) }
            }
            // Already connecting (common after "abandon then tap back"): claimExpand
            // has already reclaimed it and the spinner is reinstated; no second
            // connection, the in-flight one will count when it lands.
            connecting.contains(key) -> rebuild()
            else -> {
                connecting.add(key)
                rebuild()
                viewModelScope.launch {
                    val r = runCatching { withContext(io) { connectAndList(n.conn, key) } }
                    val mine = landExpand(key)
                    r.fold(
                        {
                            applyRestored(it, expand = mine) // Connection is already up; fall through to normal landing, just skip expanding.
                            if (mine) {
                                if (currentKey == key) currentDir = keyFile[key] ?: currentDir
                                accordionExpand(key)
                            }
                            rebuild()
                        },
                        { rebuild(); if (mine) emitError(it.message) },
                    )
                }
            }
        }
    }

    /** Connect to a server (register a unique scheme per server in FsRegistry) and list its root; IO thread, no VM state writes. */
    private fun connectAndList(conn: SavedConnection, key: String): Restored {
        val root = XFile(schemeForConn(conn), "/", isDir = true)
        return Restored(key, root, listChildren(root))
    }

    /**
     * Get (or establish) the registered scheme for a connection; server nodes and
     * favorites share the same connection. The actual connect/register work is
     * delegated to [Connections.ensure] (the single source of truth); this method
     * only maintains the VM's reverse-lookup table.
     */
    internal fun schemeForConn(conn: SavedConnection, recheck: Boolean = false): String {
        val nodeKey = "s:${conn.label()}"
        if (!recheck) serverScheme[nodeKey]?.let { return it }
        val s = Connections.ensure(getApplication(), conn) { info -> serverInfo[conn.label()] = info }
        serverScheme[nodeKey] = s
        schemeToConn[s] = conn
        return s
    }

    /** Get (or establish) the registered scheme for a restic repository. */
    private fun schemeForRestic(repoDir: XFile, password: String): String {
        val nodeKey = "restic:${fileKey(repoDir)}"
        resticScheme[nodeKey]?.let { return it }
        val repo = ResticRepo.open(
            FsRegistry.of(repoDir), repoDir, password, NativeZstd(),
            com.twig.app.ResticCache.of(getApplication()),
        )
        val s = "restic" + Integer.toHexString(nodeKey.hashCode())
        FsRegistry.register(ResticFileSystem(repo, s, repoDir))
        resticScheme[nodeKey] = s
        schemeToRestic[s] = repoDir
        return s
    }

    /**
     * Unlock a restic repository with a password: open it, register ResticFileSystem,
     * list snapshots as children.
     *
     * While unlocking the row shows a spinner (reuse [connecting]) and **duplicate
     * taps are ignored** — unlocking a network repo takes tens of seconds. Previously
     * there was neither a spinner nor dedup, so the user thought "nothing happened" and
     * tapped again, each tap launching a full `ResticRepo.open` (scrypt + reading the
     * whole index), all queued on SMB's serial lock — clicking more made it slower,
     * ending in "never opens".
     */
    fun unlockRestic(repoDir: XFile, password: String, onResult: (Boolean, String?) -> Unit) {
        closeAllInfo()
        val nodeKey = "restic:${fileKey(repoDir)}"
        currentKey = nodeKey
        claimExpand(nodeKey) // Before the dedup: tapping back on a just-abandoned repo should reclaim it and reinstate the spinner.
        if (!connecting.add(nodeKey)) { rebuild(); return } // Already unlocking; this tap is not stacked on top.
        rebuild() // Show the spinner first.
        viewModelScope.launch {
            val r = runCatching {
                withContext(io) {
                    val scheme = schemeForRestic(repoDir, password)
                    scheme to FsRegistry.of(scheme).list(XFile(scheme, "/", isDir = true))
                }
            }
            val mine = landExpand(nodeKey)
            r.fold(
                onSuccess = { (_, snaps) ->
                    putChildren(nodeKey, snaps)
                    if (mine) accordionExpand(nodeKey)
                    rebuild()
                    onResult(true, null)
                },
                onFailure = {
                    forgetRestic(nodeKey)
                    rebuild()
                    onResult(false, it.message)
                },
            )
        }
    }

    /**
     * Drop an unlock that didn't complete. ★ Rollback is mandatory (settled
     * 2026-08-04): [schemeForRestic] records the scheme in [resticScheme] the moment
     * the repo opens, but the immediately following "list snapshots" can still fail
     * (SMB disconnect / short read / index mid-read timeout). Without rollback, the
     * node renders as unlocked with empty `children`, and later taps only go through
     * [toggleRestic] expanding an empty node — **never retrying the unlock**. That
     * is exactly the user-reported symptom: "first time I entered the password it
     * worked, after that it never expands again".
     */
    private fun forgetRestic(nodeKey: String) {
        val s = resticScheme.remove(nodeKey) ?: return
        schemeToRestic.remove(s)
        FsRegistry.unregister(s)
        children.remove(nodeKey)
        expanded.remove(nodeKey)
    }

    /** Collapse / expand an already-unlocked restic node. */
    fun toggleRestic(node: ResticNode) {
        closeAllInfo()
        currentKey = node.key
        claimExpand(node.key)
        if (collapseBranch(node.key)) {
            rebuild()
        } else {
            accordionExpand(node.key); rebuild()
        }
    }

    // ---- Favorites ----

    /** Build a favorite from a directory node (returns null for unsupported sources). */
    fun favoriteFrom(file: XFile): Favorite? {
        if (!file.isDir) return null
        return when {
            file.scheme == "file" ->
                Favorite(label = file.name, kind = "local", path = file.path)
            schemeToConn.containsKey(file.scheme) -> {
                val c = schemeToConn[file.scheme]!!
                Favorite(label = "${c.displayLabel()}:${file.name}", kind = "conn", path = file.path, connLabel = c.label())
            }
            // SAF: the grant was taken via takePersistableUriPermission, document
            // URIs survive across sessions, so this location CAN be persisted (same
            // as the saf branch in trackFrom). ★ The name must be stored too — the
            // URI has no file name; slicing the path's last segment only yields a
            // string of %XX escapes (see Favorite.pathName).
            file.scheme == SafFileSystem.SCHEME ->
                Favorite(label = file.name, kind = "saf", path = file.path, pathName = file.name)
            schemeToRestic.containsKey(file.scheme) -> {
                val repoDir = schemeToRestic[file.scheme]!! // Underlying repo XFile (possibly on SMB, etc.).
                val repoConn = when {
                    repoDir.scheme == "file" -> ""
                    schemeToConn.containsKey(repoDir.scheme) -> schemeToConn[repoDir.scheme]!!.label()
                    // Repo lives on a source where "how to reach here" can't be
                    // persisted (inside an archive); repos on SAF would need an
                    // extra dimension (repo also being saf) — not done.
                    else -> return null
                }
                Favorite(
                    label = "restic:${file.name}",
                    kind = "restic",
                    path = file.path,
                    repoPath = repoDir.path,
                    repoConnLabel = repoConn,
                    snapshotLabel = if (file.path.trim('/').substringBefore('/') == "latest") "" else
                        (FsRegistry.of(file) as? ResticFileSystem)?.listedSnapshot(file.path)
                            ?.let { com.twig.app.resticSnapshotLabel(it) }.orEmpty(),
                )
            }
            else -> null
        }
    }

    private val connectionGroups = setOf("lan", "nfs", "ftp", "sftp", "dav", "s3", "media")
    private var sortingGroup: String? = null
    private var pendingItemOrder: List<String>? = null
    val sortingItems: Boolean get() = sortingGroup != null

    fun isSortingGroup(group: String): Boolean = sortingGroup == group

    private fun canSortGroup(group: String): Boolean =
        group == "fav" || group == "websites" || group == "cmp" || group == "saf" || group in connectionGroups

    fun startItemSorting(group: String) {
        require(canSortGroup(group))
        saveItemOrder()
        sortingGroup = group
        expanded.add("g:$group")
        rebuild()
    }

    fun finishItemSorting() {
        saveItemOrder()
        sortingGroup = null
        rebuild()
    }

    /** Move only after the adapter has caught up with the preceding tree update. */
    fun moveSortedItem(source: String, target: String, displayedKeys: List<String>): Boolean {
        val items = state.value.rows.filter { it.reordering }
        if (items.map { it.key } != displayedKeys) return false
        val from = displayedKeys.indexOf(source)
        val to = displayedKeys.indexOf(target)
        if (from < 0 || to < 0 || from == to) return false
        pendingItemOrder = items.map { it.sortId }.toMutableList().apply { add(to, removeAt(from)) }
        rebuild()
        return true
    }

    /** Persist on drop; ordinary directory expansion never writes ordering. */
    fun saveItemOrder() {
        val order = pendingItemOrder ?: return
        val app = getApplication<Application>()
        when (sortingGroup) {
            "fav" -> FavoritesStore.reorder(app, order)
            "websites" -> WebsiteStore.reorder(app, order)
            "cmp" -> CompareStore.reorder(app, order)
            "saf" -> Prefs.setDocumentTreeOrder(app, order)
            in connectionGroups -> ConnectionStore.reorder(app, order)
        }
        pendingItemOrder = null
    }

    private fun <T> orderedGroupItems(group: String, items: List<T>, idOf: (T) -> String): List<T> {
        val order = pendingItemOrder
        return if (isSortingGroup(group) && order != null) items.inSavedItemOrder(order, idOf) else items
    }

    fun addFavorite(fav: Favorite) {
        FavoritesStore.add(getApplication(), fav)
        expanded.add("g:fav")
        rebuild()
    }

    fun removeFavorite(fav: Favorite) {
        FavoritesStore.remove(getApplication(), fav)
        rebuild()
    }

    /** Rename a favorite (passing an empty string restores the auto-generated full path name). */
    fun renameFavorite(fav: Favorite, newLabel: String) {
        FavoritesStore.rename(getApplication(), fav, newLabel)
        rebuild()
    }

    // ---- Compare favorites ----

    fun removeCompare(session: CompareSession) {
        CompareStore.remove(getApplication(), session)
        rebuild()
    }

    fun renameCompare(session: CompareSession, newLabel: String) {
        CompareStore.rename(getApplication(), session, newLabel)
        rebuild()
    }

    /**
     * The actual directory a favorite points at — only resolvable after it has been
     * expanded (connected / unlocked) once ([resolveFavorite] stores it in [keyFile]);
     * returns null if it hasn't, so menu items that need the directory are hidden.
     */
    fun favoriteTarget(node: FavoriteNode): XFile? = keyFile[node.key]

    /** The root directory a server node points at — same as [favoriteTarget]; only resolvable after connecting (expanding) once. */
    fun serverTarget(node: ServerNode): XFile? = keyFile[node.key]

    /** Refresh a favorite node: drop the cached children and re-list (connection / unlock is already set up, no need to re-run resolveFavorite). */
    fun refreshFavorite(node: FavoriteNode) = refreshVirtual(node.key)

    /** Same, but for a server node (connection already up, no reconnect). */
    fun refreshServer(node: ServerNode) = refreshVirtual(node.key)

    /** Refresh for virtual rows like favorite/server whose children hang on their own key; see [refreshNode] for the regular-directory version. */
    private fun refreshVirtual(key: String) {
        val target = keyFile[key] ?: return
        children.remove(key)
        if (!expanded.contains(key)) { rebuild(); return }
        connecting.add(key) // Favorite rows reuse the "connecting" spinner indicator.
        rebuild()
        viewModelScope.launch {
            val r = runCatching { withContext(io) { listChildren(target) } }
            connecting.remove(key)
            r.fold(
                { putListing(key, it); rebuild() },
                { rebuild(); emitError(it.message) },
            )
        }
    }

    /**
     * Expand / collapse a favorite node. On expand, connect (network) / unlock
     * (restic) as needed and list the target directory.
     * For restic, [password] provides the password (empty = fail, Fragment shows a
     * dialog to retry).
     */
    fun toggleFavorite(node: FavoriteNode, password: String?, onResult: (Boolean, String?) -> Unit) {
        if (isSortingGroup("fav")) return
        closeAllInfo()
        val key = node.key
        currentKey = key
        claimExpand(key)
        when {
            collapseBranch(key) -> {
                dropSearchUnder(key) // Same as toggleServer: drop search results under this row when collapsing.
                currentDir = keyFile[key] ?: currentDir // A favorite is itself a real directory; sync currentDir to it the same way as toggleServer.
                rebuild(); onResult(true, null)
            }
            hasSearchUnder(key) -> {
                dropSearchUnder(key); rebuild(); onResult(true, null)
            }
            children.containsKey(key) -> {
                currentDir = keyFile[key] ?: currentDir
                accordionExpand(key); rebuild(); onResult(true, null)
                keyFile[key]?.let { relistQuietly(key, it) }
            }
            // Already connecting (common after "abandon then tap back"): claimExpand
            // has already reclaimed it and the spinner is reinstated; no second
            // connection, the in-flight one will count when it lands.
            connecting.contains(key) -> rebuild()
            else -> {
                connecting.add(key); rebuild()
                viewModelScope.launch {
                    val r = runCatching { withContext(io) { resolveFavorite(node.fav, password) } }
                    val mine = landExpand(key)
                    r.fold(
                        { restored ->
                            applyRestored(restored, expand = mine)
                            if (mine) {
                                if (currentKey == key) currentDir = keyFile[key] ?: currentDir
                                accordionExpand(key)
                            }
                            rebuild(); onResult(true, null)
                        },
                        { rebuild(); if (mine) onResult(false, it.message) },
                    )
                }
            }
        }
    }

    /** Shared persisted repository locator for favorites and Recent; an open session needs no password. */
    private fun resticLocationScheme(fav: Favorite, password: String?): Pair<XFile, String> {
        val repoScheme = if (fav.repoConnLabel.isEmpty()) "file" else {
            val conn = connFor(fav.repoConnLabel) ?: throw FsException(str(R.string.err_repo_conn_deleted))
            schemeForConn(conn)
        }
        val repoDir = XFile(repoScheme, fav.repoPath, true)
        val nodeKey = "restic:${fileKey(repoDir)}"
        val pw = password ?: Prefs.resticPassword(getApplication(), fav.repoPath)
            ?: if (resticScheme.containsKey(nodeKey)) "" else throw FsException(str(R.string.err_need_restic_password))
        return repoDir to schemeForRestic(repoDir, pw)
    }

    private fun resolveFavorite(fav: Favorite, password: String?): Restored {
        var extra: Pair<String, List<XFile>>? = null
        val scheme = when (fav.kind) {
            "local" -> "file"
            "conn" -> {
                val conn = ConnectionStore.all(getApplication()).firstOrNull { it.label() == fav.connLabel }
                    ?: throw com.twig.core.FsException(str(R.string.err_conn_deleted))
                schemeForConn(conn)
            }
            "restic" -> {
                val (repoDir, s) = resticLocationScheme(fav, password)
                // Favorites take this independent unlock path — they don't go through
                // unlockRestic() in the tree's normal restic-node expansion, so the
                // snapshot-list cache (nodeKey) doesn't get filled in as a side effect.
                // Without it, expanding "all snapshots" for the same repo later in the
                // tree reads the cache (resticScheme already says "unlocked") and gets
                // an empty list.
                val nodeKey = "restic:${fileKey(repoDir)}"
                // The snapshot list is also just fetched here; persistence is delegated to applyRestored.
                if (!children.containsKey(nodeKey)) {
                    extra = nodeKey to FsRegistry.of(s).list(XFile(s, "/", isDir = true))
                }
                s
            }
            "saf" -> SafFileSystem.SCHEME
            else -> throw com.twig.core.FsException(str(R.string.err_unsupported_favorite))
        }
        // ★ displayName must travel back: SAF's path last-segment is NOT a name; without
        // it, the long-press menu title, properties card, and the destination name
        // when copying all become a string of percent-encoded characters (same lesson
        // as the PlaylistTrackNameTest).
        val target = XFile(scheme, fav.path, isDir = true, displayName = fav.pathName.ifEmpty { null })
        return Restored("fav:${fav.id}", target, listChildren(target), extra) // listChildren also identifies git / restic along the way.
    }

    private val readableDataRoots = mutableSetOf<String>()
    private var trashNotices: List<String> = emptyList()

    /**
     * One listing's result: children + whatever was **incidentally discovered** this time.
     *
     * Discoveries (restic repo / git repo) used to be written directly into the VM's
     * tables by [listChildren], which runs on the IO thread. Now they're carried back
     * and persisted on the main thread by [applyListing] — IO only fetches data, and
     * that's the only threading rule worth remembering in this class.
     */
    private class Listing(
        val children: List<XFile>,
        val dataRootAccess: Pair<String, Boolean>? = null,
        val trashNotices: List<String>? = null,
        /** This directory itself is a restic repository (value is `fileKey(dir)`). */
        val resticRepo: String? = null,
        /** This directory contains a .git; the data source has been built and registered in FsRegistry, pending registration in the VM's reverse-lookup table. */
        val git: Git? = null,
        /**
         * This listing was for an archive; value is the **mounted archive root** (scheme is the zip/7z/rar family).
         * On expand, use this as "current directory" so copy/new-folder can land inside
         * the archive — the XFile on this row in the tree is the **host file**
         * (isDir=false), which cannot be used as a directory.
         */
        val mountRoot: XFile? = null,
    ) {
        class Git(val dirKey: String, val dir: XFile, val scheme: String, val label: String, val cheap: Boolean)
    }

    /**
     * Apply [listChildren]'s discoveries into VM state and return the children.
     * **Main thread only.**
     * Idempotent: re-applying the same directory has no side effects (schemes are
     * deterministically derived from keys).
     */
    private fun applyListing(l: Listing): List<XFile> {
        l.trashNotices?.let { trashNotices = it }
        l.dataRootAccess?.let { (path, readable) ->
            if (readable) readableDataRoots.add(path) else readableDataRoots.remove(path)
        }
        l.resticRepo?.let { resticRepos.add(it) }
        l.git?.let { g ->
            gitInfo[g.dirKey] = g.scheme to g.label
            schemeToGitHost[g.scheme] = g.dir
            if (g.cheap) cheapGitSchemes.add(g.scheme)
        }
        return l.children
    }

    /** [applyListing] + sort + write into [children]; main thread. */
    private fun putListing(key: String, l: Listing) {
        l.mountRoot?.let { mountRoots[key] = it }
        putChildren(key, applyListing(l))
    }

    /**
     * Expanded archive key → archive-root directory. When an archive is expanded,
     * "current directory" must land here so copy/new-folder can enter the archive
     * (see [toggleFile]). **Do NOT stuff this into [keyFile]** — that table stores
     * "the XFile needed to re-list", which for archives has to be the **host file**
     * itself (refresh goes through [listChildren]'s archive branch and needs to
     * materialize + decrypt); putting the archive root in there would scramble everything.
     */
    private val mountRoots = ConcurrentHashMap<String, XFile>()

    /**
     * List children: directories are listed directly (also identifying restic repos / git repos); archives are mounted and the archive root is listed. IO thread.
     * [rowKey] is the tree row this listing was requested for, so a nested archive that needs local materialization ([localArchive]) can notice mid-copy that the
     * row was abandoned (collapsed / superseded by a later tap) and stop instead of downloading to completion in the background; null for call sites that don't
     * go through the claim/land/[abandoned] dance (session restore, favorites) and so have nothing meaningful to check.
     */
    private fun listChildren(file: XFile, rowKey: String? = null): Listing =
        if (file.scheme == "trash" && file.path == "/") {
            val fs = FsRegistry.of(file)
            val root = (fs as? com.twig.app.TrashFileSystem)?.listRoot()
            if (root == null) Listing(fs.list(file)) else Listing(root.children, trashNotices = root.notices)
        } else if (file.isDir) {
            val fs = FsRegistry.of(file)
            val app = getApplication<Application>()
            if (file.scheme == "file" && file.path == PrivateSpace.directory(app).path) {
                PrivateSpace.ensureDirectory(app)
            }
            val listed = runCatching { if (fs is LocalFileSystem) fs.listForBrowsing(file) else fs.list(file) }
            // Android can deny enumerating / while allowing direct access to known children.
            // These are navigation shortcuts only: filesystem listings must still fail for
            // copy, comparison and recursive scans rather than pretending this is a complete root.
            val rootShortcuts = if (file.scheme == "file" && file.path == "/" && listed.getOrNull().isNullOrEmpty()) {
                listOf("/system", "/vendor", "/product", "/system_ext", "/apex", "/odm", "/oem", "/proc", "/mnt", "/storage", "/etc")
                    .mapNotNull { path -> runCatching { fs.stat(path) }.getOrNull()?.takeIf { it.isDir && it.isReadable } }
            } else emptyList()
            val granted = if (AndroidDataAccess.isRoot(file)) AndroidDataAccess.instance?.let { access ->
                (listOfNotNull(access.ownFolder(file)) + access.grantedFolders(file)).distinctBy { it.path }
            }.orEmpty() else emptyList()
            val ownChild = if (file.scheme == "file") PrivateSpace.navigationChild(app, file.path)?.takeIf {
                runCatching { fs.stat(app.applicationInfo.dataDir) }.getOrNull()?.let { own -> own.isDir && own.isReadable } == true
            } else null
            val kids = when {
                rootShortcuts.isNotEmpty() -> rootShortcuts
                granted.isNotEmpty() -> listed.getOrDefault(emptyList()).filter { entry -> granted.none { it.name == entry.name } } + granted
                ownChild != null -> listed.getOrDefault(emptyList())
                else -> listed.getOrThrow()
            }.let { entries -> if (ownChild != null && entries.none { it.path == ownChild.path }) entries + ownChild else entries }
            Listing(
                children = kids,
                dataRootAccess = if (AndroidDataAccess.isRoot(file)) file.path to (listed.getOrNull()?.let {
                    AndroidDataAccess.instance?.hasFullListing(file, it) == true
                } == true) else null,
                resticRepo = if (ResticRepo.looksLikeRepo(kids)) fileKey(file) else null,
                // .git may also be a **file** (worktree / submodule, contents are "gitdir: …") — don't only recognize directories.
                git = if (kids.any { it.name == ".git" }) buildGit(file) else null,
            )
        } else {
            // zip/7z/rar parse over the seekable read channel (no full download for remote hosts).
            // Materialize to cache first when the host cannot slice the nested archive directly (see archiveTarget):
            // - nested archive (archive-in-archive) with the inner entry compressed: seeking through the outer decompression stream degenerates into repeated full decompressions. STORED (uncompressed, the normal case for zip-in-zip) can be sliced directly — no materialization, instant open.
            val (afs, archive) = archiveTarget(file, rowKey)
            // ★ rootOf must run **before** the encryption probe: non-local hosts (SMB/WebDAV/S3...) are only registered at mount time, before that needsPassword would try to open a remote path as a local file, read no bytes, and get silently swallowed by the internal runCatching into "no password needed" — remote encrypted archives would never prompt for a password again (see RemoteArchiveMountTest).
            val root = afs.rootOf(archive)
            unlockIfEncrypted(afs, archive, file)
            Listing(afs.list(root), mountRoot = root)
        }

    // ---- Encrypted archives ----

    /**
     * Unlock an encrypted archive before mounting. Already unlocked? Pass through. A
     * saved password exists? Use it. Otherwise (or saved one is wrong) throw
     * [ArchivePasswordException] for the UI to prompt. **IO thread** (reads the archive header).
     *
     * [original] is the file the user tapped; [archive] may be a materialized local
     * copy of it — the password is keyed by [original], so an encrypted archive on SMB
     * still works after the cache filename changes.
     */
    private fun unlockIfEncrypted(afs: ArchiveFileSystem, archive: XFile, original: XFile) {
        val path = archive.path
        if (afs.hasPassword(path) || !afs.needsPassword(path)) return
        val key = archivePwKey(original)
        val saved = Prefs.archivePassword(getApplication(), key) ?: throw ArchivePasswordException(path)
        if (!afs.checkPassword(path, saved)) {
            // The saved password no longer works (archive was re-encrypted) — clear it so we don't keep retrying.
            Prefs.setArchivePassword(getApplication(), key, null)
            throw ArchivePasswordException(path, wrong = true)
        }
        afs.setPassword(path, saved)
    }

    /**
     * The user gave a password in the dialog: if it checks out, store it and re-expand
     * [file]; if not, return false so the UI can ask again.
     * [save] decides whether to persist it ([Prefs.setArchivePassword]).
     */
    fun unlockArchive(file: XFile, password: String, save: Boolean, expand: Boolean = true, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val ok = runCatching {
                withContext(io) {
                    val (afs, archive) = archiveTarget(file)
                    afs.rootOf(archive) // Same as above: register the host by mounting first so remote archives can be read.
                    if (!afs.checkPassword(archive.path, password)) return@withContext false
                    afs.setPassword(archive.path, password)
                    true
                }
            }.getOrElse { emitFailure(it, null); false }
            onResult(ok)
            if (!ok) return@launch
            if (save) Prefs.setArchivePassword(getApplication(), archivePwKey(file), password)
            // The previous expansion failed, so its children aren't cached — go through the full mount again here.
            if (expand) {
                children.remove(fileKey(file))
                expandFileNode(file)
            }
        }
    }

    /** Same mounting, saved passwords and nested-archive cache policy as tree expansion. */
    internal suspend fun extractionSources(file: XFile): List<XFile> = withContext(io) {
        var contents = listChildren(file).children
        // A tar's conventional ./ prefix is its root, not an enclosing directory.
        while (contents.size == 1 && contents.single().isDir && contents.single().name == ".") {
            val root = contents.single()
            contents = FsRegistry.of(root).list(root)
        }
        contents
    }

    internal suspend fun extractionNeedsMaterialization(file: XFile): Boolean = withContext(io) {
        materializeConfirmNeeded(file, fileKey(file)) != null
    }

    /** Password storage key: use the **file the user tapped** (not the cache copy's path), so changing device cache doesn't break it. */
    private fun archivePwKey(file: XFile): String = "${file.scheme}:${file.path}"

    private fun archiveSchemeFor(file: XFile): String? =
        if (file.isDir) null else forcedArchiveSchemes[fileKey(file)] ?: Archives.schemeFor(file)

    /**
     * Archive file → (matching ArchiveFileSystem, the XFile that actually gets mounted).
     * Materialization rules match [listChildren] exactly — extracted because both places need them. IO thread.
     */
    private fun archiveTarget(file: XFile, rowKey: String? = null): Pair<ArchiveFileSystem, XFile> {
        val scheme = archiveSchemeFor(file) ?: throw FsException(str(R.string.err_unsupported_type))
        val afs = FsRegistry.of(scheme) as ArchiveFileSystem
        val needLocal = needsLocalMaterialization(file)
        return afs to if (needLocal) localArchive(file, rowKey) else file
    }

    /** Whether mounting [file] needs [localArchive] because its archive host cannot slice it directly. Cheap, no IO: also used by [materializeConfirmNeeded]. */
    private fun needsLocalMaterialization(file: XFile): Boolean {
        val hostFs = runCatching { FsRegistry.of(file) }.getOrNull()
        return hostFs is ArchiveFileSystem && !hostFs.fastRandom(file)
    }

    /** Threshold above (or at unknown size) which expanding a row that needs [localArchive] first asks for confirmation instead of silently downloading/decompressing — see [State.confirmMaterialize]. */
    private val materializeConfirmBytes = 200L * 1024 * 1024

    /**
     * Whether tapping [file] (tree row [rowKey]) should show the "this needs downloading,
     * continue?" dialog instead of expanding straight away: it must actually need
     * [localArchive] at all, not already be cached locally (a cache hit expands
     * instantly — nothing to warn about), not already have been confirmed once this
     * session, and be large enough — or of unknown size, which [localArchive]'s own
     * "size 0 means unknown, not empty" handling means we genuinely can't rule out being
     * huge — to be worth asking about. Cheap, no IO (a single cache-directory file stat).
     */
    private fun materializeConfirmNeeded(file: XFile, rowKey: String): XFile? {
        if (rowKey in confirmedMaterialize) return null
        archiveSchemeFor(file) ?: return null
        if (!needsLocalMaterialization(file)) return null
        if (file.size in 1 until materializeConfirmBytes) return null
        val out = archiveCacheFile(file)
        val cached = out.exists() && (file.size <= 0 || out.length() == file.size)
        return if (cached) null else file
    }

    /** Where [localArchive] would place (or has already placed) the local copy of [file] — extracted so [materializeConfirmNeeded] can check for a cache hit without downloading anything. */
    private fun archiveCacheFile(file: XFile): java.io.File {
        val dir = com.twig.app.CacheDirs.dir(getApplication(), com.twig.app.CacheDirs.ARCHIVES)
        val key = Integer.toHexString(
            "${file.scheme}:${file.path}:${file.size}:${file.lastModified}".hashCode(),
        )
        return java.io.File(dir, "${key}_${file.name}")
    }

    /**
     * The user answered the "this needs downloading, continue?" dialog (see
     * [State.confirmMaterialize]). [proceed] false just dismisses it — the row stays
     * collapsed, nothing else happens; true remembers the row as confirmed (so
     * re-entering [materializeConfirmNeeded] this session lets it straight through) and
     * re-runs the tap that was held back.
     */
    fun answerMaterializeConfirm(file: XFile, proceed: Boolean) {
        _state.value = _state.value.copy(confirmMaterialize = null)
        val fileKey = fileKey(file)
        val key = currentKey?.takeIf { it == EXTERNAL_KEY_PREFIX + fileKey } ?: fileKey
        if (!proceed) {
            pendingArchiveFallback.remove(key)
            pendingSqliteFallback.remove(key)
            pendingSqliteSearch.remove(key)
            pendingSqliteSql.remove(key)
            return
        }
        confirmedMaterialize.add(key)
        expandFileNode(file)
    }

    /** Re-expand this row after a successful unlock (the row that already exists in the tree, or the externally mounted row). */
    private fun expandFileNode(file: XFile) {
        val key = fileKey(file)
        if (externalMount?.let { fileKey(it) } == key) {
            val external = state.value.rows.filterIsInstance<FileNode>()
                .firstOrNull { it.key == EXTERNAL_KEY_PREFIX + key }
            if (external != null && (isSqlite(file, external.key) || pendingArchiveFallback.containsKey(external.key))) {
                expanded.remove(external.key)
                toggleFile(external.copy(expandable = true))
            } else mountExternal(file)
            return
        }
        val node = _state.value.rows.filterIsInstance<FileNode>().firstOrNull { it.key == key }
        if (node != null) {
            expanded.remove(key) // toggleFile toggles; ensure it starts collapsed.
            toggleFile(node.copy(expandable = node.expandable || isSqlite(file, key) || pendingArchiveFallback.containsKey(key)))
        }
    }

    /**
     * Materialize a nested archive whose host cannot slice it directly into the cache
     * directory, keyed by source + path + size + mtime so re-expanding the same
     * archive doesn't re-download / re-extract.
     *
     * [rowKey], when given, is polled between chunks: if the row that asked for this
     * has since been abandoned (collapsed, or superseded by a later tap — see
     * [abandoned]), the copy aborts instead of downloading/decompressing a — possibly
     * huge — nested archive to completion for a row nobody is waiting on anymore.
     */
    private fun localArchive(file: XFile, rowKey: String? = null): XFile {
        val dir = com.twig.app.CacheDirs.dir(getApplication(), com.twig.app.CacheDirs.ARCHIVES)
        val out = archiveCacheFile(file)
        // ★ A size of 0 must not be used as the validity check: bz2 cannot report its
        // uncompressed size (the format has no such field), so a tar inside one is a host
        // of "unknown size" — comparing against 0 would re-inflate the whole thing on
        // every expand. Dropping that check is safe because the cache key already covers
        // source + path + size + mtime: a different host is a different key.
        if (!out.exists() || (file.size > 0 && out.length() != file.size)) {
            val tmp = java.io.File(dir, "${out.name}.part")
            try {
                // 1MB buffer (the default 8KB turns network round-trip latency into many small reads; see CopyEngine);
                // also our own read/write loop rather than InputStream.copyTo so there's a spot to poll abandonment.
                FsRegistry.of(file).openInput(file).use { ins ->
                    tmp.outputStream().use { outs ->
                        val buf = ByteArray(1 shl 20)
                        while (true) {
                            if (rowKey != null && rowKey in abandoned) {
                                throw java.io.IOException("archive materialization abandoned: $rowKey")
                            }
                            val n = ins.read(buf)
                            if (n < 0) break
                            outs.write(buf, 0, n)
                        }
                    }
                }
                out.delete()
                if (!tmp.renameTo(out)) throw FsException(str(R.string.err_cache_archive_failed, file.name))
            } finally {
                tmp.delete()
            }
            com.twig.app.CacheDirs.trim(dir, keep = out)
        }
        out.setLastModified(System.currentTimeMillis()) // Mark one LRU use.
        return XFile(
            scheme = ArchiveFileSystem.HOST_SCHEME, path = out.path,
            isDir = false, size = out.length(), lastModified = file.lastModified,
        )
    }

    // ---- Building the tree ----

    private val rebuildHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var rebuildScheduled = false

    private fun rebuild() {
        // A scheduled rebuild is older than this one; drop it instead of rendering twice.
        if (rebuildScheduled) {
            rebuildScheduled = false
            rebuildHandler.removeCallbacksAndMessages(null)
        }
        pruneUsage()
        val trashEnabled = Prefs.trashEnabled(getApplication())
        if (trashEnabled && !trashPresenceLoaded && trashRefresh?.isActive != true) refreshTrashRoot()
        if (!trashEnabled) {
            synchronized(expanded) { expanded.removeAll { it.startsWith("f:trash:") } }
            children.keys.filter { it.startsWith("f:trash:") }.forEach { children.remove(it) }
            if (currentDir?.scheme == "trash" || currentKey?.startsWith("f:trash:") == true) {
                currentDir = null
                currentKey = null
            }
        }
        val rows = ArrayList<Node>()
        attachedKeys.clear()
        storageShortcutKeys.clear()
        showHidden = Prefs.showHidden(getApplication()) // Read once per round, not once per directory from SharedPreferences.
        val lock = lockRoot
        if (lock != null) {
            addFile(rows, lock, 0, lockLabel)
        } else {
            val internal = StorageVolumes.internalRoots(getApplication())
            val volumes = StorageVolumes.cached(getApplication())
            // Register all shortcut identities before rendering any expanded subtree:
            // Their paths may also appear below another root, regardless of root order.
            if (rootVisible("internal")) internal.forEach {
                storageShortcutKeys.add(fileKey(XFile("file", it, isDir = true)))
            }
            if (rootVisible("root")) storageShortcutKeys.add(fileKey(XFile("file", "/", isDir = true)))
            if (rootVisible("removable")) volumes.forEach {
                storageShortcutKeys.add(fileKey(XFile("file", it.path, isDir = true)))
            }
            val privateDir = XFile("file", PrivateSpace.directory(getApplication()).path, isDir = true)
            if (rootVisible("private")) storageShortcutKeys.add(fileKey(privateDir))
            // Externally opened archives go at the top — they don't belong to any storage tree, so wedged in the middle they'd be hard to find.
            externalMount?.let { addFile(rows, it, 0, externalLabel, keyPrefix = EXTERNAL_KEY_PREFIX) }
            val orderedRoots = Prefs.rootItemOrder(getApplication()).iterator()
            // Only configurable roots trade places. Fixed entries retain their slots,
            // and each moved root is rendered together with its expanded subtree.
            fun addNextRoot() {
                val item = orderedRoots.next()
                if (!rootVisible(item.id)) return
                when (item.id) {
                    "internal" -> internal.forEachIndexed { index, path ->
                        val label = str(R.string.group_internal_storage) + if (index == 0) "" else " (${path.substringAfterLast('/')})"
                        addFile(rows, XFile("file", path, isDir = true), 0, label, capacity(path))
                    }
                    "removable" -> volumes.forEach { v ->
                        addFile(rows, storageRoot(v.path), 0, v.label, capacity(v.path))
                    }
                    "root" -> addFile(rows, XFile("file", "/", isDir = true), 0,
                        str(R.string.group_root), capacity("/"))
                    "private" -> addFile(rows, privateDir, 0, str(R.string.private_space))
                    "apps" -> addFile(rows, XFile(AppsFileSystem.SCHEME, "/", isDir = true, canWrite = false),
                        0, str(R.string.apps_root))
                    else -> addGroup(rows, item.id, str(item.label))
                }
            }
            addNextRoot()
            if (CompareStore.all(getApplication()).isNotEmpty()) {
                addGroup(rows, "cmp", str(R.string.compare_saved))
            }
            repeat(4) { addNextRoot() }
            if (trashEnabled && showsTrashRoot()) {
                addFile(rows, trashRoot, 0, str(R.string.trash_title))
            }
            while (orderedRoots.hasNext()) addNextRoot()
        }
        selectionInfo?.let { info ->
            val index = rows.indexOfFirst { it.key == info.anchor }
            if (index < 0) closeSelectionInfo()
            else {
                val anchor = rows[index] as FileNode
                rows.add(index, InfoNode(anchor.file, anchor.depth + 1,
                    com.twig.app.FileInfo.selection(getApplication(), info.targets, info.scan.stat),
                    scanning = info.scan.scanning, selection = true, dirStat = info.scan.stat))
            }
        }
        // Auto-close and discard the cache of info cards whose containing directory was collapsed (so no card row was built).
        val liveInfo = rows.mapNotNullTo(HashSet()) { (it as? InfoNode)?.takeUnless { it.selection }?.let { n -> fileKey(n.file) } }
        infoOpen.retainAll(liveInfo)
        infoCache.keys.retainAll(infoOpen)
        infoLoads.keys.toList().forEach { key -> if (key !in infoOpen) infoLoads.remove(key)?.cancel() }
        infoTab.keys.retainAll(infoOpen)
        requestedInfoTab.keys.retainAll(infoOpen)
        hashCache.keys.retainAll(infoOpen)
        // If a card is gone (closed / collapsed), stop scanning its directory.
        dirScan.keys.toList().forEach { k -> if (k !in infoOpen) dirScan.remove(k)?.job?.cancel() }
        // Auto-cancel and discard search tasks whose root row is no longer visible (ancestor collapsed), same as info cards.
        val liveSearch = rows.mapNotNullTo(HashSet()) { (it as? SearchNode)?.let { n -> fileKey(n.root) } }
        searchState.keys.toList().forEach { k ->
            // Reauthorization hides index owners temporarily; their searches must survive
            // until the final list can distinguish a reload from an actual collapse.
            val reloadingIndex = indexReloading && k.startsWith("f:index:") && indexBranchOpen()
            if (k !in liveSearch && !reloadingIndex) {
                searchState.remove(k)?.job?.cancel()
                if (currentKey == "search:$k") currentKey = null // The highlight used to point at it; if the row is gone, don't leave it dangling.
            }
        }
        rows.filterIsInstance<FileNode>().firstOrNull {
            it.key == currentKey && it.file.scheme == currentDir?.scheme && it.file.path == currentDir?.path
        }?.let { currentDir = it.file }
        val parentStack = ArrayDeque<Node>()
        for (row in rows) {
            while (parentStack.isNotEmpty() && parentStack.last().depth >= row.depth) parentStack.removeLast()
            val parent = parentStack.lastOrNull()
            if (parent == null) expansionParents.remove(row.key) else expansionParents[row.key] = parent.key
            parentStack.addLast(row)
        }
        val liveKeys = rows.mapTo(HashSet()) { it.key }
        if (allowMultipleExpandedNodes()) {
            // Folding an ancestor abandons hidden loads even if that ancestor is
            // reopened before IO completes. Tapping the child can reclaim it.
            abandoned.addAll(loadingKeys.filter { it !in liveKeys })
            abandoned.addAll(connecting.filter { it !in liveKeys })
        }
        usageBranches.removeAll { it.anchor !in liveKeys }
        val databases = rows.filterIsInstance<FileNode>().filter { isSqlite(it.file, it.key) }
        sqliteTree.retain(databases.filter { it.expanded }.mapTo(HashSet()) { it.key }, databases.mapTo(HashSet()) { it.key })
        _state.value = State(rows, currentDir, currentKey, _state.value.error, null, null,
            restoring || revealingPath || revealLoadingKey != null || pendingPin != null || indexReloading, revealLoadingKey ?: scrollKey,
            openAsFallback = _state.value.openAsFallback)
    }

    private fun addFile(
        rows: MutableList<Node>,
        file: XFile,
        depth: Int,
        label: String? = null,
        capacity: String? = null,
        /** See [FileNode.keyPrefix]; the whole subtree must carry it, otherwise archive entries would clash with the row at their original location. */
        keyPrefix: String = "",
        gridMode: Int = -1,
        reordering: Boolean = false,
        searchTerms: List<String> = emptyList(),
        searchGroupKey: String? = null,
    ) {
        // Storage shortcuts also occur below / at their real paths. Distinguish
        // that row from the shortcut so accordion ancestry and DiffUtil stay local.
        // Children retain ordinary keys: only one branch is expanded at a time.
        val fileKey = fileKey(file)
        if (file.scheme == "file" && file.isDir && depth == 0 && label != null && keyPrefix.isEmpty()) {
            storageShortcutKeys.add(fileKey)
        }
        val rowPrefix = if (keyPrefix.isEmpty() && depth > 0 && fileKey in storageShortcutKeys)
            TreeKeys.NESTED_STORAGE_PREFIX else keyPrefix
        val key = rowPrefix + fileKey
        val sqlite = isSqlite(file, key)
        val expandable = file.isDir || expandableArchive(file, key) || sqlite
        if (expandable) keyFile[key] = file
        val exp = expandable && expanded.contains(key)
        val needsDataGrant = file.path !in readableDataRoots && AndroidDataAccess.isRootHint(file)
        // A directory with a search result hangs shows the chevron as "expanded" (even if not actually expanded) — visually echoing the search-result virtual directory below; this only affects the icon, the actual children list is still only fetched/rendered when exp is true, so a collapsed directory that starts a search won't also show its original files/dirs below.
        rows += FileNode(
            file, depth, expandable, !reordering && (exp || searchState.containsKey(key)),
            label, capacity ?: remoteCapacity(file), busy(key) || sqliteTree.loading(key), rowPrefix,
            DirectoryCounts.known(file, showHidden),
            if (usageOf(key) != null) 0 else gridMode,
            usage = usageOf(key),
            keptOpen = exp && key in keptOpen,
            searchTerms = searchTerms,
            searchGroupKey = searchGroupKey,
            reordering = reordering,
            hasVirtualChildren = searchState.containsKey(fileKey) || gitInfo.containsKey(fileKey) ||
                resticRepos.contains(fileKey) || needsDataGrant,
        )
        if (reordering) return
        addAttachments(rows, file, depth, expandableFile = expandable && !file.isDir, sqlite = sqlite)
        if (exp && sqlite) {
            rows.addAll(sqliteTree.rows(key, depth + 1))
        } else if (exp) {
            // Put the git virtual root first, no need to dig through a pile of real files.
            // Don't use the display name frozen at registration in gitInfo (after switching branches it'd keep showing the old one); read GitFileSystem.displayName instead — it follows the latest branch in statusCache.
            gitInfo[fileKey(file)]?.let { (s, gl) ->
                val live = (runCatching { FsRegistry.of(s) }.getOrNull() as? GitFileSystem)?.displayName ?: gl
                addFile(rows, XFile(s, "/", isDir = true, displayName = live, canWrite = false), depth + 1)
            }
            addListedFiles(rows, key, depth + 1, keyPrefix)
            if (file.scheme == "trash" && file.path == "/" && children.containsKey(key)) {
                val notices = trashNotices.ifEmpty {
                    if (children[key].isNullOrEmpty()) listOf(str(R.string.trash_no_items)) else emptyList()
                }
                notices.forEachIndexed { index, text ->
                    rows += ActionNode("trash_notice:$key:$index", text, depth + 1, informational = true)
                }
            }
            if (needsDataGrant) {
                rows += ActionNode(AndroidDataAccess.ACTION_PREFIX + file.path,
                    str(R.string.android_data_grant), depth + 1)
            }
            addResticIfDetected(rows, file, depth + 1)
        }
    }

    private fun addListedFiles(rows: MutableList<Node>, key: String, depth: Int, keyPrefix: String = "") {
        val grid = if (usageOf(key) != null) 0 else
            DirectoryViewStore.resolve(directoryViews, mountRoots[key] ?: keyFile[key], parentOf = ::directoryViewParent).gridMode
                ?: defaultGridMode
        val listed = visible(children[key])
        val ordered = if (listed.any { usageOf(keyPrefix + fileKey(it)) != null })
            listed.sortedByDescending { usageOf(keyPrefix + fileKey(it))?.bytes ?: -1L }
        else listed
        ordered.forEach { addFile(rows, it, depth, keyPrefix = keyPrefix, gridMode = grid) }
    }

    /**
     * Attached rows hanging under a directory row: info cards + search-result virtual
     * directory (both render regardless of whether the directory is expanded; when
     * expanded they come before its children). [depth] is the row's own depth.
     * Favorite rows don't go through [addFile], but their menu can still open
     * properties / start a search — so this method is shared between the two.
     */
    private fun addAttachments(
        rows: MutableList<Node>,
        file: XFile,
        depth: Int,
        expandableFile: Boolean = false,
        sqlite: Boolean = false,
    ) {
        val key = fileKey(file)
        // The same directory may appear multiple times in the tree (favorite + its
        // original position in the storage tree, the same directory in search results,
        // …). Attached-row keys are keyed only by directory, and re-attaching would
        // collide keys in DiffUtil — only honor the first occurrence in this round.
        if (!attachedKeys.add(key)) return
        if (infoOpen.contains(key)) {
            rows += InfoNode(
                file, depth + 1, infoCache[key],
                tab = infoTab[key] ?: 0,
                hashRows = hashCache[key],
                hashing = hashing.contains(key),
                dirStat = dirScan[key]?.stat,
                scanning = dirScan[key]?.scanning == true,
                expandableFile = expandableFile,
                sqlite = sqlite,
            )
        }
        searchState[key]?.let { st ->
            rows += SearchNode(
                file, depth + 1, st.pattern, st.scanning,
                matchedFiles = st.results.count { !it.isDir },
                matchedDirs = st.results.count { it.isDir },
                index = st.index, truncated = st.truncated, failed = st.failed, filter = st.filter,
                sizeInput = st.sizeInput,
            )
            val results = if (file.scheme == "index") sortList(file.path, st.results) else st.results
            results.forEach { result ->
                if (file.scheme == "index") addIndexedFile(rows, FileNode(result, depth + 2,
                    result.isDir && !result.isSymbolicLink, false, keyPrefix="index:search:$key:",
                    indexLibrary=st.libraries[fileKey(result)],
                    sourceConnection=indexSources.firstOrNull { it.indexLibrary==st.libraries[fileKey(result)] }?.sourceConnection,
                    indexBrowse=true, searchTerms=st.searchTerms, searchGroupKey=key))
                else addFile(rows, result, depth + 2, searchTerms = st.searchTerms, searchGroupKey = key)
            }
        }
    }

    /**
     * Directory detected to have a .git: build the data source, register the virtual
     * FileSystem, and carry back what needs registering (**IO thread**).
     *
     * Registration in [FsRegistry] stays here rather than moving to the main thread —
     * building GitData itself reads .git (SSH repos also run a remote exec) and must
     * be on IO; FsRegistry itself is thread-safe. What moves is just the writes to
     * the VM's reverse-lookup tables, see [applyListing].
     */
    private fun buildGit(dir: XFile): Listing.Git? {
        val key = fileKey(dir)
        if (gitInfo.containsKey(key)) return null // Already registered — don't rebuild.
        val (data, cheap) = runCatching { com.twig.app.gitDataFor(dir) }.getOrNull() ?: return null
        val branch = runCatching { data.branch() }.getOrDefault("?")
        val scheme = "git" + Integer.toHexString(key.hashCode())
        val label = "Git ($branch)"
        // host passes dir: the virtual tree's "worktree" needs it to map the repo's
        // stored absolute paths back here (see GitFileSystem).
        FsRegistry.register(GitFileSystem(getApplication(), data, scheme, label, host = dir))
        return Listing.Git(key, dir, scheme, label, cheap)
    }

    private fun addResticIfDetected(rows: MutableList<Node>, dir: XFile?, depth: Int) {
        if (dir == null) return
        val dirKey = fileKey(dir)
        if (dirKey !in resticRepos) return
        val nodeKey = "restic:$dirKey"
        // "Unlocked" = the repo is open **AND** the snapshot list was also fetched.
        // If we only checked resticScheme, a single "open succeeded, list snapshots
        // failed" would pin this row as unlocked forever, yet tapping it expands to
        // nothing (see [forgetRestic]); checking both means a half-done state
        // re-walks the unlock path on tap, self-healing.
        val unlocked = resticScheme.containsKey(nodeKey) && children.containsKey(nodeKey)
        val exp = expanded.contains(nodeKey)
        rows += ResticNode(dir, depth, exp, unlocked, busy(nodeKey))
        if (exp && unlocked) {
            // fs-restic is a pure JVM module with no string resources available, so
            // the "latest" virtual directory (path=="/latest") only carries the raw,
            // language-neutral name; apply the shared display label here.
            visible(children[nodeKey]).forEach { f ->
                val shown = if (f.path == "/latest") f.copy(displayName = com.twig.app.ResticLocation.LATEST_NAME) else f
                addFile(rows, shown, depth + 1)
            }
        }
    }

    private fun addGroup(rows: MutableList<Node>, id: String, label: String) {
        if (id != "cmp" && !rootVisible(id)) return
        val key = "g:$id"
        val exp = expanded.contains(key)
        val hasSearch = id == "index" && fileKey(indexSearchRoot) in searchState
        rows += GroupNode(id, label, exp || hasSearch, sortable = id == "index" || canSortGroup(id))
        if (id == "index") addAttachments(rows, indexSearchRoot, 0)
        if (!exp) return
        val app = getApplication<Application>()
        when (id) {
            "index" -> {
                indexSources.forEach { source -> addIndexedFile(rows, source) }
            }
            in connectionGroups -> {
                val saved = ConnectionStore.all(app).filter { groupIdFor(it) == id }
                val sorting = isSortingGroup(id)
                for (conn in orderedGroupItems(id, saved, SavedConnection::label)) addServer(rows, conn, sorting)
                when (id) {
                    "lan" -> rows += ActionNode("add_smb", str(R.string.action_add_smb))
                    "nfs" -> rows += ActionNode("add_nfs", str(R.string.action_add_nfs))
                    "ftp" -> rows += ActionNode("add_ftp", str(R.string.action_add_ftp))
                    "sftp" -> rows += ActionNode("add_sftp", str(R.string.action_add_sftp))
                    "s3" -> rows += ActionNode("add_s3", str(R.string.action_add_s3))
                    "dav" -> {
                        rows += ActionNode("add_webdav", str(R.string.action_add_webdav))
                        rows += ActionNode("add_scan_twig", str(R.string.share_scan))
                    }
                    "media" -> {
                        rows += ActionNode("add_jellyfin", str(R.string.action_add_jellyfin))
                        rows += ActionNode("add_emby", str(R.string.action_add_emby))
                    }
                }
            }
            "websites" -> {
                val sites = orderedGroupItems(id, WebsiteStore.all(app)) { it.id }
                sites.forEach { rows += WebsiteNode(it, reordering = isSortingGroup(id)) }
                rows += ActionNode("add_website", str(R.string.website_add))
            }
            "saf" -> {
                val sorting = isSortingGroup(id)
                orderedGroupItems(id, safRoots(), XFile::path).forEach {
                    addFile(rows, it, depth = 1, reordering = sorting)
                }
                rows += ActionNode("add_saf", str(R.string.action_add_saf))
            }
            "fav" -> {
                val favs = orderedGroupItems(id, FavoritesStore.all(app)) { it.id }
                if (favs.isEmpty()) rows += ActionNode("fav_hint", str(R.string.fav_hint))
                else {
                    val conns = ConnectionStore.all(app).associateBy { it.label() }
                    for (fav in favs) addFavorite(rows, fav, conns)
                }
            }
            "cmp" -> {
                val sessions = orderedGroupItems(id, CompareStore.all(app)) { it.id }
                sessions.forEach { rows += CompareNode(it, depth = 1, reordering = isSortingGroup(id)) }
            }
        }
    }

    /**
     * Authorized document trees, one row each. New grants follow the saved order.
     *
     * Row names come in two flavors: **third-party app providers use the app name**
     * (see [SafFileSystem.providerApp] — their document id is a real path, with a
     * last-segment like "home" that's neither recognizable nor nice-looking); the
     * rest (external storage / downloads — system providers) use the document id's last segment.
     * ★ When the same app authorizes multiple trees, just the app name can't tell
     * them apart — append the directory name.
     */
    private fun safRoots(): List<XFile> {
        val app = getApplication<Application>()
        val roots = app.contentResolver.persistedUriPermissions.mapNotNull { perm ->
            runCatching {
                val docId = DocumentsContract.getTreeDocumentId(perm.uri)
                val docUri = DocumentsContract.buildDocumentUriUsingTree(perm.uri, docId)
                // The document id can be "primary:DCIM" or a real path; last-segment cut on both separators.
                val tail = docId.substringAfterLast('/').substringAfterLast(':').ifEmpty { docId }
                val file = XFile("saf", docUri.toString(), isDir = true, displayName = tail,
                    canRead = perm.isReadPermission, canWrite = perm.isWritePermission)
                Triple(file, SafFileSystem.providerApp(app, file)?.label, tail)
            }.getOrNull()
        }
        val order = Prefs.documentTreeOrder(app).withIndex().associate { it.value to it.index }
        return roots.sortedBy { order[it.first.path] ?: Int.MAX_VALUE }.map { (file, appLabel, tail) ->
            when {
                appLabel == null -> file
                roots.count { it.second == appLabel } > 1 -> file.copy(displayName = "$appLabel · $tail")
                else -> file.copy(displayName = appLabel)
            }
        }
    }

    private fun addFavorite(rows: MutableList<Node>, fav: Favorite, conns: Map<String, SavedConnection>) {
        val key = "fav:${fav.id}"
        val exp = expanded.contains(key)
        val conn = when (fav.kind) {
            "conn" -> conns[fav.connLabel]
            "restic" -> conns[fav.repoConnLabel]
            else -> null
        }
        val sortingFavorites = isSortingGroup("fav")
        rows += FavoriteNode(fav, conn, depth = 1, expanded = exp && !sortingFavorites,
            connecting = busy(key) && !sortingFavorites, reordering = sortingFavorites)
        if (sortingFavorites) return // Keep cached expansion state; only hide children while handles are shown.
        // Info cards / search results hang under it like a regular directory row (key based on the actual directory the favorite points at).
        keyFile[key]?.let { dir -> addAttachments(rows, dir, depth = 1) }
        if (exp) {
            addListedFiles(rows, key, 2)
            addResticIfDetected(rows, keyFile[key], 2)
        }
    }

    private fun addServer(rows: MutableList<Node>, conn: SavedConnection, reordering: Boolean) {
        val key = "s:${conn.label()}"
        val exp = expanded.contains(key)
        val dir = keyFile[key]
        val capacity = dir?.let { remoteCapacity(it) }
        rows += ServerNode(conn, exp && !reordering, busy(key) && !reordering,
            listOfNotNull(serverInfo[conn.label()], capacity).takeIf { it.isNotEmpty() }?.joinToString("  "),
            reordering = reordering)
        if (reordering) return
        // Info cards / search results hang under it like a regular directory row (key based on the server root directory), same as [addFavorite].
        dir?.let { addAttachments(rows, it, depth = 1) }
        if (exp) {
            addListedFiles(rows, key, 2)
            addResticIfDetected(rows, dir, 2)
        }
    }

    // ---- Utilities ----

    /** Get a string resource (multi-language: follows AppCompatDelegate's current locale). */
    private fun str(id: Int, vararg args: Any): String = LanguagePref.appContext(getApplication()).getString(id, *args)

    private fun remoteCapacity(file: XFile): String? {
        // The endpoint and its immediate source/drive directories are capacity entry points.
        // Use backend paths so expanding or pinning a deeper folder cannot promote its label.
        if (!file.isDir || '/' in file.path.trim('/')) return null
        val source = runCatching { FsRegistry.of(file) }.getOrNull() as? StorageSpaceSource
        val space = source?.knownStorageSpace(file) ?: return null
        return str(R.string.capacity_format, Format.size(space.available), Format.size(space.total))
    }

    private data class CapacitySample(val bytes: Pair<Long, Long>?, val checkedAt: Long)
    private val capacities = HashMap<String, CapacitySample>()
    private val capacityPending = HashSet<String>()

    @androidx.annotation.VisibleForTesting
    internal var capacityReader: (String) -> Pair<Long, Long> = { path ->
        val st = StatFs(path)
        st.availableBytes to st.totalBytes
    }

    /** A disconnected or unhealthy mount can block statvfs indefinitely. Never read it while rendering. */
    private fun capacity(path: String): String? {
        val cached = capacities[path]
        if ((cached == null || SystemClock.elapsedRealtime() - cached.checkedAt >= 10_000L) &&
            capacityPending.add(path)) {
            viewModelScope.launch {
                try {
                    val bytes = withContext(io) { runCatching { capacityReader(path) }.getOrNull() }
                    capacities[path] = CapacitySample(bytes, SystemClock.elapsedRealtime())
                    // Store failures too: rebuilding must not immediately retry an unreadable mount.
                    if (bytes != cached?.bytes) rebuild()
                } finally {
                    capacityPending.remove(path)
                }
            }
        }
        return cached?.bytes?.let { (available, total) ->
            str(R.string.capacity_format, Format.size(available), Format.size(total))
        }
    }

    private fun emitError(msg: String?) {
        _state.value = _state.value.copy(error = msg ?: str(R.string.err_operation_failed))
    }

    /**
     * Unified exit point for failed expansions: an encrypted archive's missing
     * password isn't an "error" — it needs to ask the user for the password; that
     * path goes through [State.passwordFor], don't toast the English exception
     * message from fs-archive here.
     */
    private fun emitFailure(t: Throwable, file: XFile?) {
        if (t is ArchivePasswordException && file != null) {
            _state.value = _state.value.copy(
                passwordFor = file,
                error = if (t.wrong) str(R.string.archive_wrong_pw) else null,
            )
        } else if (file != null && AndroidDataAccess.supports(file)) {
            _state.value = _state.value.copy(dataAccessFor = file)
        } else {
            emitError(t.message)
        }
    }

    /** Collect cached descendants for cancellation. Use row keys and visit each cache once:
     * virtual listings may revisit a file, and a deep tree must not exhaust the call stack. */
    private fun descendantFilesByKey(rootKey: String): List<XFile> {
        val out = mutableListOf<XFile>()
        val pending = ArrayDeque<String>()
        val visited = HashSet<String>()
        val prefix = if (rootKey.startsWith(EXTERNAL_KEY_PREFIX)) EXTERNAL_KEY_PREFIX else ""
        pending.add(rootKey)
        while (pending.isNotEmpty()) {
            val key = pending.removeLast()
            if (!visited.add(key)) continue
            for (c in children[key].orEmpty()) {
                out.add(c)
                val childKey = prefix + fileKey(c)
                if (expanded.contains(childKey)) pending.add(childKey)
            }
        }
        return out
    }

    companion object {
        /**
         * The key prefix for the externally-opened ("Open with Twig") subtree hanging
         * off the top of the tree. It's **two rows** alongside the file's original
         * row in the storage tree; without distinguishing them they'd collide on
         * DiffUtil's keys.
         */
        const val EXTERNAL_KEY_PREFIX = "x:"

        /** See [TreeKeys.fileKey]; this same-name entry point stays so the dozens of call sites don't all need changing. */
        fun fileKey(file: XFile): String = TreeKeys.fileKey(file)
    }
}
