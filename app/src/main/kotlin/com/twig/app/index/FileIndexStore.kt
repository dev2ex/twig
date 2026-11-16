package com.twig.app.index

import android.content.Context
import java.io.Closeable
import java.io.File

/**
 * Worker-owned store, shared by all producers/readers. A binding adapter must
 * establish current access before calling open; this class cannot authorize it.
 * Sources without a trustworthy persistent identity must keep using live tasks.
 */
class FileIndexStore(
    context: Context,
    private val perSourceBudgetBytes: Long,
    private val now: () -> Long = System::currentTimeMillis,
) : Closeable {
    private val context = context.applicationContext
    private val directory = File(this.context.noBackupFilesDir, "file-index")
    private val repositories = HashMap<FileIndexSource, FileIndexRepository>()
    private var closed = false

    init { require(perSourceBudgetBytes > 0) }

    @Synchronized fun open(source: FileIndexSource): FileIndexRepository {
        check(!closed)
        return repositories.getOrPut(source) {
            check(directory.isDirectory || directory.mkdirs()) { "Cannot create private file index directory" }
            val file = File(directory, "${source.id}.db")
            // A second store must never mistake a live staging generation for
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
