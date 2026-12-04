package com.overdrive.app.overlay

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import com.overdrive.glasskit.GlassNightSource

/** The glass widgets' night or day as the app picks it: the widgets' own setting, else the app's theme. */
internal object GlassAppNight {
    /** [pick] is the widgets' theme setting: "night", "day", or "auto" to follow the app's theme. */
    fun of(context: Context, pick: String): GlassNightSource =
        if (pick == "auto") GlassNightSource { appNight(context) } else GlassNightSource.fixed(pick == "night")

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
