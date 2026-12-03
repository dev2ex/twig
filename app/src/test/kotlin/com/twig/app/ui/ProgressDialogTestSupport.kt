package com.twig.app.ui

import android.app.Dialog
import android.view.View
import com.twig.app.R

internal fun Dialog.backgroundAction(): View {
    val matches = ArrayList<View>()
    window!!.decorView.findViewsWithText(
        matches,
        context.getString(R.string.transfer_background),
        View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION,
    )
    return matches.single()
}
