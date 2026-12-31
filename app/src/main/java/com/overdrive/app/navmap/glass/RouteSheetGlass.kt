package com.overdrive.app.navmap.glass

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.overdrive.app.R

/**
 * The route options panel and its stops on the map's Glass kit ([MapGlassChrome]), in the map's own day/night: the
 * panel, its header, the stop rows, the pills on a route option and the Start key. The pill colours are plain ints
 * ([Pill]) so their contrast on the glass is unit-tested.
 */
object RouteSheetGlass {

    /** The panel's top corners; it sits on the bottom edge, so its bottom corners are square. */
    const val SHEET_RADIUS_DP = 24f

    /** The Start key rests on the panel: a shallower shadow than the floating controls'. */
    const val START_ELEVATION_DP = 3f

    private val HEADER_KEYS = intArrayOf(R.id.btnRouteCarNav, R.id.btnRouteSheetSave, R.id.btnRouteSheetClose)
    private val STOP_KEYS = intArrayOf(R.id.btnStopUp, R.id.btnStopDown, R.id.btnStopRemove)

    /**
     * The panel ([sheet], the route options' bottom sheet): the HUD's glass (square on the bottom edge) on its content,
     * over a backing in the glass's own surface colour on the sheet, which casts the soft shadow. A list panel this big
     * covers the map's own controls in a small pane, and through bare glass they would show as ghosts; on the backing
     * the glass looks the same and nothing shows through. Then the drag handle in the hint colour, the title, the
     * header keys as glass keys in the panel, the divider, the routing credit and the Start key. Each restyles itself;
     * the rows bind from the adapter and [stopRow].
     */
    fun sheet(glass: MapGlassChrome, sheet: View) {
        val density = sheet.resources.displayMetrics.density
        sheet.findViewById<View>(R.id.routeSheetContent)?.let { glass.surface(it, SHEET_RADIUS_DP, 0f, elevationDp = 0f) }
        glass.style(sheet) { c ->
            val r = SHEET_RADIUS_DP * density
            sheet.background = GradientDrawable().apply {
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(c.surface)
            }
            sheet.outlineProvider = ViewOutlineProvider.BACKGROUND
            sheet.elevation = MapGlassChrome.ELEVATION_DP * density
            sheet.outlineAmbientShadowColor = c.shadow
            sheet.outlineSpotShadowColor = c.shadow
        }
        sheet.findViewById<View>(R.id.routeSheetHandle)?.let { h ->
            glass.style(h) { c -> h.background = GradientDrawable().apply { cornerRadius = 2f * density; setColor(c.text3) } }
        }
        sheet.findViewById<TextView>(R.id.tvRouteSheetTitle)?.let { t -> glass.style(t) { c -> glass.text(t, c = c) } }
        for (id in HEADER_KEYS) sheet.findViewById<View>(id)?.let { glass.button(it) }
        sheet.findViewById<View>(R.id.routeStopsDivider)?.let { v -> glass.style(v) { c -> glass.divider(v, c) } }
        sheet.findViewById<TextView>(R.id.tvRouteProvider)?.let { t ->
            glass.style(t) { c -> glass.text(t, secondary = true, c = c) }
        }
        sheet.findViewById<MaterialButton>(R.id.btnRouteStart)?.let { startKey(glass, it) }
    }

    /** A small pill's colours on the glass: the "Fastest" hint, or a neutral status or traffic pill. */
    class Pill(val fill: Int, val rim: Int, val text: Int) {
        companion object {
            /** "Fastest": the accent wash and rim, the label in the primary text (it sits on a chosen row's wash too). */
            @JvmStatic fun hint(c: MapGlassColors) = Pill(c.fillSelected, c.rimSelected, c.text)

            /** "Clear", "Not mapped yet", "No delays": the soft fill and hairline rim, secondary text. */
            @JvmStatic fun neutral(c: MapGlassColors) = Pill(c.fill, c.rim, c.text2)

            /**
             * A traffic delay: slow's (or, for a long one, [jam]'s) colours as the route's ribbons show them, out of the
             * accent's way ([TrafficColours]): its wash and rim, the label in its tone, as the trip bar's delay pill.
             */
            @JvmStatic fun traffic(c: MapGlassColors, jam: Boolean): Pill {
                val t = MapGlassPalette.of(c.theme).traffic
                val glow = if (jam) t.jamGlow else t.slowGlow
                return Pill(MapGlassColors.alpha(glow, 0.17f), MapGlassColors.alpha(glow, 0.42f), if (jam) t.jamTone else t.slowTone)
            }
        }
    }

