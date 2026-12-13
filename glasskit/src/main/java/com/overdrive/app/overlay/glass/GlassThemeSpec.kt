package com.overdrive.app.overlay.glass

/**
 * A host's theme for the glass widgets, for [GlassTheme.of]: the launcher's look, its accent as it shows it now (after
 * Pace, the ambient light or the wallpaper) and its glass settings, as the launcher tells the main app. Immutable and
 * compared by value, so the same theme told again gives the same [GlassTheme].
 *
 * @property accent the accent (ARGB, made opaque) in the launcher's own tone for its look; [GlassTheme] makes it read
 *   on the widgets' glass.
 * @property transparency 0 (nearly solid) to 100 (very clear); [TRANSPARENCY] is today's glass.
 * @property blur the launcher's glass blur in px, 0 to [BLUR_MAX]; the host blurs behind its windows where it can.
 */
class GlassThemeSpec(
    val look: Look,
    accent: Int,
    val style: Style = Style.FROSTED,
    transparency: Int = TRANSPARENCY,
    blur: Int = 0,
) {
    val accent: Int = accent or OPAQUE
    val transparency: Int = transparency.coerceIn(0, 100)
    val blur: Int = blur.coerceIn(0, BLUR_MAX)

    /** The launcher's looks: Glass (its night look), Glass Day, and Clear's flat cards (by day or at night). */
    enum class Look(val wire: String) {
        GLASS("glass"), GLASS_DAY("glass_day"), CLEAR("clear");

        companion object {
            fun from(wire: String?): Look? = entries.firstOrNull { it.wire == wire }
        }
    }

    /** The Glass family's glass: Frosted, or Lens's clear glass with a lit rim. Clear's cards are neither. */
    enum class Style(val wire: String) {
        FROSTED("frosted"), LENS("lens");

        companion object {
            fun from(wire: String?): Style = entries.firstOrNull { it.wire == wire } ?: FROSTED
        }
    }

    override fun equals(other: Any?) = other is GlassThemeSpec && other.look == look && other.accent == accent &&
        other.style == style && other.transparency == transparency && other.blur == blur

    override fun hashCode() = (((look.hashCode() * 31 + accent) * 31 + style.hashCode()) * 31 + transparency) * 31 + blur

    override fun toString() = "GlassThemeSpec(${look.wire}, #${Integer.toHexString(accent)}, ${style.wire}, " +
        "transparency $transparency, blur $blur)"

    companion object {
        const val TRANSPARENCY = 50
        const val BLUR_MAX = 32
        private const val OPAQUE = 0xFF shl 24

        /**
         * The theme the launcher's extras say, or null when they name no look this engine knows (an older launcher says
         * none: the widgets keep their own theme). A missing accent is the look's own, a missing or unknown style
         * Frosted, a missing transparency today's, a missing blur none.
         */
        @JvmStatic
        fun of(look: String?, accent: Int?, style: String?, transparency: Int?, blur: Int?): GlassThemeSpec? {
            val l = Look.from(look) ?: return null
            return GlassThemeSpec(l, accent ?: GlassTheme.referenceAccent(l), Style.from(style), transparency ?: TRANSPARENCY,
                blur ?: 0)
        }
    }
}
