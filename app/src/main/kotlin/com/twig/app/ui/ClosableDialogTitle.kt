package com.twig.app.ui

import android.content.Context
import android.content.DialogInterface
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import com.twig.app.R

internal class ClosableDialogTitle(context: Context, @StringRes titleRes: Int) : LinearLayout(context) {
    private val closeButton: ImageButton

    init {
        val density = resources.displayMetrics.density
        val touchSize = (48 * density).toInt()
        gravity = Gravity.CENTER_VERTICAL
        setPaddingRelative((24 * density).toInt(), (8 * density).toInt(), (12 * density).toInt(), 0)
        val title = TextView(context).apply {
            setText(titleRes)
            setTextAppearance(androidx.appcompat.R.style.TextAppearance_AppCompat_Title)
            ViewCompat.setAccessibilityHeading(this, true)
        }
        closeButton = ImageButton(context, null, android.R.attr.borderlessButtonStyle).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(title.currentTextColor)
            contentDescription = context.getString(R.string.dialog_close)
        }
        addView(title, LayoutParams(0, WRAP_CONTENT, 1f))
        addView(closeButton, LayoutParams(touchSize, touchSize))
    }

    fun closeDialogOnClick(dialog: DialogInterface) {
        closeButton.setOnClickListener { dialog.cancel() }
    }
}
