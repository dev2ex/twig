package com.twig.app

import android.content.Context
import android.net.Uri
import android.system.OsConstants
import android.system.StructStat
import com.twig.core.FileSystem
import com.twig.core.XFile
import java.io.IOException

/** Read-only view of recovery payloads, rendered by the ordinary expandable pane tree. */
class TrashFileSystem(private val ctx: Context, val store: TrashStore = TrashStore(ctx)) : FileSystem {
    override val scheme = "trash"
    override val displayName get() = ctx.getString(R.string.trash_title)
    data class Item(val entry: TrashStore.Entry, val relative: String)
    internal data class RootListing(val children: List<XFile>, val notices: List<String>)
    @Volatile private var entries = emptyMap<String, TrashStore.Entry>()
    @Volatile var notices: List<String> = emptyList()
        private set
    override fun root() = XFile(scheme, "/", true, canWrite = false, displayName = displayName)
    private fun failure(path: String): Nothing = throw IOException(ctx.getString(R.string.trash_failed, path))
    private fun token(entry: TrashStore.Entry) = Uri.encode(entry.directory.path)
    private val order = compareBy<XFile> { !it.isDir }.thenBy { it.name.lowercase() }
    /** Listing metadata only: row binding must not stat or scan storage on the UI thread. */
    fun deletedAt(file: XFile): Long? = if (file.scheme == scheme)
        entries[file.path.removePrefix("/").substringBefore('/')]?.deletedAt?.takeIf { it > 0 }
        else null

    fun item(file: XFile): Item = locate(file).also { store.payload(it.entry, it.relative) }

    private fun locate(file: XFile): Item {
        if (file.scheme != scheme || file.path == "/") failure(file.path)
        val parts = file.path.removePrefix("/").split('/', limit = 2)
        val entry = entries[parts[0]] ?: store.snapshot().entries.associateBy(::token).let {
            entries = it
            it[parts[0]] ?: failure(file.path)
        }
        return Item(entry, parts.getOrElse(1) { "" })
    }

    private fun path(entry: TrashStore.Entry, relative: String): String =
        "/${token(entry)}" + if (relative.isEmpty()) "" else "/$relative"

    private fun node(path: String, name: String, stat: StructStat): XFile {
        val directory = OsConstants.S_ISDIR(stat.st_mode)
        return XFile(scheme, path, directory, size = if (directory) 0 else stat.st_size,
            lastModified = stat.st_mtime * 1000,
            canRead = directory || OsConstants.S_ISREG(stat.st_mode), canWrite = false,
            displayName = name)
    }

    override fun resolve(path: String): XFile {
        if (path == "/") return root()
        val (entry, relative) = locate(XFile(scheme, path, false))
        val payload = store.inspectPayload(entry, relative)
        return node(path(entry, relative), if (relative.isEmpty()) entry.name else payload.file.name, payload.stat)
    }

    @Synchronized
    internal fun listRoot(): RootListing {
        val snapshot = store.snapshot()
        val warnings = snapshot.damaged.map { ctx.getString(R.string.trash_invalid, it) }
        val children = snapshot.entries.map { entry ->
            node(path(entry, ""), entry.name, store.inspectPayload(entry, "").stat)
        }.sortedWith(order)
        entries = snapshot.entries.associateBy(::token)
        notices = warnings
        return RootListing(children, warnings)
    }

    override fun list(dir: XFile): List<XFile> {
        if (dir.path == "/") return listRoot().children
        val (entry, relative) = locate(dir)
        val parentPath = path(entry, relative)
        return store.listPayload(entry, relative).map { (child, stat) ->
            node("$parentPath/${child.name}", child.name, stat)
        }.sortedWith(order)
    }

    private fun regularPayload(file: XFile): TrashStore.Payload {
        val (entry, relative) = locate(file)
        val payload = store.inspectPayload(entry, relative)
        if (!OsConstants.S_ISREG(payload.stat.st_mode)) failure(file.path)
        return payload
    }

    override fun openInput(file: XFile): java.io.InputStream = regularPayload(file).file.inputStream()

    /** Local decoder input only; retain the original name for type detection and thumbnail keys. */
    fun thumbnailSource(file: XFile): XFile =
        file.copy(scheme = "file", path = regularPayload(file).file.path, displayName = file.name)

    override fun exists(file: XFile) = runCatching { resolve(file.path) }.isSuccess
    override fun writable() = false
    override fun openOutput(file: XFile, append: Boolean): java.io.OutputStream = failure(file.path)
    override fun mkdir(parent: XFile, name: String): XFile = failure(parent.path)
    override fun delete(file: XFile): Unit = failure(file.path)
    override fun rename(file: XFile, newName: String): XFile = failure(file.path)
}
