package com.twig.app.share

import android.os.Handler
import android.os.HandlerThread
import android.provider.DocumentsContract.Document
import android.util.Base64
import com.twig.app.Connections
import com.twig.app.SafFileSystem
import com.twig.app.isMovableSource
import com.twig.core.FsRegistry
import com.twig.core.RandomSource
import com.twig.core.RandomWriteHandle
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest

/** One session-bound SAF view. Only the virtual all-sources root has no backing file. */
internal class ShareDocuments(
    private val root: ShareRoot,
    private val scope: ShareScope,
    private val label: String,
    val readOnly: Boolean = true,
) {
    data class Entry(val id: String, val name: String, val file: XFile?, val providerFlags: Int? = null)

    // IDs survive restarting the same scope. Never interpret a caller's ID as a backend path.
    private fun key(scheme: String, path: String): String {
        val connection = Connections.ofScheme(scheme)
        val identity = listOf(scheme, connection?.label(), connection?.user, path).joinToString("\u0000")
        val hash = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
        return Base64.encodeToString(hash, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    val rootId = when (scope) {
        ShareScope.AllSources -> "all"
        is ShareScope.Dir -> key(scope.scheme, scope.path)
    }

    fun resolve(id: String): Entry {
        checkActive()
        val parts = id.split('/')
        if (parts.first() != rootId) throw FileNotFoundException()
        val base = when (scope) {
            ShareScope.AllSources -> null
            is ShareScope.Dir -> {
                if (key(scope.scheme, scope.path) != rootId) throw FileNotFoundException()
                root.resolve("/", followLinks = false)?.takeIf(root::canPublishDocument) ?: throw FileNotFoundException()
            }
        }
        var entry = Entry(rootId, label, base)
        for (part in parts.drop(1)) {
            if (part.isEmpty()) throw FileNotFoundException()
            val nextId = "${entry.id}/$part"
            entry = children(entry).firstOrNull { it.id == nextId } ?: throw FileNotFoundException()
            // A cached local row may have been replaced by a link since the last listing.
            val f = entry.file!!
            if (!root.canPublishDocument(f) || (f.scheme == "file" && File(f.path).canonicalFile != File(f.path).absoluteFile)) {
                throw FileNotFoundException()
            }
        }
        return entry
    }

    fun children(parent: Entry, includeFlags: Boolean = false): Sequence<Entry> {
        val dir = parent.file
        if (dir == null) return root.sources().asSequence().mapNotNull { source ->
            val f = XFile(source.scheme, source.basePath, isDir = true)
            if (!root.canPublishDocument(f)) return@mapNotNull null
            Entry("${parent.id}/${key(f.scheme, f.path)}", source.label, f)
        }
        if (!dir.isDir) throw FileNotFoundException()
        val saf = if (includeFlags && !readOnly) FsRegistry.of(dir) as? SafFileSystem else null
        val flags = if (saf == null) null else HashMap<String, Int>()
        val children = saf?.listWithFlags(dir, flags) ?: root.list(dir)
        return children.asSequence().filter {
            !it.isSymbolicLink && it.name.isNotEmpty() && it.name != "." && it.name != ".." && '/' !in it.name
        }.map { Entry("${parent.id}/${key(it.scheme, it.path)}", it.name, it, flags?.get(it.path)) }
    }

    @Volatile private var closed = false
    private val handles = mutableSetOf<Handle>()
    private val mutations = Any()

    fun checkActive() {
        if (closed) throw FileNotFoundException()
    }

    private fun isMount(id: String) = id == rootId ||
        (scope === ShareScope.AllSources && id.substringBeforeLast('/') == rootId)

    fun canCreate(): Boolean = !readOnly && when (scope) {
        ShareScope.AllSources -> root.sources().any { root.writable(XFile(it.scheme, it.basePath, true)) }
        is ShareScope.Dir -> flags(resolve(rootId)) and Document.FLAG_DIR_SUPPORTS_CREATE != 0
    }

    fun flags(entry: Entry): Int {
        val file = entry.file ?: return 0
        if (readOnly || !root.writable(file) || !file.isWritable) return 0
        var allowed = if (file.isDir) Document.FLAG_DIR_SUPPORTS_CREATE else Document.FLAG_SUPPORTS_WRITE
        if (!isMount(entry.id) && file.isMovableSource() && !root.protectsPrivateData(file)) {
            allowed = allowed or Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_DELETE
        }
        val fs = FsRegistry.of(file)
        return if (fs is SafFileSystem) allowed and (entry.providerFlags ?: fs.documentFlags(file)) else allowed
    }

    private fun requireWrite(id: String, flag: Int): XFile {
        check(!readOnly)
        val entry = resolve(id)
        check(flags(entry) and flag != 0)
        checkActive()
        return requireNotNull(entry.file)
    }

    private fun parent(id: String): XFile =
        requireNotNull(resolve(id.substringBeforeLast('/')).file)

    private fun nameAvailable(dir: XFile, name: String, source: XFile? = null) {
        require(name.isNotBlank() && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() })
        // Include hidden symlinks and private entries when checking for collisions.
        check(FsRegistry.of(dir).list(dir).none {
            val sameEntry = source != null && it.scheme == source.scheme && it.path == source.path
            !sameEntry && it.name.equals(name, ignoreCase = true)
        })
        checkActive()
    }

    private fun <T> mutate(block: () -> T): T = synchronized(mutations) {
        checkActive()
        check(!readOnly)
        root.invalidateAll()
        try { block() } finally { root.invalidateAll() }
    }

    fun create(parentId: String, name: String, directory: Boolean): String = mutate {
        val dir = requireWrite(parentId, Document.FLAG_DIR_SUPPORTS_CREATE)
        val fs = FsRegistry.of(dir)
        nameAvailable(dir, name)
        val created = if (directory) fs.mkdir(dir, name) else {
            val target = fs.createFile(dir, name)
            check(root.canPublishDocument(target))
            if (target.scheme == "file") {
                check(File(target.path).createNewFile())
            } else if (target.scheme != SafFileSystem.SCHEME) {
                FsRegistry.of(target).openOutput(target).close()
            }
            target
        }
        "$parentId/${key(created.scheme, created.path)}"
    }

    private fun checkIdle(id: String, file: XFile) = synchronized(handles) {
        check(handles.none {
            it.writer != null && (it.id.startsWith("$id/") ||
                (it.file.scheme == file.scheme && (it.file.path == file.path ||
                    it.file.path.startsWith(file.path.trimEnd('/') + "/"))))
        })
    }

    fun rename(id: String, name: String): String = mutate {
        val file = requireWrite(id, Document.FLAG_SUPPORTS_RENAME)
        if (name == file.name) return@mutate id
        checkIdle(id, file)
        nameAvailable(parent(id), name, source = file)
        val result = FsRegistry.of(file).rename(file, name)
        "${id.substringBeforeLast('/')}/${key(result.scheme, result.path)}"
    }

    fun delete(id: String) = mutate {
        val file = requireWrite(id, Document.FLAG_SUPPORTS_DELETE)
        checkIdle(id, file)
        checkActive()
        FsRegistry.of(file).delete(file)
    }

    fun open(id: String, mode: String = "r"): Handle {
        if (mode == "r") {
            val file = resolve(id).file?.takeUnless { it.isDir } ?: throw FileNotFoundException()
            return register(id, file, mode, null)
        }
        require(mode in setOf("w", "wt", "wa", "rw", "rwt"))
        return mutate {
            val file = requireWrite(id, Document.FLAG_SUPPORTS_WRITE)
            checkIdle(id, file)
            val dir = parent(id)
            checkActive()
            val writer = openShareWriter(FsRegistry.of(file), file, dir, mode, ::checkActive)
            register(id, file, mode, writer)
        }
    }

    private fun register(id: String, file: XFile, mode: String, writer: RandomWriteHandle?): Handle {
        var source: RandomSource? = null
        try {
            if (mode.startsWith("r")) source = FsRegistry.of(file).openRandom(file)
            val length = when (mode) {
                "w", "wt", "rwt" -> 0L
                else -> writer?.length() ?: file.size.takeIf { it > 0 } ?: source!!.length()
            }
            val handle = Handle(id, file, mode, source, writer, length)
            synchronized(handles) {
                checkActive()
                handles.add(handle)
            }
            return handle
        } catch (e: Exception) {
            runCatching { source?.close() }
            runCatching { writer?.close() }
            throw e
        }
    }

    inner class Handle(
        val id: String,
        val file: XFile,
        private val mode: String,
        private val source: RandomSource?,
        val writer: RandomWriteHandle?,
        private var length: Long,
    ) {
        private var failed = false
        private var released = false
        private var dirty = false

        private fun ready() {
            checkActive()
            check(!failed)
        }

        fun size(): Long {
            ready()
            return length
        }

        fun read(offset: Long, size: Int, data: ByteArray): Int {
            var read = 0
            ready()
            val input = requireNotNull(source)
            while (read < size) {
                val n = input.readAt(offset + read, data, read, size - read)
                checkActive()
                if (n <= 0) break
                read += n
            }
            return read
        }

        // Do not replay a failed mutation, even from onRelease after an fsync error.
        private fun <T> edit(block: (RandomWriteHandle) -> T): T {
            ready()
            try {
                return block(requireNotNull(writer))
            } catch (e: Exception) {
                failed = true
                throw e
            } finally {
                root.invalidateAll()
            }
        }

        @Synchronized
        fun activate() {
            ready()
            if (mode == "w" || mode == "wt" || mode == "rwt") edit {
                it.truncate(0)
                length = 0
                dirty = true
            }
        }

        fun write(offset: Long, size: Int, data: ByteArray): Int = edit { output ->
            val start = if (mode == "wa") length else offset
            require(start >= 0 && size in 0..data.size && start <= Long.MAX_VALUE - size)
            var done = 0
            while (done < size) {
                checkActive()
                val n = output.writeAt(start + done, data, done, size - done)
                check(n in 1..(size - done))
                done += n
                dirty = true
                length = maxOf(length, start + done)
            }
            checkActive()
            done
        }

        fun sync(): Boolean {
            ready()
            if (!dirty) return true
            return edit {
                val stable = it.sync()
                dirty = false
                stable
            }
        }

        @Synchronized
        fun release(commit: Boolean = true) {
            if (released) return
            released = true
            try {
                if (dirty && !failed) {
                    if (commit && !closed) sync()
                    else if (writer is SequentialWriter) root.saveFailed(file.name)
                }
            } catch (_: Exception) {
                root.saveFailed(file.name)
            } finally {
                runCatching { source?.close() }
                runCatching { writer?.close() }.onFailure { root.saveFailed(file.name) }
                synchronized(handles) { handles.remove(this) }
                failed = true
            }
        }
    }

    fun close() {
        closed = true
        val pending = synchronized(handles) { handles.toList() }
        // Serialize close with proxy reads, never block the stop button on remote I/O.
        if (pending.isNotEmpty()) io.post {
            LocalFileSystem.withoutElevation { pending.forEach { it.release(commit = false) } }
        }
    }

    companion object {
        val io by lazy { Handler(HandlerThread("twig-saf").apply { start() }.looper) }
    }
}
