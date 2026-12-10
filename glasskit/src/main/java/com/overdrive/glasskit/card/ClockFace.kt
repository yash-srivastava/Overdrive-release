package com.overdrive.glasskit.card

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import com.overdrive.glasskit.GlassDataSource
import com.overdrive.glasskit.R
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max

/**
 * Clock: the time, large, in the owner's 12 or 24 hours ([com.overdrive.app.overlay.glass.GlassEnv.clock24]) with a
 * small AM/PM, and the date under it ("THU 10 DEC"), left-aligned in the look's face with Latin digits.
 *
 * Type: the time is [ClockText.TIME] of the card's height (at most [ClockText.TIME_MAX] design px) and the date
 * [ClockText.DATE]; both shrink together when the widest time this card can show would not fit its width, so the
 * size never changes from one minute to the next. Display tracking for the time, its colon lifted onto the figures'
 * centre, the AM/PM's caps level with the figures' tops, and the time's and the date's ink lined up on one left edge.
 *
 * The head unit's own clock: it never fogs while core is away. It formats once a minute (on a tick posted for the
 * next minute while it shows) and draws three runs of the time, the AM/PM and the date, allocating nothing per frame.
 */
class ClockFace(ctx: Context) : CardFace(ctx) {
    override val parts = 0
    override val labelRes = R.string.glass_card_clock
    override val ownData: Boolean get() = true

    private val timeP = textPaint()
    private val ampmP = textPaint()
    private val dateP = textPaint()

    // what shows now (formatted once a minute)
    private var time = ""
    private var colonAt = -1
    private var ampm = ""
    private var date: CharSequence = ""
    private var dateSrc = ""
    private var dateLaid = -1
    private var layoutGen = 0
    private var minuteKey = Long.MIN_VALUE
    private var shown24 = true
    private var laid24: Boolean? = null
    private var hoursW = 0f
    private var colonW = 0f
    private var minutesW = 0f
    private var timeX = 0f
    private var dateX = 0f
    private val cal = Calendar.getInstance()

    // geometry (layout)
    private var timeBase = 0f
    private var dateBase = 0f
    private var ampmBase = 0f
    private var colonDy = 0f
    private var ampmGap = 0f
    private var room = 0f
    private val bounds = Rect()

    override fun hasData(data: GlassDataSource) = true

    override fun bind(data: GlassDataSource, parts: Int): Boolean = false

    override fun layout() {
        val is24 = use24()
        laid24 = is24
        val locale = locale()
        val am = ClockText.amPm(0, false, locale)
        val pm = ClockText.amPm(12, false, locale)
        room = w - pad * 2f
        val s = ClockText.sizes(h / u)
        types(s[0], s[1])
        // the widest time this card shows (two figures each side of the colon, and the longer AM/PM in 12 hours) sets
        // the sizes once: they never move with the minutes
        var widest = 0f
        for (i in DIGITS.indices) widest = max(widest, timeP.measureText(DIGITS, i, i + 1))
        var timeW = widest * 4f + timeP.measureText(":")
        if (!is24) timeW += gapAfterTime() + max(ampmP.measureText(am), ampmP.measureText(pm))
        if (timeW > room && timeW > 0f) {
            val k = room / timeW
            types(s[0] * k, s[1] * k)
        }
        ampmGap = gapAfterTime()

        // the figures' box, and the colon lifted onto its middle (a colon sits for lower case in most faces)
        timeP.getTextBounds(DIGITS, 0, 1, bounds)
        val figTop = bounds.top.toFloat()
        val figBottom = bounds.bottom.toFloat()
        timeP.getTextBounds(":", 0, 1, bounds)
        colonDy = ((figTop + figBottom) - (bounds.top + bounds.bottom)) / 2f
        dateP.getTextBounds(CAPS, 0, CAPS.length, bounds)
        val dateTop = bounds.top.toFloat()
        ampmP.getTextBounds(CAPS, 0, CAPS.length, bounds)
        val ampmTop = bounds.top.toFloat()

        // the time over the date, the pair centred in the card: as far apart as the date's caps are tall
        val gap = -dateTop
        val group = -figTop + gap + -dateTop
        val top = (h - group) / 2f
        timeBase = top - figTop
        dateBase = timeBase + gap - dateTop
        ampmBase = timeBase + figTop - ampmTop
        minuteKey = Long.MIN_VALUE
        layoutGen++
        refresh(clockNow())
    }

