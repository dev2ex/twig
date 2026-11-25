package com.twig.app.index

import com.twig.core.XFile
import java.io.Closeable

/** Request-scoped reader with live-backend or private-library authorization. All methods, including close, belong on workers. */
internal class AuthorizedIndexRead(
    val selection: IndexSelection,
    private val reader: FileIndexReader,
    val file: (IndexEntry) -> XFile,
    private val probeDirectory: (XFile) -> Unit,
    private val checkAccess: (Boolean) -> Unit,
) : Closeable {
    fun validate() { checkAccess(true); reader.validate() }
    fun probe(file: XFile) { validate(); probeDirectory(file); validate() }
    fun totals(): IndexTotals { validate(); return reader.totals().also { validate() } }
    fun forEach(filter: IndexFilter = IndexFilter(), limit: Int = Int.MAX_VALUE,
        matches: (String) -> Boolean = { true }, checkpoint: () -> Unit = {},
        rulesListed: ((IndexEntry, List<IndexEntry>) -> Unit)? = null,
        excludeDirectory: (IndexEntry) -> Boolean = { false }, maxDepth: Int = Int.MAX_VALUE,
        nameLikes: List<String> = emptyList(),
        visit: (IndexEntry, String, IndexScanState, Long?) -> Unit,
    ): Boolean {
        validate()
        return reader.forEach(filter, limit, { checkpoint(); checkAccess(false); reader.validate() }, matches,
            rulesListed, excludeDirectory, maxDepth, nameLikes, visit).also { validate() }
    }
    fun directory(key: String = selection.candidate.directoryKey): IndexDirectory {
        validate()
        return reader.directory(key).also { validate() }
    }
    fun directories(key: String, checkpoint: () -> Unit, visit: (IndexDirectory) -> Unit) {
        validate()
        reader.directories(key, { checkpoint(); checkAccess(false); reader.validate() }, visit)
        validate()
    }
    fun children(key: String, limit: Int, checkpoint: () -> Unit, visit: (IndexEntry) -> Unit): Boolean {
        validate()
        return reader.children(key, limit, { checkpoint(); checkAccess(false); reader.validate() }, visit).also { validate() }
    }
    override fun close() = reader.close()
}
