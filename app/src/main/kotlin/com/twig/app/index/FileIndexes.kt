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

    internal fun runtime(ctx: Context): FileIndexRuntime {
        val runtime = synchronized(this) { runtimes.getOrPut(ctx.applicationContext) {
            FileIndexRuntime(ctx.applicationContext)
        } }
        scheduleRemovals(ctx.applicationContext, runtime, ConnectionStore.pendingIndexRemovals(ctx))
        return runtime
    }

    private val pendingFlush = ConcurrentHashMap.newKeySet<FileIndexRuntime>()

    internal val hierarchicalTypes = setOf("ftp", "sftp", "smb", "webdav", "s3", "nfs")
    fun supports(root: XFile) = root.scheme == "file" || Connections.ofScheme(root.scheme)?.type in hierarchicalTypes
    fun candidates(ctx: Context, root: XFile) = runtime(ctx).candidates(root)
    fun hasCompleteWithin(ctx: Context, root: XFile) = runtime(ctx).hasCompleteWithin(root)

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

    fun observations(ctx: Context, trigger: String, useIndex: Boolean = false,
        filterTraversal: Boolean = trigger == "search" || trigger == "generate",
        reused: (IndexSelection) -> Unit = {},
    ): ScanObservationFactory = { root ->
        if (Secrets.locked(ctx)) throw IndexAccessException()
        val rules = ScanExclusions(root, ScanExclusionSettings.load(ctx, root))
        val runtime = runtime(ctx)
        val coverage = if (!useIndex) null else try { runtime.completedScopes(root) } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException || e is SecurityException) throw e
            android.util.Log.w("twig-index", "Could not inspect cached coverage", e); null
        }
        val reuse = coverage != null
        val scanReads by lazy { runtime.scanReads(root) }
        val delegate = try { runtime.observe(root, trigger, rules, coverage) }
        catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException || e is SecurityException) throw e
            android.util.Log.w("twig-index", "Could not record scan observations", e); null
        }
        object : ScanObservation {
            override val exclusions = rules
            override val appliesExclusions = filterTraversal
            override val reusesSubtrees = reuse
            override fun prepareSubtrees(directories: List<XFile>, stopped: () -> Boolean) {
                if (coverage != null) scanReads?.prepare(directories.filter(coverage::reuses), stopped)
            }
            override fun completedSubtree(directory: XFile): CachedScanSubtree? {
                if (coverage?.reuses(directory) != true) return null
                val read = scanReads?.open(directory) ?: return null
                try {
                    val totals = read.totals()
                    reused(read.selection)
                    return CachedScanSubtree(totals, { depth, stopped, visit ->
                        val parents = object : LinkedHashMap<String, XFile>(256, 0.75f, true) {
                            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, XFile>?) = size > 512
                        }.apply { put(read.selection.candidate.directoryKey, directory) }
                        try {
                            read.forEach(checkpoint = { if (stopped()) throw CompletedTreeStopped() },
                                rulesListed = if (!filterTraversal) null else { parent, entries -> rules.listed(read.file(parent), entries.map(read.file)) },
                                excludeDirectory = { filterTraversal && rules.omitted(read.file(it)) },
                                maxDepth = depth,
                            ) { entry, parent, _, _ ->
                                val file = read.file(entry)
                                val owner = parents.getOrPut(parent) {
                                    read.file(IndexEntry(parent, parent, parent.substringAfterLast('/'), IndexKind.DIRECTORY))
                                }
                                if (file.isDir) parents[entry.key] = file
                                visit(owner, file)
                            }
                        } catch (_: CompletedTreeStopped) { true }
                    }, read::close)
                } catch (e: Exception) { read.close(); throw e }
            }
            override fun entry(parent: XFile, file: XFile) { if (Secrets.locked(ctx)) throw IndexAccessException(); delegate?.entry(parent, file) }
            override fun listed(directory: XFile, state: ListingState, completedAtMs: Long) { delegate?.listed(directory, state, completedAtMs) }
            override fun finished(outcome: IndexAttempt) { delegate?.finished(outcome) }
        }
    }

    /** Revoke immediately on the caller; SQLite and deletion always run on a worker. */
    internal fun retireSources(ctx: Context, sources: List<FileIndexSource>) {
        if (sources.isNotEmpty()) scheduleRemovals(ctx.applicationContext, runtime(ctx), sources)
    }

    private fun scheduleRemovals(ctx: Context, runtime: FileIndexRuntime, sources: Collection<FileIndexSource>) {
        for (source in sources) if (runtime.revoke(source)) maintenance.execute {
            runCatching { runtime.remove(source) { ConnectionStore.indexRemoved(ctx, source) } }
                .onFailure {
                    runtime.retryRemoval(source)
                    android.util.Log.w("twig-index", "Could not remove retired index", it)
                }
        }
    }

    internal fun resetForTests(ctx: Context) {
        maintenance.submit { }.get(10, java.util.concurrent.TimeUnit.SECONDS)
        val previous = synchronized(this) { runtimes.remove(ctx.applicationContext) }
        previous?.close()
    }

    internal fun connectionSource(label: String) = FileIndexSource.connection(label)
}

