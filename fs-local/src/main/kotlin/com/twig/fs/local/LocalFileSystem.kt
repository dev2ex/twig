package com.twig.fs.local

import com.twig.core.CopyListingSource
import com.twig.core.DirectNewFileWrite
import com.twig.core.FileSystem
import com.twig.core.FsRegistry
import com.twig.core.FsException
import com.twig.core.NameConflictException
import com.twig.core.XFile
import com.twig.core.UnixMetadata
import com.twig.core.UnixMetadataSource
import com.twig.core.UnixMetadataWrite
import com.twig.core.TransferAttributes
import com.twig.core.MetadataResult
import com.twig.core.RandomSource
import com.twig.core.TreeObservation
import com.twig.core.ListingState
import com.twig.core.TreeWalkResult
import com.twig.fs.local.priv.PrivilegedFs
import com.twig.fs.local.priv.PrivilegedShell
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID


/**
 * Local storage file system, based on java.io.File.
 *
 * Android can supply a document-access route for explicitly authorized folders.
 * Routed listings and creations may return entries belonging to that provider.
 *
 * @param rootDir the root directory this file system exposes (defaults to external storage root).
 */
class LocalFileSystem(
    private val rootDir: File = File("/"),
    override val displayName: String = "Local storage",
    private val readLink: (String) -> String? = { symbolicLinkTarget?.invoke(it) },
    private val readUnix: (String) -> UnixMetadata? = { unixMetadataReader?.invoke(it) },
    private val writeMetadata: (String, TransferAttributes) -> MetadataResult? = { path, attributes -> unixMetadataWriter?.invoke(path, attributes) },
    private val writeLink: (String, String) -> Boolean = { path, target -> symbolicLinkWriter?.invoke(path, target) ?: false },
    private val readContext: (String) -> String? = { selinuxContextReader?.invoke(it) },
    private val unixModifiedHasMillis: Boolean = false,
    private val hasReadWriteAccess: (String) -> Boolean = { false },
    private val openExclusiveOutput: ((File) -> OutputStream?)? = null,
) : FileSystem, com.twig.core.ResumableWrite, UnixMetadataSource, UnixMetadataWrite, CopyListingSource, DirectNewFileWrite {

    override val scheme: String = SCHEME
    override val ownershipDomain = "local"

    override fun root(): XFile = toXFile(rootDir)

    /** The privileged fallback for this call: [elevation], unless the current thread opted out ([withoutElevation]). */
    private val fallback: PrivilegedFs?
        get() = if (noElevation.get() == true) null else elevation

    override fun resolve(path: String): XFile {
        documents(path)?.let { return it.resolve(path) }
        val f = File(path)
        if (!f.exists() && readLink(path) == null) {
            if (maybeHidden(f)) fallback?.stat(path)?.let { return it }
            throw FsException("No such path: $path")
        }
        return toXFile(f)
    }

    /** A real stat, with the privileged fallback for paths we cannot see ourselves. */
    override fun stat(path: String): XFile? {
        documents(path)?.let { return it.stat(path) }
        val f = File(path)
        if (f.exists() || readLink(path) != null) return toXFile(f)
        return if (maybeHidden(f)) fallback?.stat(path) else null
    }

    override fun list(dir: XFile): List<XFile> = readChildren(dir, order = true, readEntry = ::toXFile)

    /** Native children retain metadata for sorting; access is queried when the pane needs it. */
    fun listForBrowsing(dir: XFile): List<XFile> = readChildren(dir, order = true) { toXFile(it, deferAccess = true) }

    override fun listForCopy(directory: XFile): List<XFile> = listForBrowsing(directory)

    override fun listForCopyPlan(directory: XFile): List<XFile> = readChildren(directory) { file ->
        val path = file.absolutePath
        val unix = readUnix(path)
        if (unix != null && !unix.isSymbolicLink) {
            val isDir = unix.isDirectory
            XFile(scheme, path, isDir, size = if (isDir) 0 else unix.size)
        } else {
            val isDir = file.isDirectory
            val link = unix?.isSymbolicLink ?: (readLink(path) != null)
            XFile(scheme, path, isDir, size = if (isDir) 0 else file.length(), isSymbolicLink = link)
        }
    }

    private fun readChildren(dir: XFile, order: Boolean = false, readEntry: (File) -> XFile): List<XFile> {
        documents(dir)?.let { return it.list(dir) }
        val f = File(dir.path)
        // An inaccessible native directory may still be listable through elevation.
        val entries = if (!f.isDirectory) {
            elevated(dir.path) ?: throw FsException("Not a directory: ${dir.path}")
        } else {
            val children = f.listFiles()
            children?.map { documents(it.path)?.stat(it.path) ?: readEntry(it) }
                ?: elevated(dir.path) ?: throw FsException("Cannot read directory (permission?): ${dir.path}")
        }
        return if (order) sorted(entries) else entries
    }

    /**
     * Unsorted listing for recursive size scans. The Android caller supplies a
     * single stat(2) reader instead of querying type, length, time and permissions
     * separately for every entry. Keep elevation here so thread-local opt-out and
     * unreadable-directory fallback behave exactly like ordinary listings.
     * Entries omit permissions and are only suitable for scan results, not access checks.
     */
    fun listForSize(dir: XFile, readEntry: (File) -> XFile): List<XFile> {
        documents(dir)?.let { return it.list(dir) }
        val children = File(dir.path).listFiles()
            ?: return elevated(dir.path)
                ?: throw FsException("Cannot read directory (permission?): ${dir.path}")
        return children.map(readEntry)
    }

    /**
     * Visits descendants with their listing parent, without sorting. Provider children
     * may use opaque document URIs whose parent cannot be derived from their path.
     * Unreadable native subtrees use one privileged scan. Optional observations
     * include empty/failed listings; the result reports depth/stop limits. Callers
     * indexing a scope pass followLinks=false (starting directory aliases still work).
     */
    fun walk(
        dir: XFile,
        maxDepth: Int,
        readEntry: (File) -> XFile = ::toXFile,
        stopped: () -> Boolean,
        observation: TreeObservation? = null,
        followLinks: Boolean = true,
        excludedPaths: Set<String> = emptySet(),
        policy: LocalScanPolicy? = null,
        onDirectory: ((String) -> Unit)? = null,
        visit: (parent: XFile, file: XFile) -> Unit,
    ): TreeWalkResult {
        val pending = ArrayDeque<Pair<XFile, Int>>()
        pending.addLast(dir to 0)
        var limited = false
        var failed = false
        val snapshot = policy ?: scanPolicy(dir)
        val pruned = snapshot.excludedPaths + excludedPaths
        val identities = snapshot.identities
        val seen = hashSetOf(identities.resolve(dir.path))
        while (pending.isNotEmpty()) {
            if (stopped()) return TreeWalkResult(true, failed)
            val (parent, depth) = pending.removeFirst()
            if (depth >= maxDepth) { limited = true; continue }
            onDirectory?.invoke(parent.path)
            val provider = documents(parent)
            val children = if (provider == null) File(parent.path).listFiles() else null
            if (provider == null && children == null) {
                val privileged = fallback
                if (privileged == null) {
                    observation?.listed(parent, ListingState.UNREADABLE)
                    failed = true
                } else {
                    var lastPath = parent.path
                    val result = privileged.walk(File(parent.path).absolutePath, maxDepth - depth, stopped,
                        observation = observation, followLinks = followLinks, excludedPaths = pruned, policy = snapshot) { file ->
                        val path = file.parentPath
                        if (onDirectory != null && path != lastPath) {
                            lastPath = path
                            onDirectory(path)
                        }
                        visit(XFile(scheme, path, true), file)
                    }
                    limited = limited || result.limited
                    failed = failed || result.failedListings
                }
                continue
            }
            val entries = try {
                provider?.list(parent) ?: children!!.asSequence().map(readEntry).asIterable()
            } catch (e: java.util.concurrent.CancellationException) {
                throw e
            } catch (_: Exception) {
                observation?.listed(parent, ListingState.UNREADABLE)
                failed = true
                continue
            }
            val iterator = entries.iterator()
            while (iterator.hasNext()) {
                if (stopped()) {
                    observation?.listed(parent, ListingState.PARTIAL)
                    return TreeWalkResult(true, failed)
                }
                val file = iterator.next()
                observation?.entry(parent, file)
                visit(parent, file)
                if (file.isDir && (followLinks || !file.isSymbolicLink)) {
                    if (file.path in pruned) observation?.listed(file, ListingState.UNREADABLE)
                    else if (depth + 1 >= maxDepth) limited = true
                    else if (seen.add(identities.resolve(file.path))) pending.addLast(file to (depth + 1))
                }
            }
            observation?.listed(parent, ListingState.COMPLETE)
        }
        return TreeWalkResult(limited, failed)
    }

    /** Batch only the next directory frontier; rules can prune children before the next request. */
    fun scanListings(directories: List<XFile>, stopped: () -> Boolean,
        readEntry: (File) -> XFile = ::toXFile,
        onDirectory: ((String) -> Unit)? = null,
    ): Map<String, ScanDirectoryListing> {
        val result = LinkedHashMap<String, ScanDirectoryListing>()
        val elevated = ArrayList<String>()
        for (directory in directories) {
            if (stopped()) throw java.util.concurrent.CancellationException()
            onDirectory?.invoke(directory.path)
            val provider = documents(directory)
            try {
                if (provider != null) result[directory.path] = ScanDirectoryListing(provider.list(directory))
                else {
                    val children = File(directory.path).listFiles()
                    if (children == null) elevated += directory.path
                    else result[directory.path] = ScanDirectoryListing(children.map(readEntry))
                }
            } catch (e: Exception) {
                if (e is java.util.concurrent.CancellationException) throw e
                result[directory.path] = ScanDirectoryListing(emptyList(), ListingState.UNREADABLE)
            }
        }
        val privileged = fallback
        if (privileged != null && elevated.isNotEmpty()) {
            val batch = ArrayList<String>()
            fun readBatch() {
                onDirectory?.invoke(batch.first())
                result.putAll(privileged.scanListings(batch, stopped))
            }
            var bytes = 0
            for (path in elevated) {
                val length = path.toByteArray(Charsets.UTF_8).size + 8
                if (batch.isNotEmpty() && (batch.size >= 128 || bytes + length > 24000)) {
                    readBatch()
                    batch.clear()
                    bytes = 0
                }
                batch += path; bytes += length
            }
            if (batch.isNotEmpty()) readBatch()
        }
        else elevated.forEach { result[it] = ScanDirectoryListing(emptyList(), ListingState.UNREADABLE) }
        return result
    }

    /** Shared by fresh traversal and completed-child reuse decisions. */
    fun scanExclusions(root: XFile): Set<String> = scanPolicy(root).excludedPaths

    fun scanPolicy(root: XFile): LocalScanPolicy {
        fallback?.let { return it.scanPolicy(root.path) }
        val lines = runCatching { File("/proc/self/mountinfo").readLines() }.getOrDefault(emptyList())
        val identities = DirectoryIdentity.fromMountInfo(lines)
        fun readable(paths: Set<String>) = paths.filterTo(HashSet()) { File(it).let { file -> file.canRead() && file.canExecute() } }
        return LocalScanPolicy(identities, systemScanSkips(root.path, ::readable) { lines } + identities.exclusions(root.path, ::readable) +
            identities.storageExclusions(root.path))
    }

    fun directoryIdentity(): DirectoryIdentity = fallback?.directoryIdentity() ?: runCatching {
        DirectoryIdentity.fromMountInfo(File("/proc/self/mountinfo").readLines())
    }.getOrDefault(DirectoryIdentity.EMPTY)

    /** Directories first, then by name case-insensitively — the conventional file manager sort. */
    private fun sorted(items: List<XFile>): List<XFile> = items
        .sortedWith(compareByDescending<XFile> { it.isDir }.thenBy { it.name.lowercase() })

    private fun elevated(path: String): List<XFile>? = fallback?.list(path)

    private fun documents(path: String): FileSystem? = documentAccess?.invoke(path)
    private fun documents(file: XFile): FileSystem? =
        if (file.scheme == scheme) documents(file.path) else FsRegistry.of(file)

    override fun openInput(file: XFile): InputStream =
        documents(file)?.openInput(file) ?: runCatching { File(file.path).inputStream() }.getOrElse { e ->
            fallback?.openInput(file.path) ?: throw e
        }

    override fun randomAccessEfficient(): Boolean = true

    override fun openRandom(file: XFile): RandomSource {
        documents(file)?.let { return it.openRandom(file) }
        val raf = try {
            java.io.RandomAccessFile(file.path, "r")
        } catch (e: IOException) {
            return fallback?.openRandom(file.path) ?: throw e
        }
        return object : RandomSource {
            @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                raf.seek(position)
                return raf.read(buffer, offset, length)
            }
            override fun length(): Long = raf.length()
            override fun close() = raf.close()
        }
    }

    /**
     * The notification moment for a write is **stream close**, not open — the
     * media library needs the file as it is after writing (at open the length is
     * still 0, and MediaStore would index an invalid record).
     * `FilterOutputStream.write(ByteArray,Int,Int)` forwards byte by byte by
     * default and must be overridden, otherwise every copy degrades to one
     * syscall per byte.
     */
    override fun canResumeWrites(directory: XFile): Boolean =
        directory.scheme == scheme && documents(directory) == null

    override fun supportsDirectWriteLookup(directory: XFile): Boolean = canResumeWrites(directory)

    override fun findWriteEntries(directory: XFile, names: Set<String>): List<XFile> {
        documents(directory)?.let { fs -> return fs.list(directory).filter { it.name in names } }
        val parent = File(directory.path)
        // A failed inspection is unknown, not a missing child. Keep the elevated
        // listing fallback and its errors for directories Java cannot inspect.
        if (!parent.isDirectory || !parent.canRead()) return list(directory).filter { it.name in names }
        return names.mapNotNull { name ->
            val child = File(parent, name)
            if (child.exists() || readLink(child.path) != null) toXFile(child, deferAccess = true) else null
        }
    }

    override fun writeNewFile(directory: XFile, name: String, write: (OutputStream) -> Unit): XFile? {
        val open = openExclusiveOutput ?: return null
        if (!canResumeWrites(directory)) return null
        val target = File(directory.path, name)
        if (documents(target.path) != null) return null
        val output = open(target) ?: return null
        try {
            output.use(write)
        } catch (failure: Throwable) {
            if (!target.delete() && target.exists()) {
                failure.addSuppressed(IOException("Cannot remove incomplete file: ${target.path}"))
            }
            throw failure
        }
        changed?.invoke(target.absolutePath)
        return XFile(scheme, target.absolutePath, isDir = false)
    }

    override fun appendPartial(file: XFile): OutputStream = openOutput(file, true)

    override fun openOutput(file: XFile, append: Boolean): OutputStream {
        documents(file)?.let { return it.openOutput(file, append) }
        val f = File(file.path)
        f.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val out = runCatching { java.io.FileOutputStream(f, append) as OutputStream }.getOrElse { e ->
            val privFs = fallback ?: throw e
            // The unprivileged mkdirs above may also have been the thing that failed;
            // redo it with privileges before opening, or the write hits a missing parent.
            f.parent?.let { privFs.shell.exec("mkdir -p ${PrivilegedShell.quote(it)}") }
            privFs.openOutput(file.path, append)
        }
        val hook = changed ?: return out
        return object : java.io.FilterOutputStream(out) {
            private var done = false
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun close() {
                super.close()
                if (!done) { done = true; hook(f.absolutePath) }
            }
        }
    }

    override fun mkdir(parent: XFile, name: String): XFile {
        documents(parent)?.let { return it.mkdir(parent, name) }
        val dir = File(parent.path, name)
        if (!dir.exists() && !dir.mkdirs()) {
            if (fallback?.mkdir(dir.path) != true) {
                throw FsException("Could not create directory: ${dir.path}")
            }
            return XFile(SCHEME, dir.path, isDir = true)
        }
        return toXFile(dir)
    }

    override fun delete(file: XFile) {
        documents(file)?.let { it.delete(file); return }
        val f = File(file.path)
        if (!deleteRecursively(f) && fallback?.delete(file.path) != true) {
            throw FsException("Delete failed: ${file.path}")
        }
        changed?.invoke(f.absolutePath)
    }

    override fun rename(file: XFile, newName: String): XFile {
        documents(file)?.let { return it.rename(file, newName) }
        val src = File(file.path)
        val dst = File(src.parentFile, newName)
        // ★ POSIX rename(2) atomically replaces the existing target, and
        // File.renameTo maps straight to it — without the pre-check, renaming
        // a.txt to b.txt when b.txt already exists in the same directory
        // silently eats b.txt.
        if (dst.exists() || readLink(dst.path) != null) {
            if (src.name == newName || !src.name.equals(newName, ignoreCase = true) ||
                !renameCaseAlias(src, dst)
            ) throw NameConflictException(newName)
        } else if (!src.renameTo(dst)) {
            val privFs = fallback ?: throw FsException("Rename failed: ${file.path}")
            // dst.exists() above can be a false negative on a path we cannot stat,
            // so the privileged path re-checks before moving — never silently replace.
            if (privFs.exists(dst.path)) throw NameConflictException(newName)
            if (!privFs.rename(src.path, dst.path)) throw FsException("Rename failed: ${file.path}")
            changed?.invoke(src.absolutePath)
            changed?.invoke(dst.absolutePath)
            return XFile(SCHEME, dst.path, isDir = file.isDir)
        }
        changed?.invoke(src.absolutePath) // also report the old path: MediaStore needs to drop it
        changed?.invoke(dst.absolutePath)
        return toXFile(dst)
    }

    private fun renameCaseAlias(src: File, dst: File): Boolean {
        val parent = src.parentFile ?: return false
        // Check the actual directory entries. Two names can reference the same
        // inode even when both entries exist (hard links).
        fun matchingNames() = parent.list { _, name -> name.equals(src.name, ignoreCase = true) }?.toList()
        if (matchingNames() != listOf(src.name)) return false

        src.renameTo(dst)
        when (matchingNames()) {
            listOf(dst.name) -> return true
            listOf(src.name) -> Unit
            else -> throw FsException("Could not verify rename: ${dst.path}")
        }

        // Some filesystems treat a rename to the same entry as a no-op.
        val suffix = src.extension.takeIf { it.isNotEmpty() }?.let { ".$it" }.orEmpty()
        val temporary = File(parent, "twig-${UUID.randomUUID()}$suffix")
        if (temporary.exists() || readLink(temporary.path) != null || !src.renameTo(temporary)) {
            throw FsException("Rename failed: ${src.path}")
        }
        if (!dst.exists() && readLink(dst.path) == null && temporary.renameTo(dst)) return true

        if (!src.exists() && readLink(src.path) == null && temporary.renameTo(src)) {
            throw FsException("Rename failed: ${src.path}")
        }
        changed?.invoke(src.absolutePath)
        changed?.invoke(temporary.absolutePath)
        throw FsException("Could not restore ${src.path}. Entry remains at ${temporary.path}")
    }

    override fun exists(file: XFile): Boolean {
        documents(file)?.let { return it.exists(file) }
        val f = File(file.path)
        if (f.exists()) return true
        if (!maybeHidden(f)) return false
        return fallback?.exists(file.path) == true
    }

    /**
     * Could the answer "does not exist" actually be "just invisible"?
     *
     * `File.exists()` cannot distinguish ENOENT from EACCES, and [exists] is on
     * the hot path of a batch copy (each file asks once whether the destination
     * is there). Without this guard, copying a thousand files to `/sdcard`
     * wastes a thousand extra shell round trips — and the parents of those
     * paths are normally readable, so the answer there is trustworthy. Only
     * when the parent itself is unreadable is it worth elevating and asking
     * again. `canRead` is a single access(2); it doesn't fork a process.
     */
    private fun maybeHidden(f: File): Boolean {
        if (fallback == null) return false
        val parent = f.parentFile ?: return true
        return !parent.canRead()
    }

    fun supportsTimeEdit(file: XFile): Boolean = documents(file) == null && readLink(file.path) == null

    override fun setModifiedTime(file: XFile, time: Long): Boolean {
        documents(file)?.let { return it.setModifiedTime(file, time) }
        if (file.isSymbolicLink || readLink(file.path) != null) return false
        return File(file.path).setLastModified(time) || fallback?.setModifiedTime(file.path, time) == true
    }

    override fun applyMetadata(file: XFile, attributes: TransferAttributes): MetadataResult {
        documents(file)?.let { return com.twig.core.TransferMetadata.apply(it, file, attributes) }
        val direct = writeMetadata(file.path, attributes) ?: run {
            val link = file.isSymbolicLink || readLink(file.path) != null
            val time = attributes.modified?.takeUnless { link }?.let { File(file.path).setLastModified(it) } ?: false
            MetadataResult(attributes.mode == null && attributes.uid == null && attributes.gid == null &&
                (attributes.modified == null || link || time), time, if (time) File(file.path).lastModified() else null)
        }
        if (direct.complete) return direct
        val elevated = fallback?.applyMetadata(file.path, attributes) ?: return direct
        return MetadataResult(elevated.complete, direct.modified || elevated.modified, elevated.modifiedTime ?: direct.modifiedTime)
    }

    fun supportsPermissionEdit(file: XFile, ownedByApp: Boolean): Boolean =
        documents(file) == null && (ownedByApp || fallback != null)

    fun supportsOwnershipEdit(file: XFile): Boolean =
        documents(file) == null && fallback?.shell?.isRoot == true

    override fun createSymbolicLink(parent: XFile, name: String, target: String): XFile {
        if (documents(parent) != null) throw FsException("Document storage cannot create symbolic links")
        require(name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name)
        val path = super.createFile(parent, name).path
        val created = runCatching { writeLink(path, target) }.getOrDefault(false)
        if (!created && fallback?.createSymbolicLink(path, target) != true) throw FsException("Cannot create symbolic link: $name")
        changed?.invoke(path)
        return XFile(scheme, path, false, isSymbolicLink = true, linkTarget = target)
    }

    override fun createFile(parent: XFile, name: String): XFile =
        documents(parent)?.createFile(parent, name) ?: super.createFile(parent, name)

    override fun moveWithin(src: XFile, destDir: XFile, newName: String): Boolean {
        // Let CopyEngine stream across independently authorized trees; never try a direct rename.
        if (documents(src) != null || documents(destDir) != null) return false
        // Same-volume rename is the O(1) optimal move; cross-volume renameTo fails,
        // return false to fall back to the copy engine.
        val from = File(src.path)
        val to = File(destDir.path, newName)
        // Same as rename: renameTo silently replaces an existing target. CopyEngine
        // only calls this when there is no same-name conflict, but its check is
        // based on a directory listing snapshot — the destination dir may have been
        // mutated externally in the meantime — so as a final safety net we bail
        // back to "copy + delete source", where the full conflict prompt runs.
        if (to.exists() || readLink(to.path) != null) return false
        val ok = runCatching { from.renameTo(to) }.getOrDefault(false)
        if (ok) {
            changed?.invoke(from.absolutePath)
            changed?.invoke(to.absolutePath)
        }
        return ok
    }

    /**
     * Recursive delete. **Symlinks delete only the link itself, never into the
     * target** — both `File.isDirectory` and `listFiles()` follow symlinks, so
     * without this check, deleting a directory containing a "directory symlink
     * pointing elsewhere" would first wipe out everything at the link's
     * destination before removing the link itself. On Android this isn't a
     * theoretical concern: a local shell can create such links, and the system
     * is full of them already.
     */
    private fun deleteRecursively(f: File): Boolean {
        if (f.isDirectory && !isSymlink(f)) {
            f.listFiles()?.forEach { if (!deleteRecursively(it)) return false }
        }
        return f.delete()
    }

    /**
     * Whether the path is a symlink. **Canonicalise the parent directory first
     * before comparing**; you can't just do `f.canonicalFile != f.absoluteFile`
     * — that fires when *any* level of the path is a link, and on Android
     * `/sdcard` itself is a link to `/storage/emulated/0`, so every
     * `/sdcard/anything` would be mis-flagged as a symlink and recursive delete
     * would silently stop working. (Same approach as Apache Commons IO's
     * `FileUtils.isSymlink`; this is a pure JVM module, so `android.system.Os.lstat`
     * isn't available, and `java.nio.file` needs API 26 while minSdk is 24.)
     */
    private fun isSymlink(f: File): Boolean = runCatching {
        val parent = f.parentFile ?: return false
        val inCanonicalDir = File(parent.canonicalFile, f.name)
        inCanonicalDir.canonicalFile != inCanonicalDir.absoluteFile
    }.getOrDefault(false)

    private fun access(f: File, combine: Boolean): XFile.Access {
        val readWrite = combine && hasReadWriteAccess(f.absolutePath)
        return XFile.Access(readWrite || f.canRead(), readWrite || f.canWrite())
    }

    private val browseAccess = XFile.AccessProbe { access(File(it), combine = true) }

    private fun toXFile(f: File): XFile = toXFile(f, deferAccess = false)

    private fun toXFile(f: File, deferAccess: Boolean): XFile {
        val path = f.absolutePath
        val unix = readUnix(path)
        val target = if (unix == null || unix.isSymbolicLink) readLink(path) else null
        val link = unix?.isSymbolicLink ?: (target != null || isSymlink(f))
        val directory = if (unix != null && !link) unix.isDirectory else f.isDirectory
        val probe = browseAccess.takeIf { deferAccess && unix != null && !link }
        val access = if (probe == null) access(f, combine = unix != null && !link) else null
        return XFile(
            scheme = SCHEME,
            path = path,
            isDir = directory,
            // Streams follow links, so their byte count must still describe the target.
            size = if (directory) 0L else if (unix != null && !link) unix.size else f.length(),
            // Preserve java.io.File's millisecond precision for resume checks and thumbnail keys.
            lastModified = if (unixModifiedHasMillis && unix != null && !link) unix.modified else f.lastModified(),
            canRead = access?.read ?: false,
            canWrite = access?.write ?: false,
            accessProbe = probe,
            isSymbolicLink = link,
            linkTarget = target,
            unixMode = unix?.mode, unixUid = unix?.uid, unixGid = unix?.gid,
        )
    }

    override fun unixMetadata(file: XFile, includeContext: Boolean): UnixMetadata? {
        if (documents(file) != null) return null
        val unix = readUnix(file.path) ?: return fallback?.unixMetadata(file.path, includeContext)
        return if (includeContext) unix.copy(selinuxContext = readContext(file.path) ?: fallback?.selinuxContext(file.path)) else unix
    }

    /** Called from properties on a worker thread; privileged listings do not read each link. */
    override fun linkTarget(file: XFile): String? =
        file.linkTarget ?: readLink(file.path) ?: fallback?.readLink(file.path)

    /** Only an explicitly selected, unresolved link needs a privileged round trip. */
    fun canonicalDirectoryPath(file: XFile): String {
        val ordinary = File(file.path).canonicalPath
        return if (file.isSymbolicLink && ordinary == File(file.path).absolutePath) fallback?.canonicalPath(file.path) ?: ordinary
        else ordinary
    }

    companion object {
        const val SCHEME = "file"

        /** Android supplies Os.readlink; this module also runs on JVMs and Android API 24. */
        @Volatile var symbolicLinkTarget: ((String) -> String?)? = null
        @Volatile var unixMetadataWriter: ((String, TransferAttributes) -> MetadataResult)? = null
        @Volatile var symbolicLinkWriter: ((String, String) -> Boolean)? = null
        @Volatile var unixMetadataReader: ((String) -> UnixMetadata?)? = null
        @Volatile var selinuxContextReader: ((String) -> String?)? = null

        /** Optional persisted document-tree routes, supplied by the Android layer; no Android dependency here. */
        @Volatile var documentAccess: ((String) -> FileSystem?)? = null

        /**
         * Notification hook for local file writes / deletes / renames (path is
         * absolute and may already no longer exist).
         *
         * There is exactly one reason this exists: **to tell the system media
         * library that something changed** — without notification, images
         * copied into `DCIM/` never show up in the gallery (MediaStore only
         * recognises what it has indexed itself, and writing files via
         * `java.io` doesn't trigger a scan). All local writes go through
         * `openOutput` here, so attaching at this layer covers every entry
         * point: over-copy copy, archive extraction, editor save, WiFi share
         * upload — all of them.
         *
         * This is a pure JVM module: it has no Context and no MediaStore; the
         * concrete implementation is installed at startup by `:app` (see
         * `com.twig.app.MediaScan`). Callbacks may arrive from any thread;
         * the implementation handles that itself.
         */
        @Volatile
        @JvmStatic
        var changed: ((path: String) -> Unit)? = null

        /**
         * Privileged fallback (root / Shizuku). Once installed, only the steps
         * where the normal API fails switch to the privileged shell:
         * directories that can't be listed, files that can't be read, entries
         * that can't be deleted. When nothing is installed it is null, and
         * behaviour is identical to before this hook existed.
         *
         * ★ Why this is a "fallback" rather than an independent scheme: users
         * want to be able to tap into **the root** tree, not have a separate
         * privileged tree sitting next to it that looks identical. By sharing
         * the scheme, every path with a stored `file:` favourite, every
         * cross-source copy (which `CopyEngine` only knows via
         * openInput / openOutput), thumbnails, and search — all of them benefit
         * for free with zero changes.
         *
         * ★ And precisely because it is a fallback, **paths we can read
         * ourselves never go through it**: every command forks a process, and
         * using it to list `/sdcard` is dozens of times slower for no reason;
         * furthermore, permission bits on the normal path are real, whereas
         * the privileged path can only report canWrite=true across the board.
         *
         * Same pattern as [changed]: pure JVM module provides the mount point,
         * `:app` installs / uninstalls based on the user's toggle (see
         * `com.twig.app.Privileged`). Callbacks may arrive from any thread.
         */
        @Volatile
        @JvmStatic
        var elevation: PrivilegedFs? = null

        private val noElevation = ThreadLocal<Boolean>()

        /**
         * Runs [block] with the privileged fallback switched off **for this thread**.
         *
         * ★ For work done on someone else's behalf — the WiFi share serves LAN clients
         * through this same file system, and with elevation on, a request for
         * `/data/...` was answered by the root shell: every app's private data, and with
         * writes enabled, root writes anywhere. Elevation is the *user's* tool; a
         * visitor gets exactly what the app itself can reach.
         *
         * A thread-local rather than a second instance, because the work fans out through
         * `FsRegistry` (and `CopyEngine`) by scheme, which would find the elevated instance
         * again. Streams opened inside [block] keep working after it returns; they were
         * opened unprivileged.
         */
        @JvmStatic
        fun <T> withoutElevation(block: () -> T): T {
            val outer = noElevation.get()
            noElevation.set(true)
            try {
                return block()
            } finally {
                if (outer == null) noElevation.remove() else noElevation.set(outer)
            }
        }
    }
}

/** A failed batch listing retains observations without claiming empty coverage. */
data class ScanDirectoryListing(val entries: List<XFile>, val state: ListingState = ListingState.COMPLETE)
