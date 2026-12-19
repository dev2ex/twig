package com.twig.app.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import com.twig.app.OpenFiles
import com.twig.app.ShareSourceFileSystem
import com.twig.core.XFile
import com.twig.app.ui.largeeditor.LargeEditorActivity

/** Stable entry point for the unified native viewer/editor, including existing shortcuts. */
class TextViewerActivity : LargeEditorActivity() {
    companion object {
        fun start(context: Context, file: XFile, preview: Boolean = OpenFiles.isPreviewable(file), edit: Boolean = false, previewFormat: String? = null) {
            context.startActivity(fileIntent(context, file)
                .putExtra("preview", preview || previewFormat != null).putExtra("previewFormat", previewFormat).putExtra("edit", edit))
        }

        internal fun fileIntent(context: Context, file: XFile): Intent =
            Intent(context, TextViewerActivity::class.java)
                .putExtra("scheme", file.scheme).putExtra("path", file.path).putExtra("name", file.name)
                .putExtra("size", file.size).putExtra("modified", file.lastModified)
                .apply {
                    if (file.scheme == ShareSourceFileSystem.SCHEME && file.path.startsWith("content://")) {
                        val uri = Uri.parse(file.path)
                        data = uri
                        // Each viewer instance needs its own grant when the preceding Activity finishes.
                        for (mode in listOf(Intent.FLAG_GRANT_READ_URI_PERMISSION, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)) {
                            if (context.checkUriPermission(uri, Process.myPid(), Process.myUid(), mode) ==
                                PackageManager.PERMISSION_GRANTED) addFlags(mode)
                        }
                    }
                }
    }
}
