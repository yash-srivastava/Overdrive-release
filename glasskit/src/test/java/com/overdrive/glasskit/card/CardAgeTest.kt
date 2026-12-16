package com.overdrive.glasskit.card

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** When the cards caption the car's readings while core is away, and how they say when the readings are from. */
class CardAgeTest {
    private val zone = TimeZone.getTimeZone("Europe/London")

    /** Thursday 10 December 2026 at [h]:[m] in [zone], plus [days] days. */
    private fun at(h: Int, m: Int, days: Int = 0): Long = Calendar.getInstance(zone, Locale.ROOT).run {
        clear()
        set(2026, Calendar.DECEMBER, 10, h, m, 0)
        add(Calendar.DAY_OF_MONTH, days)
        timeInMillis
    }

    @Test
    fun captionsOnlyOldReadingsWhileCoreIsAway() {
        val now = at(18, 50)
        // core answers (or only reconnects): never, however old
        assertFalse(CardAge.captioned(away = false, atMs = at(9, 0), nowMs = now))
        // away: from two minutes on
        assertFalse(CardAge.captioned(true, now - CardAge.CAPTION_AFTER_MS + 1, now))
        assertTrue(CardAge.captioned(true, now - CardAge.CAPTION_AFTER_MS, now))
        assertTrue(CardAge.captioned(true, at(18, 42), now))
        // a reading of no known time says nothing; one from the future (the clock moved) neither
        assertFalse(CardAge.captioned(true, 0L, now))
        assertFalse(CardAge.captioned(true, now + CardAge.AHEAD_MS + 1, now))
    }

    @Test
    fun nextChangeIsTheThresholdThenMidnight() {
        val read = at(18, 42)
        assertEquals(read + CardAge.CAPTION_AFTER_MS, CardAge.nextChangeMs(true, read, at(18, 43), zone))
        // captioned: the wording changes at midnight ("18:42" becomes "Thu 18:42")
        assertEquals(at(0, 0, days = 1), CardAge.nextChangeMs(true, read, at(18, 50), zone))
        assertEquals(CardAge.NEVER, CardAge.nextChangeMs(false, read, at(18, 50), zone))
        assertEquals(CardAge.NEVER, CardAge.nextChangeMs(true, 0L, at(18, 50), zone))
    }

    @Test
    fun todayInTheOwnersHours() {
        val now = at(18, 50)
        assertEquals("18:42", CardAge.time(at(18, 42), now, true, zone, Locale.UK))
        assertEquals("6:42 PM", CardAge.time(at(18, 42), now, false, zone, Locale.US))
        assertEquals("00:05", CardAge.time(at(0, 5), now, true, zone, Locale.UK))
        assertEquals("12:05 AM", CardAge.time(at(0, 5), now, false, zone, Locale.US))
        assertEquals("12:00 PM", CardAge.time(at(12, 0), now, false, zone, Locale.US))
    }

    @Test
    fun anEarlierDayNamesItsWeekdayThenItsDate() {
        val now = at(9, 10)
        assertEquals("Wed 18:42", CardAge.time(at(18, 42, days = -1), now, true, zone, Locale.UK))
        assertEquals("Fri 6:42 PM", CardAge.time(at(18, 42, days = -6), now, false, zone, Locale.US))
        assertEquals("3 Dec", CardAge.time(at(18, 42, days = -7), now, true, zone, Locale.UK))
        // across the new year: counted in days, not in days of the year
        val jan = at(0, 30, days = 22) // 1 January 2027
        assertEquals("Thu 23:55", CardAge.time(at(23, 55, days = 21), jan, true, zone, Locale.UK))
    }

    @Test
    fun theShortFormNeverReadsAsToday() {
        val now = at(18, 50)
        assertEquals("6:42", CardAge.shortTime(at(18, 42), now, false, zone, Locale.US))
        assertEquals("18:42", CardAge.shortTime(at(18, 42), now, true, zone, Locale.UK))
        // an earlier day: its weekday alone, never a bare time
        assertEquals("Wed", CardAge.shortTime(at(18, 42, days = -1), now, true, zone, Locale.UK))
        assertEquals("3 Dec", CardAge.shortTime(at(18, 42, days = -7), now, false, zone, Locale.UK))
    }

    @Test
    fun digitsStayLatin() {
        val now = at(18, 50)
        for (tag in listOf("ar", "hi", "fa")) {
            val saved = Locale.getDefault()
            try {
                Locale.setDefault(Locale.forLanguageTag(tag))
                assertEquals(tag, "18:42", CardAge.time(at(18, 42), now, true, zone, Locale.forLanguageTag(tag)))
                assertTrue(tag, CardAge.time(at(18, 42, days = -9), now, true, zone, Locale.forLanguageTag(tag)).startsWith("1 "))
            } finally {
                Locale.setDefault(saved)
            }
        }
    }

    @Test
    fun onlyWhatChangesTheCarWaitsForCore() {
        for (t in intArrayOf(CardAction.LOCK, CardAction.UNLOCK, CardAction.TRUNK_OPEN, CardAction.TRUNK_CLOSE,
                CardAction.WINDOWS_CLOSE, CardAction.WINDOWS_VENT, CardAction.FIND_CAR, CardAction.FLASH_LIGHTS,
                CardAction.CLIMATE_POWER, CardAction.FAN_STEP, CardAction.FAN_SET, CardAction.TEMP_STEP, CardAction.SEAT_HEAT,
                CardAction.SEAT_VENT, CardAction.STEERING_HEAT, CardAction.DEFROST, CardAction.RECIRC, CardAction.AUTO,
                CardAction.CHARGE_TARGET, CardAction.BATTERY_WARM, CardAction.SENTRY, CardAction.RUN_SHORTCUT,
                CardAction.APPLY_SEAT)) {
            assertTrue(CardAction.name(t), CardAction.toCar(t))
        }
        // opening something, media, a call and the cards' own settings work as usual while core is away
        for (t in intArrayOf(CardAction.MEDIA_PLAY_PAUSE, CardAction.MEDIA_NEXT, CardAction.MEDIA_PREV, CardAction.MEDIA_OPEN,
                CardAction.DIAL, CardAction.OPEN_PHONE, CardAction.NAVIGATE, CardAction.OPEN_NAV, CardAction.LAUNCH,
                CardAction.OPEN_CORE, CardAction.GRANT, CardAction.EDIT_SHORTCUT, CardAction.TYRE_UNIT)) {
            assertFalse(CardAction.name(t), CardAction.toCar(t))
        }
    }
}