    /** Paints [view] as a [Pill] (fully rounded). */
    fun pill(view: TextView, p: Pill) {
        val d = view.resources.displayMetrics.density
        view.background = GradientDrawable().apply {
            cornerRadius = 100f * d
            setColor(p.fill)
            setStroke((1f * d).toInt().coerceAtLeast(1), p.rim)
        }
        view.setTextColor(p.text)
    }

    /** What an itinerary row is: the origin, a place (a via stop or the destination) or the "Add stop" row. */
    enum class StopKind { ORIGIN, PLACE, ADD }

    /**
     * One itinerary row (item_nav_stop) on the glass: a rounded ripple (the origin isn't tappable and stays clear),
     * the place glyph on a soft disc, a via stop's number on the lit accent, and the reorder and remove keys in the
     * secondary colour. "Add stop" is the accent action. Paints once; the row keeps [kind] as its tag so
     * [restyleStops] repaints it when the map's day/night or size class changes.
     */
    fun stopRow(glass: MapGlassChrome, row: View, kind: StopKind, c: MapGlassColors = glass.colors) {
        row.tag = kind
        if (kind == StopKind.ORIGIN) row.background = null else glass.row(row, false, c)
        row.findViewById<ImageView>(R.id.ivStopIcon)?.let {
            glass.icon(it, secondary = true, accent = kind == StopKind.ADD, disc = true, c = c)
        }
        row.findViewById<TextView>(R.id.tvStopLabel)?.let { glass.text(it, accent = kind == StopKind.ADD, c = c) }
        row.findViewById<TextView>(R.id.tvStopSubtitle)?.let { glass.text(it, secondary = true, c = c) }
        row.findViewById<TextView>(R.id.tvStopOrdinal)?.let { badge ->
            val d = badge.resources.displayMetrics.density
            badge.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(c.cta)
                // a rim in the glass's colour parts the badge from the disc under it
                setStroke((1.5f * d).toInt().coerceAtLeast(1), c.surface)
            }
            badge.setTextColor(c.onAccent)
        }
        for (id in STOP_KEYS) row.findViewById<ImageView>(id)?.let { key ->
            glass.icon(key, secondary = true, c = c)
            key.background = RippleDrawable(ColorStateList.valueOf(c.ripple), null, null)
        }
    }

    /** Repaints the rows [stopRow] painted inside [container] (on [MapGlassChrome.onChange]). */
    fun restyleStops(glass: MapGlassChrome, container: android.view.ViewGroup, c: MapGlassColors = glass.colors) {
        for (i in 0 until container.childCount) {
            val row = container.getChildAt(i)
            (row.tag as? StopKind)?.let { stopRow(glass, row, it, c) }
        }
    }

    /**
     * The Start key: the lit accent glass of the HUD's selected key (activated, so nothing reads it as selected),
     * the label and glyph in [MapGlassColors.onAccent], a soft shadow on the panel and the HUD's press. Restyles
     * itself with the map's day/night and size class. Material drew its button inset inside the view and the glass
     * fills the view, so the view gives up that inset from its padding: the key shows at the same size.
     */
    fun startKey(glass: MapGlassChrome, button: MaterialButton) {
        val density = button.resources.displayMetrics.density
        button.setPaddingRelative(button.paddingStart, button.paddingTop - button.insetTop, button.paddingEnd,
            button.paddingBottom - button.insetBottom)
        button.isActivated = true
        glass.press(button)
        glass.style(button) { c ->
            val r = glass.rowRadiusDp
            val d = (button.background as? MapGlassDrawable)?.takeIf { it.kind == MapGlassDrawable.Kind.KEY }
                ?: (glass.drawable(MapGlassDrawable.Kind.KEY, r) as MapGlassDrawable).also {
                    button.background = it
                    // AppCompat tints a replaced background with the button's theme tint, a flat colour over the glass
                    button.backgroundTintList = null
                    it.colorFilter = null
                }
            d.theme = c.theme; d.radiusTopDp = r; d.radiusBottomDp = r
            button.setTextColor(c.onAccent)
            button.iconTint = ColorStateList.valueOf(c.onAccent)
            button.outlineProvider = ViewOutlineProvider.BACKGROUND
            button.elevation = START_ELEVATION_DP * density
            button.outlineAmbientShadowColor = c.shadow
            button.outlineSpotShadowColor = c.shadow
        }
    }
}
