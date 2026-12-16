package com.overdrive.glasskit.card

import com.overdrive.glasskit.GlassShape
import com.overdrive.glasskit.GlassSpan
import kotlin.math.max
import kotlin.math.min

/**
 * How much a home grid card's contents grow with its size. A face is drawn for its kind's design size: up to that
 * size a bigger card only gives the face more room, and past it in both directions the face's design px grow by
 * [of] (its padding, type, keys, icons, the controls it draws and their touch areas, all together), up to [MAX]. Never
 * below 1: a smaller span is another shape with an arrangement of its own, not a shrunken one.
 *
 * Each shape is measured against its own base ([base]): the kind's default span ([CardCatalog.Kind.preferred]) grown to
 * that shape's smallest span ([smallest]). A face lays each shape out in its own way (a tall card's bigger figures, the
 * Music card's bigger artwork, the car beside the Vehicle controls' keys, more rows of a list), so the base is where
 * that arrangement is drawn at 1, and a richer shape isn't scaled again for what it already draws bigger. So only a
 * tall card grows: one taller than three rows and wider than its kind's default width (three columns at least). One
 * row, two rows and the two-column squares are drawn as designed at any width.
 *
 * Pure: it reads only the catalog's spans. The card's glass (its corners, edge and shadow) keeps the host's unit.
 */
object CardScale {
    /** The most a card's contents grow. */
    const val MAX = 2f

    /** The content scale of a [kind] card spanning [cols]×[rows] cells; 1 for an unknown kind. */
    fun of(kind: String, cols: Int, rows: Int): Float = of(CardCatalog.kind(kind), cols, rows)

    /** The content scale of a [kind] card spanning [cols]×[rows] cells; 1 for none. */
    fun of(kind: CardCatalog.Kind?, cols: Int, rows: Int): Float {
        if (kind == null || cols <= 0 || rows <= 0) return 1f
        val b = base(kind, GlassShape.forSpan(cols, rows))
        return min(cols.toFloat() / b.cols, rows.toFloat() / b.rows).coerceIn(1f, MAX)
    }

    /** The span [kind]'s [shape] is drawn for at scale 1: the kind's default span, at least the shape's smallest. */
    fun base(kind: CardCatalog.Kind, shape: GlassShape): GlassSpan {
        val s = smallest(shape)
        return GlassSpan(max(kind.preferred.cols, s.cols), max(kind.preferred.rows, s.rows))
    }

    /** The smallest span of [shape] ([GlassShape.of]'s). */
    fun smallest(shape: GlassShape): GlassSpan = when (shape) {
        GlassShape.PILL -> GlassSpan(1, 1)
        GlassShape.STRIP -> GlassSpan(3, 1)
        GlassShape.SQUARE -> GlassSpan(2, 2)
        GlassShape.CARD -> GlassSpan(3, 2)
        GlassShape.LARGE -> GlassSpan(3, 3)
    }
}
