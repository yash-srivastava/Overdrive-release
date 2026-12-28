package com.overdrive.glasskit.car

/**
 * Car values: the spans a Car value or Car control tile takes on the home grid, by its style and shape (its placement's
 * flat config: `style`, `shape`). A number takes 1×1 to 4×2, a gauge 2×2 to 4×4, a bar 2×1 to 6×2, a light (on/off)
 * 1×1 to 2×2, words 2×1 to 6×2 and a control 1×1 to 3×2 (a step keeps its − and + beside the value: 3×1, 2×2 or 3×2).
 * A circle takes only the square spans of these, and only a number, a gauge, a light and a control's key are drawn
 * round; another style is a box whatever its shape says. Each is drawn for every span it allows (CardScale grows the
 * contents past the design size), so a legal size never looks stretched. Pure.
 */
object CarTileSpans {
    const val SHAPE_BOX = "box"
    const val SHAPE_CIRCLE = "circle"

    /** One tile's spans: [minW]..[maxW] columns by [minH]..[maxH] rows, only squares when [square]. */
    class Range internal constructor(
        val minW: Int, val maxW: Int, val minH: Int, val maxH: Int, val square: Boolean, private val step: Boolean,
        /** Where it goes when added or restyled. */
        val defaultW: Int, val defaultH: Int,
    ) {
        fun allows(w: Int, h: Int): Boolean {
            if (w !in minW..maxW || h !in minH..maxH) return false
            if (square && w != h) return false
            // a step's − and + beside its value
            return !step || (w >= 2 && (w >= 3 || h >= 2))
        }

        /** The allowed span nearest [w]×[h] (fewest cells changed, a row counting more than a column), packed `w shl 8 or h`. */
        fun nearestPacked(w: Int, h: Int): Int {
            if (allows(w, h)) return w shl 8 or h
            var best = -1
            var bestD = Int.MAX_VALUE
            for (ww in minW..maxW) for (hh in minH..maxH) {
                if (!allows(ww, hh)) continue
                val d = kotlin.math.abs(ww - w) * 2 + kotlin.math.abs(hh - h) * 3
                if (d < bestD) { bestD = d; best = ww shl 8 or hh }
            }
            return best
        }

        override fun toString() = "${minW}x$minH..${maxW}x$maxH${if (square) " square" else ""}${if (step) " step" else ""}"
    }

    // one instance per rule: asked per frame while resizing, so nothing is made then
    private val NUMBER = Range(1, 4, 1, 2, false, false, 2, 2)
    private val NUMBER_ROUND = Range(1, 2, 1, 2, true, false, 2, 2)
    private val GAUGE = Range(2, 4, 2, 4, false, false, 2, 2)
    private val GAUGE_ROUND = Range(2, 4, 2, 4, true, false, 2, 2)
    private val BAR = Range(2, 6, 1, 2, false, false, 3, 1)
    private val LIGHT = Range(1, 2, 1, 2, false, false, 2, 1)
    private val LIGHT_ROUND = Range(1, 2, 1, 2, true, false, 1, 1)
    private val TEXT = Range(2, 6, 1, 2, false, false, 3, 1)
    private val KEY = Range(1, 3, 1, 2, false, false, 2, 2)
    private val KEY_ROUND = Range(1, 2, 1, 2, true, false, 1, 1)
    private val STEP = Range(2, 3, 1, 2, false, true, 3, 1)

    /** Whether a value in [style] may be drawn round. */
    fun roundSuits(style: String): Boolean =
        style == CarValueFormat.STYLE_NUMBER || style == CarValueFormat.STYLE_GAUGE || style == CarValueFormat.STYLE_ONOFF

    /** Whether [control] may be drawn round (a key; a step's − and + need a box). */
    fun roundSuits(control: CarControls.Control?): Boolean = control != null && control.kind != CarControls.Kind.STEP

    /** A Car value tile of [key] in its [style] (the config's, null: the reading's own) and [shape] ("circle" or not). */
    fun value(key: String, style: String?, shape: String?): Range {
        val s = CarSignals.of(key)
        val st = if (s == null) CarValueFormat.STYLE_NUMBER else CarValueFormat.styleOf(s, style)
        val round = shape == SHAPE_CIRCLE && roundSuits(st)
        return when (st) {
            CarValueFormat.STYLE_GAUGE -> if (round) GAUGE_ROUND else GAUGE
            CarValueFormat.STYLE_BAR -> BAR
            CarValueFormat.STYLE_ONOFF -> if (round) LIGHT_ROUND else LIGHT
            CarValueFormat.STYLE_TEXT -> TEXT
            else -> if (round) NUMBER_ROUND else NUMBER
        }
    }

    /** A Car control tile of control [id] in its [shape]. */
    fun control(id: String, shape: String?): Range {
        val c = CarControls.of(id)
        if (c?.kind == CarControls.Kind.STEP) return STEP
        return if (shape == SHAPE_CIRCLE && roundSuits(c)) KEY_ROUND else KEY
    }

    /**
     * A key tile that isn't a car control (the launcher's talk button), in its [shape]: a control key's spans, 1×1 to
     * 3×2, and as a circle only 1×1 and 2×2.
     */
    fun key(shape: String?): Range = if (shape == SHAPE_CIRCLE) KEY_ROUND else KEY

    /** Whether the tile is drawn round: a circle asked for, in a style that may be. */
    fun isRound(valueKey: String?, controlId: String?, style: String?, shape: String?): Boolean {
        if (shape != SHAPE_CIRCLE) return false
        if (controlId != null) return roundSuits(CarControls.of(controlId))
        val s = valueKey?.let { CarSignals.of(it) }
        return roundSuits(if (s == null) CarValueFormat.STYLE_NUMBER else CarValueFormat.styleOf(s, style))
    }
}
