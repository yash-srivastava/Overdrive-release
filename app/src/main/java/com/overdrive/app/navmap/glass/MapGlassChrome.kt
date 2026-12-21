package com.overdrive.app.navmap.glass

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.StateListAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.chip.Chip
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.snackbar.Snackbar
import com.overdrive.app.R
import com.overdrive.app.navmap.ui.HudMetrics
import com.overdrive.app.navmap.ui.MapSizeClass
import com.overdrive.app.overlay.glass.GlassTheme
import java.lang.ref.WeakReference

/**
 * The map controls' Glass kit: the HUD's glass ([MapGlassDrawable]), colour roles ([MapGlassColors]) and corner
 * radii (the HUD's, per [MapSizeClass]) for the search field, result and stop rows, route cards, map buttons,
 * chips, snackbars and dialogs. It follows the map's own day/night and, on the head unit, the launcher's look and
 * accent: the activity calls [setTheme] on every style load and every change of the launcher's theme, and every view
 * styled through here is restyled then. One instance per map activity; main thread only.
 *
 * Styles: [surface] (a card, sheet or dropdown), [capsule] (a column of keys on one pill), [button] (a key on a
 * capsule or standalone), [field] (the search pill), [row] (a list row, optionally selected), plus [text],
 * [icon], [divider], [chip], [snackbar], [press] and [themed] (a context whose Material colours are the
 * palette's, for popups, dialogs and bottom-sheet dialogs). [surface], [capsule], [button] and [field] register
 * the view and restyle it on every change; [row], [text], [icon], [divider] and [chip] paint once with the
 * colours given, so recycled rows call them from bind() and re-bind from [onChange], and a fixed view wraps them
 * in [style].
 */
class MapGlassChrome(private val context: Context) {

    private val density = context.resources.displayMetrics.density
    // each view keeps its own applier (a tag), so this list holds views weakly and nothing leaks
    private val styled = ArrayList<WeakReference<View>>()
    private val listeners = ArrayList<(MapGlassColors) -> Unit>()
    private var styledOnce = false

    /** The glass the map draws in now (its day/night; on the head unit the launcher's look and accent). */
    var theme: GlassTheme = GlassTheme.NIGHT
        private set
    val night: Boolean get() = theme.night
    var sizeClass = MapSizeClass.EXPANDED
        private set
    /** The current colour roles. */
    val colors: MapGlassColors get() = MapGlassColors.of(theme)

    /** Card, sheet and dropdown corners: the HUD card's radius for the size class. */
    val panelRadiusDp: Float get() = HudMetrics.of(sizeClass).cardR
    /** A list row's highlight inside a panel. */
    val rowRadiusDp: Float get() = HudMetrics.of(sizeClass).cardR - 6f
    /** Chips and small pills. */
    val chipRadiusDp: Float get() = HudMetrics.of(sizeClass).keySize / 3f

    /** The map's theme changed (its day/night, the launcher's look or accent; or first set): every styled view and listener follows. */
    fun setTheme(theme: GlassTheme) {
        if (this.theme === theme && styledOnce) return
        this.theme = theme
        restyle()
    }

    /** The window's size class changed: radii follow. */
    fun setSizeClass(c: MapSizeClass) {
        if (sizeClass == c) return
        sizeClass = c
        restyle()
    }

    private fun restyle() {
        styledOnce = true
        val c = colors
        val it = styled.iterator()
        while (it.hasNext()) {
            val v = it.next().get()
            if (v == null) it.remove() else applier(v)?.invoke(c)
        }
        for (l in listeners.toList()) l(c)
    }

    @Suppress("UNCHECKED_CAST")
    private fun applier(v: View) = v.getTag(R.id.map_glass_applier) as? (MapGlassColors) -> Unit

    /** Runs [apply] now and on every theme or size-class change (one per view; a later call replaces it). */
    fun style(view: View, apply: (MapGlassColors) -> Unit) {
        if (applier(view) == null) styled.add(WeakReference(view))
        view.setTag(R.id.map_glass_applier, apply)
        apply(colors)
    }

