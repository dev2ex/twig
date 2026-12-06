package com.twig.app.index

import android.content.Context
import java.io.Closeable
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Worker-owned store, shared by all producers/readers. A binding adapter must
 * establish the appropriate access before calling open: live backend access for reuse,
 * or app-private library access for metadata-only management. This class cannot authorize either.
 * Sources without a trustworthy persistent identity must keep using live tasks.
 */
class FileIndexStore(
    context: Context,
    private val perSourceBudgetBytes: Long,
    private val now: () -> Long = System::currentTimeMillis,
) : Closeable {
    private val context = context.applicationContext
    private val directory = File(this.context.noBackupFilesDir, "file-index")
    private val repositories = java.util.concurrent.ConcurrentHashMap<FileIndexSource, FileIndexRepository>()
    private val lock = ReentrantLock()
    private var closed = false

    init { require(perSourceBudgetBytes > 0) }

    fun open(source: FileIndexSource): FileIndexRepository = lock.withLock {
        check(!closed)
        discardMissing(source)
        repositories[source]?.let { check(!it.retired) { "File index source is being removed" }; return it }
        repositories.getOrPut(source) {
            check(directory.isDirectory || directory.mkdirs()) { "Cannot create private file index directory" }
            val file = File(directory, "${source.id}.db")
            // A second store must never mistake a live staged task for
            // process-death debris. Enforce one owner even across store instances.
            synchronized(openFiles) { check(openFiles.add(file.absolutePath)) { "File index source is already open" } }
            try {
                FileIndexRepository(context, file, perSourceBudgetBytes, now)
            } catch (e: Exception) {
                synchronized(openFiles) { openFiles.remove(file.absolutePath) }
                throw e
            }
        }
    }

    internal fun openExisting(source: FileIndexSource, checkpoint: () -> Unit = {}): FileIndexRepository? =
        lock.withCheckpoint(checkpoint) {
            check(!closed)
            discardMissing(source)
            if (repositories[source]?.retired == true || !File(directory, "${source.id}.db").exists()) null
            else open(source)
        }

    /** Catalog only the app-private databases; never inspect indexed storage. */
    internal fun sources(): List<FileIndexSource> = lock.withLock {
        directory.listFiles().orEmpty().mapNotNull { file ->
            val id = file.name.removeSuffix(".db")
            if (file.extension == "db" && id.length == 64 && id.all { it in '0'..'9' || it in 'a'..'f' })
                FileIndexSource.stored(id) else null
        }.sortedBy { it.id }
    }

    /** A manually deleted database must not leave future scans writing to an unlinked handle. */
    private fun discardMissing(source: FileIndexSource) {
        val repository = repositories[source] ?: return
        if (!repository.retired && !repository.file.exists()) remove(source)
    }

    /** Hide immediately; deletion waits for producers/readers to release their revision. */
    fun remove(source: FileIndexSource, removed: () -> Unit = {}): Unit = lock.withLock {
        check(!closed)
        val file = File(directory, "${source.id}.db")
        val repository = repositories[source]
        if (repository != null) {
            repository.retire {
                repository.close()
                deleteFiles(file)
                synchronized(openFiles) { openFiles.remove(file.absolutePath) }
                repositories.remove(source, repository)
                removed()
            }
        } else synchronized(openFiles) {
            check(file.absolutePath !in openFiles) { "File index source is owned by another store" }
            deleteFiles(file)
            removed()
        }
    }

    private fun deleteFiles(file: File) {
        for (suffix in listOf("", "-journal", "-wal", "-shm")) {
            val target = File(file.path + suffix)
            check(!target.exists() || target.delete()) { "Cannot remove private file index" }
        }
    }

    override fun close(): Unit = lock.withLock {
        if (closed) return
        val entries = repositories.entries.iterator()
        while (entries.hasNext()) {
            val repository = entries.next().value
            repository.close()
            synchronized(openFiles) { openFiles.remove(repository.file.absolutePath) }
            entries.remove()
        }
        closed = true
    }

    companion object { private val openFiles = HashSet<String>() }
}
