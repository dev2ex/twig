package com.twig.app.ui

import android.content.Context
import android.content.Intent
import com.twig.app.OpenFiles
import com.twig.core.XFile
import com.twig.app.ui.largeeditor.LargeEditorActivity

/** Stable entry point for the unified native viewer/editor, including existing shortcuts. */
class TextViewerActivity : LargeEditorActivity() {
    companion object {
        fun start(context: Context, file: XFile, preview: Boolean = OpenFiles.isPreviewable(file), edit: Boolean = false, previewFormat: String? = null) {
            context.startActivity(Intent(context, TextViewerActivity::class.java)
                .putExtra("scheme", file.scheme).putExtra("path", file.path).putExtra("name", file.name)
                .putExtra("size", file.size).putExtra("modified", file.lastModified)
                .putExtra("preview", preview || previewFormat != null).putExtra("previewFormat", previewFormat).putExtra("edit", edit))
        }
    }
}
