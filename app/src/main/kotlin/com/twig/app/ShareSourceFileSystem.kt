package com.twig.app

import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import com.twig.core.FileSystem
import com.twig.core.FsException
import com.twig.core.RandomSource
import com.twig.core.XFile
import java.io.InputStream
import java.io.OutputStream

/**
 * Wraps shared text or a `content://` URI handed to us by another app as an
 * [XFile]. Two entry points share it:
 *  - Share ("Copy to…", [ui.ShareTargetActivity]): handed to [com.twig.core.CopyEngine]
 *    to copy anywhere
 *  - Open ("Open with Twig", [ui.ViewIntentActivity]): handed to the appropriate
 *    viewer / archive mount
 *
 * No new copy/view logic — just one new source, following the project's
 * "new source = new FileSystem" architecture. Entries are always leaf files
 * (no directory support). Content can be replaced through the original URI when
 * Android grants write access and the provider supports it.
 */
class ShareSourceFileSystem(context: android.content.Context) : FileSystem {

    private val ctx = context.applicationContext
    private val resolver: ContentResolver = ctx.contentResolver
    private fun s(id: Int, vararg args: Any) = ctx.getString(id, *args)

    override val scheme: String = SCHEME
    override val displayName: String = "Share"

    /** [uri] stored in path; [name]/[size] come from OpenableColumns metadata queried by the caller. */
    fun wrap(uri: Uri, name: String, size: Long): XFile =
        XFile(SCHEME, uri.toString(), isDir = false, size = size, displayName = name, canWrite = false)

    /** Self-contained source: retries and background copies need no Activity or temporary file. */
    fun wrapText(text: String, name: String): XFile {
        val bytes = text.toByteArray(Charsets.UTF_8)
        return XFile(SCHEME, TEXT_PREFIX + Base64.encodeToString(bytes, Base64.NO_WRAP),
            isDir = false, size = bytes.size.toLong(), displayName = name, canWrite = false)
    }

    /** Queries OpenableColumns itself to wrap an entry; if the query misses, name
     * falls back to the URI's last segment and size to the fd's length. */
    fun wrap(uri: Uri): XFile {
        var name: String? = null
        var size = -1L
        var modified = 0L
        var canWrite = hasWriteGrant(uri)
        runCatching {
            resolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                    val mi = c.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
                    if (mi >= 0 && !c.isNull(mi)) modified = c.getLong(mi)
                    val flags = c.getColumnIndex(Document.COLUMN_FLAGS)
                    if (flags >= 0) canWrite = canWrite && (c.getInt(flags) and Document.FLAG_SUPPORTS_WRITE != 0)
                }
            }
        }
        if (size < 0 || (canWrite && modified == 0L)) runCatching {
            resolver.openFileDescriptor(uri, "r")?.use { descriptor ->
                if (size < 0) size = descriptor.statSize
                if (canWrite && modified == 0L) {
                    val stat = Os.fstat(descriptor.fileDescriptor)
                    if (OsConstants.S_ISREG(stat.st_mode)) {
                        modified = stat.st_mtime * 1000
                        if (Build.VERSION.SDK_INT >= 27) modified += stat.st_mtim.tv_nsec / 1_000_000
                    }
                }
            }
        }
        return wrap(uri, name ?: uri.lastPathSegment?.substringAfterLast('/').orEmpty().ifEmpty { "file" }, size.coerceAtLeast(0))
            .copy(canWrite = canWrite, lastModified = modified)
    }

    override fun root(): XFile = throw FsException(s(R.string.err_share_no_root))
    override fun resolve(path: String): XFile = XFile(SCHEME, path, isDir = false, canWrite = false)
    // Shared items have no enumerable parent. Query the item itself, not list(parent).
    override fun stat(path: String): XFile =
        if (path.startsWith(TEXT_PREFIX)) {
            val size = Base64.decode(path.removePrefix(TEXT_PREFIX), Base64.DEFAULT).size.toLong()
            XFile(SCHEME, path, isDir = false, size = size, canWrite = false)
        } else wrap(Uri.parse(path))

    override fun list(dir: XFile): List<XFile> = emptyList()

    /** Top-level entry — no parent (the default implementation would slice path as a URI, meaningless for content://). */
    override fun parentOf(file: XFile): XFile? = null

    override fun openInput(file: XFile): InputStream =
        if (file.path.startsWith(TEXT_PREFIX)) Base64.decode(file.path.removePrefix(TEXT_PREFIX), Base64.DEFAULT).inputStream()
        else resolver.openInputStream(Uri.parse(file.path)) ?: throw FsException(s(R.string.err_read_failed, file.name))

    /**
     * Random-access read: most providers (MediaStore / DocumentsProvider /
     * FileProvider) can give a real fd, which supports pread — this is what
     * streaming archive parsing and video seek rely on, no need to materialize
     * the whole file into a cache. When no fd is available (pure pipe-style
     * providers) we fall back to the base class's "reopen and skip" implementation.
     */
    override fun openRandom(file: XFile): RandomSource {
        if (file.path.startsWith(TEXT_PREFIX)) return super.openRandom(file)
        val uri = Uri.parse(file.path)
        val pfd = runCatching { resolver.openFileDescriptor(uri, "r") }.getOrNull()
            ?: return super.openRandom(file)
        val fis = java.io.FileInputStream(pfd.fileDescriptor)
        return object : RandomSource {
            private val ch = fis.channel
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int =
                ch.read(java.nio.ByteBuffer.wrap(buffer, offset, length), position)
            override fun length(): Long = pfd.statSize.takeIf { it >= 0 } ?: file.size
            override fun close() {
                runCatching { fis.close() }
                runCatching { pfd.close() }
            }
        }
    }

    /** True random access when an fd is available (local disk); falls back to the base class reopen-and-skip when not — caller's responsibility. */
    override fun randomAccessEfficient(): Boolean = true

    internal fun hasWriteGrant(uri: Uri): Boolean = uri.scheme == ContentResolver.SCHEME_CONTENT &&
        ctx.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_WRITE_URI_PERMISSION) ==
        PackageManager.PERMISSION_GRANTED

    override fun openOutput(file: XFile, append: Boolean): OutputStream {
        if (append || !stat(file.path).canWrite) throw FsException(s(R.string.err_share_read_only))
        return resolver.openOutputStream(Uri.parse(file.path), "wt")
            ?: throw FsException(s(R.string.err_write_failed, file.name))
    }

    override fun mkdir(parent: XFile, name: String): XFile = throw FsException(s(R.string.err_share_read_only))
    override fun delete(file: XFile) = throw FsException(s(R.string.err_share_read_only))
    override fun rename(file: XFile, newName: String): XFile = throw FsException(s(R.string.err_share_read_only))
    override fun exists(file: XFile): Boolean = true

    companion object {
        const val SCHEME = "share"
        private const val TEXT_PREFIX = "data:text/plain;charset=utf-8;base64,"
    }
}
