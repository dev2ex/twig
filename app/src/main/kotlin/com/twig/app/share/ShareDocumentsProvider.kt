package com.twig.app.share

import android.content.Context
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import com.twig.app.OpenFiles
import com.twig.app.R
import com.twig.fs.local.LocalFileSystem
import java.io.FileNotFoundException

class ShareDocumentsProvider : DocumentsProvider() {
    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): MatrixCursor {
        val rows = MatrixCursor(projection ?: ROOT_COLUMNS)
        val session = WebShare.session ?: return rows
        val docs = session.documents ?: return rows
        rows.newRow()
            .add(Root.COLUMN_ROOT_ID, docs.rootId)
            .add(Root.COLUMN_DOCUMENT_ID, docs.rootId)
            .add(Root.COLUMN_TITLE, context!!.getString(R.string.app_name))
            .add(Root.COLUMN_SUMMARY, session.scopeLabel)
            .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_IS_CHILD)
            .add(Root.COLUMN_ICON, R.drawable.ic_launcher)
        return rows
    }

    private fun <T> access(block: (ShareDocuments) -> T): T {
        val docs = WebShare.session?.documents ?: throw FileNotFoundException()
        // The framework has checked the URI grant. Nested SAF calls use Twig's own grants.
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            LocalFileSystem.withoutElevation { block(docs) }
        } catch (e: Exception) {
            throw FileNotFoundException().apply { initCause(e) }
        } finally {
            android.os.Binder.restoreCallingIdentity(identity)
        }
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?) = access { docs ->
        MatrixCursor(projection ?: COLUMNS).apply {
            append(docs.resolve(documentId))
            docs.checkActive()
        }
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?) =
        access { docs ->
            MatrixCursor(projection ?: COLUMNS).apply {
                docs.children(docs.resolve(parentDocumentId)).forEach { append(it) }
                docs.checkActive()
            }
        }

    private fun MatrixCursor.append(entry: ShareDocuments.Entry) {
        val file = entry.file
        val dir = file == null || file.isDir
        newRow()
            .add(Document.COLUMN_DOCUMENT_ID, entry.id)
            .add(Document.COLUMN_DISPLAY_NAME, entry.name)
            .add(Document.COLUMN_MIME_TYPE, if (dir) Document.MIME_TYPE_DIR else OpenFiles.mimeOf(entry.name))
            .add(Document.COLUMN_FLAGS, 0)
            .add(Document.COLUMN_SIZE, file?.size?.takeIf { !dir && it >= 0 })
            .add(Document.COLUMN_LAST_MODIFIED, file?.lastModified?.takeIf { it > 0 })
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        if (!documentId.startsWith("$parentDocumentId/")) return false
        return try {
            access { docs ->
                docs.resolve(documentId)
                docs.checkActive()
                true
            }
        } catch (_: FileNotFoundException) {
            false
        }
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (mode != "r" || android.os.Build.VERSION.SDK_INT < 26) throw FileNotFoundException()
        signal?.throwIfCanceled()
        return access { docs ->
            val reader = docs.open(documentId)
            try {
                context!!.getSystemService(StorageManager::class.java)!!.openProxyFileDescriptor(
                    ParcelFileDescriptor.MODE_READ_ONLY, Callback(reader), ShareDocuments.io,
                )
            } catch (e: Exception) {
                reader.release()
                throw e
            }
        }
    }

    @android.annotation.TargetApi(26)
    private class Callback(private val reader: ShareDocuments.Reader) : ProxyFileDescriptorCallback() {
        private fun <T> request(block: () -> T): T = try {
            LocalFileSystem.withoutElevation(block)
        } catch (_: Exception) {
            throw ErrnoException("read", OsConstants.EIO)
        }

        override fun onGetSize() = request { reader.size() }
        override fun onRead(offset: Long, size: Int, data: ByteArray) = request { reader.read(offset, size, data) }
        override fun onRelease() = LocalFileSystem.withoutElevation { reader.release() }
    }

    companion object {
        private val ROOT_COLUMNS = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY, Root.COLUMN_FLAGS, Root.COLUMN_ICON)
        private val COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)

        fun notifyRoots(ctx: Context) {
            val uri = DocumentsContract.buildRootsUri("${ctx.packageName}.documents")
            runCatching { ctx.contentResolver.notifyChange(uri, null) }
        }
    }
}
