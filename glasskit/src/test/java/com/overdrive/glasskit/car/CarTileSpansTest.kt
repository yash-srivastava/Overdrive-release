package com.overdrive.glasskit.car

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Car values: each style's spans ([CarTileSpans]): a number 1×1–4×2, a gauge 2×2–4×4, a bar 2×1–6×2, a light 1×1–2×2,
 * words 2×1–6×2, a control 1×1–3×2 (a step 3×1, 2×2, 3×2); a circle only at their square spans and only where it suits.
 */
class CarTileSpansTest {
    private fun spans(r: CarTileSpans.Range): Set<Pair<Int, Int>> {
        val out = HashSet<Pair<Int, Int>>()
        for (w in 1..12) for (h in 1..12) if (r.allows(w, h)) out.add(w to h)
        return out
    }

    private fun grid(w: IntRange, h: IntRange) = w.flatMap { a -> h.map { b -> a to b } }.toSet()

    @Test
    fun eachStyleTakesItsOwnSpans() {
        assertEquals(grid(1..4, 1..2), spans(CarTileSpans.value("soc", "number", null)))
        assertEquals(grid(2..4, 2..4), spans(CarTileSpans.value("soc", "gauge", null)))
        assertEquals(grid(2..6, 1..2), spans(CarTileSpans.value("soc", "bar", null)))
        assertEquals(grid(1..2, 1..2), spans(CarTileSpans.value("locked", "onoff", null)))
        assertEquals(grid(2..6, 1..2), spans(CarTileSpans.value("gear", "text", null)))
        assertEquals(grid(1..3, 1..2), spans(CarTileSpans.control("locks", null)))
        assertEquals(setOf(3 to 1, 2 to 2, 3 to 2), spans(CarTileSpans.control("temperature", null)))
    }

    @Test
    fun aCircleTakesOnlyItsStylesSquares() {
        assertEquals(setOf(1 to 1, 2 to 2), spans(CarTileSpans.value("soc", "number", "circle")))
        assertEquals(setOf(2 to 2, 3 to 3, 4 to 4), spans(CarTileSpans.value("soc", "gauge", "circle")))
        assertEquals(setOf(1 to 1, 2 to 2), spans(CarTileSpans.value("locked", "onoff", "circle")))
        assertEquals(setOf(1 to 1, 2 to 2), spans(CarTileSpans.control("locks", "circle")))
        // a bar, words and a step stay boxes whatever the shape says
        assertEquals(spans(CarTileSpans.value("soc", "bar", null)), spans(CarTileSpans.value("soc", "bar", "circle")))
        assertEquals(spans(CarTileSpans.value("gear", "text", null)), spans(CarTileSpans.value("gear", "text", "circle")))
        assertEquals(spans(CarTileSpans.control("fan", null)), spans(CarTileSpans.control("fan", "circle")))
        assertTrue(CarTileSpans.isRound("soc", null, "gauge", "circle"))
        assertFalse(CarTileSpans.isRound("soc", null, "bar", "circle"))
        assertFalse(CarTileSpans.isRound(null, "temperature", null, "circle"))
        assertTrue(CarTileSpans.isRound(null, "hazard", null, "circle"))
    }

    @Test
    fun aStyleTheReadingLacksIsItsOwn() {
        // a gauge needs a range: a yes/no reading draws its light, a word its words
        assertEquals(spans(CarTileSpans.value("locked", "onoff", null)), spans(CarTileSpans.value("locked", "gauge", null)))
        // an unknown key (a newer layout's) is a number
        assertEquals(grid(1..4, 1..2), spans(CarTileSpans.value("some_new.key", null, null)))
    }

    @Test
    fun eachIsAddedAtAnAllowedSizeAndSnapsToOne() {
        for (st in listOf("number", "gauge", "bar", "onoff", "text")) for (shape in listOf(null, "circle")) {
            val key = if (st == "onoff") "locked" else if (st == "text") "gear" else "soc"
            val r = CarTileSpans.value(key, st, shape)
            assertTrue("$st $shape", r.allows(r.defaultW, r.defaultH))
        }
        val gauge = CarTileSpans.value("soc", "gauge", "circle")
        assertEquals(2 shl 8 or 2, gauge.nearestPacked(3, 2)) // (a row counts more than a column)
        assertEquals(4 shl 8 or 4, gauge.nearestPacked(6, 5))
        val step = CarTileSpans.control("charge_limit", null)
        assertEquals(3 shl 8 or 1, step.nearestPacked(1, 1))
    }

    @Test
    fun aKeyTileTakesAControlsSpans() {
        // the launcher's talk button: a key that isn't a car control, sized and shaped as a control's key
        assertEquals(grid(1..3, 1..2), spans(CarTileSpans.key(null)))
        assertEquals(grid(1..3, 1..2), spans(CarTileSpans.key(CarTileSpans.SHAPE_BOX)))
        assertEquals(setOf(1 to 1, 2 to 2), spans(CarTileSpans.key(CarTileSpans.SHAPE_CIRCLE)))
        assertEquals(2, CarTileSpans.key(null).defaultW)
        assertEquals(1, CarTileSpans.key(CarTileSpans.SHAPE_CIRCLE).defaultW)
    }
}
