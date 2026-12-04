package com.overdrive.glasskit

import com.overdrive.app.overlay.glass.GlassArrangeLayer
import com.overdrive.app.overlay.glass.GlassWidgets
import kotlin.math.min

/** The shapes a home grid gives a widget, by its span in cells. */
enum class GlassShape {
    /** 1×1. */
    PILL,
    /** Three or more columns, one row. */
    STRIP,
    /** 2×2. */
    SQUARE,
    /** Three or more columns, two rows. */
    CARD,
    /** Three or more columns, three or more rows. */
    LARGE;

    companion object {
        /** The shape of a [cols]×[rows] span, or null for one the grid doesn't offer (2×1, 1×3…). */
        fun of(cols: Int, rows: Int): GlassShape? = when {
            cols == 1 && rows == 1 -> PILL
            rows == 1 && cols >= 3 -> STRIP
            cols == 2 && rows == 2 -> SQUARE
            rows == 2 && cols >= 3 -> CARD
            rows >= 3 && cols >= 3 -> LARGE
            else -> null
        }

        /**
         * The shape of any [cols]×[rows] span, the ones [of] leaves out included: one row is a pill up to two columns
         * and a strip from three; two columns or fewer from two rows is a square; then card and large by rows. A home
         * grid's card lays itself out by this.
         */
        fun forSpan(cols: Int, rows: Int): GlassShape = of(cols, rows) ?: when {
            rows <= 1 -> if (cols <= 2) PILL else STRIP
            cols <= 2 -> SQUARE
            rows == 2 -> CARD
            else -> LARGE
        }
    }
}

/** A span of [cols]×[rows] cells. */
data class GlassSpan(val cols: Int, val rows: Int) {
    val shape: GlassShape? get() = GlassShape.of(cols, rows)
    override fun toString() = "${cols}×$rows"
}

/**
 * A host's grid in dp: [cols]×[rows] cells of [cellW]×[cellH] (each with its share of the gutter), and
 * [gutter] between neighbouring glasses. A span's glass box is its cells less one gutter.
 */
data class GlassGrid(val cols: Int, val rows: Int, val cellW: Float, val cellH: Float, val gutter: Float) {
    fun boxW(spanCols: Int) = spanCols * cellW - gutter
    fun boxH(spanRows: Int) = spanRows * cellH - gutter

    companion object {
        /**
         * The launcher mocks' home grid: 12×6 over the 1840×845 px between the status strip and the bar of a
         * 1920×1080 screen at 240 dpi, so cells of 102.2×93.9 dp, with the widgets' 16 dp spacing between glasses.
         */
        val REFERENCE = GlassGrid(12, 6, 1840f / 12f / 1.5f, 845f / 6f / 1.5f, 16f)
    }
}

/**
 * What a home grid needs to place a glass widget. Every glass widget keeps its design aspect and scales as
 * a whole ([com.overdrive.app.overlay.glass.GlassWidgetView.sizeK]); a span fits it when the scale its glass
 * box allows is at least [MIN_SCALE], the smallest the overlay lets a user make a widget. All glass widgets
 * are 184 units tall, so one row is too short for any of them: none takes a pill or a strip.
 *
 * @property designW the glass in design units (dp at scale 1), without the shadow margin.
 * @property morphs the glass changes shape with its data (RoadSense shrinks to a 214×64 pill on a clear road);
 *   its span must hold the full size.
 */
class GlassWidgetSpec(val id: String, val designW: Float, val designH: Float, val morphs: Boolean = false) {

    /** The scale a [span] of [grid] gives this widget: its glass as large as the box allows, aspect kept. */
    fun scaleAt(grid: GlassGrid, span: GlassSpan): Float = min(grid.boxW(span.cols) / designW, grid.boxH(span.rows) / designH)

    fun fits(grid: GlassGrid, span: GlassSpan): Boolean = scaleAt(grid, span) >= MIN_SCALE

    /** The smallest span of [shape] on [grid] it fits, or null when it fits none. */
    fun smallest(grid: GlassGrid, shape: GlassShape): GlassSpan? {
        for (s in spans(grid, shape)) if (fits(grid, s)) return s
        return null
    }

    /** The shapes it takes on [grid]. */
    fun shapes(grid: GlassGrid = GlassGrid.REFERENCE): Set<GlassShape> =
        GlassShape.values().filterTo(LinkedHashSet()) { smallest(grid, it) != null }

    /**
     * Its default span on [grid]: the smallest square or card that shows it at [PREFERRED_SCALE] or more, else
     * the square or card that shows it largest; when two rows are too short for it (a dense screen), the
     * smallest large span it fits. Null when it fits nowhere on [grid].
     */
    fun preferred(grid: GlassGrid = GlassGrid.REFERENCE): GlassSpan? {
        var best: GlassSpan? = null
        var bestK = 0f
        for (shape in TWO_ROW) for (s in spans(grid, shape)) {
            val k = scaleAt(grid, s)
            if (k >= PREFERRED_SCALE) return s
            if (k >= MIN_SCALE && k > bestK) { best = s; bestK = k }
        }
        return best ?: smallest(grid, GlassShape.LARGE)
    }

    override fun toString() = "$id ${designW.toInt()}×${designH.toInt()}"

    companion object {
        /** The overlay's own floor for a widget's size (arrange mode's smallest). */
        const val MIN_SCALE = GlassArrangeLayer.MIN_SIZE
        /** Its ceiling: past it the glass stops growing and sits centred in its box. */
        const val MAX_SCALE = GlassArrangeLayer.MAX_SIZE
        /** Near enough the design size to be the span a widget gets when it is dropped on the grid. */
        const val PREFERRED_SCALE = 0.9f

        private val TWO_ROW = arrayOf(GlassShape.SQUARE, GlassShape.CARD)

        /** Every built-in widget, in the catalog's order ([GlassWidgets.IDS]). */
        val BUILT_IN: List<GlassWidgetSpec> = GlassWidgets.IDS.map { id ->
            val (w, h) = GlassWidgets.size(id, GlassDocSource.NONE)
            GlassWidgetSpec(id, w, h, morphs = id == "roadsense")
        }

        /** [id]'s spec: a built-in one, or a custom or ready-made one with a doc in [docs] (small, medium or wide). */
        fun of(id: String, docs: GlassDocSource = GlassDocSource.NONE): GlassWidgetSpec? {
            if (!GlassWidgets.isCustom(id)) return BUILT_IN.firstOrNull { it.id == id }
            val d = docs.doc(id) ?: return null
            return GlassWidgetSpec(id, d.w, d.h)
        }

        // a shape's spans on [grid], smallest first (fewest rows, then fewest columns)
        private fun spans(grid: GlassGrid, shape: GlassShape): List<GlassSpan> = when (shape) {
            GlassShape.PILL -> listOf(GlassSpan(1, 1))
            GlassShape.STRIP -> (3..grid.cols).map { GlassSpan(it, 1) }
            GlassShape.SQUARE -> listOf(GlassSpan(2, 2))
            GlassShape.CARD -> (3..grid.cols).map { GlassSpan(it, 2) }
            GlassShape.LARGE -> (3..grid.rows).flatMap { r -> (3..grid.cols).map { c -> GlassSpan(c, r) } }
        }.filter { it.cols <= grid.cols && it.rows <= grid.rows }
    }
}
