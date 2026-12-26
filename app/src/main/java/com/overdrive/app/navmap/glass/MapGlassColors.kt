package com.overdrive.app.navmap.glass

/**
 * Colour roles for the map's floating controls (search, results, route options, stops, map buttons, chips,
 * dialogs), from the glass the HUD draws ([com.overdrive.app.overlay.glass.GlassTheme] through
 * [MapGlassPalette]): the reference looks, or a head-unit map's in the launcher's look and accent. Picked by the map's
 * own day/night, not the system's. Plain ARGB ints, worked out without framework calls so the roles are unit-tested.
 */
class MapGlassColors private constructor(
    /** The same GlassTheme MapGlassPalette.theme holds. */
    val theme: com.overdrive.app.overlay.glass.GlassTheme,
) {
    val night: Boolean = theme.night
    private val t = theme

    /** Primary text and icons on glass. */
    val text: Int = t.text
    /** Secondary text (subtitles, distances) and resting icons. */
    val text2: Int = t.text2
    /** Hints, disabled text, the drag handle. */
    val text3: Int = t.text3
    /** Selected text and icons (a chosen route's label and ETA, a set place). */
    val accent: Int = t.accent
    /** Text and icons on [cta]. */
    val onAccent: Int = WHITE
    /**
     * The lit accent glass of a selected toggle or a primary button (the HUD's selected key: its glow deepened at night),
     * deep enough for its white icons where a light accent's isn't.
     */
    val cta: Int = when {
        !night -> t.accent
        t.spec == null -> N_CTA
        else -> MapGlassRoles.apart(darken(t.glowAccent, 0.42f), onAccent, ICON_MIN)
    }
    val ctaRim: Int = alpha(t.glowAccent, if (night) 0.5f else 0.35f)
    /** Soft fill under icon discs, chips and pressed rows. */
    val fill: Int = if (night) alpha(WHITE, 0.06f) else alpha(t.ink, 0.05f)
    /** A selected row or chip: an accent wash with an accent rim. */
    val fillSelected: Int = if (night) alpha(t.glowAccent, 0.14f) else alpha(t.accent, 0.10f)
    val rimSelected: Int = alpha(t.accent, if (night) 0.55f else 0.45f)
    /** Hairline rim of chips and pills, and dividers inside glass. */
    val rim: Int = if (night) alpha(WHITE, 0.12f) else alpha(t.ink, 0.12f)
    val divider: Int = if (night) alpha(WHITE, 0.08f) else alpha(t.ink, 0.08f)
    /** Touch feedback on glass. */
    val ripple: Int = if (night) alpha(WHITE, 0.14f) else alpha(t.ink, 0.10f)
    /** The soft drop shadow's colour (the view's elevation shadow). */
    val shadow: Int = if (night) alpha(BLACK, 0.6f) else alpha(t.shadow, 0.28f)
    /**
     * An opaque stand-in for the glass where only a flat colour fits (snackbars, dialog windows), and the ground a
     * panel's glass stands on over the map (MapGlassDrawable), so nothing under the panel reads through.
     */
    val surface: Int = if (night) 0xFF131D19.toInt() else 0xFFF7FAF8.toInt()
    /** Destructive text (remove, end). */
    val danger: Int = t.glowDanger
    /** The text field's caret and selection. */
    val selection: Int = alpha(t.accent, 0.35f)

    companion object {
        @JvmField val NIGHT = MapGlassColors(com.overdrive.app.overlay.glass.GlassTheme.NIGHT)
        @JvmField val DAY = MapGlassColors(com.overdrive.app.overlay.glass.GlassTheme.DAY)

        @JvmStatic
        fun of(night: Boolean): MapGlassColors = if (night) NIGHT else DAY

        /** The roles for [theme]: the reference ones for the reference looks, else made once per theme while in use. */
        @JvmStatic
        fun of(theme: com.overdrive.app.overlay.glass.GlassTheme): MapGlassColors {
            if (theme === NIGHT.theme) return NIGHT
            if (theme === DAY.theme) return DAY
            synchronized(made) {
                for (c in made) if (c.theme === theme) return c
                val c = MapGlassColors(theme)
                if (made.size >= MADE_MAX) made.removeAt(0)
                made.add(c)
                return c
            }
        }

        private val made = ArrayList<MapGlassColors>(6)
        private const val MADE_MAX = 6

        private const val WHITE = -0x1
        private const val BLACK = -0x1000000
        /** The reference night's lit accent glass (Mint's). */
        private const val N_CTA = 0xFF1B8B6D.toInt()
        /** White icons on the lit accent glass: 3:1, for graphics. */
        private const val ICON_MIN = 3.0

        /** [c] moved [k] of the way to black (its alpha kept), as GlassColor.darken. */
        private fun darken(c: Int, k: Float): Int {
            fun ch(shift: Int) = ((c shr shift and 0xFF) * (1f - k) + 0.5f).toInt().coerceIn(0, 255)
            return (c and 0xFF000000.toInt()) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }

        internal fun alpha(c: Int, a: Float): Int =
            (c and 0x00FFFFFF) or ((a.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 24)

        /** [top] composited over an opaque [bottom]. */
        @JvmStatic
        fun over(top: Int, bottom: Int): Int {
            val a = (top ushr 24) / 255f
            fun ch(shift: Int): Int {
                val f = (top shr shift) and 0xFF
                val b = (bottom shr shift) and 0xFF
                return (f * a + b * (1f - a) + 0.5f).toInt()
            }
            return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }

        /** WCAG contrast ratio of [fg] (composited over [bg]) on the opaque [bg]. */
        @JvmStatic
        fun contrast(fg: Int, bg: Int): Double {
            fun lum(c: Int): Double {
                fun lin(v: Int): Double {
                    val s = v / 255.0
                    return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
                }
                return 0.2126 * lin((c shr 16) and 0xFF) + 0.7152 * lin((c shr 8) and 0xFF) + 0.0722 * lin(c and 0xFF)
            }
            val a = lum(over(fg, bg)); val b = lum(bg)
            return (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
        }
    }
}
