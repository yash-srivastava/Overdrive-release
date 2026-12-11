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
 * The owner's style ([CardStyle]): the weight (Light, Regular as above, Bold), the alignment (each line's ink on the
 * left or the right edge, or centred), the date line and the AM/PM shown or not (the time alone is centred in the card),
 * and the time in the ink or the accent. With no glass behind it, it draws in [CardBare]'s inks over its halo.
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
    /** The AM/PM said aloud: there even when it isn't shown, so the time is never ambiguous. */
    private var ampmSaid = ""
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
        // the widest time this card shows (two figures each side of the colon, and the longer AM/PM where it shows) sets
        // the sizes once: they never move with the minutes
        var widest = 0f
        for (i in DIGITS.indices) widest = max(widest, timeP.measureText(DIGITS, i, i + 1))
        var timeW = widest * 4f + timeP.measureText(":")
        if (!is24 && cardStyle.amPm) timeW += gapAfterTime() + max(ampmP.measureText(am), ampmP.measureText(pm))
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

        // the time over the date, the pair centred in the card, as far apart as the date's caps are tall (the time
        // alone when the date is off)
        timeBase = ClockText.timeBase(h, figTop, dateTop, cardStyle.date)
        dateBase = ClockText.dateBase(timeBase, dateTop)
        ampmBase = timeBase + figTop - ampmTop
        minuteKey = Long.MIN_VALUE
        layoutGen++
        refresh(clockNow())
    }

    /** Sets the three paints for a [timeD] and [dateD] design px time and date, in the style's weight and colour. */
    private fun types(timeD: Float, dateD: Float) {
        val wt = cardStyle.weight
        type(timeP, ClockText.timeWeight(wt), timeD, ClockText.timeTracking(wt))
        timeP.color = if (cardStyle.accent) t.accent else t.ink
        timeP.fontFeatureSettings = TIME_FEATURES
        type(ampmP, ClockText.smallWeight(wt), timeD * ClockText.AM_PM, 0.04f); ampmP.color = t.ink2
        type(dateP, ClockText.smallWeight(wt), dateD, ClockText.dateTracking(wt)); dateP.color = t.ink2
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
        ampmSaid = ClockText.amPm(hour, is24, locale)
        ampm = if (cardStyle.amPm) ampmSaid else ""
        hoursW = timeP.measureText(time, 0, colonAt)
        colonW = timeP.measureText(time, colonAt, colonAt + 1)
        minutesW = timeP.measureText(time, colonAt + 1, time.length)
        // the first figure's ink, not its advance, on the card's text edge (a big figure's side bearing shows); right
        // or centred, the line's last ink (the AM/PM's, else the last figure's) too
        timeP.getTextBounds(time, 0, 1, bounds)
        val inkL = bounds.left.toFloat()
        timeX = if (cardStyle.align == CardStyle.Align.LEFT) pad - inkL else {
            val inkR = if (ampm.isNotEmpty()) {
                ampmP.getTextBounds(ampm, 0, ampm.length, bounds)
                hoursW + colonW + minutesW + ampmGap + bounds.right
            } else {
                timeP.getTextBounds(time, colonAt + 1, time.length, bounds)
                hoursW + colonW + bounds.right
            }
            ClockText.lineX(cardStyle.align, w, pad, inkL, inkR)
        }
        val d = ClockText.date(cal.get(Calendar.DAY_OF_WEEK), cal.get(Calendar.DAY_OF_MONTH), cal.get(Calendar.MONTH), locale)
        if (d != dateSrc || dateLaid != layoutGen) {
            dateSrc = d
            dateLaid = layoutGen
            date = ellipsize(d, dateP, room)
            dateX = pad
            if (date.isNotEmpty()) {
                val line = date.toString()
                if (cardStyle.align == CardStyle.Align.LEFT) {
                    dateP.getTextBounds(line, 0, 1, bounds)
                    if (!bounds.isEmpty) dateX = pad - bounds.left
                } else {
                    dateP.getTextBounds(line, 0, line.length, bounds)
                    if (!bounds.isEmpty) dateX = ClockText.lineX(cardStyle.align, w, pad, bounds.left.toFloat(), bounds.right.toFloat())
                }
            }
        }
        view?.contentDescription = describe()
    }

    override fun describe(): CharSequence {
        val said = if (ampmSaid.isEmpty()) time else "$time $ampmSaid"
        return if (cardStyle.date) "$said, $dateSrc" else said
    }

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
        if (cardStyle.date && date.isNotEmpty()) c.drawText(date, 0, date.length, dateX, dateBase, dateP)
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
        /** Proportional lining figures: the time reads as a word, not a column of digits. */
        private const val TIME_FEATURES = "'pnum' 1, 'lnum' 1"

        /** Debug builds and previews only: the wall clock the card reads (null: the real one). */
        @JvmStatic var debugClock: (() -> Long)? = null
    }
}
