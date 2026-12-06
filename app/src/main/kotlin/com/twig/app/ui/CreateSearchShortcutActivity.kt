package com.twig.app.ui

import android.content.Intent
import android.os.Bundle
import com.twig.app.MainActivity
import com.twig.app.R
import com.twig.app.TwigActivity

class CreateSearchShortcutActivity : TwigActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action != Intent.ACTION_CREATE_SHORTCUT) {
            finish()
            return
        }

        SecurityUi.gate(this) {
            val target = MainActivity.instantSearchIntent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            setResult(RESULT_OK, launcherShortcutResult(this, getText(R.string.action_search), target,
                R.drawable.ic_shortcut_search))
            finish()
        }
    }
}