    /** Sets the three paints for a [timeD] and [dateD] design px time and date. */
    private fun types(timeD: Float, dateD: Float) {
        type(timeP, MEDIUM, timeD, TIME_TRACKING); timeP.color = t.ink
        timeP.fontFeatureSettings = TIME_FEATURES
        type(ampmP, SEMIBOLD, timeD * ClockText.AM_PM, 0.04f); ampmP.color = t.ink2
        type(dateP, SEMIBOLD, dateD, 0.08f); dateP.color = t.ink2
    }

    private fun gapAfterTime() = timeP.textSize * 0.08f

    /** Formats the time and the date for [now] (once a minute, and when the card lays out or the clock changes). */
    private fun refresh(now: Long) {
        val is24 = use24()
        minuteKey = now / 60_000L
        shown24 = is24
        val locale = locale()
        cal.timeZone = TimeZone.getDefault() // the car may have crossed into another zone
        cal.timeInMillis = now
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        time = ClockText.time(hour, cal.get(Calendar.MINUTE), is24)
        colonAt = time.indexOf(':')
        ampm = ClockText.amPm(hour, is24, locale)
        hoursW = timeP.measureText(time, 0, colonAt)
        colonW = timeP.measureText(time, colonAt, colonAt + 1)
        minutesW = timeP.measureText(time, colonAt + 1, time.length)
        // the first figure's ink, not its advance, on the card's text edge (a big figure's side bearing shows)
        timeP.getTextBounds(time, 0, 1, bounds)
        timeX = pad - bounds.left
        val d = ClockText.date(cal.get(Calendar.DAY_OF_WEEK), cal.get(Calendar.DAY_OF_MONTH), cal.get(Calendar.MONTH), locale)
        if (d != dateSrc || dateLaid != layoutGen) {
            dateSrc = d
            dateLaid = layoutGen
            date = ellipsize(d, dateP, room)
            dateX = pad
            if (date.isNotEmpty()) {
                val first = date.toString()
                dateP.getTextBounds(first, 0, 1, bounds)
                if (!bounds.isEmpty) dateX = pad - bounds.left
            }
        }
        view?.contentDescription = describe()
    }

    override fun describe(): CharSequence = if (ampm.isEmpty()) "$time, $dateSrc" else "$time $ampm, $dateSrc"

    override fun draw(c: Canvas) {
        if (w <= 0f || h <= 0f) return // not laid out yet
        val now = clockNow()
        val is24 = use24()
        if (is24 != laid24) layout() // the owner's 12/24 hours changed: the widest time differs
        else if (now / 60_000L != minuteKey || is24 != shown24) refresh(now)
        if (colonAt > 0) {
            var x = timeX
            c.drawText(time, 0, colonAt, x, timeBase, timeP)
            x += hoursW
            c.drawText(time, colonAt, colonAt + 1, x, timeBase + colonDy, timeP)
            x += colonW
            c.drawText(time, colonAt + 1, time.length, x, timeBase, timeP)
            x += minutesW
            if (ampm.isNotEmpty()) c.drawText(ampm, 0, ampm.length, x + ampmGap, ampmBase, ampmP)
        }
        if (date.isNotEmpty()) c.drawText(date, 0, date.length, dateX, dateBase, dateP)
        // the next minute, while in sight
        val v = view
        if (v != null && !env.hidden) {
            v.removeCallbacks(minuteTick)
            v.postDelayed(minuteTick, 60_000L - now % 60_000L + 50L)
        }
    }

    override fun onHidden(hidden: Boolean) {
        val v = view ?: return
        v.removeCallbacks(minuteTick)
        if (!hidden) { minuteKey = Long.MIN_VALUE; v.invalidate() }
    }

    private val minuteTick = Runnable { invalidate() }

    private fun use24(): Boolean = env.clock24 ?: android.text.format.DateFormat.is24HourFormat(ctx)

    private fun locale(): Locale = ctx.resources.configuration.locales[0] ?: Locale.getDefault()

    private fun clockNow(): Long = debugClock?.invoke() ?: System.currentTimeMillis()

    companion object {
        private const val DIGITS = "0123456789"
        /** Latin caps: where the date's and the AM/PM's tops are. */
        private const val CAPS = "HMX"
        /** Display tracking for the big figures. */
        private const val TIME_TRACKING = -0.025f
        /** Proportional lining figures: the time reads as a word, not a column of digits. */
        private const val TIME_FEATURES = "'pnum' 1, 'lnum' 1"

        /** Debug builds and previews only: the wall clock the card reads (null: the real one). */
        @JvmStatic var debugClock: (() -> Long)? = null
    }
}
