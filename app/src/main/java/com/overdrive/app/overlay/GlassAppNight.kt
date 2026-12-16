package com.overdrive.app.overlay

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import com.overdrive.app.overlay.glass.GlassTheme
import com.overdrive.glasskit.GlassNightSource

/** The glass widgets' night or day as the app picks it: the widgets' own setting, else the app's theme. */
internal object GlassAppNight {
    /** [pick] is the widgets' theme setting: "night", "day", or "auto" to follow the app's theme. */
    fun of(context: Context, pick: String): GlassNightSource =
        if (pick == "auto") GlassNightSource { appNight(context) } else GlassNightSource.fixed(pick == "night")

    /**
     * The widgets' theme for [pick]: with "auto", OverDrive Launcher's own while it says one from a process that lives
     * ([HomeFront.launcherTheme]); else the reference night or day look, by [pick] or the app's theme, as before.
     */
    fun theme(context: Context, pick: String): GlassTheme = theme(pick, HomeFront.launcherTheme()) { of(context, pick).isNight() }

    /** [theme]'s rule, pure: [launcher] is the launcher's theme (null: none), [night] the app's own pick or theme. */
    fun theme(pick: String, launcher: HomeFront.LauncherTheme?, night: () -> Boolean): GlassTheme =
        if (pick == "auto" && launcher != null) GlassTheme.of(launcher.night, launcher.spec) else GlassTheme.of(night())

    /** AppCompat's default night mode when the app set one, else the system's dark theme. */
    fun appNight(context: Context): Boolean {
        val mode = AppCompatDelegate.getDefaultNightMode()
        return when (mode) {
            AppCompatDelegate.MODE_NIGHT_YES -> true
            AppCompatDelegate.MODE_NIGHT_NO -> false
            else -> (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
    }
}