/** A reported storage identity and its current canonical mount point; unknown UUIDs are ineligible. */
internal data class IndexVolume(val identity: String, val directory: String)

internal class FileIndexRuntime(
    private val context: Context,
    private val volumes: () -> List<IndexVolume> = { localVolumes(context) },
    private val permissions: () -> String = { permissionContext(context) },
    private val locked: () -> Boolean = { Secrets.locked(context) },
    private val directoryIdentities: (LocalFileSystem) -> com.twig.fs.local.DirectoryIdentity = { it.directoryIdentity() },
    private val budgetBytes: Long = 256L * 1024 * 1024,
) : Closeable {
    private val storage = lazy { FileIndexStore(context, budgetBytes) }
    private val store get() = storage.value
    private val revoked = ConcurrentHashMap.newKeySet<FileIndexSource>()
    private val removing = ConcurrentHashMap.newKeySet<FileIndexSource>()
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

    fun revoke(source: FileIndexSource): Boolean { revoked += source; return removing.add(source) }
    fun retryRemoval(source: FileIndexSource) { removing.remove(source) }
    fun remove(source: FileIndexSource, removed: () -> Unit) {
        store.remove(source) {
            try { removed(); revoked.remove(source) } finally { removing.remove(source) }
        }
    }

    private fun access(root: XFile): Access? {
        if (locked()) return null
        val fs = FsRegistry.of(root)
        if (fs is SearchSource) return null
        val permissionState = if (fs is LocalFileSystem) permissions() else null
        val elevation = LocalFileSystem.elevation
        val binding = if (fs is LocalFileSystem) {
            if (elevation != null && (Privileged.active == Privileged.OFF || Privileged.uid < 0)) return null
            val ordinarySelected = File(root.path).canonicalPath
            val selected = fs.canonicalDirectoryPath(root)
            val reported = volumes().map { it.copy(directory = File(it.directory).canonicalPath) }
            val storageVolume = reported.filter { contains(it.directory, selected) }.maxByOrNull { it.directory.length }
            val system = storageVolume == null && (selected == "/" || elevation != null)
            if (storageVolume == null && !system) return null
            fun layout(items: List<IndexVolume>) = items.sortedWith(compareBy<IndexVolume> { it.directory }.thenBy { it.identity })
                .joinToString("|") { "${it.identity.length}:${it.identity}${it.directory.length}:${it.directory}" }
            val storageLayout = layout(reported)
            val identities = directoryIdentities(fs)
            val actualRoot = identities.resolve(selected)
            val aliasTargets = identities.aliases.map { (alias, target) -> alias to identities.resolve(target) }
            val original = File(root.path).absolutePath.trimEnd('/').ifEmpty { "/" }
            val source = localSource(reported, permissionState!!)
            val mode = Privileged.active
            val uid = Privileged.uid
            val directoryKeys = object : LinkedHashMap<String, String>(256, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 512
            }
            var recentFile: XFile? = null
            var recentKey = ""
            fun resolveKey(file: XFile): String {
                require(file.scheme == root.scheme) { "Source changed through a document route" }
                val path = File(file.path).absolutePath.trimEnd('/').ifEmpty { "/" }
                require(contains(original,path)) { "Observation escaped the selected scope" }
                val suffix = path.removePrefix(original.trimEnd('/'))
                val logical = if (path == original) selected else if (file.isDir && file.isSymbolicLink) {
                    File(file.path).canonicalPath.takeIf { it != path } ?: (selected.trimEnd('/') + suffix)
                } else selected.trimEnd('/') + suffix
                if (!file.isDir && path != original) {
                    val parentFile = XFile(file.scheme, file.parentPath, true)
                    val parent = directoryKeys.getOrPut(parentFile.path) { resolveKey(parentFile) }
                    val child = parent.trimEnd('/') + "/" + path.substringAfterLast('/')
                    // A bind mount may name a leaf on either the logical or canonical route.
                    if (logical !in identities.aliases && child !in identities.aliases)
                        return child.also(::requireCanonical)
                }
                return identities.resolve(logical).also(::requireCanonical)
            }
            val key: (XFile) -> String = { file ->
                require(file.scheme == root.scheme) { "Source changed through a document route" }
                if (file.isDir && !file.isSymbolicLink) directoryKeys.getOrPut(file.path) { resolveKey(file) }
                else if (file === recentFile) recentKey
                else resolveKey(file).also { recentFile = file; recentKey = it }
            }
            Binding(source, "file", key, { entry ->
                require(contains(actualRoot,entry.path)) { "Indexed path escaped the selected scope" }
                root.path.trimEnd('/') + entry.path.removePrefix(actualRoot.trimEnd('/'))
            }, { LocalFileSystem.elevation === elevation && Privileged.active == mode && Privileged.uid == uid }, {
                File(root.path).canonicalPath == ordinarySelected &&
                    layout(volumes().map { it.copy(directory = File(it.directory).canonicalPath) }) == storageLayout
            }, { file ->
                val target = key(file)
                val placement = if (file.path.trimEnd('/') == root.path.trimEnd('/')) original else {
                    key(XFile(file.scheme,file.parentPath,true)).trimEnd('/') + "/" + file.path.trimEnd('/').substringAfterLast('/')
                }
                val alias = file.isDir && placement != target
                placement to target.takeIf { alias }
            }, { fs.canonicalDirectoryPath(root) == selected && directoryIdentities(fs).aliases == identities.aliases }, { directory ->
                val actual = key(directory)
                val logical = selected.trimEnd('/') + directory.path.removePrefix(original.trimEnd('/'))
                buildSet {
                    add(actual)
                    for ((alias, target) in aliasTargets)
                        if (contains(logical, alias) || contains(actual, alias)) add(target)
                }
            }, identities.storageExclusions(root.path))
        } else {
            val connection = Connections.ofScheme(root.scheme) ?: return null
            if (connection.type !in FileIndexes.hierarchicalTypes) return null
            val label = connection.label()
            val connectionRevision = ConnectionStore.indexRevision(label)
            if (!ConnectionStore.indexConnectionCurrent(context, connection)) return null
            Binding(FileIndexes.connectionSource(label), connection.type, { file ->
                require(file.scheme == root.scheme) { "Observation changed filesystem" }
                requireCanonical(file.path)
                require(contains(root.path, file.path)) { "Observation escaped the selected scope" }
                file.path
            }, { entry -> requireCanonical(entry.path); require(contains(root.path, entry.path)); entry.path },
                { ConnectionStore.indexRevision(label) == connectionRevision }, { true })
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
        fun authorize(): List<XFile> {
            authorizeCondition(fullValid())
            // One real listing validates current grants/login; cached XFile flags
            // and optimistic resolve/stat implementations cannot authorize a read.
            val listing = try { fs.list(root) } catch (e: Exception) {
                if (e is java.util.concurrent.CancellationException) throw e
                throw IndexAccessException(e)
            }
            authorizeCondition(fullValid())
            return listing
        }
    }

    /** Called only by recursive-task workers, never by rendering or ordinary tree expansion. */
    fun observe(root: XFile, trigger: String,
        rules: ScanExclusions = ScanExclusions(root, ScanExclusionSettings.load(context, root)),
        coverage: CompletedScanScopes? = null,
    ): ScanObservation? {
        val access = access(root) ?: return null
        if (rules.config.excluded.any { ScanExclusionSettings.contains(it,root.path) }) throw IndexAccessException()
        val binding = access.binding
        flushChanges()
        val startRevision = revision.get()
        if (binding.source in revoked) return null
        val repository = store.open(binding.source)
        rules.localPolicy = (access.fs as? LocalFileSystem)?.scanPolicy(root)
        rules.rootPaths(binding.omittedRoots)
        val excludedPaths = rules.localPolicy?.excludedPaths.orEmpty()
        val observers = LinkedHashMap<String, FileIndexObservation?>()
        val routes = HashMap<String, FileIndexObservation?>()
        fun observer(directory: XFile): FileIndexObservation? {
            if (routes.containsKey(directory.path)) return routes[directory.path]
            val branch = if (coverage == null) root else coverage.writableRoot(root, directory)
            if (branch == null) {
                routes[directory.path] = null
                return null
            }
            val sink = if (observers.containsKey(branch.path)) observers[branch.path] else synchronized(repository.lock) {
                FileIndexObservation.begin(repository, branch, trigger, { file ->
                    val metadata = binding.metadata(file)
                    if (!file.isDir) metadata else metadata.copy(
                        excludedFromParent = if (rules.isSystemRoot) rules.rootExcluded(file) else null,
                        excludedByRules = rules.excluded(file))
                }, binding.key,
                    retainCompletedRoot = trigger in setOf("search", "properties", "usage"))
            }.also { observers[branch.path] = it }
            routes[directory.path] = sink
            return sink
        }
        if (coverage == null && observer(root) == null) return null
        return object : ScanObservation {
            override val exclusions = rules
            override val appliesExclusions = trigger in setOf("generate", "search")
            private var ended = false
            private var currentParent: XFile? = null
            private var parentAllowed = false
            private fun ready() = !ended && access.valid()
            override fun entry(parent: XFile, file: XFile) {
                if (!ready()) return
                if (currentParent !== parent) {
                    currentParent = parent
                    parentAllowed = !rules.omitted(parent)
                }
                if (parentAllowed) observer(parent)?.entry(parent, file)
            }
            override fun listed(directory: XFile, state: ListingState, completedAtMs: Long) {
                try {
                    if (ready() && !rules.omitted(directory) &&
                        (directory.path !in excludedPaths || binding.metadata(directory).targetPath == null)) observer(directory)?.listed(directory, state, completedAtMs)
                } finally { routes.remove(directory.path); currentParent = null }
            }
            override fun finished(outcome: IndexAttempt) {
                if (ended) return
                ended = true
                routes.clear(); currentParent = null
                try {
                    val allowed = access.fullValid() && binding.publishValid()
                    if (!allowed || revision.get() != startRevision) runCatching { repository.markChanged() }
                    repository.finishBatch {
                        observers.values.filterNotNull().forEach { it.finish(if (allowed) outcome else IndexAttempt.CANCELLED, allowed) }
                    }
                } catch (e: Exception) {
                    runCatching { repository.markChanged() }
                    repository.finishBatch { observers.values.filterNotNull().forEach { it.finish(IndexAttempt.CANCELLED, false) } }
                    if (e is java.util.concurrent.CancellationException) throw e
                    android.util.Log.w("twig-index", "Index authorization check failed", e)
                }
            }
        }
    }

    internal fun hasImportOverlap(root: XFile): Boolean {
        require(root.scheme != "file")
        flushChanges()
        val access = access(root) ?: throw IndexAccessException()
        access.authorize()
        return store.openExisting(access.binding.source)?.hasIndexWithin(access.binding.key(root)) == true
    }

    internal fun importIndex(root: XFile, input: XFile, replace: Boolean, checkCancelled: () -> Unit): IndexAttempt {
        require(root.scheme != "file" && root.isDir && !root.isSymbolicLink)
        require(input.scheme == root.scheme && !input.isDir && !input.isSymbolicLink &&
            input.path == root.path.trimEnd('/') + "/.twigindex.db")
        flushChanges()
        val access = access(root) ?: throw IndexAccessException()
        val sidecars = setOf(input.path + "-journal", input.path + "-wal", input.path + "-shm")
        fun checkPublication(listing: List<XFile>) {
            if (listing.any { it.path in sidecars })
                throw IndexImportException(com.twig.app.R.string.index_import_invalid)
            val current = listing.firstOrNull { it.path == input.path && !it.isDir && !it.isSymbolicLink }
                ?: throw IndexImportException(com.twig.app.R.string.index_import_invalid)
            if (current.size != input.size || current.lastModified != input.lastModified)
                throw IndexImportException(com.twig.app.R.string.index_import_invalid)
        }
        checkPublication(access.authorize())
        val startRevision = revision.get()
        fun validate() {
            checkCancelled()
            authorizeCondition(access.fullValid() && revision.get() == startRevision && clean())
        }
        val temporary = File.createTempFile("twig-index-import-", ".db", context.cacheDir)
        try {
            if (input.size > budgetBytes) throw IndexImportException(com.twig.app.R.string.index_import_limit)
            access.fs.openInput(input).use { source -> temporary.outputStream().use { target ->
                val buffer = ByteArray(64 * 1024)
                var bytes = 0L
                while (true) {
                    validate()
                    val count = source.read(buffer)
                    if (count < 0) break
                    bytes += count
                    if (bytes > budgetBytes) throw IndexImportException(com.twig.app.R.string.index_import_limit)
                    target.write(buffer, 0, count)
                }
                if (input.size >= 0 && bytes != input.size) throw IndexImportException(com.twig.app.R.string.index_import_invalid)
            } }
            // Recheck access and publication after the download, outside the SQLite transaction.
            checkPublication(access.authorize())
            validate()
            return store.open(access.binding.source).importPortable(temporary, access.binding.key(root), replace, ::validate)
        } finally {
            for (suffix in listOf("", "-journal", "-wal", "-shm")) File(temporary.path + suffix).delete()
        }
    }

    fun hasCompleteWithin(root: XFile): Boolean = completedScopes(root) != null

    internal fun completedScopeLookup(root: XFile): ((XFile) -> Boolean)? = completedScopes(root)?.let { it::reuses }

    /** A scan-start hint only. Actual reuse still passes openRead's current authorization gate. */
    internal fun completedScopes(root: XFile): CompletedScanScopes? {
        flushChanges()
        val access = access(root) ?: return null
        val repository = store.openExisting(access.binding.source) ?: return null
        val scopes = access.binding.scopes(root)
        val tasks = synchronized(repository.lock) {
            val covered = scopes.filterTo(HashSet()) { scope ->
                repository.candidates(scope).singleOrNull()?.let {
                    it.scanState == IndexScanState.COMPLETE && !it.knownChanged && repository.hasCompletedTaskCovering(scope)
                } == true
            }
            repository.completedTaskRoots().filterTo(HashSet()) { task ->
                scopes.any { contains(it, task) || it in covered && contains(task, it) }
            }
        }
        if (tasks.isEmpty() || !access.fullValid()) return null
        return CompletedScanScopes(tasks, access.binding.key, access.binding::scopes)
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

    fun openRead(root: XFile, selected: IndexSelection? = null): AuthorizedIndexRead? {
        flushChanges()
        val access = access(root) ?: return null
        return openRead(root, selected, access, access::authorize, access.binding.path)
    }

    /** Saved metadata is private app data, not proof that its source is still accessible. */
    internal fun libraries(): List<IndexLibrary> {
        if (locked()) throw IndexAccessException()
        val connections = ConnectionStore.all(context).filter { it.type in FileIndexes.hierarchicalTypes }
            .associateBy { FileIndexes.connectionSource(it.label()) }
        return store.sources().filter { it !in revoked }.map { IndexLibrary(it,connections[it]) }
    }

    private fun storedRepository(source: FileIndexSource): FileIndexRepository? {
        authorizeCondition(!locked() && source !in revoked)
        return store.openExisting(source)
    }

    private fun storedSource(root: XFile): FileIndexSource? {
        val libraries = libraries()
        return if (root.scheme == "file") libraries.firstOrNull { it.connection == null }?.source
        else libraries.firstOrNull { it.connection?.let(Connections::schemeOf) == root.scheme }?.source
    }

    internal fun browse(root: XFile, records: Boolean, checkpoint: () -> Unit = {}): List<IndexBrowserEntry> =
        storedSource(root)?.let { browseLibrary(it,root,records,checkpoint) }.orEmpty()

    internal fun browseLibrary(source: FileIndexSource, root: XFile, records: Boolean,
        checkpoint: () -> Unit = {},
    ): List<IndexBrowserEntry> {
        val repository = storedRepository(source) ?: return emptyList()
        val result = repository.browse(if (records) null else root.path, checkpoint)
        authorizeCondition(!locked() && source !in revoked)
        return result
    }

    internal fun searchStored(source: FileIndexSource, root: XFile, pattern: String,
        checkpoint: () -> Unit, visit: (XFile) -> Boolean,
    ) {
        val repository = storedRepository(source) ?: return
        val matches = com.twig.app.ui.searchMatcher(pattern)
        repository.searchStored(root.path,com.twig.app.ui.indexSearchLike(pattern) ?: "%", {
            checkpoint(); authorizeCondition(!locked() && source !in revoked)
        }) { entry -> if (!matches(entry.name)) true else visit(storedFile(root.scheme,entry)) }
        authorizeCondition(!locked() && source !in revoked)
    }

    internal fun openStoredRead(source: FileIndexSource, root: XFile): AuthorizedIndexRead? {
        val reader = storedRepository(source)?.acquireStored(root.path) ?: return null
        return AuthorizedIndexRead(IndexSelection(source,reader.candidate), reader,
            { entry -> storedFile(root.scheme,entry) }, {},
            { authorizeCondition(!locked() && source !in revoked) })
    }

    private fun storedFile(scheme: String, entry: IndexEntry) = XFile(scheme,entry.path,
        entry.kind == IndexKind.DIRECTORY || entry.kind == IndexKind.DIRECTORY_SYMLINK,
        entry.sizeBytes ?: -1,entry.mtimeMs ?: 0,canWrite=false,displayName=entry.name,
        isSymbolicLink=entry.kind == IndexKind.SYMLINK || entry.kind == IndexKind.DIRECTORY_SYMLINK)

    internal fun exclude(root: XFile, source: FileIndexSource? = storedSource(root)) {
        if (source == null) return
        val repository = storedRepository(source) ?: return
        val config = ScanExclusionSettings.load(context,root)
        ScanExclusionSettings.save(context,root,config.copy(excluded = config.excluded + root.path))
        repository.forget(root.path)
    }

    /** A worker scan shares source/mount bindings and batches actual local listing authorization. */
    internal fun scanReads(root: XFile): ScanIndexReads? {
        flushChanges()
        val access = access(root) ?: return null
        val binding = access.binding
        val local = access.fs as? LocalFileSystem
        val authorized = HashSet<String>()
        return object : ScanIndexReads {
            override fun prepare(directories: List<XFile>, stopped: () -> Boolean) {
                authorized.clear()
                if (directories.isEmpty()) return
                authorizeCondition(access.fullValid() && binding.publishValid())
                if (local != null) {
                    local.scanListings(directories, stopped).filterValues { it.state == ListingState.COMPLETE }.keys.let(authorized::addAll)
                    authorizeCondition(access.fullValid())
                }
            }
            override fun open(directory: XFile): AuthorizedIndexRead? {
                val canonical = binding.key(directory)
                return openRead(directory, null, access, {
                    authorizeCondition(access.fullValid())
                    if (local != null) authorizeCondition(directory.path in authorized)
                    else {
                        try { access.fs.list(directory) } catch (e: Exception) {
                            if (e is java.util.concurrent.CancellationException) throw e
                            throw IndexAccessException(e)
                        }
                    }
                    authorizeCondition(access.fullValid())
                }, { entry ->
                    require(contains(canonical, entry.path)) { "Indexed path escaped the selected scope" }
                    directory.path.trimEnd('/') + entry.path.removePrefix(canonical.trimEnd('/'))
                })
            }
        }
    }

    private fun openRead(root: XFile, selected: IndexSelection?, access: Access,
        authorize: () -> Unit, path: (IndexEntry) -> String,
    ): AuthorizedIndexRead? {
        val binding = access.binding
        val repository = store.openExisting(binding.source) ?: return null
        val options = repository.candidates(binding.key(root))
        val candidates = options.filter { it.scanState == IndexScanState.COMPLETE && !it.knownChanged &&
            it.lastAttempt == IndexAttempt.COMPLETE && !repository.scanning(it.directoryKey) &&
            repository.hasCompletedTaskCovering(it.directoryKey) &&
            (selected == null || selected.source == binding.source && it.revision == selected.candidate.revision &&
                it.directoryKey == selected.candidate.directoryKey) }
        if (candidates.isEmpty()) return null
        // Inspect private coverage first; authorize before acquiring or exposing any recorded data.
        authorize()
        for (candidate in candidates) {
            val reader = repository.acquire(candidate) ?: continue
            try {
                val start = revision.get()
                var entries = 0
                val read = AuthorizedIndexRead(IndexSelection(binding.source, reader.candidate), reader, { entry ->
                    XFile(root.scheme, path(entry), entry.kind == IndexKind.DIRECTORY || entry.kind == IndexKind.DIRECTORY_SYMLINK,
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
                return read
            } catch (e: Exception) { reader.close(); throw e }
        }
        return null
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
        val placement: ((XFile) -> Pair<String, String?>)? = null,
        val publishValid: () -> Boolean = { true },
        private val aliasScopes: ((XFile) -> Set<String>)? = null,
        val omittedRoots: Set<String> = emptySet(),
    ) {
        fun scopes(file: XFile): Set<String> = aliasScopes?.invoke(file) ?: setOf(key(file))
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
            val (path, target) = placement?.invoke(file) ?: (key(file) to null)
            return IndexEntry(path, path, file.name, kind, size, file.lastModified.takeIf { it > 0 }, target)
        }
    }

    companion object {
        internal fun localSource(volumes: List<IndexVolume>, permission: String): FileIndexSource {
            val layout = volumes.sortedWith(compareBy<IndexVolume> { it.directory }.thenBy { it.identity })
                .joinToString("|") { "${it.identity.length}:${it.identity}${it.directory.length}:${it.directory}" }
            return FileIndexSource.of("file", "local:user=${android.os.Process.myUid()/100000}:$layout", "/",
                "$permission|mode=${Privileged.active}|uid=${Privileged.uid}")
        }
        private fun contains(root: String, path: String) = indexContains(root, path)
        private fun requireCanonical(path: String) {
            require(path.startsWith('/') && !path.contains("/./") && !path.contains("/../") &&
                !path.endsWith("/.") && !path.endsWith("/..")) { "Unsupported source path" }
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

internal interface ScanIndexReads {
    fun prepare(directories: List<XFile>, stopped: () -> Boolean)
    fun open(directory: XFile): AuthorizedIndexRead?
}

internal class IndexAccessException(cause: Throwable? = null) : SecurityException("Index access changed", cause)
private fun authorizeCondition(allowed: Boolean) { if (!allowed) throw IndexAccessException() }
