package com.overdrive.glasskit.card

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Locale

/** The Clock card's text: 12 and 24 hours, Latin digits in every locale, the date line and the type sizes. */
class ClockTextTest {
    private val saved = Locale.getDefault()

    @After
    fun restoreLocale() = Locale.setDefault(saved)

    @Test
    fun latinDigitsAndEdges() {
        assertEquals("12:00", ClockText.time(0, 0, false)); assertEquals("AM", ClockText.amPm(0, false))
        assertEquals("12:30", ClockText.time(12, 30, false)); assertEquals("PM", ClockText.amPm(12, false))
        assertEquals("9:05", ClockText.time(9, 5, false)); assertEquals("21:47", ClockText.time(21, 47, true))
        assertEquals("", ClockText.amPm(21, true))
        Locale.setDefault(Locale("ar")); assertEquals("21:47", ClockText.time(21, 47, true))
    }

    @Test
    fun twelveHoursInArabicAndHindi() {
        for (tag in listOf("ar", "ar-EG", "hi", "hi-IN", "fa")) {
            Locale.setDefault(Locale.forLanguageTag(tag))
            assertEquals(tag, "12:00", ClockText.time(0, 0, false))
            assertEquals(tag, "12:00", ClockText.time(12, 0, false))
            assertEquals(tag, "11:59", ClockText.time(23, 59, false))
            assertEquals(tag, "00:00", ClockText.time(0, 0, true))
            assertEquals(tag, "09:05", ClockText.time(9, 5, true))
        }
    }

    @Test
    fun dateLine() = assertEquals("THU 10 DEC", ClockText.date(Calendar.THURSDAY, 10, 11, Locale.UK))

    @Test
    fun dateDigitsStayLatin() {
        for (tag in listOf("ar", "hi", "fa")) {
            val d = ClockText.date(Calendar.THURSDAY, 10, 11, Locale.forLanguageTag(tag))
            assertTrue("$tag: $d", d.contains(" 10 "))
        }
    }

    @Test
    fun sizes() {
        assertArrayEquals(floatArrayOf(110f, 32f), ClockText.sizes(200f), 0.01f)
        assertEquals(168f, ClockText.sizes(400f)[0], 0.01f)
    }

    @Test
    fun regularIsTheCardsFirstLook() {
        val r = CardStyle.Weight.REGULAR
        assertEquals(500, ClockText.timeWeight(r))
        assertEquals(600, ClockText.smallWeight(r))
        assertEquals(-0.025f, ClockText.timeTracking(r), 0f)
        assertEquals(0.08f, ClockText.dateTracking(r), 0f)
        // light is lighter and bold bolder, the small lines a step bolder than a light time
        assertEquals(300, ClockText.timeWeight(CardStyle.Weight.LIGHT))
        assertEquals(500, ClockText.smallWeight(CardStyle.Weight.LIGHT))
        assertEquals(700, ClockText.timeWeight(CardStyle.Weight.BOLD))
        assertEquals(700, ClockText.smallWeight(CardStyle.Weight.BOLD))
    }

    @Test
    fun linesAlignByTheirInk() {
        // a line whose ink runs from 6 to 206 past where it starts, in a 600 wide card with 28 at each side
        assertEquals(22f, ClockText.lineX(CardStyle.Align.LEFT, 600f, 28f, 6f, 206f), 0f) // ink from 28
        assertEquals(366f, ClockText.lineX(CardStyle.Align.RIGHT, 600f, 28f, 6f, 206f), 0f) // ink to 572
        assertEquals(194f, ClockText.lineX(CardStyle.Align.CENTRE, 600f, 28f, 6f, 206f), 0f) // ink 200..400
        // a negative side bearing (a big figure's ink before its start) is still on the edge
        assertEquals(31f, ClockText.lineX(CardStyle.Align.LEFT, 600f, 28f, -3f, 100f), 0f)
    }

    @Test
    fun theTimeAndTheDateSitAsTheyAlwaysDid() {
        val h = 290f
        val figTop = -112f // the figures' tops above their baseline
        val dateTop = -33f // the date's caps above its own
        // the card's first arithmetic: the pair as far apart as the date's caps are tall, centred
        val gap = -dateTop
        val group = -figTop + gap + -dateTop
        val timeBase = (h - group) / 2f - figTop
        assertEquals(timeBase, ClockText.timeBase(h, figTop, dateTop, date = true), 0f)
        assertEquals(timeBase + gap - dateTop, ClockText.dateBase(timeBase, dateTop), 0f)
        // the time alone: its figures centred in the card
        val alone = ClockText.timeBase(h, figTop, dateTop, date = false)
        assertEquals(h / 2f, alone + figTop / 2f, 0.001f)
        assertTrue(alone > timeBase) // it moves down to the middle
        assertEquals(h - alone, alone + figTop, 0.001f) // as much room above its tops as under its baseline
    }
}
