package com.overdrive.glasskit.card

import com.overdrive.glasskit.GlassShape
import com.overdrive.glasskit.GlassSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A card's contents grow with it past its kind's design size, in both directions, and only there: every shape against
 * its own base, never below 1 nor above [CardScale.MAX].
 */
class CardScaleTest {
    private val kinds = CardCatalog.KINDS + CardCatalog.APP + CardCatalog.kind(CardCatalog.MISSING)!!

    /** Every span a kind takes on the landscape grid (12×6). */
    private fun spans(k: CardCatalog.Kind) = (1..12).flatMap { c -> (1..6).map { r -> GlassSpan(c, r) } }.filter { k.allows(it) }

    private fun k(id: String, cols: Int, rows: Int) = CardScale.of(id, cols, rows)

    @Test
    fun aCardAtItsDefaultSizeIsDrawnAsDesigned() {
        for (kind in kinds) assertEquals(kind.id, 1f, CardScale.of(kind, kind.preferred.cols, kind.preferred.rows), 0f)
    }

    @Test
    fun neverBelowOneNorAboveTheMost() {
        var most = 0f
        for (kind in kinds) for (s in spans(kind)) {
            val v = CardScale.of(kind, s.cols, s.rows)
            assertTrue("$kind $s: $v", v in 1f..CardScale.MAX)
            most = maxOf(most, v)
        }
        // the catalog's tallest cards: four rows (4/3), the Music card's five (5/3); the rule's own cap past that
        assertEquals(5f / 3f, most, 1e-6f)
        assertEquals(CardScale.MAX, k("music", 12, 6), 0f)
        assertEquals(CardScale.MAX, k("music", 12, 12), 0f)
    }

    @Test
    fun oneRowTwoRowsAndSquaresNeverGrow() {
        // a strip or a pill is one row, a card two, a square two columns: none is bigger than its base both ways
        for (kind in kinds) for (s in spans(kind)) {
            if (GlassShape.forSpan(s.cols, s.rows) == GlassShape.LARGE) continue
            assertEquals("$kind $s", 1f, CardScale.of(kind, s.cols, s.rows), 0f)
        }
        assertEquals(1f, k("music", 12, 2), 0f)
        assertEquals(1f, k("music", 2, 5), 0f)
        assertEquals(1f, k("battery", 12, 1), 0f)
    }

    @Test
    fun aTallCardGrowsByTheDimensionThatGrewLeast() {
        // Music: its tall arrangement (bigger artwork and title) is drawn for 3×3
        assertEquals(1f, k("music", 3, 3), 0f)
        assertEquals(1f, k("music", 6, 3), 0f) // only wider: more room, same size
        assertEquals(1f, k("music", 3, 5), 0f) // only taller: the same
        assertEquals(4f / 3f, k("music", 4, 4), 1e-6f)
        assertEquals(4f / 3f, k("music", 6, 4), 1e-6f)
        assertEquals(5f / 3f, k("music", 5, 5), 1e-6f)
        assertEquals(5f / 3f, k("music", 12, 5), 1e-6f)
        // Battery: drawn for its 5 columns, three rows tall
        assertEquals(1f, k("battery", 4, 4), 0f)
        assertEquals(1f, k("battery", 5, 4), 0f)
        assertEquals(1.2f, k("battery", 6, 4), 1e-6f)
        assertEquals(4f / 3f, k("battery", 8, 4), 1e-6f)
        assertEquals(4f / 3f, k("battery", 12, 4), 1e-6f)
        // Charging: its figures and curve want its 7 columns
        assertEquals(1f, k("charging", 6, 4), 0f)
        assertEquals(8f / 7f, k("charging", 8, 4), 1e-6f)
        // the Clock from its 6 columns, the Weather and Drive from 4, the Vehicle controls (the car beside its keys) from 5
        assertEquals(7f / 6f, k("clock", 7, 4), 1e-6f)
        assertEquals(4f / 3f, k("clock", 8, 4), 1e-6f)
        assertEquals(1.25f, k("weather", 5, 4), 1e-6f)
        assertEquals(4f / 3f, k("weather", 8, 4), 1e-6f)
        assertEquals(1.25f, k("drive", 5, 4), 1e-6f)
        assertEquals(1.2f, k("controls", 6, 4), 1e-6f)
        assertEquals(4f / 3f, k("controls", 10, 4), 1e-6f)
    }

    @Test
    fun itGrowsWithTheCardAndNeverShrinksAsItGrows() {
        for (kind in kinds) for (s in spans(kind)) {
            val v = CardScale.of(kind, s.cols, s.rows)
            for (bigger in listOf(GlassSpan(s.cols + 1, s.rows), GlassSpan(s.cols, s.rows + 1))) {
                if (!kind.allows(bigger) || GlassShape.forSpan(bigger.cols, bigger.rows) != GlassShape.forSpan(s.cols, s.rows)) continue
                assertTrue("$kind $s → $bigger", CardScale.of(kind, bigger.cols, bigger.rows) >= v)
            }
        }
    }

    @Test
    fun eachKindsTallBase() {
        // the span each kind's tall (LARGE) arrangement is drawn for at 1: its default width (three columns at least),
        // three rows. A kind whose largest card is three rows tall never grows; tiles and lists of keys have no tall card.
        val tall = mapOf(
            "battery" to GlassSpan(5, 3), "charging" to GlassSpan(7, 3), "trip" to GlassSpan(5, 3), "drive" to GlassSpan(4, 3),
            "dynamics" to GlassSpan(3, 3), "roadsense" to GlassSpan(3, 3), "power" to GlassSpan(3, 3), "controls" to GlassSpan(5, 3),
            "climate" to GlassSpan(3, 3), "weather" to GlassSpan(4, 3), "clock" to GlassSpan(6, 3), "music" to GlassSpan(3, 3),
            "phone" to GlassSpan(3, 3), "places" to GlassSpan(3, 3), "departure" to GlassSpan(3, 3), "sentry" to GlassSpan(4, 3),
            "speed" to GlassSpan(3, 3), "session" to GlassSpan(7, 3), "wait" to GlassSpan(5, 3), "target" to GlassSpan(5, 3),
            "tyres" to GlassSpan(3, 3), CardCatalog.MISSING to GlassSpan(3, 3),
        )
        for ((id, base) in tall) {
            val kind = CardCatalog.kind(id)!!
            assertTrue(id, GlassShape.LARGE in kind.shapes)
            assertEquals(id, base, CardScale.base(kind, GlassShape.LARGE))
        }
        // every kind with a tall card is listed
        assertEquals(kinds.filter { GlassShape.LARGE in it.shapes }.map { it.id }.toSet(), tall.keys)
        // the ones that never grow: no span of theirs is past their base both ways
        val never = kinds.filter { kind -> spans(kind).all { CardScale.of(kind, it.cols, it.rows) == 1f } }.map { it.id }.toSet()
        assertEquals(setOf("roadsense", "shortcuts", "seats", "departure", "sentry", "session", "wait", "target",
            "lock", "trunk", "windows", "findcar", CardCatalog.APP_PREFIX), never)
    }

    @Test
    fun anUnknownKindIsDrawnAsDesigned() {
        assertEquals(1f, k("no-such-kind", 12, 6), 0f)
        assertEquals(1f, k("app:com.example", 4, 2), 0f)
        assertEquals(1f, CardScale.of(null as CardCatalog.Kind?, 6, 6), 0f)
        assertEquals(1f, k("music", 0, 4), 0f)
    }
}
