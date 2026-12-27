package com.twig.app

import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged

/** Bind after showing the dialog so prefilled connections are validated immediately. */
internal fun AlertDialog.enableServerSaveWhen(vararg fields: EditText, valid: () -> Boolean) {
    val ok = getButton(AlertDialog.BUTTON_POSITIVE)
    fields.forEach { field ->
        field.doAfterTextChanged { ok.isEnabled = valid() }
    }
    ok.isEnabled = valid()
}
