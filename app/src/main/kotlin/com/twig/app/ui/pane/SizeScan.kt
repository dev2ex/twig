package com.twig.app.ui.pane

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.core.TreeObservation
import com.twig.core.TreeWalkResult
import com.twig.fs.local.LocalFileSystem
import java.io.File

/** Size scans need type and byte count, but neither permissions nor name sorting. */
internal fun listForSize(dir: XFile): List<XFile> {
    val fs = FsRegistry.of(dir)
    if (fs !is LocalFileSystem) return fs.list(dir)
    return fs.listForSize(dir, ::localSizeEntry)
}

internal fun walkLocalForSize(
    dir: XFile,
    maxDepth: Int,
    stopped: () -> Boolean,
    observation: TreeObservation? = null,
    excludedPaths: Set<String> = emptySet(),
    policy: com.twig.fs.local.LocalScanPolicy? = null,
    onDirectory: ((String) -> Unit)? = null,
    visit: (parent: XFile, file: XFile) -> Unit,
): TreeWalkResult = (FsRegistry.of(dir) as LocalFileSystem).walk(
    dir, maxDepth, ::localSizeEntry, stopped, observation, followLinks = false, excludedPaths = excludedPaths,
    policy = policy, onDirectory = onDirectory, visit = visit,
)

internal fun localSizeEntry(file: File): XFile = try {
    // Use the target type and metadata for link entries, as ordinary search does.
    // All recursive consumers still treat descendant links as leaves.
    val stat = Os.lstat(file.path)
    val link = OsConstants.S_ISLNK(stat.st_mode)
    val isDir = if (link) file.isDirectory else OsConstants.S_ISDIR(stat.st_mode)
    val mtime = if (link || Build.VERSION.SDK_INT < 27) file.lastModified()
        else stat.st_mtim.tv_sec * 1000 + stat.st_mtim.tv_nsec / 1_000_000
    XFile(LocalFileSystem.SCHEME, file.absolutePath, isDir,
        size = if (isDir) 0 else if (link) file.length() else stat.st_size,
        lastModified = mtime, isSymbolicLink = link, unixMode = stat.st_mode)
} catch (_: ErrnoException) {
    // A file can disappear or become inaccessible between readdir and stat.
    // Preserve its name/type but keep failed metadata explicitly unknown.
    val link = runCatching {
        val parent = file.parentFile
        parent != null && File(parent.canonicalFile, file.name).let { it.canonicalFile != it.absoluteFile }
    }.getOrDefault(false)
    val isDir = file.isDirectory
    XFile(LocalFileSystem.SCHEME, file.absolutePath, isDir, size = -1L, lastModified = -1L,
        isSymbolicLink = link)
}

/** Fetch permissions only for the entry whose action menu is being opened. */
internal fun sizeScanActionFile(file: XFile): XFile {
    val fs = FsRegistry.of(file)
    return if (fs is LocalFileSystem) {
        fs.stat(file.path) ?: file.copy(canRead = false, canWrite = false, accessProbe = null)
    } else file
}

/** Logical regular-file totals exclude links and special-file contents. */
internal fun XFile.isScanRegularFile(): Boolean = !isDir && !isSymbolicLink &&
    (unixMode?.let { it and 0xF000 == 0x8000 } ?: true)
