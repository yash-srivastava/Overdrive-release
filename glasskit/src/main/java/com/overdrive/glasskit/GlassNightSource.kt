package com.overdrive.glasskit

import android.content.Context
import android.content.res.Configuration
import com.overdrive.app.overlay.glass.GlassTheme

/**
 * Whether the glass draws [GlassTheme.NIGHT] or [GlassTheme.DAY]. Asked again whenever a host refreshes its
 * theme (a configuration change, the user's pick); it is only a question, so it must be cheap and must not block.
 */
fun interface GlassNightSource {
    fun isNight(): Boolean

    companion object {
        /** Always night, or always day. */
        fun fixed(night: Boolean): GlassNightSource = if (night) NIGHT else DAY

        /** The system's dark theme: [context]'s configuration UI mode, read on every ask. */
        fun system(context: Context): GlassNightSource = GlassNightSource {
            (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }

        private val NIGHT = GlassNightSource { true }
        private val DAY = GlassNightSource { false }
    }
}
