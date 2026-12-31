package com.twig.app

import android.app.ActivityManager
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.twig.app.ui.player.MusicTint
import com.twig.app.ui.StatusBarFullscreen

open class TwigActivity : AppCompatActivity() {
    protected enum class InsetMode { CONTENT, FULLSCREEN_TOGGLE, MEDIA }
    protected open val insetMode = InsetMode.CONTENT
    private var navigation: ColorDrawable? = null
    internal var navigationTint: Int? = null
        set(value) {
            field = value
            if (value != null) navigation?.color = value
        }
    private var taskTitle: CharSequence? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        AppTheme.apply(this)
        super.onCreate(savedInstanceState)
    }

    /**
     * Set this activity's title in Recents. The label is reapplied in [onResume] so that
     * returning from a child activity, which shared the same task and changed its label,
     * does not leave that child's title on this screen.
     */
    protected fun setTaskTitle(title: CharSequence) {
        taskTitle = title
        applyTaskTitle()
    }

    @Suppress("DEPRECATION")
    private fun applyTaskTitle() {
        val title = taskTitle ?: return
        setTaskDescription(ActivityManager.TaskDescription(title.toString()))
    }

    override fun onResume() {
        super.onResume()
        applyTaskTitle()
    }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT < 35 || insetMode == InsetMode.MEDIA) return
        val translucent = TypedValue()
        if (theme.resolveAttribute(android.R.attr.windowIsTranslucent, translucent, true) && translucent.data != 0) return

        WindowCompat.setDecorFitsSystemWindows(window, false)
        val content = findViewById<View>(android.R.id.content)
        val original = Insets.of(content.paddingLeft, content.paddingTop, content.paddingRight, content.paddingBottom)
        val status = ColorDrawable(ContextCompat.getColor(this, R.color.toolbar))
        val nav = ColorDrawable(navigationTint ?: ContextCompat.getColor(this, R.color.bg))
        navigation = nav
        window.isNavigationBarContrastEnforced = false
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = MusicTint.isLight(status.color)
            isAppearanceLightNavigationBars = MusicTint.isLight(nav.color)
        }
        // Transparent system bars expose the window background. Paint only their visible strips,
        // keeping the content background, IME area and landscape cutout padding independent.
        content.overlay.add(status)
        content.overlay.add(nav)
        var height = 0
        var bars = Insets.NONE
        fun positionBars() {
            status.setBounds(0, 0, content.width, height)
            when {
                bars.left > 0 -> nav.setBounds(0, 0, bars.left, content.height)
                bars.right > 0 -> nav.setBounds(content.width - bars.right, 0, content.width, content.height)
                else -> nav.setBounds(0, content.height - bars.bottom, content.width, content.height)
            }
        }
        content.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionBars() }
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            height = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            bars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            positionBars()
            if (insetMode == InsetMode.CONTENT) {
                val safe = StatusBarFullscreen.contentInsets(insets, fullscreen = false, includeKeyboard = true)
                view.setPadding(original.left + safe.left, original.top + safe.top,
                    original.right + safe.right, original.bottom + safe.bottom)
                WindowInsetsCompat.CONSUMED
            } else insets
        }
        ViewCompat.requestApplyInsets(content)
    }

    protected fun registerBackHandler(action: () -> Unit) {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                isEnabled = false
                try {
                    action()
                } finally {
                    isEnabled = true
                }
            }
        })
    }
}
