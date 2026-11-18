package com.twig.app.index

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.PrivateSpace
import com.twig.app.Privileged
import com.twig.app.StorageVolumes
import com.twig.app.secure.Secrets
import com.twig.core.FsRegistry
import com.twig.core.ListingState
import com.twig.core.SearchSource
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Worker entry points for authorized filesystem observations and indexed search. */
object FileIndexes {
    private val runtimes = java.util.WeakHashMap<Context, FileIndexRuntime>()
    private val maintenance = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "twig-index-maintenance").apply { isDaemon = true }
    }

    @Synchronized internal fun runtime(ctx: Context) = runtimes.getOrPut(ctx.applicationContext) {
        FileIndexRuntime(ctx.applicationContext)
    }

    private val pendingFlush = ConcurrentHashMap.newKeySet<FileIndexRuntime>()

    fun candidates(ctx: Context, root: XFile) = runtime(ctx).candidates(root)
    fun hasScanRecords(ctx: Context, root: XFile) = runtime(ctx).hasScanRecords(root)

    /** Called at mutation boundaries, including partial/failed operations. */
    fun mutated(ctx: Context) {
        val runtime = runtime(ctx)
        runtime.mutated()
        if (pendingFlush.add(runtime)) maintenance.schedule({
            pendingFlush.remove(runtime)
            runCatching { runtime.flushChanges() }
                .onFailure { android.util.Log.w("twig-index", "Could not mark changed indexes", it) }
        }, 200, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    internal fun closeLater(resource: Closeable?) {
        if (resource != null) maintenance.execute {
            runCatching { resource.close() }.onFailure { android.util.Log.w("twig-index", "Could not close index reader", it) }
        }
    }

    fun observations(ctx: Context, trigger: String, options: IndexScanOptions = IndexScanOptions.FULL): ScanObservationFactory = { root ->
        runtime(ctx).observe(root, trigger, options)
    }

    /** Revoke immediately on the caller; SQLite and deletion always run on a worker. */
    internal fun retireConnections(ctx: Context, bindings: List<Pair<String, String>>) {
        if (bindings.isEmpty()) return
        val runtime = runtime(ctx)
        val sources = bindings.map { (type, id) -> connectionSource(type, id) }
        runtime.revoke(sources)
        maintenance.execute {
            for (source in sources) runCatching { runtime.remove(source) }
                .onFailure { android.util.Log.w("twig-index", "Could not remove retired index", it) }
        }
    }

    internal fun resetForTests(ctx: Context) {
        maintenance.submit { }.get(10, java.util.concurrent.TimeUnit.SECONDS)
        val previous = synchronized(this) { runtimes.remove(ctx.applicationContext) }
        previous?.close()
    }

    internal fun connectionSource(type: String, binding: String) =
        FileIndexSource.of(type, binding, "/", "saved-account")
}

/** A reported storage identity and its current canonical mount point; unknown UUIDs are ineligible. */
internal data class IndexVolume(val identity: String, val directory: String)

internal class FileIndexRuntime(
    private val context: Context,
    private val volumes: () -> List<IndexVolume> = { localVolumes(context) },
    private val permissions: () -> String = { permissionContext(context) },
    private val locked: () -> Boolean = { Secrets.locked(context) },
    budgetBytes: Long = 256L * 1024 * 1024,
) : Closeable {
    private val storage = lazy { FileIndexStore(context, budgetBytes) }
    private val store get() = storage.value
    private val revoked = ConcurrentHashMap.newKeySet<FileIndexSource>()
    private val revision = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var flushedRevision = 0L
    @Volatile private var closed = false
    internal fun mutated() { revision.incrementAndGet() }
    @Synchronized internal fun flushChanges() {
        if (closed || revision.get() == flushedRevision) return
        val latest = revision.get()
        store.markAllChanged()
        flushedRevision = latest
    }
    private fun clean() = revision.get() == flushedRevision

    fun revoke(sources: List<FileIndexSource>) { revoked.addAll(sources) }
    fun remove(source: FileIndexSource) { revoked += source; store.remove(source) }

    private fun access(root: XFile): Access? {
        if (locked()) return null
        val fs = FsRegistry.of(root)
        if (fs is SearchSource) return null
        val permissionState = if (fs is LocalFileSystem) permissions() else null
        val elevation = LocalFileSystem.elevation
        val binding = if (fs is LocalFileSystem) {
            if (elevation != null && (Privileged.active == Privileged.OFF || Privileged.uid < 0)) return null
            val selected = File(root.path).canonicalPath
            val reported = volumes().map { it.copy(directory = File(it.directory).canonicalPath) }
            val storageVolume = reported.filter { contains(it.directory, selected) }.maxByOrNull { it.directory.length }
            val system = storageVolume == null && (selected == "/" || elevation != null)
            if (storageVolume == null && !system) return null
            fun layout(items: List<IndexVolume>) = items.sortedWith(compareBy<IndexVolume> { it.directory }.thenBy { it.identity })
                .joinToString("|") { "${it.identity.length}:${it.identity}${it.directory.length}:${it.directory}" }
            val storageLayout = layout(reported)
            val volume = storageVolume ?: IndexVolume("system:user=${android.os.Process.myUid() / 100000}:$storageLayout", "/")
            val original = File(root.path).absolutePath.trimEnd('/')
            val relative = selected.removePrefix(volume.directory.trimEnd('/')).ifEmpty { "/" }
            val source = FileIndexSource.of("file", volume.identity, "/",
                "$permissionState|mode=${Privileged.active}|uid=${Privileged.uid}")
            val mode = Privileged.active
            val uid = Privileged.uid
            Binding(source, "file", { file ->
                require(file.scheme == root.scheme) { "Source changed through a document route" }
                val path = File(file.path).absolutePath.trimEnd('/')
                require(path == original || path.startsWith("$original/")) { "Observation escaped the selected scope" }
                val suffix = path.removePrefix(original)
                val key = if (relative == "/") suffix.ifEmpty { "/" } else relative + suffix
                requireCanonical(key)
                // A reported nested mount must not inherit its containing volume's identity.
                val canonical = selected.trimEnd('/') + suffix
                if (!system) require(reported.none { it.identity != volume.identity && contains(it.directory, canonical) })
                key
            }, { entry ->
                require(contains(relative, entry.path)) { "Indexed path escaped the selected scope" }
                val suffix = if (relative == "/") entry.path else entry.path.removePrefix(relative)
                root.path.trimEnd('/') + suffix
            }, { LocalFileSystem.elevation === elevation && Privileged.active == mode && Privileged.uid == uid }, {
                File(root.path).canonicalPath == selected && if (system) {
                    layout(volumes().map { it.copy(directory = File(it.directory).canonicalPath) }) == storageLayout
                } else volumes().any {
                    it.identity == volume.identity && File(it.directory).canonicalPath == volume.directory
                }
            })
        } else {
            val connection = Connections.ofScheme(root.scheme) ?: return null
            if (connection.type !in setOf("ftp", "sftp", "smb", "webdav", "s3", "nfs")) return null
            val id = ConnectionStore.indexBinding(context, connection) ?: return null
            Binding(FileIndexes.connectionSource(connection.type, id), connection.type, { file ->
                require(file.scheme == root.scheme) { "Observation changed filesystem" }
                requireCanonical(file.path)
                require(contains(root.path, file.path)) { "Observation escaped the selected scope" }
                file.path
            }, { entry -> requireCanonical(entry.path); require(contains(root.path, entry.path)); entry.path }, { ConnectionStore.indexBindingCurrent(id) }, { true })
        }
        return Access(root, fs, permissionState, binding)
    }

    private inner class Access(
        val root: XFile,
        val fs: com.twig.core.FileSystem,
        val permissionState: String?,
        val binding: Binding,
    ) {
        fun valid() = !locked() && binding.source !in revoked && binding.valid() &&
            runCatching { FsRegistry.of(root) === fs }.getOrDefault(false)
        fun fullValid() = valid() && (permissionState == null || permissions() == permissionState) && binding.finishValid()
        fun authorize() {
            authorizeCondition(fullValid())
            // One real listing validates current grants/login; cached XFile flags
            // and optimistic resolve/stat implementations cannot authorize a read.
            try { fs.list(root) } catch (e: Exception) {
                if (e is java.util.concurrent.CancellationException) throw e
                throw IndexAccessException(e)
            }
            authorizeCondition(fullValid())
        }
    }

    /** Called only by recursive-task workers, never by rendering or ordinary tree expansion. */
    fun observe(root: XFile, trigger: String, options: IndexScanOptions = IndexScanOptions.FULL): ScanObservation? {
        val access = access(root) ?: return null
        val binding = access.binding
        val startRevision = revision.get()
        if (binding.source in revoked) return null
        val repository = store.open(binding.source)
        val excludedPaths = (access.fs as? LocalFileSystem)?.scanExclusions(root).orEmpty()
        if (options.skipScanned) access.authorize()
        val (observer, cached, completedTasks) = synchronized(repository.lock) {
            // Capture tasks before begin replaces this root's latest attempt with RUNNING.
            val rootKey = binding.key(root)
            val prefix = rootKey.trimEnd('/') + "/"
            val tasks = if (options.skipScanned) repository.completedTaskRoots().filterTo(HashSet()) {
                it != rootKey && it.startsWith(prefix) && excludedPaths.none { path -> contains(path, it) }
            } else emptySet()
            val observer = FileIndexObservation.begin(repository, root, trigger,
                { file -> binding.metadata(file) }, binding.key, tasks) ?: return null
            val cached = try {
                if (tasks.isNotEmpty()) repository.scanReader(binding.metadata(root)) else null
            } catch (e: Exception) { observer.finished(IndexAttempt.CANCELLED); throw e }
            Triple(observer, cached, tasks)
        }
        return object : ScanObservation {
            private var ended = false
            private val reused = HashSet<String>()
            private fun completedTask(key: String) = key != binding.key(root) && key in completedTasks
            private fun recordedFile(entry: IndexEntry) = XFile(root.scheme, binding.path(entry),
                entry.kind in setOf(IndexKind.DIRECTORY, IndexKind.DIRECTORY_SYMLINK),
                entry.sizeBytes ?: -1L, entry.mtimeMs ?: 0L, displayName = entry.name,
                isSymbolicLink = entry.kind in setOf(IndexKind.SYMLINK, IndexKind.DIRECTORY_SYMLINK),
                unixMode = if (entry.kind in setOf(IndexKind.SPECIAL, IndexKind.UNSUPPORTED)) 0 else null)
            override val reusesSubtrees: Boolean get() = cached != null
            private var nextFullCheckNs = 0L
            private var checksSinceFull = 0
            private fun checked(full: Boolean = false) {
                authorizeCondition(access.valid() && revision.get() == startRevision)
                val now = System.nanoTime()
                // Volume enumeration and permission/grant IPC belong at bounded checkpoints,
                // not at every directory lookup. Cheap revocation checks remain immediate.
                if (full || ++checksSinceFull >= 256 || now >= nextFullCheckNs) {
                    authorizeCondition(access.fullValid())
                    checksSinceFull = 0
                    nextFullCheckNs = now + 100_000_000L
                }
            }
            override fun preferFreshSubtree(directory: XFile): Boolean {
                if (access.fs !is LocalFileSystem) return false
                val prefix = binding.key(directory).trimEnd('/') + "/"
                // Preserve exact completed-task pruning. Where no child task can be
                // skipped, retain the original single-command fallback.
                return completedTasks.none { it.startsWith(prefix) }
            }
            override fun completedSubtree(directory: XFile): CachedScanSubtree? {
                if (!options.skipScanned || cached == null || completedTasks.isEmpty()) return null
                val key = binding.key(directory)
                if (!completedTask(key)) return null
                checked()
                val previous = cached.scanDirectory(key) ?: return null
                if (previous.first.scanState != IndexScanState.COMPLETE || previous.second != IndexListing.COMPLETE) return null
                reused += key
                observer.reused(directory)
                return CachedScanSubtree(previous.first.totals, previous.first.coveredMs ?: 0L) { maxDepth, stopped, visit ->
                    val directories = HashMap<String, XFile>().apply { put(key, directory) }
                    var count = 0
                    try {
                        val limited = cached.scanTree(key, maxDepth, checkpoint = {
                            if (stopped()) throw CompletedTreeStopped()
                            authorizeCondition(access.valid() && revision.get() == startRevision)
                            if (++count % 256 == 0) checked(full = true)
                        }) { entry, parent, _, _ ->
                            val file = recordedFile(entry)
                            if (entry.kind == IndexKind.DIRECTORY) directories[entry.key] = file
                            visit(directories.getValue(parent), file)
                        }
                        checked()
                        limited
                    } catch (_: CompletedTreeStopped) { true }
                }
            }
            private fun valid() = access.valid()
            private fun ready(): Boolean {
                if (ended) return false
                val allowed = try { valid() } catch (e: Exception) {
                    ended = true
                    try { observer.finished(IndexAttempt.CANCELLED) }
                    finally { cached?.close() }
                    if (e is java.util.concurrent.CancellationException) throw e
                    return false
                }
                if (allowed) return true
                ended = true
                try { observer.finished(IndexAttempt.CANCELLED) }
                finally { cached?.close() }
                return false
            }
            override fun entry(parent: XFile, file: XFile) {
                if (ready() && (binding.key(parent) !in reused || file.isDir && !file.isSymbolicLink)) observer.entry(parent, file)
            }
            override fun listed(directory: XFile, state: ListingState, completedAtMs: Long) {
                if (ready()) observer.listed(directory, state, completedAtMs)
            }
            override fun finished(outcome: IndexAttempt) {
                if (!ready()) return
                ended = true
                // Permission/grant changes during traversal cannot activate this binding.
                val allowed = try { access.fullValid() } catch (e: Exception) {
                    try { observer.finished(IndexAttempt.CANCELLED) }
                    finally { cached?.close() }
                    if (e is java.util.concurrent.CancellationException) throw e
                    return
                }
                if (revision.get() != startRevision) runCatching { store.open(binding.source).markChanged() }
                try { observer.finished(if (allowed) outcome else IndexAttempt.CANCELLED) }
                finally { cached?.close() }
            }
        }
    }

    fun hasScanRecords(root: XFile): Boolean {
        flushChanges()
        val access = access(root) ?: return false
        val repository = store.openExisting(access.binding.source) ?: return false
        access.authorize()
        return repository.hasScanRecords(access.binding.key(root)).also { authorizeCondition(access.fullValid()) }
    }

    /** No cached names leave this gate without a current backend listing. */
    fun candidates(root: XFile): List<IndexSelection> {
        flushChanges()
        val access = access(root) ?: return emptyList()
        val repository = store.openExisting(access.binding.source) ?: return emptyList()
        access.authorize()
        val result = repository.candidates(access.binding.key(root)).map { IndexSelection(access.binding.source, it) }
        authorizeCondition(access.fullValid() && clean())
        return result
    }

    fun openRead(root: XFile, selected: IndexSelection? = null, exactSizes: Boolean = false): AuthorizedIndexRead? {
        flushChanges()
        val access = access(root) ?: return null
        val binding = access.binding
        val repository = store.openExisting(binding.source) ?: return null
        val options = repository.candidates(binding.key(root))
        val candidates = if (selected != null) {
            if (selected.source != binding.source) return null
            options.filter { it.revision == selected.candidate.revision &&
                it.directoryKey == selected.candidate.directoryKey }
        } else options.filter { (it.scanState == IndexScanState.COMPLETE ||
            it.scanState == IndexScanState.INTERRUPTED && it.coveredMs != null) &&
            !it.knownChanged && it.lastAttempt != IndexAttempt.RUNNING && !repository.scanning(it.directoryKey) }
        if (candidates.isEmpty()) return null
        // Inspect private coverage first; authorize before acquiring or exposing any recorded data.
        access.authorize()
        for (candidate in candidates) {
            val reader = repository.acquire(candidate) ?: continue
            try {
                val start = revision.get()
                var entries = 0
                val read = AuthorizedIndexRead(IndexSelection(binding.source, reader.candidate), reader, { entry ->
                    XFile(root.scheme, binding.path(entry), entry.kind == IndexKind.DIRECTORY || entry.kind == IndexKind.DIRECTORY_SYMLINK,
                        entry.sizeBytes ?: -1L, entry.mtimeMs ?: 0L, displayName = entry.name,
                        isSymbolicLink = entry.kind == IndexKind.SYMLINK || entry.kind == IndexKind.DIRECTORY_SYMLINK)
                }, { file ->
                    try { access.fs.list(file) }
                    catch (e: Exception) {
                        if (e is java.util.concurrent.CancellationException) throw e
                        throw IndexAccessException(e)
                    }
                }) { full ->
                    authorizeCondition(access.valid() && revision.get() == start && clean())
                    if (full || ++entries % 256 == 0) authorizeCondition(access.fullValid())
                }
                read.validate()
                if (selected == null && exactSizes && !read.totals().exact) { read.close(); continue }
                return read
            } catch (e: Exception) { reader.close(); throw e }
        }
        return null
    }

    fun search(root: XFile, selected: IndexSelection?, filter: IndexFilter,
        matches: (String) -> Boolean, checkpoint: () -> Unit,
        chosen: (IndexSelection) -> Unit, visit: (XFile) -> Unit,
    ): Boolean? = openRead(root, selected)?.use { read ->
        chosen(read.selection)
        read.forEach(filter, 5000, matches, checkpoint) { entry, _, _, _ -> visit(read.file(entry)) }
    }

    internal fun repository(source: FileIndexSource): FileIndexRepository {
        check(source !in revoked)
        return store.open(source)
    }

    @Synchronized override fun close() { flushChanges(); if (storage.isInitialized()) storage.value.close(); closed = true }

    private class Binding(
        val source: FileIndexSource,
        val backend: String,
        val key: (XFile) -> String,
        val path: (IndexEntry) -> String,
        val valid: () -> Boolean,
        val finishValid: () -> Boolean,
    ) {
        fun metadata(file: XFile): IndexEntry {
            val mode = file.unixMode?.and(0xF000)
            val kind = when {
                file.isSymbolicLink && file.isDir -> IndexKind.DIRECTORY_SYMLINK
                file.isSymbolicLink -> IndexKind.SYMLINK
                file.isDir -> IndexKind.DIRECTORY
                mode != null && mode != 0x8000 -> IndexKind.SPECIAL
                backend == "file" && file.unixMode == null && !file.canRead -> IndexKind.UNSUPPORTED
                else -> IndexKind.FILE
            }
            // Every backend's zero lengths count as zero; absent lengths add no bytes.
            val size = file.size.takeIf { it >= 0 }
            val path = key(file)
            return IndexEntry(path, path, file.name, kind, size, file.lastModified.takeIf { it > 0 })
        }
    }

    companion object {
        private fun contains(root: String, path: String) = path == root || path.startsWith(root.trimEnd('/') + "/")
        private fun requireCanonical(path: String) {
            require(path.startsWith('/') && path.split('/').none { it == "." || it == ".." }) { "Unsupported source path" }
        }

        private fun localVolumes(ctx: Context): List<IndexVolume> = buildList {
            val private = PrivateSpace.directory(ctx).canonicalPath
            add(IndexVolume("private:${ctx.packageName}:$private", private))
            // Scoped media grants do not define a stable directory-wide access
            // context. Private space remains eligible; public volumes need full
            // file access or the explicitly enabled elevated provider.
            if (Build.VERSION.SDK_INT >= 30 && !runCatching { Environment.isExternalStorageManager() }.getOrDefault(false) && LocalFileSystem.elevation == null) return@buildList
            val manager = ctx.getSystemService(Context.USER_SERVICE) as android.os.UserManager
            val primary = Environment.getExternalStorageDirectory().canonicalPath
            for (root in StorageVolumes.internalRoots(ctx)) {
                val canonical = File(root).canonicalPath
                val user = if (canonical == primary) android.os.Process.myUserHandle() else {
                    val id = File(canonical).name.toIntOrNull()?.takeIf { it in 0..21474 } ?: continue
                    android.os.UserHandle.getUserHandleForUid(id * 100000)
                }
                val serial = runCatching { manager.getSerialNumberForUser(user) }.getOrDefault(-1L)
                if (serial >= 0) add(IndexVolume("emulated:$serial:$canonical", canonical))
            }
            for ((root, uuid) in StorageVolumes.indexVolumeIdentities(ctx)) add(IndexVolume("volume:$uuid", root))
        }

        private fun permissionContext(ctx: Context): String = buildString {
            val names = listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE,
                "android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO", "android.permission.READ_MEDIA_AUDIO")
            for (name in names) append(if (ctx.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED) '1' else '0')
            append(if (Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()) '1' else '0')
            // Persisted provider grants partition local access context even though cross-route observations are declined.
            ctx.contentResolver.persistedUriPermissions.sortedBy { it.uri.toString() }.forEach {
                append('|').append(it.uri).append(':').append(it.isReadPermission).append(':').append(it.isWritePermission)
            }
        }
    }
}

private class CompletedTreeStopped : RuntimeException(null, null, false, false)

internal class IndexAccessException(cause: Throwable? = null) : SecurityException("Index access changed", cause)
private fun authorizeCondition(allowed: Boolean) { if (!allowed) throw IndexAccessException() }
