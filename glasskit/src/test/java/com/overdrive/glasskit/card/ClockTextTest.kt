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
}
