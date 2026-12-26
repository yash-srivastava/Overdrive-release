package com.overdrive.app.navmap.glass

import android.graphics.Color
import com.overdrive.app.overlay.glass.GlassColor
import com.overdrive.app.overlay.glass.GlassTheme
import com.overdrive.app.overlay.glass.GlassThemeSpec

/**
 * Map overlay colours for one theme, derived from [GlassTheme] (dev/roadsense-map/03-GLASS-UI.md §Colours): the reference
 * looks, or a head-unit map's in the launcher's look and accent ([theme]). The route always takes the theme's accent;
 * slow and jam step out of its way ([TrafficColours]).
 */
class MapGlassPalette private constructor(val theme: GlassTheme, navigator: Boolean = false) {

    val night: Boolean = theme.night

    /** Rim, body, core and glow of one ribbon (route or a congestion level). */
    class Ribbon(val rim: Int, val body: Int, val core: Int, val glow: Int)

    val route = if (navigator) {
        val casing = if (night) 0xff173631.toInt() else 0xffedfbf0.toInt()
        val line = if (night) 0xff77d3bc.toInt() else 0xff157f6d.toInt()
        Ribbon(casing, line, line, line)
    } else Ribbon(
        rim = if (night) GlassColor.darken(theme.accent, 0.55f) else GlassColor.darken(theme.accent, 0.42f),
        body = if (night) GlassColor.mix(theme.accent, theme.glowAccent, 0.5f) else theme.accent,
        core = if (night) GlassColor.lighten(theme.accent, 0.45f) else theme.glowAccent,
        glow = theme.glowAccent
    )
    /** Slow and jam for this route ([TrafficColours]): today's orange and red unless the accent sits on them. */
    val traffic: TrafficColours = TrafficColours.of(route.body, night)
    val slow = Ribbon(
        rim = if (night) GlassColor.darken(traffic.slowGlow, 0.5f) else GlassColor.darken(traffic.slowTone, 0.2f),
        body = traffic.slowGlow,
        core = if (night) traffic.slowTone else GlassColor.lighten(traffic.slowGlow, 0.35f),
        glow = traffic.slowGlow
    )
    val jam = Ribbon(
        rim = if (night) GlassColor.darken(traffic.jamGlow, 0.5f) else GlassColor.darken(traffic.jamTone, 0.2f),
        body = traffic.jamGlow,
        core = if (night) traffic.jamTone else GlassColor.lighten(traffic.jamGlow, 0.38f),
        glow = traffic.jamGlow
    )
    /** Alternative routes in the route preview: a quiet neutral ribbon. */
    val alternate = Ribbon(
        rim = if (night) 0xFF1B2328.toInt() else 0xFF9AA6A1.toInt(),
        body = if (night) 0xFF5E6E72.toInt() else 0xFFC4CDC9.toInt(),
        core = if (night) 0xFF7F8F93.toInt() else 0xFFDDE4E1.toInt(),
        glow = if (night) 0xFF5E6E72.toInt() else 0xFFC4CDC9.toInt()
    )
    val specular = Color.WHITE
    val shadow: Int = theme.shadow

    val arrowRim: Int = if (night) theme.glassBot else theme.ink
    val arrowBody: Int = if (night) GlassColor.mix(Color.WHITE, theme.accent, 0.05f) else Color.WHITE

    /** Puck accent: mix(accent, glowAccent, .55). */
    val puck: Int = GlassColor.mix(theme.accent, theme.glowAccent, 0.55f)

    // Layer opacities that differ by theme.
    val routeShadowOpacity = if (navigator) 0f else if (night) 0.55f else 0.30f
    val specOpacity = if (navigator) 0f else if (night) 0.78f else 0.85f
    val trafficSpecOpacity = if (night) 0.75f else 0.85f
    val trafficGlowOpacity = if (night) 0.75f else 0.55f
    val arrowShadowOpacity = if (night) 0.60f else 0.34f

    companion object {
        private val NIGHT = MapGlassPalette(GlassTheme.NIGHT)
        private val DAY = MapGlassPalette(GlassTheme.DAY)
        fun of(night: Boolean): MapGlassPalette = if (night) NIGHT else DAY
        fun navigator(night: Boolean) = MapGlassPalette(GlassTheme.of(night), navigator = true)

        /**
         * The palette for [theme]: the reference ones for the reference looks, else one made once per theme and kept
         * while in use (the launcher's day and night, Pace's bands, an accent switched back and forth).
         */
        fun of(theme: GlassTheme): MapGlassPalette {
            if (theme === GlassTheme.NIGHT) return NIGHT
            if (theme === GlassTheme.DAY) return DAY
            synchronized(made) {
                for (p in made) if (p.theme === theme) return p
                val p = MapGlassPalette(theme)
                if (made.size >= MADE_MAX) made.removeAt(0)
                made.add(p)
                return p
            }
        }

        private val made = ArrayList<MapGlassPalette>(MADE_MAX)
        private const val MADE_MAX = 6

        /**
         * The glass a head-unit map draws in for its [night]: the launcher's look and accent ([launcher], from
         * HomeFront.launcherTheme), or the reference look when the launcher says none. Glass Day is the launcher's day
         * look; on a night map (its own Dark pin, the app's night) it is Glass, with the launcher's accent made to read
         * there, so the glass always matches the basemap's day or night.
         */
        @JvmStatic
        fun theme(night: Boolean, launcher: GlassThemeSpec?): GlassTheme {
            if (launcher == null) return GlassTheme.of(night)
            val spec = if (night && launcher.look == GlassThemeSpec.Look.GLASS_DAY) {
                GlassThemeSpec(GlassThemeSpec.Look.GLASS, launcher.accent, launcher.style, launcher.transparency, launcher.blur)
            } else launcher
            return GlassTheme.of(night, spec)
        }

        /** "#RRGGBB" for paint properties set from a colour string. */
        fun hex(c: Int): String = String.format("#%06X", c and 0xFFFFFF)
    }
}
