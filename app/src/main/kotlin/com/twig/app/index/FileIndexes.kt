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

/** Production observation entry points. No indexed reads are exposed before the UI access gate exists. */
object FileIndexes {
    private val runtimes = java.util.WeakHashMap<Context, FileIndexRuntime>()
    private val maintenance = Executors.newSingleThreadExecutor { task ->
        Thread(task, "twig-index-maintenance").apply { isDaemon = true }
    }

    @Synchronized internal fun runtime(ctx: Context) = runtimes.getOrPut(ctx.applicationContext) {
        FileIndexRuntime(ctx.applicationContext)
    }

    fun observations(ctx: Context, trigger: String): ScanObservationFactory = { root ->
        runtime(ctx).observe(root, trigger)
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
    budgetBytes: Long = 64L * 1024 * 1024,
) : Closeable {
    private val storage = lazy { FileIndexStore(context, budgetBytes) }
    private val store get() = storage.value
    private val revoked = ConcurrentHashMap.newKeySet<FileIndexSource>()

    fun revoke(sources: List<FileIndexSource>) { revoked.addAll(sources) }
    fun remove(source: FileIndexSource) { revoked += source; store.remove(source) }

    /** Called only by recursive-task workers, never by rendering or ordinary tree expansion. */
    fun observe(root: XFile, trigger: String): ScanObservation? {
        if (locked()) return null
        val fs = FsRegistry.of(root)
        if (fs is SearchSource) return null
        val permissionState = if (fs is LocalFileSystem) permissions() else null
        val elevation = LocalFileSystem.elevation
        val binding = if (fs is LocalFileSystem) {
            if (elevation != null && (Privileged.active == Privileged.OFF || Privileged.uid < 0)) return null
            val selected = File(root.path).canonicalPath
            val reported = volumes().map { it.copy(directory = File(it.directory).canonicalPath) }
            val volume = reported.filter { contains(it.directory, selected) }.maxByOrNull { it.directory.length } ?: return null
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
                require(reported.none { it.identity != volume.identity && contains(it.directory, canonical) })
                key
            }, { LocalFileSystem.elevation === elevation && Privileged.active == mode && Privileged.uid == uid }, {
                File(root.path).canonicalPath == selected && volumes().any {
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
            }, { ConnectionStore.indexBindingCurrent(id) }, { true })
        }
        if (binding.source in revoked) return null
        val observer = FileIndexObservation.begin(store.open(binding.source), root, trigger,
            { file -> binding.metadata(file) }, binding.key) ?: return null
        return object : ScanObservation {
            private var ended = false
            private fun valid() = !locked() && binding.source !in revoked && binding.valid() &&
                runCatching { FsRegistry.of(root) === fs }.getOrDefault(false)
            private fun ready(): Boolean {
                if (ended) return false
                val allowed = try { valid() } catch (e: Exception) {
                    ended = true
                    observer.finished(IndexAttempt.CANCELLED)
                    if (e is java.util.concurrent.CancellationException) throw e
                    return false
                }
                if (allowed) return true
                ended = true
                observer.finished(IndexAttempt.CANCELLED)
                return false
            }
            override fun entry(parent: XFile, file: XFile) { if (ready()) observer.entry(parent, file) }
            override fun listed(directory: XFile, state: ListingState, completedAtMs: Long) {
                if (ready()) observer.listed(directory, state, completedAtMs)
            }
            override fun finished(outcome: IndexAttempt) {
                if (!ready()) return
                ended = true
                // Permission/grant changes during traversal cannot activate this binding.
                val allowed = try { (permissionState == null || permissions() == permissionState) && binding.finishValid() } catch (e: Exception) {
                    observer.finished(IndexAttempt.CANCELLED)
                    if (e is java.util.concurrent.CancellationException) throw e
                    return
                }
                observer.finished(if (allowed) outcome else IndexAttempt.CANCELLED)
            }
        }
    }

    internal fun repository(source: FileIndexSource): FileIndexRepository {
        check(source !in revoked)
        return store.open(source)
    }

    override fun close() { if (storage.isInitialized()) storage.value.close() }

    private class Binding(
        val source: FileIndexSource,
        val backend: String,
        val key: (XFile) -> String,
        val valid: () -> Boolean,
        val finishValid: () -> Boolean,
    ) {
        fun metadata(file: XFile): IndexEntry {
            val mode = file.unixMode?.and(0xF000)
            val kind = when {
                file.isSymbolicLink -> IndexKind.SYMLINK
                file.isDir -> IndexKind.DIRECTORY
                mode != null && mode != 0x8000 -> IndexKind.SPECIAL
                backend == "file" && file.unixMode == null && !file.canRead -> IndexKind.UNSUPPORTED
                else -> IndexKind.FILE
            }
            // Several network listings use zero for both absent and empty lengths.
            // Retain that ambiguity until the backend exposes availability explicitly.
            val zeroKnown = backend == "smb" || (backend == "file" && file.unixMode != null)
            val size = file.size.takeIf { it > 0 || (it == 0L && zeroKnown) }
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
