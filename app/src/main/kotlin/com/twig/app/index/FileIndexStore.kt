package com.twig.app.index

import android.content.Context
import java.io.Closeable
import java.io.File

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
    private var closed = false

    init { require(perSourceBudgetBytes > 0) }

    @Synchronized fun open(source: FileIndexSource): FileIndexRepository {
        check(!closed)
        discardMissing(source)
        repositories[source]?.let { check(!it.retired) { "File index source is being removed" }; return it }
        return repositories.getOrPut(source) {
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

    @Synchronized internal fun openExisting(source: FileIndexSource): FileIndexRepository? {
        check(!closed)
        discardMissing(source)
        if (repositories[source]?.retired == true) return null
        if (!File(directory, "${source.id}.db").exists()) return null
        return open(source)
    }

    /** Catalog only the app-private databases; never inspect indexed storage. */
    @Synchronized internal fun sources(): List<FileIndexSource> = directory.listFiles().orEmpty().mapNotNull { file ->
        val id = file.name.removeSuffix(".db")
        if (file.extension == "db" && id.length == 64 && id.all { it in '0'..'9' || it in 'a'..'f' })
            FileIndexSource.stored(id) else null
    }.sortedBy { it.id }

    /** A manually deleted database must not leave future scans writing to an unlinked handle. */
    private fun discardMissing(source: FileIndexSource) {
        val repository = repositories[source] ?: return
        if (!repository.retired && !repository.file.exists()) remove(source)
    }

    /** Conservative invalidation also covers databases not opened in this process. */
    @Synchronized internal fun markAllChanged() {
        for (file in directory.listFiles().orEmpty()) {
            val id = file.name.removeSuffix(".db")
            if (file.extension != "db" || id.length != 64 || id.any { it !in '0'..'9' && it !in 'a'..'f' }) continue
            val source = FileIndexSource.stored(id)
            if (repositories[source]?.retired != true) open(source).markChanged()
        }
    }

    /** Hide immediately; deletion waits for producers/readers to release their revision. */
    @Synchronized fun remove(source: FileIndexSource, removed: () -> Unit = {}) {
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

    @Synchronized override fun close() {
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
