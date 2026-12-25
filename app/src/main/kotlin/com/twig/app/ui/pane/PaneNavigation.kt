package com.twig.app.ui.pane

import android.app.Application
import com.twig.app.AppsFileSystem
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.Favorite
import com.twig.app.FavoritesStore
import com.twig.app.PrivateSpace
import com.twig.app.R
import com.twig.app.SavedConnection
import com.twig.app.StorageVolumes
import com.twig.app.ui.pane.PaneViewModel.Companion.EXTERNAL_KEY_PREFIX
import com.twig.app.ui.pane.PaneViewModel.Companion.fileKey
import com.twig.app.ui.pane.PaneViewModel.Listing
import com.twig.app.ui.pane.PaneViewModel.Restored
import com.twig.core.FsException
import com.twig.core.FsRegistry
import com.twig.core.XFile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import com.twig.app.ui.LanguagePref

/**
 * Plans navigation from the pane's read-only cache views. Reads can establish a
 * connection, but only PaneViewModel merges listings, expands rows and selects a target.
 */
internal class PaneNavigation(
    private val app: Application,
    private val children: Map<String, List<XFile>>,
    private val keyFile: Map<String, XFile>,
    private val mountRoots: Map<String, XFile>,
    private val gitInfo: Map<String, Pair<String, String>>,
    private val schemeToConn: Map<String, SavedConnection>,
    private val rootVisible: (String) -> Boolean,
    private val listChildren: (XFile) -> Listing,
    private val schemeForConn: (SavedConnection) -> String,
    private val resolveFavorite: (Favorite) -> Restored,
) {
    private fun str(id: Int, vararg args: Any) = LanguagePref.appContext(app).getString(id, *args)

    /** Network subdirectories use the server's spinner until its session scheme is available. */
    class Location(val parts: List<String>, val key: String?) {
        val kind get() = parts[0]
        val local get() = kind == "file" || kind == "nestedfile" || kind == "apps"
    }

    fun locations(descriptors: List<String>): List<Location> = descriptors.sorted().map { descriptor ->
        Location(descriptor.split('\t'), TreeKeys.keyOfDescriptor(descriptor) { null })
    }

    fun showConnecting(location: Location): Boolean = when (location.kind) {
        "server" -> connFor(location.parts[1]) != null
        "fav" -> FavoritesStore.contains(app, location.parts[1])
        else -> false
    }

    /** Start local reads together, but deliver all results in descriptor order on the caller's dispatcher. */
    suspend fun restore(
        locations: List<Location>,
        io: CoroutineDispatcher,
        active: () -> Boolean,
        accept: (Location, Restored?) -> Unit,
    ) = coroutineScope {
        val localReads = locations.filter { it.local }.associateWith { async(io) { fetchRestored(it) } }
        try {
            for (location in locations) {
                if (!active()) break
                if (location.kind == "group") continue
                val local = localReads[location]
                val result = if (local != null) local.await() else withContext(io) { fetchRestored(location) }
                if (!active()) break
                accept(location, result)
            }
        } finally {
            localReads.values.forEach { it.cancel() }
        }
    }

    private fun fetchRestored(location: Location): Restored? = runCatching {
        val p = location.parts
        when (location.kind) {
            "server" -> fetchServer(p[1])
            "file", "nestedfile" -> fetchDir(XFile("file", p[1], isDir = true), requireNotNull(location.key))
            // A saved app entry can be an APK explicitly opened as an archive.
            "apps" -> FsRegistry.of(AppsFileSystem.SCHEME).stat(p[1])?.let { fetchDir(it) }
            "conn" -> connFor(p[1])?.let { fetchDir(XFile(schemeForConn(it), p[2], isDir = true)) }
            "fav" -> fetchFavoriteById(p[1])
            else -> null
        }
    }.getOrNull()

    private fun fetchServer(label: String): Restored? =
        connFor(label)?.let { connectAndList(it, "s:$label") }

    fun connectAndList(conn: SavedConnection, key: String): Restored =
        fetchDir(XFile(schemeForConn(conn), "/", isDir = true), key)

    private fun fetchDir(dir: XFile, key: String = fileKey(dir)): Restored =
        Restored(key, dir, listChildren(dir))

    /** Reconnect / unlock the directory a favorite points at (a restic favorite without a stored password fails — it stays folded, same as a manual expand). */
    private fun fetchFavoriteById(id: String): Restored? {
        val fav = FavoritesStore.all(app).firstOrNull { it.id == id } ?: return null
        return resolveFavorite(fav)
    }

    fun connFor(label: String): SavedConnection? =
        ConnectionStore.all(app).firstOrNull { it.label() == label }

    fun groupIdFor(conn: SavedConnection): String = when {
        conn.type == "smb" -> "lan"
        conn.type == "nfs" -> "nfs"
        conn.type == "webdav" -> "dav"
        conn.isMediaServer() -> "media" // Jellyfin and Emby share one group.
        else -> conn.type
    }

    class RevealPlan(
        val keep: Set<String>,
        /** In order from root to target; already-cached entries carry only XFile, ones that need listing carry [Restored]. */
        val expand: List<Pair<String, XFile>>,
        val fetched: List<Restored>,
        val gitKey: String?,
    )

    /** IO: compute the reveal plan (connecting and listing on demand), without changing the tree. */
    fun planReveal(target: XFile, openGit: Boolean): RevealPlan {
        // Accordion rule: after locating the same side keeps only this one expanded chain, all others fold up (matches accordionExpand).
        val keep = HashSet<String>()
        val chain = ArrayList<String>()
        val expand = ArrayList<Pair<String, XFile>>()
        val fetched = ArrayList<Restored>()
        if (target.scheme == "file") {
            val internal = StorageVolumes.internalRoots(app).firstOrNull { target.path == it || target.path.startsWith("$it/") }
            val privatePath = PrivateSpace.directory(app).path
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
                ?: ConnectionStore.all(app).firstOrNull { Connections.schemeOf(it) == target.scheme }
                    ?.also { schemeForConn(it) }
                ?: throw FsException(str(R.string.err_reveal_unsupported))
            val group = groupIdFor(conn)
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

    /**
     * Split the typed path into segments to descend through.
     *
     * An absolute path pasted from elsewhere is the common case, so when it really
     * sits under this root, that prefix is cut off first. This only applies when the
     * root's own path is slash-shaped — a SAF document URI or a media server's item
     * ids are matched by name only.
     */
    fun relativeSegments(root: XFile?, path: String): List<String> {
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

    /** The chain [PaneViewModel.revealUnder] has to land: which rows to expand, what was fetched, where we stopped. */
    class DescendPlan(
        val expand: List<Pair<String, XFile>>,
        val fetched: List<Restored>,
        val target: XFile,
        /** Key of the row the highlight lands on — the root's own key when nothing was descended. */
        val targetKey: String,
        val focus: XFile?,
        val keyPrefix: String,
    )

    /** IO: descend from [root] segment by segment, producing the plan; leaves the tree unchanged. */
    fun planDescend(rootKey: String, root: XFile?, segs: List<String>, matchPaths: Boolean = false): DescendPlan {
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
    fun serverGroupKey(rootKey: String): String? {
        val label = rootKey.removePrefix("s:").takeIf { it != rootKey } ?: return null
        return connFor(label)?.let { "g:${groupIdFor(it)}" }
    }
}
