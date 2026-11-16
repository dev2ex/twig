package com.twig.app.index

import com.twig.core.XFile
import java.io.Closeable

/** Request-scoped generation lease. All methods, including close, belong on workers. */
internal class AuthorizedIndexRead(
    val selection: IndexSelection,
    private val reader: FileIndexReader,
    val file: (IndexEntry) -> XFile,
    private val probeDirectory: (XFile) -> Unit,
    private val checkAccess: (Boolean) -> Unit,
) : Closeable {
    fun validate() = checkAccess(true)
    fun probe(file: XFile) { validate(); probeDirectory(file); validate() }
    fun totals(): IndexTotals { validate(); return reader.totals().also { validate() } }
    fun forEach(filter: IndexFilter = IndexFilter(), limit: Int = Int.MAX_VALUE,
        matches: (String) -> Boolean = { true }, checkpoint: () -> Unit = {},
        visit: (IndexEntry, String, IndexCoverage, Long?) -> Unit,
    ): Boolean {
        validate()
        return reader.forEach(filter, limit, { checkpoint(); checkAccess(false) }, matches, visit).also { validate() }
    }
    fun children(key: String, limit: Int, checkpoint: () -> Unit, visit: (IndexEntry) -> Unit): Boolean {
        validate()
        return reader.children(key, limit, { checkpoint(); checkAccess(false) }, visit).also { validate() }
    }
    override fun close() = reader.close()
}
