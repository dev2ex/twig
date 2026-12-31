package com.twig.app

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.webkit.MimeTypeMap
import com.twig.app.sqlite.SqliteSession
import com.twig.core.FsRegistry
import com.twig.core.XFile
import java.io.File

/** File-opening helpers: open in external apps, materialize non-local sources, text detection. */
object OpenFiles {

    /**
     * Extensions that can be opened directly in the built-in text viewer.
     * Excludes "ts" because it collides with MPEG-TS video; in a file manager, TS
     * video is far more common than raw TypeScript source, so we yield to [VIDEO_EXT].
     */
    private val TEXT_EXT = setOf(
        "txt", "log", "md", "markdown", "json", "xml", "csv", "ini", "conf", "cfg", "properties", "prop",
        "html", "htm", "css", "js", "kt", "kts", "java", "c", "cpp", "h", "py",
        "sh", "gradle", "yml", "yaml", "toml", "rs", "go", "sql",
        "bash", "zsh", "cc", "cxx", "hpp", "hh", "hxx", "mjs", "cjs", "jsx", "tsx", "mts", "cts",
        "cs", "csx", "php", "rb", "rake", "gemspec", "ru", "lua", "pl", "pm", "t",
        "swift", "dart", "scala",
        "vcf", "vcard", "ics", "ifb",
        "srt", "vtt", "ass", "ssa", "lrc",
        "tsv", "jsonl", "ndjson", "list",
        "cnf", "desktop", "service", "socket", "timer", "rules", "cmake",
        "rst", "adoc", "patch", "diff",
    )

    private val TEXT_NAMES = setOf(
        "readme", "license", "dockerfile", "makefile", ".gitignore", ".editorconfig", ".env",
    )

    private val PREVIEW_EXT = setOf("md", "markdown", "html", "htm")

