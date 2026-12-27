package com.twig.app

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import androidx.appcompat.app.AppCompatDelegate
import java.util.Collections
import java.util.WeakHashMap

/** OLED uses night-mode text and controls with a separate, theme-backed surface palette. */
object AppTheme : Application.ActivityLifecycleCallbacks {
    // Separate from AppCompat's mode constants; persisted in the existing theme preference.
    const val MODE_OLED = 3
    const val MODE_SYSTEM_OLED = 4
    private val activities = Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())

    enum class Palette(val label: Int, val overlay: Int = 0) {
        GREEN(R.string.palette_green),
        BLUE(R.string.palette_blue, R.style.TwigPalette_Blue),
        ORANGE(R.string.palette_orange, R.style.TwigPalette_Orange),
        PURPLE(R.string.palette_purple, R.style.TwigPalette_Purple),
        YELLOW(R.string.palette_yellow, R.style.TwigPalette_Yellow),
        MONOCHROME(R.string.palette_monochrome, R.style.TwigPalette_Monochrome),
        RANDOM(R.string.palette_random),
    }

    private fun nightMode(choice: Int): Int =
        when (choice) {
            MODE_OLED -> AppCompatDelegate.MODE_NIGHT_YES
            MODE_SYSTEM_OLED -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            else -> choice
        }

    fun install(app: Application) {
        AppCompatDelegate.setDefaultNightMode(nightMode(Prefs.themeMode(app)))
        applyApplicationTheme(app)
        app.registerActivityLifecycleCallbacks(this)
    }

    private fun applyApplicationTheme(context: Context) {
        val base = when (Prefs.themeMode(context)) {
            MODE_OLED -> R.style.Theme_Twig_Oled
            MODE_SYSTEM_OLED -> R.style.Theme_Twig_SystemOled
            else -> R.style.Theme_Twig
        }
        context.setTheme(base)
        // Replace the application theme so removing an overlay restores the base colors.
        val theme = context.resources.newTheme()
        theme.applyStyle(base, true)
        applyPalette(context, theme)
        context.theme.setTo(theme)
    }

    private fun applyPalette(context: Context, theme: android.content.res.Resources.Theme = context.theme) {
        val overlay = Prefs.palette(context).overlay
        if (overlay != 0) theme.applyStyle(overlay, true)
    }

    fun shuffleOnLaunch(activity: MainActivity) {
        if (Prefs.paletteChoice(activity) != Palette.RANDOM) return
        Prefs.shufflePalette()
        applyApplicationTheme(activity.applicationContext)
    }

    fun changePalette(context: Context) {
        applyApplicationTheme(context.applicationContext)
        activities.toList().filterIsInstance<TwigActivity>().forEach {
            if (!it.isFinishing && !it.isDestroyed) it.recreate()
        }
    }

    /** Select a complete theme before AppCompat initializes its Window and decor. */
    fun apply(activity: Activity) {
        val choice = Prefs.themeMode(activity)
        if (usesOledPalette(choice)) {
            val translucent = android.util.TypedValue()
            activity.theme.resolveAttribute(android.R.attr.windowIsTranslucent, translucent, true)
            activity.setTheme(when {
                choice == MODE_SYSTEM_OLED && translucent.data != 0 -> R.style.Theme_Twig_SystemOled_Translucent
                choice == MODE_SYSTEM_OLED -> R.style.Theme_Twig_SystemOled
                translucent.data != 0 -> R.style.Theme_Twig_Oled_Translucent
                else -> R.style.Theme_Twig_Oled
            })
        }
        applyPalette(activity)
    }

    private fun usesOledPalette(choice: Int) = choice == MODE_OLED || choice == MODE_SYSTEM_OLED

    fun change(context: Context, previous: Int, choice: Int) {
        // Reset application-context colors as well, for views built outside an Activity.
        applyApplicationTheme(context.applicationContext)
        val targetNight = when (nightMode(choice)) {
            AppCompatDelegate.MODE_NIGHT_YES -> Configuration.UI_MODE_NIGHT_YES
            AppCompatDelegate.MODE_NIGHT_NO -> Configuration.UI_MODE_NIGHT_NO
            else -> context.applicationContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        }
        val paletteOnly = if (usesOledPalette(previous) || usesOledPalette(choice)) {
            activities.toList().filter {
                !it.isFinishing && !it.isDestroyed &&
                    (it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == targetNight
            }
        } else emptyList()
        AppCompatDelegate.setDefaultNightMode(nightMode(choice))
        // Also covers Follow system <-> OLED when the system is already dark:
        // AppCompat only recreates screens whose effective uiMode changes.
        paletteOnly.forEach { it.recreate() }
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) {
        activities.add(activity)
    }

    override fun onActivityDestroyed(activity: Activity) { activities.remove(activity) }
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
}
