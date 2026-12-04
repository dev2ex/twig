package com.twig.app.ui

import android.content.Context
import android.content.DialogInterface
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import com.twig.app.R

internal class ClosableDialogTitle(
    context: Context,
    titleText: CharSequence,
    @DrawableRes actionIconRes: Int = R.drawable.ic_close,
    @StringRes actionDescriptionRes: Int = R.string.dialog_close,
) : LinearLayout(context) {
    constructor(
        context: Context,
        @StringRes titleRes: Int,
        @DrawableRes actionIconRes: Int = R.drawable.ic_close,
        @StringRes actionDescriptionRes: Int = R.string.dialog_close,
    ) : this(context, context.getText(titleRes), actionIconRes, actionDescriptionRes)

    private val actionButton: ImageButton

    init {
        val density = resources.displayMetrics.density
        val touchSize = (48 * density).toInt()
        gravity = Gravity.CENTER_VERTICAL
        setPaddingRelative((24 * density).toInt(), (8 * density).toInt(), (12 * density).toInt(), 0)
        val title = TextView(context).apply {
            text = titleText
            setTextAppearance(androidx.appcompat.R.style.TextAppearance_AppCompat_Title)
            ViewCompat.setAccessibilityHeading(this, true)
        }
        actionButton = ImageButton(context, null, android.R.attr.borderlessButtonStyle).apply {
            setImageResource(actionIconRes)
            setColorFilter(title.currentTextColor)
            contentDescription = context.getString(actionDescriptionRes)
        }
        addView(title, LayoutParams(0, WRAP_CONTENT, 1f))
        addView(actionButton, LayoutParams(touchSize, touchSize))
    }

    fun setOnActionClick(action: () -> Unit) {
        actionButton.setOnClickListener { action() }
    }

    fun hideAction() {
        actionButton.visibility = GONE
    }

    fun closeDialogOnClick(dialog: DialogInterface) {
        setOnActionClick { dialog.cancel() }
    }
}
