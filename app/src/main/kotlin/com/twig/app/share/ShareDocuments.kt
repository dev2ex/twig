package com.twig.app.share

import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import com.twig.app.Connections
import com.twig.core.FsRegistry
import com.twig.core.RandomSource
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest

/** One read-only SAF view. Only the virtual all-sources root has no backing file. */
internal class ShareDocuments(
    private val root: ShareRoot,
    private val scope: ShareScope,
    private val label: String,
) {
    data class Entry(val id: String, val name: String, val file: XFile?)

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

    fun children(parent: Entry): Sequence<Entry> {
        val dir = parent.file
        if (dir == null) return root.sources().asSequence().mapNotNull { source ->
            val f = XFile(source.scheme, source.basePath, isDir = true)
            if (!root.canPublishDocument(f)) return@mapNotNull null
            Entry("${parent.id}/${key(f.scheme, f.path)}", source.label, f)
        }
        if (!dir.isDir) throw FileNotFoundException()
        return root.list(dir).asSequence().filter {
            !it.isSymbolicLink && it.name.isNotEmpty() && it.name != "." && it.name != ".." && '/' !in it.name
        }.map { Entry("${parent.id}/${key(it.scheme, it.path)}", it.name, it) }
    }

    @Volatile private var closed = false
    private val handles = mutableSetOf<Reader>()

    fun checkActive() {
        if (closed) throw FileNotFoundException()
    }

    fun open(id: String): Reader {
        checkActive()
        val file = resolve(id).file?.takeUnless { it.isDir } ?: throw FileNotFoundException()
        val source = FsRegistry.of(file).openRandom(file)
        try {
            val reader = Reader(source, if (file.size > 0) file.size else source.length())
            synchronized(handles) {
                checkActive()
                handles.add(reader)
            }
            return reader
        } catch (e: Exception) {
            source.close()
            throw e
        }
    }

    inner class Reader(private val source: RandomSource, private val length: Long) {
        fun size(): Long {
            checkActive()
            return length
        }

        fun read(offset: Long, size: Int, data: ByteArray): Int {
            var read = 0
            checkActive()
            while (read < size) {
                val n = source.readAt(offset + read, data, read, size - read)
                checkActive()
                if (n <= 0) break
                read += n
            }
            return read
        }

        fun release() {
            if (synchronized(handles) { handles.remove(this) }) runCatching { source.close() }
        }
    }

    fun close() {
        closed = true
        val pending = synchronized(handles) { handles.toList() }
        // Serialize close with proxy reads, never block the stop button on remote I/O.
        if (pending.isNotEmpty()) io.post {
            LocalFileSystem.withoutElevation { pending.forEach { it.release() } }
        }
    }

    companion object {
        val io by lazy { Handler(HandlerThread("twig-saf").apply { start() }.looper) }
    }
}