    private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "gif", "bmp", "webp", "svg")

    /**
     * Images the platform decoder only learned about in a later Android release:
     * HEIF from Android 9 (API 28), AVIF from Android 12 (API 31).
     *
     * ★ Below that version the framework cannot decode the format **at all**, so the
     * file must not be treated as an image there: the built-in viewer would only
     * show "load failed", while the system resolver can still hand it to an app
     * that does understand it (the gallery, the browser). So the type table is
     * version-aware instead of listing every format unconditionally.
     */
    private val LATE_IMAGE_EXT = mapOf(
        "heic" to 28,
        "heif" to 28,
        "avif" to 31,
    )
    private val VIDEO_EXT = setOf("mp4", "mkv", "webm", "3gp", "m4v", "mov", "avi", "ts", "m2ts", "flv")
    private val AUDIO_EXT = setOf("mp3", "aac", "m4a", "flac", "ogg", "opus", "wav", "wma", "mid")
    private val DOC_EXT = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
        "odt", "ods", "odp", "rtf", "epub", "mobi",
    )
    /** Multi-apk bundles; see [isApkBundle]. */
    private val BUNDLE_EXT = setOf("xapk", "apks", "apkm")

    private val ARCHIVE_EXT = setOf(
        "zip", "jar", "7z", "rar", "tar", "gz", "bz2", "xz", "zst",
        "tgz", "txz", "tbz", "tbz2",
    )

    fun isText(file: XFile): Boolean = !file.isDir &&
        (file.extension in TEXT_EXT || file.name.lowercase() in TEXT_NAMES)

    /** [XFile.extension], or for an extensionless file whatever [FileSniff] already found in its head. */
    fun typeExt(file: XFile): String = file.extension.ifEmpty { FileSniff.cached(file).orEmpty() }

    /** markdown/html: openable via [com.twig.app.ui.TextViewerActivity] preview mode (WebView render). */
    fun isPreviewable(file: XFile): Boolean = !file.isDir && file.extension in PREVIEW_EXT

    fun isImage(file: XFile): Boolean = !file.isDir && isImageExt(file.extension)

    /** Whether [ext] names an image the running platform can decode. */
    private fun isImageExt(ext: String): Boolean =
        ext in IMAGE_EXT || (LATE_IMAGE_EXT[ext]?.let { Build.VERSION.SDK_INT >= it } == true)

    fun isVideo(file: XFile): Boolean = !file.isDir && file.extension in VIDEO_EXT

    fun isAudio(file: XFile): Boolean = !file.isDir && file.extension in AUDIO_EXT

    fun isDoc(file: XFile): Boolean = !file.isDir && file.extension in DOC_EXT

    /**
     * Openable by the built-in [com.twig.app.ui.PdfViewerActivity] — **every** source is
     * (★ 2026-09-09; it used to be `file`/SAF/`share` only).
     *
     * PdfRenderer has no streaming interface and needs a seekable fd, which is why this was
     * once restricted to the sources that can hand one back; a PDF on SMB or inside a zip was
     * sent to an external app instead. That turned out to be the worse half of the trade: the
     * external app gets the very same bytes through [StreamProvider], so it hit the same wall
     * — except a third-party reader seeking around a compressed archive entry has no
     * materialize fallback, and just never opens (see docs/lessons/archives.md). Meanwhile the
     * user had to pick an app for a file type we render ourselves.
     * [com.twig.app.ui.PdfDoc.OpenSession] now covers the gap for every source: a seekable fd when one
     * exists (local, SAF, another app's provider, or our own proxy fd for SMB/WebDAV-class
     * sources with real positional reads), and one bounded copy to the cache when it doesn't.
     *
     * ★ This is deliberately *not* the same rule [com.twig.app.ui.Thumbs] uses for PDF
     * thumbnails, which stays local-only: a thumbnail is speculative work the user never asked
     * for, so downloading a whole document to draw one is a bad trade — opening one they just
     * tapped is not.
     */
    fun canViewPdf(file: XFile): Boolean = !file.isDir && file.extension == "pdf"

    fun isApk(file: XFile): Boolean = !file.isDir && file.extension == "apk"

    /**
     * The three ways one app's base.apk + split apks get shipped as a single zip:
     * `.xapk` (APKPure, and what [com.twig.app.XapkPack] writes when a split app is
     * copied out of the "Apps" tree), `.apks` (bundletool / SAI) and `.apkm`
     * (APKMirror). They differ in metadata and in where the apks sit inside the zip,
     * which is exactly what [com.twig.app.ui.ApkBundleInstall] does not care about:
     * it installs whatever `.apk` entries it finds. Handling them apart would only
     * mean three names for one code path.
     *
     * They cannot go to the system installer at all — an `ACTION_VIEW` intent takes
     * one apk, never a set.
     */
    fun isApkBundle(file: XFile): Boolean = !file.isDir && file.extension in BUNDLE_EXT

    /**
     * Types a tap installs rather than expands. They are all zips, so the tree would
     * happily mount them; it deliberately doesn't (see `PaneViewModel.expandableArchive`),
     * and "Open as archive" in the long-press menu is the way in for anyone who wants
     * the contents.
     */
    fun isInstallable(file: XFile): Boolean = isApk(file) || isApkBundle(file)

    /** m3u/m3u8 playlist files (opened with the music player). */
    fun isPlaylist(file: XFile): Boolean = !file.isDir && file.extension in setOf("m3u", "m3u8")

    fun isArchive(file: XFile): Boolean = !file.isDir && file.extension in ARCHIVE_EXT

    /**
     * Returns a directly readable local file, copying into cache when necessary.
     * Restricted local paths (e.g. Android/data via Shizuku) also need a copy:
     * platform decoders cannot use the filesystem's privileged stream fallback.
     * Blocking IO; call from a worker thread.
     */
    fun materialize(context: Context, file: XFile): File {
        if (directlyReadable(file)) return File(file.path)
        val dir = CacheDirs.dir(context, CacheDirs.OPEN)
        // Prefix the filename with a hash of source + path. Using just file.name
        // would let same-named files in different directories (the ever-present
        // cover.jpg) overwrite each other, so opening A shows B's content.
        val key = Integer.toHexString("${file.scheme}:${file.path}:${file.size}:${file.lastModified}".hashCode())
        val out = File(dir, "${key}_${file.name}")
        // 1MB buffer (the 8KB default amplifies network round-trip latency into many
        // small reads — see CopyEngine).
        FsRegistry.of(file).openInput(file).use { input ->
            out.outputStream().use { input.copyTo(it, COPY_BUFFER_SIZE) }
        }
        CacheDirs.trim(dir, keep = out)
        return out
    }

    private const val COPY_BUFFER_SIZE = 1 shl 20

    /** Platform path APIs cannot use LocalFileSystem's root/Shizuku fallback. */
    fun directlyReadable(file: XFile): Boolean = file.scheme == "file" && File(file.path).canRead()

    /**
     * Reads a stream into a byte array with a large buffer. ★ Do NOT use
     * `InputStream.readBytes(bufferSize)` — that deprecated overload only uses the
     * argument as the ByteArrayOutputStream initial capacity; the actual read() is
     * still 8KB, useless for network round-trip latency (stepped on this on
     * 2026-07-28). Use `copyTo(out, bufferSize)` — bufferSize actually controls
     * read() size here.
     */
    fun readAllBytes(input: java.io.InputStream, bufferSize: Int = COPY_BUFFER_SIZE): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        input.copyTo(out, bufferSize)
        return out.toByteArray()
    }

    /** Resolves MIME type from filename; returns *&#47;* if unknown. */
    fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        // Some devices' MimeTypeMap has no APK mapping; spell it out so the
        // installer is actually launched.
        if (ext == "apk") return "application/vnd.android.package-archive"
        // MimeTypeMap only learned the modern still-image formats in later releases
        // (AVIF in Android 12); without them the file would be shared and opened
        // as an unknown blob.
        when (ext) {
            "avif" -> return "image/avif"
            "heic" -> return "image/heic"
            "heif" -> return "image/heif"
        }
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    }

    internal fun knownOpenMimeOf(name: String): String? {
        if (name.endsWith(".dwg", ignoreCase = true)) return "application/dwg"
        val extension = name.substringAfterLast('.', "").lowercase()
        if (SqliteSession.recognizesExtension(extension)) {
            return SqliteSession.MIME_TYPE
        }
        return mimeOf(name).takeUnless { it == "*/*" }
    }

    internal fun archiveMime(extension: String): String = when (extension) {
        "zip", "xapk", "apks", "apkm", "apk" -> "application/zip"
        "rar" -> "application/vnd.rar"
        "7z" -> "application/x-7z-compressed"
        "tar" -> "application/x-tar"
        "jar" -> "application/java-archive"
        "gz", "tgz" -> "application/gzip"
        "xz", "txz" -> "application/x-xz"
        "bz2", "tbz", "tbz2" -> "application/x-bzip2"
        "zst" -> "application/zstd"
        else -> "application/x-archive"
    }

    internal fun openMimeOf(name: String): String = knownOpenMimeOf(name) ?: "application/octet-stream"

    private const val DIRECT_SHARE_LIMIT = 512L * 1024

    /** Share local files and small known-size sources directly; otherwise prepare the batch first. */
    fun share(context: Context, file: XFile) {
        share(context, listOf(file))
    }

    /** Multiple streams keep their individual URI grants, including across backends. */
    fun share(context: Context, files: List<XFile>) {
        require(files.isNotEmpty() && files.none { it.isDir })
        if (needsSharePreparation(files)) {
            com.twig.app.ui.share.ShareTransfers.start(context, files)
            return
        }
        sharePrepared(context, files)
    }

    internal fun needsSharePreparation(files: List<XFile>): Boolean =
        files.any { !directlyReadable(it) && (it.size <= 0 || it.size > DIRECT_SHARE_LIMIT) }

    /** Dispatch the granted URIs after applying the sharing preparation policy. */
    internal fun sharePrepared(context: Context, files: List<XFile>) {
        val uris = ArrayList(files.map { StreamProvider.uriFor(context, it) })
        val types = files.map { mimeOf(it.name) }.distinct()
        val majorTypes = types.map { it.substringBefore('/') }.distinct()
        val send = Intent(if (files.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            type = when {
                types.size == 1 -> types.single()
                majorTypes.size == 1 -> "${majorTypes.single()}/*"
                else -> "*/*"
            }
            if (files.size == 1) putExtra(Intent.EXTRA_STREAM, uris.single())
            else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            clipData = ClipData.newRawUri("", uris.first()).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, context.getString(R.string.action_share)))
    }

    /**
     * Build one hand-off policy for the resolver, pinned shortcuts and explicit apps.
     * Editing is limited to documents and text whose original local/SAF handle accepts writes.
     */
    internal fun externalIntent(context: Context, file: XFile, mime: String = openMimeOf(file.name)): Intent {
        var target = StreamProvider.uriFor(context, file)
        var edit = false
        if (isDoc(file) || isText(file)) {
            val document = when (file.scheme) {
                SafFileSystem.SCHEME -> file
                "file" -> runCatching { AndroidDataAccess.instance?.documentFor(file) }.getOrNull()
                else -> null
            }
            if (document != null && SafFileSystem(context).supportsEditing(document)) {
                target = Uri.parse(document.path)
                edit = true
            } else if (file.scheme == "file" && !file.isDir && directlyReadable(file) && File(file.path).canWrite()) {
                target = StreamProvider.uriForLocalEdit(context, file)
                edit = true
            }
        }
        target = StreamProvider.withOpenMime(context, target, mime)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(target, mime)
            clipData = ClipData.newRawUri(file.name, target)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (edit) addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    }

    /** VIEW keeps readers visible; writable documents also offer edit-only components. */
    fun openWith(context: Context, file: XFile, forceChooser: Boolean = false, mime: String? = null): Boolean {
        val intent = externalIntent(context, file, mime ?: openMimeOf(file.name))
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val target = if (forceChooser) {
            val editors = editOnlyViewers(context, intent)
            if (mime != null && editors.isEmpty() && viewers(context, intent).isEmpty()) return false
            Intent.createChooser(intent, context.getString(R.string.open_with_external)).apply {
                val editorIntents = editors.map {
                    Intent(intent).setAction(Intent.ACTION_EDIT).setComponent(componentOf(it))
                }
                if (editorIntents.isNotEmpty()) putExtra(Intent.EXTRA_INITIAL_INTENTS, editorIntents.toTypedArray())
                if (mime != null) {
                    putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(
                        ComponentName(context, com.twig.app.ui.ViewIntentActivity::class.java),
                    ))
                }
            }
        } else intent
        return try {
            context.startActivity(target)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    private fun viewers(context: Context, intent: Intent): List<ResolveInfo> =
        context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            .filter { it.activityInfo.packageName != context.packageName }

    internal fun componentOf(info: ResolveInfo): ComponentName =
        ComponentName(info.activityInfo.packageName, info.activityInfo.name)

    private fun canOfferEditors(intent: Intent): Boolean =
        intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0

    private fun editors(context: Context, intent: Intent): List<ResolveInfo> =
        if (canOfferEditors(intent)) viewers(context, Intent(intent).setAction(Intent.ACTION_EDIT)) else emptyList()

    private fun editOnlyViewers(context: Context, intent: Intent): List<ResolveInfo> {
        val editors = editors(context, intent)
        if (editors.isEmpty()) return emptyList()
        val viewComponents = viewers(context, intent).map(::componentOf).toSet()
        return editors.filter { componentOf(it) !in viewComponents }.distinctBy(::componentOf)
    }

    internal data class AppTarget(val component: ComponentName, val wildcard: Boolean)

    internal fun withWildcardMime(intent: Intent): Intent =
        Intent(intent).setDataAndType(intent.data, "*/*")

    internal fun defaultAppIntent(context: Context, file: XFile, wildcard: Boolean): Intent {
        val intent = externalIntent(context, file)
        return if (wildcard) withWildcardMime(intent) else intent
    }

    /** Readers first, followed by edit-only apps, with each component offered once. */
    internal fun resolveViewers(context: Context, intent: Intent): List<ResolveInfo> =
        (viewers(context, intent) + editors(context, intent)).distinctBy(::componentOf)

    internal fun resolveSystemViewer(context: Context, intent: Intent): ResolveInfo? {
        val resolved = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) ?: return null
        val component = componentOf(resolved)
        return resolved.takeIf { viewers(context, intent).any { componentOf(it) == component } }
    }

    internal fun launchDefaultApp(context: Context, intent: Intent, component: ComponentName): Boolean =
        launchComponent(context, intent, component, requireMatch = true)

    /** Pinned shortcuts can still try their explicit VIEW activity if its filter changed. */
    fun openWithComponent(context: Context, file: XFile, component: ComponentName, wildcard: Boolean = false): Boolean =
        launchComponent(context, defaultAppIntent(context, file, wildcard), component, requireMatch = false)

    private fun launchComponent(context: Context, intent: Intent, component: ComponentName, requireMatch: Boolean): Boolean {
        val target = Intent(intent).setComponent(component)
        if (component.packageName != context.packageName) target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if ((requireMatch || canOfferEditors(intent)) && viewers(context, intent).none { componentOf(it) == component }) {
            if (editors(context, intent).any { componentOf(it) == component }) {
                target.action = Intent.ACTION_EDIT
            } else if (requireMatch) {
                return false
            }
        }
        return try {
            context.startActivity(target)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (error: SecurityException) {
            if (!requireMatch) throw error
            false
        }
    }
}
