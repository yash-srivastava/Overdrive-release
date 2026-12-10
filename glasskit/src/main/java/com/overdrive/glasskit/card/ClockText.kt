package com.overdrive.glasskit.card

import java.text.DateFormatSymbols
import java.util.Locale
import kotlin.math.min

/**
 * The Clock card's text and type sizes ([ClockFace]): the time in the owner's 12 or 24 hours, its AM/PM, and the
 * date line ("THU 10 DEC"). Figures are Latin in every locale, like the cards' others. Pure, so it is unit tested.
 */
object ClockText {
    /** The time's size, of the card's height. */
    const val TIME = 0.55f

    /** The date's size, of the card's height. */
    const val DATE = 0.16f

    /** The time's largest size, in design px; the date keeps its ratio to the time beyond it. */
    const val TIME_MAX = 168f

    /** AM/PM's size, of the time's. */
    const val AM_PM = 0.35f

    /** "21:47" in 24 hours, "9:47" in 12 (midnight and noon are 12). */
    fun time(hour: Int, minute: Int, is24: Boolean): String {
        val h = Math.floorMod(hour, 24)
        val m = Math.floorMod(minute, 60)
        val shown = if (is24) h else (h % 12).let { if (it == 0) 12 else it }
        val out = StringBuilder(5)
        if (is24 && shown < 10) out.append('0')
        digits(out, shown).append(':')
        if (m < 10) out.append('0')
        return digits(out, m).toString()
    }

    /** "AM" or "PM" in [locale] (the root locale's by default) after a 12-hour time; "" in 24 hours. */
    fun amPm(hour: Int, is24: Boolean, locale: Locale = Locale.ROOT): String {
        if (is24) return ""
        val s = DateFormatSymbols.getInstance(locale).amPmStrings
        return s.getOrNull(if (Math.floorMod(hour, 24) < 12) 0 else 1).orEmpty()
    }

    /**
     * "THU 10 DEC": [locale]'s short weekday ([dayOfWeek] as [java.util.Calendar.SUNDAY]..SATURDAY) and month
     * ([month0] from 0), upper-cased, around the day of the month in Latin digits.
     */
    fun date(dayOfWeek: Int, day: Int, month0: Int, locale: Locale): String {
        val s = DateFormatSymbols.getInstance(locale)
        val weekday = s.shortWeekdays.getOrNull(dayOfWeek).orEmpty()
        val month = s.shortMonths.getOrNull(month0).orEmpty()
        val out = StringBuilder(weekday.length + month.length + 4)
        if (weekday.isNotEmpty()) out.append(weekday).append(' ')
        digits(out, day)
        if (month.isNotEmpty()) out.append(' ').append(month)
        return out.toString().uppercase(locale)
    }

    /** The time's and the date's sizes for a card [cardH] tall (design px): [time, date]. */
    fun sizes(cardH: Float): FloatArray {
        val time = min(TIME * cardH, TIME_MAX).coerceAtLeast(0f)
        return floatArrayOf(time, time * (DATE / TIME))
    }

    /** [v] (≥ 0) in ASCII digits, whatever the default locale. */
    private fun digits(out: StringBuilder, v: Int): StringBuilder {
        val start = out.length
        var n = if (v < 0) 0 else v
        do {
            out.insert(start, ('0' + n % 10))
            n /= 10
        } while (n > 0)
        return out
    }
}
