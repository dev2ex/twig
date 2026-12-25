package com.twig.app.ui.pane

import android.app.Application
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.ui.pane.PaneViewModel.Companion.fileKey
import com.twig.core.FsException
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.fs.archive.ArchiveFileSystem
import com.twig.fs.archive.ArchivePasswordException
import com.twig.fs.archive.Archives
import java.util.concurrent.ConcurrentHashMap
import com.twig.app.ui.LanguagePref

internal class PaneArchive(
    private val app: Application,
    private val abandoned: Set<String>,
) {
    private fun str(id: Int, vararg args: Any) = LanguagePref.appContext(app).getString(id, *args)
    private val forcedArchiveSchemes = ConcurrentHashMap<String, String>()
    /** Row keys the user already said "yes, download it" to (see [PaneViewModel.State.confirmMaterialize]) — don't ask again for the same row this session. */
    private val confirmedMaterialize = HashSet<String>()

    fun hasOverride(file: XFile) = forcedArchiveSchemes.containsKey(fileKey(file))

    fun setOverride(file: XFile, scheme: String?) {
        if (scheme == null) forcedArchiveSchemes.remove(fileKey(file))
        else forcedArchiveSchemes[fileKey(file)] = scheme
    }

    fun confirmed(key: String) = key in confirmedMaterialize
    fun confirm(key: String) { confirmedMaterialize.add(key) }

    fun checkPassword(file: XFile, password: String): Boolean {
        val (afs, archive) = archiveTarget(file)
        afs.rootOf(archive) // Register the host by mounting first so remote archives can be read.
        if (!afs.checkPassword(archive.path, password)) return false
        afs.setPassword(archive.path, password)
        return true
    }

    fun savePassword(file: XFile, password: String) {
        Prefs.setArchivePassword(app, archivePwKey(file), password)
    }

    /**
     * Unlock an encrypted archive before mounting. Already unlocked? Pass through. A
     * saved password exists? Use it. Otherwise (or saved one is wrong) throw
     * [ArchivePasswordException] for the UI to prompt. **IO thread** (reads the archive header).
     *
     * [original] is the file the user tapped; [archive] may be a materialized local
     * copy of it — the password is keyed by [original], so an encrypted archive on SMB
     * still works after the cache filename changes.
     */
    fun unlockIfEncrypted(afs: ArchiveFileSystem, archive: XFile, original: XFile) {
        val path = archive.path
        if (afs.hasPassword(path) || !afs.needsPassword(path)) return
        val key = archivePwKey(original)
        val saved = Prefs.archivePassword(app, key) ?: throw ArchivePasswordException(path)
        if (!afs.checkPassword(path, saved)) {
            // The saved password no longer works (archive was re-encrypted) — clear it so we don't keep retrying.
            Prefs.setArchivePassword(app, key, null)
            throw ArchivePasswordException(path, wrong = true)
        }
        afs.setPassword(path, saved)
    }

    /** Password storage key: use the **file the user tapped** (not the cache copy's path), so changing device cache doesn't break it. */
    private fun archivePwKey(file: XFile): String = "${file.scheme}:${file.path}"

    fun archiveSchemeFor(file: XFile): String? =
        if (file.isDir) null else forcedArchiveSchemes[fileKey(file)] ?: Archives.schemeFor(file)

    /**
     * Archive file → (matching ArchiveFileSystem, the XFile that actually gets mounted).
     * Materialization rules match the pane listing exactly — extracted because both places need them. IO thread.
     */
    fun archiveTarget(file: XFile, rowKey: String? = null): Pair<ArchiveFileSystem, XFile> {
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

    /** Threshold above (or at unknown size) which expanding a row that needs [localArchive] first asks for confirmation instead of silently downloading/decompressing — see [PaneViewModel.State.confirmMaterialize]. */
    val materializeConfirmBytes = 200L * 1024 * 1024

    /**
     * Whether tapping [file] (tree row [rowKey]) should show the "this needs downloading,
     * continue?" dialog instead of expanding straight away: it must actually need
     * [localArchive] at all, not already be cached locally (a cache hit expands
     * instantly — nothing to warn about), not already have been confirmed once this
     * session, and be large enough — or of unknown size, which [localArchive]'s own
     * "size 0 means unknown, not empty" handling means we genuinely can't rule out being
     * huge — to be worth asking about. Cheap, no IO (a single cache-directory file stat).
     */
    fun materializeConfirmNeeded(file: XFile, rowKey: String): XFile? {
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
        val dir = com.twig.app.CacheDirs.dir(app, com.twig.app.CacheDirs.ARCHIVES)
        val key = Integer.toHexString(
            "${file.scheme}:${file.path}:${file.size}:${file.lastModified}".hashCode(),
        )
        return java.io.File(dir, "${key}_${file.name}")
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
        val dir = com.twig.app.CacheDirs.dir(app, com.twig.app.CacheDirs.ARCHIVES)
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
}
