package com.overdrive.app.navmap.glass

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip

/**
 * Colour roles the map's buttons, chips and sheets add to [MapGlassColors]: a primary key's body and destructive text,
 * each kept readable (4.5:1 for their labels). Plain ARGB maths, unit-tested.
 */
object MapGlassRoles {
    /** WCAG AA for a button's label (normal text). */
    const val TEXT_MIN = 4.5

    /** A primary key's body: the lit accent glass ([MapGlassColors.cta]), deepened just enough for its white label. */
    @JvmStatic
    fun primaryBody(c: MapGlassColors): Int = apart(c.cta, c.onAccent, TEXT_MIN)

    /** Destructive text and its outline on the glass: [MapGlassColors.danger], darkened by day until it reads. */
    @JvmStatic
    fun dangerText(c: MapGlassColors): Int = apart(c.danger, c.surface, TEXT_MIN)

    /**
     * Opaque [color] moved away from [other] in lightness until their contrast is at least [min]: toward black when it
     * is the darker of the two, toward white otherwise, by the least mix that reaches [min]. Unchanged when it reads.
     */
    @JvmStatic
    fun apart(color: Int, other: Int, min: Double): Int {
        if (MapGlassColors.contrast(color, other) >= min) return color
        val target = if (lighter(other, color)) BLACK else WHITE
        if (MapGlassColors.contrast(target, other) < min) return target
        var lo = 0f
        var hi = 1f
        repeat(24) {
            val mid = (lo + hi) / 2f
            if (MapGlassColors.contrast(mix(color, target, mid), other) >= min) hi = mid else lo = mid
        }
        return mix(color, target, hi)
    }

    /** [a] is at least as light as [b] (relative luminance, from the contrast against black). */
    private fun lighter(a: Int, b: Int) = MapGlassColors.contrast(a, BLACK) >= MapGlassColors.contrast(b, BLACK)

    private fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(shift: Int): Int {
            val x = (a shr shift) and 0xFF
            val y = (b shr shift) and 0xFF
            return (x + (y - x) * t + 0.5f).toInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private const val BLACK = -0x1000000
    private const val WHITE = -0x1
}

/** A Material button's role on the map's glass. */
enum class MapGlassButton {
    /** The sheet's main action: the lit accent glass with a white label. */
    PRIMARY,
    /** A secondary action: soft glass with a hairline rim, as the chips. */
    TONAL,
    /** Delete: a red outline and label on clear glass. */
    DANGER,
}

/**
 * The map's Material buttons, filter chips, bottom-sheet content and dialog fields on the Glass kit ([MapGlassChrome]):
 * what the kit's own calls don't cover. The paint-once calls take the colours to use; [sheetContent] registers its
 * views with the kit, so they follow the map's day/night.
 */
object MapGlassControls {

    /**
     * [b] in its [role] on the map's glass, at the HUD key's corner ([MapGlassChrome.chipRadiusDp]); paints once with
     * [c]. Its size and touch area stay the layout's.
     */
    @JvmStatic
    fun button(glass: MapGlassChrome, b: MaterialButton, role: MapGlassButton, c: MapGlassColors) {
        val d = b.resources.displayMetrics.density
        val (body, label, rim) = when (role) {
            MapGlassButton.PRIMARY -> Triple(MapGlassRoles.primaryBody(c), c.onAccent, c.ctaRim)
            MapGlassButton.TONAL -> Triple(c.fill, c.text, c.rim)
            MapGlassButton.DANGER -> MapGlassRoles.dangerText(c).let { Triple(Color.TRANSPARENT, it, it) }
        }
        b.backgroundTintList = ColorStateList.valueOf(body)
        b.setTextColor(label)
        b.iconTint = ColorStateList.valueOf(label)
        b.strokeColor = ColorStateList.valueOf(rim)
        b.strokeWidth = (1f * d).toInt().coerceAtLeast(1)
        b.rippleColor = ColorStateList.valueOf(c.ripple)
        b.cornerRadius = (glass.chipRadiusDp * d).toInt()
    }

    /**
     * A checkable (filter) chip on the glass: soft fill and hairline rim, and the accent wash, rim and tick while
     * checked (state lists, so a pick in its group shows at once; the fill as [MapGlassChrome.chipFill] lays it,
     * with no opaque surface under it). Paints once with [c].
     */
    @JvmStatic
    fun filterChip(glass: MapGlassChrome, chip: Chip, c: MapGlassColors) {
        val d = chip.resources.displayMetrics.density
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        glass.chipFill(chip, ColorStateList(states, intArrayOf(c.fillSelected, c.fill)))
        chip.chipStrokeColor = ColorStateList(states, intArrayOf(c.rimSelected, c.rim))
        chip.chipStrokeWidth = 1f * d
        chip.setTextColor(c.text)
        chip.checkedIconTint = ColorStateList.valueOf(c.accent)
        chip.rippleColor = ColorStateList.valueOf(c.ripple)
        chip.shapeAppearanceModel = chip.shapeAppearanceModel.withCornerSize(glass.chipRadiusDp * d)
    }

    /**
     * The content of one of the map's bottom-sheet dialogs on the glass, view by view, following the map's
     * day/night: labels in [primaryText] in the text colour and every other one (or one without an id) secondary,
     * icons in the accent (on a soft disc where they had one), chips as glass chips, buttons by [buttonRole], and the
     * drag handle ([handleId]) in the hint colour.
     */
    @JvmStatic
    fun sheetContent(
        glass: MapGlassChrome,
        root: View,
        primaryText: Set<Int>,
        handleId: Int,
        buttonRole: (Int) -> MapGlassButton,
    ) {
        when (root) {
            is Chip -> glass.style(root) { c -> if (root.isCheckable) filterChip(glass, root, c) else glass.chip(root, false, c) }
            is MaterialButton -> {
                val role = buttonRole(root.id)
                glass.style(root) { c -> button(glass, root, role, c) }
            }
            is EditText -> Unit
            is TextView -> {
                val secondary = root.id == View.NO_ID || root.id !in primaryText
                glass.style(root) { c -> glass.text(root, secondary = secondary, c = c) }
            }
            is ImageView -> {
                val disc = root.background != null
                glass.style(root) { c -> glass.icon(root, accent = true, disc = disc, c = c) }
            }
            is ViewGroup -> for (i in 0 until root.childCount) sheetContent(glass, root.getChildAt(i), primaryText, handleId, buttonRole)
            else -> if (root.id == handleId) {
                val r = 2f * root.resources.displayMetrics.density
                glass.style(root) { c -> root.background = GradientDrawable().apply { cornerRadius = r; setColor(c.text3) } }
            }
        }
    }

    /**
     * A dialog's own text fields, built on the activity's theme, in the palette its window was themed with ([c]):
     * text, hint, selection, caret and underline. Paints once: a dialog keeps the colours it opened with.
     */
    @JvmStatic
    fun dialogFields(root: View, c: MapGlassColors) {
        when (root) {
            is EditText -> {
                root.setTextColor(c.text)
                root.setHintTextColor(c.text3)
                root.highlightColor = c.selection
                root.backgroundTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(c.accent, c.text3))
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    root.textCursorDrawable?.mutate()?.let { it.setTint(c.accent); root.textCursorDrawable = it }
                }
            }
            is ViewGroup -> for (i in 0 until root.childCount) dialogFields(root.getChildAt(i), c)
            else -> Unit
        }
    }
}
