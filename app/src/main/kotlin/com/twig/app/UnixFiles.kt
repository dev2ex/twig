package com.twig.app

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import com.twig.core.UnixMetadata
import com.twig.core.TransferAttributes
import com.twig.core.MetadataResult

/** Android syscall hooks for the JVM local filesystem. No shell or xattr reads during listings. */
internal object UnixFiles {
    // All bits set is the sentinel for leaving a UID or GID unchanged.
    const val MAX_OWNERSHIP_ID = 0xFFFFFFFEL

    fun stat(path: String): UnixMetadata? = try {
        metadata(Os.lstat(path))
    } catch (_: ErrnoException) { null }

    // StructTimespec became public on API 27. Older versions still use File.lastModified.
    private fun modified(st: StructStat): Long =
        if (Build.VERSION.SDK_INT >= 27) st.st_mtim.tv_sec * 1000L + st.st_mtim.tv_nsec / 1_000_000L
        else st.st_mtime * 1000L

    @androidx.annotation.RequiresApi(26)
    fun openExclusiveOutput(file: java.io.File): java.io.OutputStream? = try {
        java.nio.file.Files.newOutputStream(file.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW,
            java.nio.file.StandardOpenOption.WRITE)
    } catch (_: java.nio.file.AccessDeniedException) {
        // The ordinary staged writer can still use the configured privileged fallback.
        null
    } catch (_: java.nio.file.NoSuchFileException) {
        // Android can hide another app's data directory from the app process.
        // The staged writer rechecks the directory with privileged access.
        null
    }

    fun hasReadWriteAccess(path: String): Boolean = try {
        Os.access(path, OsConstants.R_OK or OsConstants.W_OK)
    } catch (_: ErrnoException) { false }

    fun isReadOnlyMount(path: String): Boolean = try {
        Os.statvfs(path).f_flag and OsConstants.ST_RDONLY.toLong() != 0L
    } catch (_: ErrnoException) {
        // An elevated backend may still reach a path the app cannot inspect.
        false
    }

    fun metadata(st: StructStat) = UnixMetadata(
        st.st_mode, st.st_uid.toLong() and 0xFFFFFFFFL, st.st_gid.toLong() and 0xFFFFFFFFL,
        st.st_size, modified(st), st.st_atime * 1000L, st.st_ctime * 1000L,
    )

    fun apply(path: String, attributes: TransferAttributes): MetadataResult {
        val current = stat(path) ?: return MetadataResult(false)
        var complete = true
        var ownerChanged = false
        if ((attributes.uid != null && attributes.uid != current.uid) || (attributes.gid != null && attributes.gid != current.gid)) {
            try { Os.lchown(path, attributes.uid?.toInt() ?: -1, attributes.gid?.toInt() ?: -1); ownerChanged = true }
            catch (_: ErrnoException) { complete = false }
        }
        // chown may clear special bits, so permissions are restored afterwards.
        val mode = attributes.mode?.and(0xFFF)
        if (!current.isSymbolicLink && mode != null && (ownerChanged || current.mode and 0xFFF != mode)) {
            try { Os.chmod(path, mode) }
            catch (_: ErrnoException) { complete = false }
        }
        val modified = attributes.modified?.takeUnless { current.isSymbolicLink }?.let { java.io.File(path).setLastModified(it) } ?: false
        if (attributes.modified != null && !current.isSymbolicLink && !modified) complete = false
        return MetadataResult(complete, modified, if (modified) java.io.File(path).lastModified() else null)
    }

    fun symlink(path: String, target: String): Boolean = try {
        Os.symlink(target, path)
        true
    } catch (_: ErrnoException) { false }

    /** Properties only. getxattr follows links; ls -dZ reports the link's own context instead. */
    fun context(path: String): String? {
        val st = try { Os.lstat(path) } catch (_: ErrnoException) { return null }
        if (Build.VERSION.SDK_INT >= 26 && !OsConstants.S_ISLNK(st.st_mode)) {
            try {
                val value = Os.getxattr(path, "security.selinux").toString(Charsets.UTF_8).trimEnd('\u0000')
                if (value.isNotBlank()) return value
            } catch (_: ErrnoException) { /* Older systems and denied xattrs can still support ls -Z. */ }
        }
        return runCatching {
            val process = ProcessBuilder("/system/bin/ls", "-Zd", "--", path).redirectErrorStream(true).start()
            try {
                val output = process.inputStream.bufferedReader().use { it.readText() }
                if (process.waitFor() == 0) com.twig.fs.local.priv.PrivilegedFs.parseContext(output) else null
            } finally { process.destroy() }
        }.getOrNull()
    }
}
