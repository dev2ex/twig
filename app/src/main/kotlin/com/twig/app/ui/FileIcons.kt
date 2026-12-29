package com.twig.app.ui

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.ImageView
import com.twig.app.Format
import com.twig.app.OpenFiles
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.core.XFile
import com.twig.fs.network.JellyfinFileSystem
import java.io.File
import java.util.concurrent.Executors
import java.util.zip.ZipFile

/**
 * File-list icons:
 * - Pane files with a saved external opener use that activity's icon when it can open the file;
 * - Built-in openable types (video / audio / image / document / text) use coloured type icons;
 * - APKs use the in-package app icon (local files only, async resolution);
 * - For other types, if the system already has a default opener (one chosen as "always"), use that app's icon;
 * - Otherwise fall back to the generic file icon.
 *
 * Local package icons are cached by path, size and modification time; other icons use
 * "pkg:package" / "ext:extension". Resolution runs on a single background thread,
 * and the request tag is checked before filling back in to prevent RecyclerView reuse misalignment.
 */
object FileIcons {

    private data class CachedIcon(val drawable: Drawable?, val expiresAt: Long)

    private val cache = HashMap<String, CachedIcon>()
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "twig-icons").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    /** Target edge for a decoded [bundleIcon]; the largest row icon is well under this. */
    private const val ICON_PX = 128
    private const val ASSOCIATION_TTL_MS = 60_000L

    fun sharedSource(file: XFile): com.twig.core.SourcePresentation? =
        (runCatching { com.twig.core.FsRegistry.of(file) }.getOrNull() as? com.twig.core.SourcePresentationSource)
            ?.sourcePresentation(file)

    fun displayName(ctx: android.content.Context, file: XFile): String {
        val source = sharedSource(file) ?: return file.name
        return when (source.type) {
            "internal" -> ctx.getString(R.string.group_internal_storage)
            "root" -> ctx.getString(R.string.group_root)
            "apps" -> ctx.getString(R.string.apps_root)
            "trash" -> ctx.getString(R.string.trash_title)
            else -> source.name
        }
    }

    fun sharedSourceIconRes(file: XFile): Int? = sharedSource(file)?.let {
        when (it.type) {
            "root" -> R.drawable.ic_storage_root
            "internal" -> R.drawable.ic_storage
            "external" -> removableIconRes(it.name)
            else -> sourceIconOfType(it.type)
        }
    }

    fun baseIconRes(file: XFile): Int {
        sharedSourceIconRes(file)?.let { return it }
        // Extensionless file whose head was already read: iconed as what it turned out to be.
        val sniffed = com.twig.app.FileSniff.cached(file)
        return if (sniffed.isNullOrEmpty()) byName(file) else byName(com.twig.app.FileSniff.typedTwin(file, sniffed))
    }

    fun bindBase(view: ImageView, file: XFile, base: Int = baseIconRes(file)) {
        if (base == R.drawable.ic_file_doc) {
            DocumentIcons.icon(view.resources, file.extension)?.let {
                view.setImageBitmap(it)
                return
            }
        }
        view.setImageResource(base)
    }

    private fun byName(file: XFile): Int = when {
        // Entries in the "Apps" tree (.apk / .xapk for split APKs) uniformly use the apk icon as the base,
        // the real app icon is fetched live from PackageManager below by "pkg:" key (filled in async, doesn't go through the thumbnail pipeline)
        file.scheme == com.twig.app.AppsFileSystem.SCHEME -> R.drawable.ic_file_apk
        OpenFiles.isVideo(file) || file.extension == "wmv" -> R.drawable.ic_file_video
        com.twig.app.sqlite.SqliteSession.recognizes(file) -> R.drawable.ic_sqlite_database
        OpenFiles.isPlaylist(file) -> R.drawable.ic_md_playlist
        OpenFiles.isAudio(file) -> R.drawable.ic_file_audio
        OpenFiles.isImage(file) -> R.drawable.ic_file_image
        file.extension == "epub" -> R.drawable.ic_file_epub
        file.extension == "pdf" -> R.drawable.ic_file_pdf
        Thumbs.isHtml(file) -> R.drawable.ic_file_html
        file.extension == "md" || file.extension == "markdown" -> R.drawable.ic_file_markdown
        OpenFiles.isDoc(file) || OpenFiles.isText(file) -> R.drawable.ic_file_doc
        OpenFiles.isArchive(file) -> R.drawable.ic_file_archive
        OpenFiles.isApk(file) -> R.drawable.ic_file_apk
        // Its own icon rather than the apk one: a bundle installs differently (see
        // ApkBundleInstall), and the real app icon below only shows for local files.
        OpenFiles.isApkBundle(file) -> R.drawable.ic_file_apk_bundle
        else -> R.drawable.ic_file
    }

    /**
     * Source-type icon (not file-type icon): the path bar, recents, and copy / compress target rows share this set,
     * so the same directory doesn't draw three different icons across three screens.
     *
     * Just match by scheme — each server's scheme is "type + hash" (see `PaneViewModel.schemeForConn`),
     * and stripping the hash via [Format.schemeLabel] gives the type; no need to look up the connection in
     * ConnectionStore (even a deleted connection is still recognizable).
     */
    fun sourceIconRes(scheme: String): Int =
        com.twig.app.Connections.ofScheme(scheme)?.let(::connectionIcon) ?: sourceIconOfType(Format.schemeLabel(scheme))

    fun connectionIcon(conn: com.twig.app.SavedConnection): Int =
        if (conn.isDavCloud) R.drawable.ic_nextcloud
        else if (conn.type == "cloud" && conn.domain == "mediafire") R.drawable.ic_mediafire
        else if (conn.type == "cloud" && conn.domain == "mega") R.drawable.ic_mega
        else if (conn.type == "cloud" && conn.domain == "onedrive") R.drawable.ic_onedrive
        else if (conn.type == "cloud" && conn.domain == "dropbox") R.drawable.ic_dropbox
        else sourceIconOfType(conn.type)

    /** Standard local directory names; SAF supplies its display name separately from the URI. */
    fun directoryIconRes(file: XFile): Int? {
        if (!file.isDir || (file.scheme != "file" && file.scheme != "saf")) return null
        return when (file.name.lowercase(java.util.Locale.ROOT)) {
            "android" -> R.drawable.ic_folder_android
            "recordings" -> R.drawable.ic_folder_recordings
            "dcim" -> R.drawable.ic_folder_dcim
            "download", "downloads" -> R.drawable.ic_folder_download
            "picture", "pictures" -> R.drawable.ic_folder_pictures
            "music" -> R.drawable.ic_folder_music
            "movies" -> R.drawable.ic_folder_movies
            "documents" -> R.drawable.ic_folder_documents
            else -> null
        }
    }

    /** Path-aware lookup for labeled storage roots; scheme-only callers keep the source icon. */
    fun storageRootIconRes(file: XFile): Int {
        if (file.scheme != "file") return sourceIconRes(file.scheme)
        if (file.path == "/") return R.drawable.ic_storage_root
        val volume = com.twig.app.StorageVolumes.of(file.path) ?: return R.drawable.ic_storage
        return removableIconRes(volume.label)
    }

    /**
     * Public volume metadata has no transport type. Recognize explicit system labels only;
     * a custom label or UUID defaults to the SD-card icon without inferring transport.
     * USB / OTG tokens survive localized Android descriptions (e.g. "USB 驱动器").
     */
    private val usbLabel = Regex("(?i)(?<![a-z0-9])(usb|otg)(?![a-z0-9])")

    internal fun removableIconRes(label: String): Int = when {
        usbLabel.containsMatchIn(label) -> R.drawable.ic_usb_drive
        else -> R.drawable.ic_sd_card
    }

    /**
     * Which icon a given **directory** inside a media server (Jellyfin / Emby) should use; returns null for
     * non-media-server sources.
     *
     * All those directories are virtual (albums, artists, series, libraries…) — drawing them all as generic folders
     * doesn't show any difference, and once enlarged they also take up space. The type can only be inferred from
     * the path — there is no "what is this" field in `XFile`, and asking the server for one icon's sake isn't worth it.
     * For things that can't be inferred (series / albums all look like `/lib/<library>/<id>`) keep the folder icon.
     *
     * ★ Uses the **dedicated `ic_md_*`** set (same scheme as `ic_file_*`: `fillColor` is always white, all the
     * colour comes from `android:tint`, both themes share the same value), **not** the hard-coded black-and-white
     * icons from the player that callers then tint via `imageTintList` — the latter hit a major trap, see
     * the comments in the icon-binding section of [FileAdapter].
     */
    fun mediaDirIcon(file: XFile): Int? {
        if (!file.isDir) return null
        if (com.twig.app.Connections.ofScheme(file.scheme)?.isMediaServer() != true) return null
        val segs = file.path.split('/').filter { it.isNotEmpty() }
        if (segs.isEmpty()) return null
        return when {
            // Categories under the music library, and entries within those categories
            segs.any { it == JellyfinFileSystem.SEG_ALBUMS } -> R.drawable.ic_md_album
            segs.any { it == JellyfinFileSystem.SEG_ARTISTS } -> R.drawable.ic_md_artist
            segs.any { it == JellyfinFileSystem.SEG_ALBUM_ARTISTS } -> R.drawable.ic_md_artist
            segs[0] == JellyfinFileSystem.ID_PLAYLISTS -> R.drawable.ic_md_playlist
            segs[0] == JellyfinFileSystem.ID_COLLECTIONS -> R.drawable.ic_file_video
            segs[0] == JellyfinFileSystem.ID_RESUME -> R.drawable.ic_md_resume
            segs[0] == JellyfinFileSystem.ID_LATEST && segs.size == 1 -> R.drawable.ic_md_latest
            // ★ Media libraries themselves, as well as series / seasons / albums, all use the **generic folder icon**
            // (yellow, same as local directories). In the user's mind these are just "a directory", no need for a separate icon;
            // and entry icons all need to follow the theme's neutral colour; if they filled the screen it would be a sheet of grey.
            else -> null
        }
    }

    /** Same as [sourceIconRes], but given the connection type directly — recents only store the type, not the scheme. */
    fun sourceIconOfType(type: String): Int = when (type) {
        "smb" -> R.drawable.ic_lan
        "nfs" -> R.drawable.ic_nfs
        // SFTP and FTP each get their own icon: they are the two most-used connection types,
        // and sharing "a monitor" / "a cloud" with everything else made the path bar and the
        // recents list say nothing about which kind of server a row came from.
        "sftp" -> R.drawable.ic_sftp
        "ftp" -> R.drawable.ic_ftp
        "webdav", "dav" -> R.drawable.ic_webdav
        "cloud" -> R.drawable.ic_google_drive
        "s3" -> R.drawable.ic_s3
        "saf" -> R.drawable.ic_document_tree
        // Jellyfin / Emby: the same self-drawn play-button shape, differentiated by **each one's official colours**.
        // A cloud icon doesn't read as a media library; sharing one icon between the two doesn't tell them apart.
        // **Deliberately not drawing the official logos** — both names and graphics are registered trademarks, and
        // third parties are explicitly required to use their own marks; non-free assets would also fail the
        // libre / F-Droid gate; colours are not protected (Jellyfin officially states the purple-blue gradient
        // is fair game on others' shapes), so recognition relies entirely on colour. The two are functionally
        // identical; manufacturing shape differences would only be fake information.
        "jellyfin" -> R.drawable.ic_media_jellyfin
        "emby" -> R.drawable.ic_media_emby
        "trash" -> R.drawable.ic_trash
        "git" -> R.drawable.ic_git
        "restic" -> R.drawable.ic_restic
        com.twig.app.AppsFileSystem.SCHEME -> R.drawable.ic_apps
        // Archive schemes (a mounted archive's own root row), not extensions
        "zip", "7z", "rar", "tar", "gz", "xz", "bz2", "zst" -> R.drawable.ic_file_archive
        else -> R.drawable.ic_storage // local / unknown type
    }

    // Pane thumbnails have their own request in the plain tag and take precedence once loaded.
    private var ImageView.iconRequest: Any?
        get() = if (this is ThumbnailImageView) getTag(R.id.file_icon_request) else tag
        set(value) {
            if (this is ThumbnailImageView) setTag(R.id.file_icon_request, value) else tag = value
        }

    private fun ImageView.canShowIcon(): Boolean = this !is ThumbnailImageView || !thumbnailReady

    /**
     * @param onTyped called (main thread, row still showing [file]) once a bind-time sniff has
     *   given an extensionless file a type — the row may now want a thumbnail, which only a
     *   rebind lays out.
     */
    fun bind(view: ImageView, file: XFile, onTyped: (() -> Unit)? = null, useSavedDefault: Boolean = false) {
        if (!view.canShowIcon()) return
        val base = baseIconRes(file)
        bindBase(view, file, base)
        if (useSavedDefault) {
            val target = DefaultApps.configured(view.context, file)
            if (target != null) {
                val request = Any()
                view.iconRequest = request
                val context = view.context.applicationContext
                executor.execute {
                    val icon = runCatching {
                        val info = if (file.isReadable) DefaultApps.resolveSaved(context, file, target) else null
                        info?.let {
                            val key = "activity:${target.component.flattenToString()}:${info.resolvePackageName}:${info.iconResource}"
                            loadCachedIcon(key) { info.loadIcon(context.packageManager) }
                        }
                    }.getOrNull()
                    main.post {
                        if (view.iconRequest !== request || !view.canShowIcon()) return@post
                        if (icon != null) view.setImageDrawable(icon)
                        else bind(view, file, onTyped)
                    }
                }
                return
            }
        }
        val source = when {
            // "Apps" entry: ask PackageManager for the icon live; no need to parse the apk
            file.scheme == com.twig.app.AppsFileSystem.SCHEME ->
                appPackageOf(file)?.let { "pkg:$it" } ?: run { view.iconRequest = null; return }
            OpenFiles.isApk(file) && file.scheme == "file" -> file.path
            OpenFiles.isApkBundle(file) && file.scheme == "file" -> "bundle:${file.path}"
            base == R.drawable.ic_file && file.extension.isNotEmpty() -> "ext:${file.extension}"
            base == R.drawable.ic_file && sniffOnBind(view.context, file) -> return sniff(view, file, onTyped)
            else -> { view.iconRequest = null; return }
        }
        // Use listing metadata without stat calls on the binding thread. Keep the
        // loader's path separate from the cache identity, including for async replies.
        val key = if (file.scheme == "file" && (OpenFiles.isApk(file) || OpenFiles.isApkBundle(file))) {
            "$source:${file.size}:${file.lastModified}"
        } else source
        fill(view, key, source)
    }

    /**
     * Extensionless files get their head read at bind time, on every source, when the user has
     * turned [Prefs.sniffTypes] on. Only bound rows are sniffed, so a network directory full of
     * them (git objects, a restic repo) costs one small read per row scrolled past, not per entry.
     */
    private fun sniffOnBind(ctx: Context, file: XFile): Boolean =
        com.twig.app.FileSniff.applies(file) && file.size > 0 &&
            Prefs.sniffTypes(ctx) && com.twig.app.FileSniff.cached(file) == null

    /**
     * Sniffs run on their own pool, not [executor]: a network read takes a round trip, and on
     * the single icon thread every app icon queued behind it would wait for it.
     */
    private val sniffPool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "twig-sniff").apply { isDaemon = true }
    }

    private fun sniff(view: ImageView, file: XFile, onTyped: (() -> Unit)?) {
        val key = "sniff:${file.scheme}:${file.path}"
        view.iconRequest = key
        sniffPool.execute {
            if (com.twig.app.FileSniff.sniff(file) == null) return@execute
            val res = baseIconRes(file)
            main.post {
                if (view.iconRequest != key || !view.canShowIcon()) return@post
                bindBase(view, file, res)
                onTyped?.invoke()
            }
        }
    }

    /**
     * Switch to an **installed app's** icon (async + cache, same path as the "Apps" entry).
     * The caller puts down the placeholder first — SAF document tree roots use the folder icon, not [baseIconRes].
     */
    fun bindApp(view: ImageView, pkg: String) = fill(view, "pkg:$pkg")

    private fun cachedIcon(key: String): CachedIcon? = synchronized(cache) {
        cache[key]?.takeIf { it.expiresAt > SystemClock.elapsedRealtime() }
    }

    private fun loadCachedIcon(key: String, load: () -> Drawable?): Drawable? {
        cachedIcon(key)?.let { return it.drawable }
        val drawable = runCatching(load).getOrNull()
        // Both matches and misses expire so changes in the system can be picked up on the next bind.
        val expiresAt = if (key.startsWith("ext:") || key.startsWith("activity:")) {
            SystemClock.elapsedRealtime() + ASSOCIATION_TTL_MS
        } else Long.MAX_VALUE
        synchronized(cache) { cache[key] = CachedIcon(drawable, expiresAt) }
        return drawable
    }

    private fun fill(view: ImageView, key: String, source: String = key) {
        cachedIcon(key)?.let {
            view.iconRequest = null
            it.drawable?.let(view::setImageDrawable)
            return
        }
        val request = Any()
        view.iconRequest = request
        val ctx = view.context.applicationContext
        executor.execute {
            val icon = loadCachedIcon(key) { load(ctx, source) }
            if (icon != null) main.post {
                if (view.iconRequest === request && view.canShowIcon()) view.setImageDrawable(icon)
            }
        }
    }

    private fun appPackageOf(file: XFile): String? =
        (runCatching { com.twig.core.FsRegistry.of(file) }.getOrNull() as? com.twig.app.AppsFileSystem)
            ?.packageOf(file)

    private fun load(ctx: Context, key: String): Drawable? {
        val pm = ctx.packageManager
        if (key.startsWith("bundle:")) return bundleIcon(ctx, key.removePrefix("bundle:"))
        if (key.startsWith("pkg:")) { // icon of an installed app
            val ai = runCatching { pm.getApplicationInfo(key.removePrefix("pkg:"), 0) }.getOrNull()
            return ai?.loadIcon(pm)
        }
        if (!key.startsWith("ext:")) { // icon bundled with the apk
            val pi = pm.getPackageArchiveInfo(key, 0) ?: return null
            val ai = pi.applicationInfo ?: return null
            ai.sourceDir = key
            ai.publicSourceDir = key
            return ai.loadIcon(pm)
        }
        // System default app for this extension (only set after the user picks "always")
        val ext = key.removePrefix("ext:")
        val mime = OpenFiles.knownOpenMimeOf("x.$ext") ?: return null
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse("content://${ctx.packageName}.stream/probe/probe.$ext"), mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return OpenFiles.resolveSystemViewer(ctx, intent)?.loadIcon(pm)
    }

    /**
     * The app icon of a multi-apk bundle, read from the `icon.png` an XAPK carries at its
     * root (APKPure writes one, and so does [com.twig.app.AppsFileSystem] when packing).
     * `.apks` has no such thing and simply comes back without an icon.
     *
     * ★ Deliberately **not** "extract base.apk and ask PackageManager": that is the only
     * way to get the icon out of the apk itself, and it means writing a file that is
     * routinely 100 MB+ to cache to draw one 24dp row. The bundled png is a few KB and
     * sits right after the manifest. No icon.png, no icon — the row keeps
     * [R.drawable.ic_file_apk_bundle].
     */
    private fun bundleIcon(ctx: Context, path: String): Drawable? {
        val f = File(path)
        if (!f.isFile) return null
        return ZipFile(f).use { zip ->
            val entry = zip.getEntry("icon.png") ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            zip.getInputStream(entry).use { BitmapFactory.decodeStream(it, null, bounds) }
            val opts = BitmapFactory.Options().apply {
                // Row icons are ~24dp; decoding a 512² launcher icon at full size and
                // holding it in the (never-evicted) drawable cache is pure waste.
                var s = 1
                while (bounds.outWidth / (s * 2) >= ICON_PX) s *= 2
                inSampleSize = s
            }
            val bmp = zip.getInputStream(entry).use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return null
            BitmapDrawable(ctx.resources, bmp)
        }
    }
}