    /** Called with the new colours on every change (adapters re-bind their rows). */
    fun onChange(listener: (MapGlassColors) -> Unit) { listeners.add(listener) }

    fun removeOnChange(listener: (MapGlassColors) -> Unit) { listeners.remove(listener) }

    // ── surfaces ─────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Glass behind [view] (a card, sheet or dropdown) with the soft shadow. [radiusDp] defaults to the HUD card's;
     * pass [MapGlassDrawable.PILL] for pills; [radiusBottomDp] = 0 for a sheet on the bottom edge. A selected
     * (View.isSelected) surface is a chosen card: accent wash and rim. A clickable one shows a soft wash while
     * pressed; add [press] for the HUD's press too.
     */
    fun surface(
        view: View,
        radiusDp: Float? = null,
        radiusBottomDp: Float? = null,
        kind: MapGlassDrawable.Kind = MapGlassDrawable.Kind.PANEL,
        elevationDp: Float = ELEVATION_DP,
    ) = style(view) { c -> paintSurface(view, c, radiusDp, radiusBottomDp, kind, elevationDp) }

    private fun paintSurface(view: View, c: MapGlassColors, radiusDp: Float?, radiusBottomDp: Float?,
                             kind: MapGlassDrawable.Kind, elevationDp: Float) {
        val top = radiusDp ?: panelRadiusDp
        val bottom = radiusBottomDp ?: top
        val d = (view.background as? MapGlassDrawable)?.takeIf { it.kind == kind }
            ?: MapGlassDrawable(c.theme, kind, top, bottom, density).also { view.background = it }
        d.theme = c.theme; d.radiusTopDp = top; d.radiusBottomDp = bottom
        shadow(view, c, elevationDp)
    }

    /** A column (or row) of [button]s on one pill of glass, with hairlines between them. */
    fun capsule(layout: LinearLayout) = style(layout) { c ->
        paintSurface(layout, c, MapGlassDrawable.PILL, null, MapGlassDrawable.Kind.PANEL, ELEVATION_DP)
        val px = (1f * density).toInt().coerceAtLeast(1)
        layout.dividerDrawable = GradientDrawable().apply { setColor(c.divider); setSize(px, px) }
        if (layout.showDividers == LinearLayout.SHOW_DIVIDER_NONE) layout.showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
    }

    private fun shadow(view: View, c: MapGlassColors, elevationDp: Float) {
        view.outlineProvider = ViewOutlineProvider.BACKGROUND
        view.elevation = elevationDp * density
        view.outlineAmbientShadowColor = c.shadow
        view.outlineSpotShadowColor = c.shadow
    }

