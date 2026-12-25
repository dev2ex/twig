package com.twig.app.ui

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AlertDialog
import com.twig.app.Prefs
import com.twig.app.R

/** Shared editor/Hex choice; fixed theme indices remain stable in saved preferences. */
object CodeColorTheme {
    const val FOLLOW_APP = -1

    fun resolve(context: Context): CodeHighlighter.Theme {
        val choice = Prefs.codeTheme(context)
        if (choice in CodeHighlighter.THEMES.indices) return CodeHighlighter.THEMES[choice]
        val dark = context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        return CodeHighlighter.THEMES.first { it.name == if (dark) "Monokai" else "GitHub Light" }
    }

    fun pick(context: Context, onChanged: () -> Unit) {
        val names = arrayOf(context.getString(R.string.viewer_theme_follow_app)) +
            CodeHighlighter.THEMES.map { it.name }
        val choice = Prefs.codeTheme(context).takeIf { it in CodeHighlighter.THEMES.indices } ?: FOLLOW_APP
        AlertDialog.Builder(context)
            .setTitle(R.string.viewer_theme)
            .setSingleChoiceItems(names, choice + 1) { dialog, which ->
                Prefs.setCodeTheme(context, which - 1)
                onChanged()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
