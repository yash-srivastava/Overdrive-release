package com.overdrive.glasskit.card

import java.text.DateFormatSymbols
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * How old the car's readings on a home card are, and how the card says so. While core is away (the host's link has
 * been down past its grace) a card whose readings are at least [CAPTION_AFTER_MS] old captions them with their time,
 * quietly, in its caption style: "As of 18:42" (the owner's 12 or 24 hours), "As of Tue 18:42" for an earlier day this
 * week, "As of 3 Dec" before that. Fresher readings, a link that is only reconnecting, or readings of no known time
 * show nothing: a card never says more than it knows. Pure, so it is unit tested.
 */
object CardAge {
    /**
     * Two minutes: long enough that core coming back after a restart (within seconds) never captions anything, short
     * enough that a card never shows readings older than that without saying when they are from.
     */
    const val CAPTION_AFTER_MS = 2 * 60_000L

    /** A reading time this far ahead of the clock means the clock moved (set, or a new zone): its age is unknown. */
    const val AHEAD_MS = 5 * 60_000L

    /** [nextChangeMs] when nothing will change by itself. */
    const val NEVER = Long.MAX_VALUE

    private const val DAY_MS = 24 * 60 * 60_000L

    /** Whether readings taken at [atMs] (wall clock, 0 unknown) are captioned at [nowMs] while core is [away]. */
    fun captioned(away: Boolean, atMs: Long, nowMs: Long): Boolean =
        away && atMs > 0L && atMs <= nowMs + AHEAD_MS && nowMs - atMs >= CAPTION_AFTER_MS

    /**
     * When the caption for these inputs next changes by itself (wall clock): when the readings turn old enough, or,
     * once captioned, the next midnight in [zone] (today's "18:42" becomes "Tue 18:42"). [NEVER] while core is back or
     * the time is unknown.
     */
    fun nextChangeMs(away: Boolean, atMs: Long, nowMs: Long, zone: TimeZone): Long {
        if (!away || atMs <= 0L || atMs > nowMs + AHEAD_MS) return NEVER
        val due = atMs + CAPTION_AFTER_MS
        if (nowMs < due) return due
        val cal = Calendar.getInstance(zone, Locale.ROOT)
        cal.timeInMillis = nowMs
        cal.add(Calendar.DAY_OF_MONTH, 1)
        cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0); cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /**
     * The readings' time as a caption says it, from [nowMs]'s point of view in [zone]: "18:42" or "6:42 PM" ([is24])
     * today, "Tue 18:42" on an earlier day of the past week, "3 Dec" before that. Latin digits in every locale, like the
     * cards' other figures; [locale] names the weekday, the month and AM/PM.
     */
    fun time(atMs: Long, nowMs: Long, is24: Boolean, zone: TimeZone, locale: Locale): String {
        val cal = Calendar.getInstance(zone, Locale.ROOT)
        cal.timeInMillis = atMs
        val ago = localDay(nowMs, zone) - localDay(atMs, zone)
        val symbols = DateFormatSymbols.getInstance(locale)
        if (ago >= 7) {
            val month = symbols.shortMonths.getOrNull(cal.get(Calendar.MONTH)).orEmpty()
            return if (month.isEmpty()) digits(cal.get(Calendar.DAY_OF_MONTH)) else digits(cal.get(Calendar.DAY_OF_MONTH)) + " " + month
        }
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val clock = ClockText.time(hour, cal.get(Calendar.MINUTE), is24).let { t ->
            if (is24) t else ClockText.amPm(hour, false, locale).let { if (it.isEmpty()) t else "$t $it" }
        }
        if (ago <= 0) return clock
        val day = symbols.shortWeekdays.getOrNull(cal.get(Calendar.DAY_OF_WEEK)).orEmpty()
        return if (day.isEmpty()) clock else "$day $clock"
    }

    /**
     * [time]'s short form, for a card whose header has little room: today's time without AM/PM ("6:42", "18:42"), an
     * earlier day's weekday alone ("Tue"), an older one's date ("3 Dec"): never a time that could read as today's.
     */
    fun shortTime(atMs: Long, nowMs: Long, is24: Boolean, zone: TimeZone, locale: Locale): String {
        val ago = localDay(nowMs, zone) - localDay(atMs, zone)
        if (ago >= 7) return time(atMs, nowMs, is24, zone, locale)
        val cal = Calendar.getInstance(zone, Locale.ROOT)
        cal.timeInMillis = atMs
        if (ago <= 0) return ClockText.time(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), is24)
        return DateFormatSymbols.getInstance(locale).shortWeekdays.getOrNull(cal.get(Calendar.DAY_OF_WEEK)).orEmpty()
            .ifEmpty { time(atMs, nowMs, is24, zone, locale) }
    }

    /** The day [ms] falls on in [zone], counted from the epoch. */
    private fun localDay(ms: Long, zone: TimeZone): Long = Math.floorDiv(ms + zone.getOffset(ms), DAY_MS)

    private fun digits(v: Int): String {
        val out = StringBuilder(2)
        var n = if (v < 0) 0 else v
        do { out.insert(0, '0' + n % 10); n /= 10 } while (n > 0)
        return out.toString()
    }
}