    /**
     * A glass key. On a [capsule] or inside a panel ([standalone] false) it has no glass of its own: a clear body
     * that takes a soft state layer while pressed, a ripple in the map's day/night and the icon in
     * [MapGlassColors.text]. Standalone it is a round key of glass with the soft shadow and the HUD's [press] (a
     * FloatingActionButton takes no custom background, so it gets the opaque [MapGlassColors.surface] instead;
     * wrap a lone FAB in a one-key [capsule] for real glass). Selected (View.isSelected, or [toggle]) it is the
     * lit accent glass with a white icon. Its size and 48 dp touch area stay the caller's (MapChromeMetrics).
     */
    fun button(view: View, standalone: Boolean = false) = style(view) { c ->
        val selected = view.isSelected
        val icon = ColorStateList.valueOf(if (selected) c.onAccent else c.text)
        val fab = view as? FloatingActionButton
        if (fab != null) {
            val body = when { selected -> c.cta; standalone -> c.surface; else -> Color.TRANSPARENT }
            // the FAB's ripple is masked by its body (none shows on a clear key), so pressed is a state layer too
            fab.backgroundTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf()),
                intArrayOf(if (body ushr 24 == 0) c.ripple else MapGlassColors.over(c.ripple, body), body))
            // the FAB's own elevation animator: flat on a capsule; standalone it is replaced by press() below
            fab.compatElevation = if (standalone) ELEVATION_DP * density else 0f
            fab.compatPressedTranslationZ = 0f
            fab.compatHoveredFocusedTranslationZ = 0f
            fab.rippleColor = c.ripple
            fab.imageTintList = icon
            if (standalone) { press(view); shadow(view, c, ELEVATION_DP) }
        } else {
            if (standalone) {
                val d = (view.background as? MapGlassDrawable)
                    ?: MapGlassDrawable(c.theme, MapGlassDrawable.Kind.KEY, MapGlassDrawable.PILL, density = density)
                        .also { view.background = it }
                d.theme = c.theme
                shadow(view, c, ELEVATION_DP)
                if (view.getTag(R.id.map_glass_press) == null) press(view)
            } else {
                // borderless ripple in the map's colours (the theme's follows the system); a lit disc when selected
                val lit = if (selected) GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c.cta) } else null
                view.background = RippleDrawable(ColorStateList.valueOf(c.ripple), lit, null)
            }
            if (view is ImageView) view.imageTintList = icon
        }
    }

    /** Marks a [button] (or a [surface] card) on or off, e.g. POI, 3D, traffic or a pinned map theme, and restyles it. */
    fun toggle(view: View, on: Boolean) {
        view.isSelected = on
        applier(view)?.invoke(colors)
    }

    /**
     * The HUD's press on a clickable glass control: it sinks to 0.96 while held (90 ms) and settles back (160 ms),
     * as the HUD's panels do. Replaces the view's state-list animator.
     */
    fun press(view: View) {
        val ease = PathInterpolator(0.2f, 0.8f, 0.2f, 1f)
        fun to(scale: Float, ms: Long) = AnimatorSet().apply {
            playTogether(ObjectAnimator.ofFloat(null, View.SCALE_X, scale), ObjectAnimator.ofFloat(null, View.SCALE_Y, scale))
            duration = ms
            interpolator = ease
        }
        view.stateListAnimator = StateListAnimator().apply {
            addState(intArrayOf(android.R.attr.state_pressed, android.R.attr.state_enabled), to(0.96f, 90L))
            addState(intArrayOf(), to(1f, 160L))
        }
        view.setTag(R.id.map_glass_press, true)
    }

    /**
     * The glass text field: pill glass behind [container] with an accent rim while [input] is focused, the input's
     * text, hint and selection from the palette, and [icons] (search, clear) in the secondary colour.
     */
    fun field(container: View, input: EditText, vararg icons: ImageView) {
        if (container is ViewGroup) container.setAddStatesFromChildren(true)
        surface(container, MapGlassDrawable.PILL, kind = MapGlassDrawable.Kind.FIELD)
        style(input) { c ->
            input.setTextColor(c.text)
            input.setHintTextColor(c.text3)
            input.highlightColor = c.selection
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                input.textCursorDrawable?.mutate()?.let { it.setTint(c.accent); input.textCursorDrawable = it }
            }
        }
        for (ic in icons) style(ic) { c -> icon(ic, secondary = true, c = c) }
    }

    // ── rows, text, icons ────────────────────────────────────────────────────────────────────────────────────────

    /**
     * A list row (a search result, a stop, a route option): a ripple on glass, and while [selected] an accent wash
     * with an accent rim on the HUD's row radius. Call it from the adapter's bind() (rows are recycled, so it does
     * not register); re-bind from [onChange].
     */
    fun row(view: View, selected: Boolean = false, c: MapGlassColors = colors) {
        val r = rowRadiusDp * density
        val shape = GradientDrawable().apply {
            cornerRadius = r
            if (selected) { setColor(c.fillSelected); setStroke((1f * density).toInt().coerceAtLeast(1), c.rimSelected) }
            else setColor(Color.TRANSPARENT)
        }
        val mask = GradientDrawable().apply { cornerRadius = r; setColor(Color.WHITE) }
        view.background = RippleDrawable(ColorStateList.valueOf(c.ripple), shape, mask)
        view.isSelected = selected
    }

    /** [view]'s text in the primary, [secondary] or [accent] role. */
    fun text(view: TextView, secondary: Boolean = false, accent: Boolean = false, c: MapGlassColors = colors) {
        view.setTextColor(when { accent -> c.accent; secondary -> c.text2; else -> c.text })
    }

    /** An icon in the primary, [secondary] or [accent] role; on a soft disc when [disc]. */
    fun icon(view: ImageView, secondary: Boolean = false, accent: Boolean = false, disc: Boolean = false, c: MapGlassColors = colors) {
        view.imageTintList = ColorStateList.valueOf(when { accent -> c.accent; secondary -> c.text2; else -> c.text })
        if (disc) view.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (accent) c.fillSelected else c.fill)
        }
    }

    /** A divider or hairline view. */
    fun divider(view: View, c: MapGlassColors = colors) { view.setBackgroundColor(c.divider) }

    /** A Material chip on glass: a soft fill and hairline rim; [selected] (a set place) gets the accent. */
    fun chip(chip: Chip, selected: Boolean = false, c: MapGlassColors = colors) {
        chipFill(chip, ColorStateList.valueOf(if (selected) c.fillSelected else c.fill))
        chip.chipStrokeColor = ColorStateList.valueOf(if (selected) c.rimSelected else c.rim)
        chip.chipStrokeWidth = 1f * density
        chip.setTextColor(c.text)
        chip.chipIconTint = ColorStateList.valueOf(if (selected) c.accent else c.text2)
        chip.rippleColor = ColorStateList.valueOf(c.ripple)
        chip.shapeAppearanceModel = chip.shapeAppearanceModel.withCornerSize(chipRadiusDp * density)
    }

    /**
     * [fill] (a colour or a state list, e.g. checked) as [chip]'s glass, with nothing under it. A Material 3 chip lays
     * its background over its own opaque surface (chipSurfaceColor, from the theme it was built with: white under a
     * chip on the night map), which no public call changes. So the background goes clear, leaving the drawable's
     * composite that surface, which never changes again, and [fill] goes on the drawable itself, which then keeps it.
     */
    fun chipFill(chip: Chip, fill: ColorStateList) {
        chip.chipBackgroundColor = ColorStateList.valueOf(Color.TRANSPARENT)
        (chip.chipDrawable as? com.google.android.material.shape.MaterialShapeDrawable)?.fillColor = fill
    }

    /** A snackbar in the palette's surface, text and accent (its action). */
    fun snackbar(bar: Snackbar, c: MapGlassColors = colors): Snackbar = bar.apply {
        setBackgroundTint(c.surface)
        setTextColor(c.text)
        setActionTextColor(c.accent)
    }

    /**
     * A context whose Material colour roles are the palette's (ThemeOverlay.Overdrive.MapGlass.Night / .Day), for
     * PopupMenu, MaterialAlertDialogBuilder and BottomSheetDialog: they then follow the map's day/night too.
     */
    fun themed(): Context = ContextThemeWrapper(context,
        if (night) R.style.ThemeOverlay_Overdrive_MapGlass_Night else R.style.ThemeOverlay_Overdrive_MapGlass_Day)

    /** A [MapGlassDrawable] for custom use (e.g. a row's own glass). */
    fun drawable(kind: MapGlassDrawable.Kind, radiusDp: Float, radiusBottomDp: Float = radiusDp): Drawable =
        MapGlassDrawable(theme, kind, radiusDp, radiusBottomDp, density)

    companion object {
        /** The HUD panels' near shadow, as a view elevation. */
        const val ELEVATION_DP = 6f
    }
}
