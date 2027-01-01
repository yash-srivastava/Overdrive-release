package com.overdrive.glasskit.card

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import androidx.annotation.StringRes
import com.overdrive.app.overlay.glass.GlassEffBands
import com.overdrive.app.overlay.glass.GlassUnits
import com.overdrive.glasskit.GlassDataSource
import com.overdrive.glasskit.GlassShape
import com.overdrive.glasskit.R
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// ── Trip ─────────────────────────────────────────────────────────────────────────────────────

/**
 * The last (or live) trip (`tripW`): distance, consumption with the trip widget's word for it, a sparkline along the
 * way and its totals.
 */
class TripFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.TRIP
    override val labelRes = R.string.glass_card_trip
    // a finished trip carries its own time ("Today 18:05"); a trip still going is a reading like any other
    override val carReadings: Boolean get() = s?.live == true

    private var s: CardTrip? = null
    private val note = CardTxt(24)
    /** What stands in for [note] where it would run into the card's name: today's trip keeps its time. */
    private val noteShort = CardTxt(8)
    private val km = CardTxt(8)
    private val eff = CardTxt(8)
    private var kmUnit = "km"
    private var effUnit = "kWh/100"
    private val word = CardTxt(24)
    private var wordTone = Tone.MUTED
    private val wordP = textPaint()
    // the bottom line: the time, the energy, the cost, and the energy won back or the top speed; with Trip details
    // (#2907) the average speed and the battery start to now instead of the energy and the regen/top speed
    private val foot = arrayOf("", "", "", "", "", "")
    private var details = false
    private var barOn = false
    private var effWh = 0f
    private var effJudged = false
    private var effBounds = GlassEffBands.bounds(null)
    private var stripDetails = ""
    private val barRect = RectF()
    private val footW = FloatArray(foot.size)
    private val footX = FloatArray(foot.size)
    private var footOn = 0
    private val st = VStack()
    private var iBig = 0
    private var iBar = -1
    private var iSpark = 0
    private var iFoot = -1
    private var bigSize = 48f
    private val line = Path()
    private val area = Path()
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val areaPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val footP = textPaint()
    private var sparkL = 0f
    private var sparkR = 0f
    private var sparkT = 0f
    private var sparkB = 0f

    override fun hasData(data: GlassDataSource) = data.card(CardKeys.TRIP) != null

    override fun layout() {
        st.reset()
        iFoot = -1
        iBar = -1
        details = cardStyle.tripDetails
        barOn = details && (shape == GlassShape.CARD || shape == GlassShape.LARGE)
        if (compact) {
            bigSize = min(if (shape == GlassShape.PILL) 34f else 40f, h / u * .34f)
            bigType(bigSize)
            sparkL = if (shape == GlassShape.STRIP) w * .55f else 0f
            sparkR = w - pad
            // a strip with Trip details keeps its top line for the average speed and battery, the sparkline below it
            sparkT = padY + (if (shape == GlassShape.STRIP && details) 24f else 6f) * u
            sparkB = h - padY
        } else {
            st.add(10f * u, 6f * u, .5f)
            iBig = st.add(43.2f * u, 34f * u)
            if (barOn) {
                // the efficiency bar under the consumption, taking the sparkline's height, not the big figures'
                st.add(6f * u, 4f * u, .5f)
                iBar = st.add(10f * u, 8f * u)
                iSpark = st.add(36f * u, 20f * u, 3f)
            } else {
                st.add(8f * u, 4f * u, .5f)
                iSpark = st.add(44f * u, 22f * u, 3f)
            }
            if (shape != GlassShape.SQUARE) {
                st.add(4f * u, 2f * u)
                iFoot = st.add(17f * u)
            }
            st.solve(padY + headerH(false), h - padY * 2 - headerH(false))
            bigSize = (if (shape == GlassShape.LARGE) 60f else 48f) * min(1f, st.scale(iBig))
            bigType(bigSize)
            sparkL = pad; sparkR = w - pad; sparkT = st.top(iSpark); sparkB = st.bottom(iSpark)
        }
        type(faint, BOLD, 15f, 0.08f); faint.color = t.ink3
        type(footP, BOLD, 14f, 0.06f); footP.color = t.ink3
        type(wordP, BOLD, 12.5f, 0.06f)
        linePaint.color = t.accent
        linePaint.strokeWidth = 2.4f * u
        areaPaint.shader = LinearGradient(0f, sparkT, 0f, sparkB, CardColor.alpha(t.glow, .35f), CardColor.clear(t.glow), Shader.TileMode.CLAMP)
        rebuild()
    }

    private fun buildSpark() {
        line.reset(); area.reset()
        val sp = s?.spark ?: return
        val n = sp.count
        if (n < 2 || sparkR <= sparkL || shape == GlassShape.PILL) return
        var mx = sp.values[0]
        var mn = sp.values[0]
        for (i in 0 until n) { mx = max(mx, sp.values[i]); mn = min(mn, sp.values[i]) }
        val range = if (mx - mn > 0f) mx - mn else 1f
        for (i in 0 until n) {
            val x = sparkL + (sparkR - sparkL) * i / (n - 1)
            val y = sparkB - (sp.values[i] - mn) / range * (sparkB - sparkT - 8f * u) - 4f * u
            if (i == 0) { line.moveTo(x, y); area.moveTo(x, y) } else { line.lineTo(x, y); area.lineTo(x, y) }
        }
        area.lineTo(sparkR, sparkB); area.lineTo(sparkL, sparkB); area.close()
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.TRIP)
        if (n == s && n != null) return false
        s = n
        rebuild()
        return true
    }

    private fun rebuild() {
        val tr = s ?: CardTrip()
        val miles = env.miles
        kmUnit = GlassUnits.distUnit(miles)
        effUnit = if (miles) "kWh/100mi" else "kWh/100"
        labelText = str(if (tr.live) R.string.glass_card_this_trip else R.string.glass_card_last_trip).uppercase()
        note.clear()
        noteShort.clear()
        // "Live" only while the readings are: with core away the trip shows as it was, captioned with its time
        if (tr.live) { if (env.carLive) note.set(str(R.string.glass_card_live).uppercase()) }
        else if (tr.endedMin != NONE) {
            val day = when (tr.endedDaysAgo) { 0 -> str(R.string.glass_card_today); 1 -> str(R.string.glass_card_yesterday); else -> "" }
            note.set((if (day.isEmpty()) CardTxt().hhmm(tr.endedMin).toString() else str(R.string.glass_card_day_at, day, CardTxt().hhmm(tr.endedMin).toString())).uppercase())
            if (tr.endedDaysAgo == 0) noteShort.hhmm(tr.endedMin)
        }
        km.clear()
        if (tr.kmDeci == NONE) km.add('–') else km.fixed(GlassUnits.dist(tr.kmDeci / 10f, miles), 1)
        eff.clear()
        if (tr.kwh100Deci == NONE) eff.add('–') else eff.fixed(GlassUnits.consumptionValue(tr.kwh100Deci / 10f, miles), 1)
        val res = wordOf(tr)
        word.clear()
        if (res != 0) word.set(str(res).uppercase())
        wordTone = when (res) {
            R.string.glass_eff_efficient -> Tone.ACCENT
            R.string.glass_eff_heavy -> Tone.WARN
            R.string.glass_eff_very_heavy -> Tone.RED
            else -> Tone.MUTED
        }
        foot[0] = if (tr.minutes == NONE) "" else str(R.string.glass_card_minutes, tr.minutes).uppercase()
        foot[1] = if (tr.kwhDeci == NONE) "" else CardTxt().deci(tr.kwhDeci).add(" kWh").toString()
        foot[2] = if (tr.costCents == NONE) "" else CardTxt().money(tr.costCents, tr.currency).toString()
        foot[3] = when {
            tr.regenKwhDeci != NONE -> str(R.string.glass_card_regen_kwh, CardTxt().deci(tr.regenKwhDeci).toString()).uppercase()
            tr.topKmh != NONE -> str(R.string.glass_card_top_speed, GlassUnits.speed(tr.topKmh.toFloat(), miles).roundToInt(), GlassUnits.speedUnit(miles)).uppercase()
            else -> ""
        }
        foot[4] = if (!details || tr.avgKmh <= 0) "" else
            str(R.string.glass_card_avg_speed, GlassUnits.speed(tr.avgKmh.toFloat(), miles).roundToInt(), GlassUnits.speedUnit(miles)).uppercase()
        foot[5] = if (!details) "" else batteryText(tr)
        effWh = if (tr.kwh100Deci > 0) tr.kwh100Deci.toFloat() else 0f
        // as the word: a hybrid's electric figure alone is not judged once its engine ran, nor while that is unknown
        effJudged = effWh > 0f && tr.engine == NO
        effBounds = GlassEffBands.bounds(tr.usualWhPerKm.takeIf { it > 0 })
        stripDetails = if (details && shape == GlassShape.STRIP) {
            stripText(foot[4], foot[5]) { footP.measureText(it) <= sparkR - sparkL }
        } else ""
        layoutFoot()
        buildSpark()
    }

    /** The battery start to now, as the glass overlay's cell: both ends, else the end alone, else nothing. */
    private fun batteryText(tr: CardTrip): String {
        val from = tr.socStart.takeIf { it > 0 }
        val to = tr.socEnd.takeIf { it > 0 }
        return when {
            from != null && to != null -> str(R.string.glass_card_battery_range, from, to)
            to != null -> str(R.string.glass_card_battery_now, to)
            else -> ""
        }
    }

    /** The bottom line's figures from edge to edge; of three, the middle one on the card's middle (as the Battery card). */
    private fun layoutFoot() {
        for (i in foot.indices) footW[i] = if (foot[i].isEmpty()) 0f else footP.measureText(foot[i])
        val room = w - pad * 2
        val order = if (details) FOOT_ORDER_DETAILS else FOOT_ORDER
        footOn = footShown(footW, 32f * u, room, if (details) FOOT_DROPS_DETAILS else FOOT_DROPS, order)
        val n = Integer.bitCount(footOn)
        var used = 0f
        for (i in order) if (footOn and (1 shl i) != 0) used += footW[i]
        val gap = if (n > 1) (room - used) / (n - 1) else 0f
        var x = pad
        var k = 0
        for (i in order) {
            if (footOn and (1 shl i) == 0) continue
            footX[i] = if (n == 3 && k == 1) (w - footW[i]) / 2f else x
            x += footW[i] + gap
            k++
        }
    }

    override fun describe(): CharSequence = labelText + " " + km + " " + kmUnit

    override fun carLiveChanged(): Boolean {
        rebuild() // the "Live" note
        return true
    }

    override fun onTapCard(): Boolean = open(CardAction(CardAction.OPEN_CORE, text = "trips"))

    override fun draw(c: Canvas) {
        when (shape) {
            GlassShape.PILL -> {
                icon.color = t.accent
                CardIcons.route.draw(c, pad, padY, 24f * u, icon)
                drawBig(c, pad, h - padY, km, kmUnit)
            }
            GlassShape.STRIP -> {
                drawLabel(c, false)
                val base = h - padY
                val r = drawBig(c, pad, base, km, kmUnit)
                if (r + 20f * u + bigWidth(eff, effUnit) < sparkL) drawEff(c, r + 20f * u, base, sparkL - 20f * u)
                if (details) drawStripDetails(c)
                if (!area.isEmpty) { c.drawPath(area, areaPaint); c.drawPath(line, linePaint) }
            }
            else -> {
                drawLabel(c, false)
                drawNote(c, if (nameEnd + 12f * u + note.width(faint) <= w - pad) note else noteShort, false)
                val base = bigBaseline(st.top(iBig), bigSize * u)
                val r = drawBig(c, pad, base, km, kmUnit)
                if (r + 34f * u + bigWidth(eff, effUnit) <= w - pad) drawEff(c, r + 34f * u, base, w - pad)
                if (barOn && iBar >= 0) drawEffBar(c, st.top(iBar))
                if (!area.isEmpty) {
                    c.drawPath(area, areaPaint)
                    c.drawPath(line, linePaint)
                } else {
                    fill.color = t.ink4
                    c.drawRect(sparkL, sparkB - max(1f, u), sparkR, sparkB, fill)
                }
                if (iFoot >= 0) {
                    val fb = st.top(iFoot) + 14f * u
                    for (i in foot.indices) if (footOn and (1 shl i) != 0) c.drawText(foot[i], footX[i], fb, footP)
                }
            }
        }
    }

    /** A strip's average speed and battery over its sparkline, right-aligned; what does not fit gives way. */
    private fun drawStripDetails(c: Canvas) {
        if (stripDetails.isEmpty()) return
        c.drawText(stripDetails, sparkR - footP.measureText(stripDetails), padY + 14f * u, footP)
    }

    /**
     * The efficiency bar (#2907): the glass overlay meter's bands ([GlassEffBands]) across the card under the
     * consumption, filled to the trip's figure with a marker there. Static, drawn on bind like the rest of the
     * face; unjudged (a hybrid's engine ran, or unknown) it stays faint with a muted marker, as the overlay's.
     */
    private fun drawEffBar(c: Canvas, top: Float) {
        val barH = 7f * u
        val gap = 2.5f * u
        val colours = intArrayOf(t.good, t.accent, t.warn, t.dangerGlow)
        fun x(wh: Float) = pad + (w - pad * 2) * effFraction(wh, effBounds)
        var from = 0f
        for (i in effBounds.indices) {
            val to = effBounds[i]
            barRect.set(x(from) + if (i > 0) gap / 2f else 0f, top, x(to) - if (i < effBounds.size - 1) gap / 2f else 0f, top + barH)
            if (barRect.right > barRect.left) {
                fill.color = CardColor.alpha(colours[i], .22f)
                c.drawRoundRect(barRect, barH / 2f, barH / 2f, fill)
                if (effJudged && effWh > from) {
                    barRect.right = min(barRect.right, x(effWh))
                    if (barRect.right > barRect.left) {
                        fill.color = colours[i]
                        c.drawRoundRect(barRect, barH / 2f, barH / 2f, fill)
                    }
                }
            }
            from = to
        }
        if (effWh > 0f) {
            val mx = x(effWh)
            val cy = top + barH / 2f
            fill.color = t.ink
            c.drawCircle(mx, cy, 4.8f * u, fill)
            stroke.color = if (effJudged) colours[GlassEffBands.band(effWh, effBounds)] else t.ink3
            stroke.strokeWidth = 1.8f * u
            c.drawCircle(mx, cy, 4.8f * u, stroke)
        }
    }

    /** The consumption at [x] with its word: a chip after it where that ends before [limit], else small over the unit. */
    private fun drawEff(c: Canvas, x: Float, base: Float, limit: Float) {
        val r = drawBig(c, x, base, eff, effUnit)
        if (word.isEmpty) return
        val top = base - CAPS * big.textSize
        val height = min(30f, bigSize * .64f)
        val right = r + 14f * u + chipWidth(word, null, height)
        if (right <= limit) {
            drawChip(c, right, (top + base - height * u) / 2f, word, null, wordTone, height)
            return
        }
        val l = r - unit.measureText(effUnit)
        if (l + word.width(wordP) > limit) return
        wordP.color = toneColor(wordTone)
        word.draw(c, l, top + CAPS * wordP.textSize, wordP)
    }

    companion object {
        /** The height of digits and capitals, in em. */
        private const val CAPS = .71f

        /** What gives way on the bottom line when it gets tight: the energy, then the top speed. */
        private val FOOT_DROPS = intArrayOf(1, 3)

        /** With Trip details: the battery first, then the average speed; the time and the cost stay. */
        private val FOOT_DROPS_DETAILS = intArrayOf(5, 4)

        /** The bottom line left to right: time, energy, cost, regen/top speed. */
        private val FOOT_ORDER = intArrayOf(0, 1, 2, 3)

        /** With Trip details: time, average speed, battery, cost. */
        private val FOOT_ORDER_DETAILS = intArrayOf(0, 4, 5, 2)

        /** Prefer the average on a narrow strip, keeping the battery when only it fits. */
        internal inline fun stripText(average: String, battery: String, fits: (String) -> Boolean): String {
            if (average.isNotEmpty() && battery.isNotEmpty()) {
                val both = "$average  ·  $battery"
                if (fits(both)) return both
            }
            if (average.isNotEmpty() && fits(average)) return average
            return battery.takeIf { it.isNotEmpty() && fits(it) }.orEmpty()
        }

        /** Where [wh] sits on the efficiency bar, 0 to 1 across [bounds] (the meter's end is its last bound). */
        internal fun effFraction(wh: Float, bounds: FloatArray): Float =
            if (bounds.isEmpty() || bounds[bounds.size - 1] <= 0f) 0f
            else (wh / bounds[bounds.size - 1]).coerceIn(0f, 1f)

        /** The word for the trip's consumption, as the trip widget says it (#1605): by the car's usual one; 0 for none. */
        @StringRes
        internal fun wordOf(t: CardTrip): Int = when {
            t.kwh100Deci <= 0 || t.engine == NONE -> 0
            // petrol covered part of the way, so the electric figure alone can't be judged
            t.engine == YES -> R.string.glass_eff_engine
            // tenths of a kWh/100 km are Wh/km
            else -> GlassEffBands.word(GlassEffBands.band(t.kwh100Deci.toFloat(), GlassEffBands.bounds(t.usualWhPerKm)))
        }

        /**
         * Which of the bottom line's figures ([widths], 0 for none) show in [room], [gap] apart, as a mask: all of them,
         * else without the first of [FOOT_DROPS], and so on. The time and the cost stay.
         */
        internal fun footShown(widths: FloatArray, gap: Float, room: Float,
                               drops: IntArray = FOOT_DROPS, order: IntArray = FOOT_ORDER): Int {
            var mask = 0
            for (i in order) if (i in widths.indices && widths[i] > 0f) mask = mask or (1 shl i)
            for (drop in drops) {
                var used = -gap
                for (i in order) if (mask and (1 shl i) != 0) used += widths[i] + gap
                if (used <= room) break
                mask = mask and (1 shl drop).inv()
            }
            return mask
        }
    }
}

// ── Speed ────────────────────────────────────────────────────────────────────────────────────

/** Speed (drive): the big figure, the unit and the cruise set speed. Speed arrives as samples, 20 a second. */
class SpeedFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.POWER
    override val labelRes = R.string.glass_card_speed

    private var m: CardMotion? = null
    private val speed = CardTxt(4)
    private val acc = CardTxt(12)
    private var unitText = "km/h"
    private var accPrefix = ""
    private var accSuffix = ""
    private val st = VStack()
    private var iBig = 0
    private var iRow = 0
    private var bigSize = 150f
    private var shown = Int.MIN_VALUE
    private var shownAcc = Int.MIN_VALUE
    private var kmh = Float.NaN

    override fun hasData(data: GlassDataSource) = true

    override fun layout() {
        st.reset()
        if (compact) {
            bigSize = min(if (shape == GlassShape.PILL) 54f else 60f, h / u * .55f)
        } else {
            st.add(22f * u, 8f * u, 1f)
            iBig = st.add(135f * u, 70f * u)
            st.add(14f * u, 6f * u, .5f)
            iRow = st.add(30f * u)
            st.add(0f, 0f, .5f)
            st.solve(padY + headerH(false), h - padY * 2 - headerH(false))
            bigSize = 150f * min(1f, st.scale(iBig))
        }
        bigType(bigSize)
        type(text, SEMIBOLD, if (compact) 15f else 20f); text.color = t.ink2
        val tpl = str(R.string.glass_card_acc)
        val at = tpl.indexOf("%1\$d")
        accPrefix = if (at >= 0) tpl.substring(0, at) else tpl
        accSuffix = if (at >= 0) tpl.substring(at + 4) else ""
        shown = Int.MIN_VALUE - 1
        format()
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.MOTION)
        if (n == m) return false
        m = n
        unitText = GlassUnits.speedUnit(n?.miles == true)
        return format()
    }

    override fun sample(uptimeMs: Long, kmh: Float, kw: Float): Boolean {
        this.kmh = kmh
        return format()
    }

    /** Formats only when the shown figures change: nothing allocates at the feed rate. */
    private fun format(): Boolean {
        val miles = m?.miles == true
        val sp = if (kmh.isNaN()) Int.MIN_VALUE else GlassUnits.speed(kmh, miles).roundToInt()
        // primitives only: a safe-call chain on an Int boxes it (above 127) at the feed rate
        val mm = m
        val accSet = if (mm == null) NONE else mm.accSetKmh
        val a = if (mm != null && accSet != NONE && accSet > 0 && mm.accActive != NO) GlassUnits.speed(accSet.toFloat(), miles).roundToInt() else Int.MIN_VALUE
        if (sp == shown && a == shownAcc) return false
        shown = sp
        shownAcc = a
        speed.clear()
        if (sp == Int.MIN_VALUE) speed.add('–') else speed.int(sp)
        acc.clear()
        if (a != Int.MIN_VALUE) acc.add(accPrefix).int(a).add(accSuffix)
        return true
    }

    override fun describe(): CharSequence = labelText + " " + speed + " " + unitText

    override fun draw(c: Canvas) {
        if (compact) {
            if (shape == GlassShape.STRIP) drawLabel(c, false)
            val base = h - padY
            val r = drawBig(c, pad, base, speed, null)
            c.drawText(unitText, r + 10f * u, base, text)
            if (!acc.isEmpty && shape == GlassShape.STRIP) drawChip(c, w - pad, h / 2f - 15f * u, acc, null, Tone.ACCENT)
            return
        }
        drawLabel(c, false)
        speed.draw(c, pad, bigBaseline(st.top(iBig), bigSize * u), big)
        val cy = st.top(iRow) + 15f * u
        c.drawText(unitText, pad, text.baselineFor(cy), text)
        if (!acc.isEmpty) drawChip(c, w - pad, st.top(iRow), acc, null, Tone.ACCENT)
    }
}

// ── Power ────────────────────────────────────────────────────────────────────────────────────

/** Power (drive): kW with a regen/drive bar around zero and the consumption. kW arrives as samples. */
class PowerFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.POWER
    override val labelRes = R.string.glass_card_power

    private var m: CardMotion? = null
    private val power = CardTxt(6)
    private val cons = CardTxt(18)
    private var frac = 0f
    private var regenLabel = ""
    private var driveLabel = ""
    private val st = VStack()
    private var iBig = 0
    private var iBar = 0
    private var iFoot = -1
    private val kwP = textPaint()
    private val footP = textPaint()
    private var bigSize = 96f
    private var fillShader: Shader? = null
    private var driveShader: Shader? = null
    private var regenShader: Shader? = null
    private val driveGlow = SoftGlow()
    private val regenGlow = SoftGlow()
    private val glowFull = RectF()
    private val barRect = RectF()
    private var shownKw = Int.MIN_VALUE
    private var shownCons = Int.MIN_VALUE
    private var kw = Float.NaN
    private var barT = 0f
    private var barB = 0f

    override fun hasData(data: GlassDataSource) = true

    override fun layout() {
        st.reset()
        iFoot = -1
        if (compact) {
            bigSize = min(if (shape == GlassShape.PILL) 44f else 52f, h / u * .46f)
            barB = h - padY
            barT = barB - 10f * u
        } else {
            st.add(22f * u, 8f * u, 1f)
            iBig = st.add(86.4f * u, 60f * u)
            st.add(26f * u, 12f * u, 1f)
            iBar = st.add(16f * u, 12f * u)
            st.add(10f * u, 6f * u)
            iFoot = st.add(17f * u)
            st.add(0f, 0f, .5f)
            st.solve(padY + headerH(false), h - padY * 2 - headerH(false))
            bigSize = 96f * min(1f, st.scale(iBig))
            barT = st.top(iBar); barB = st.bottom(iBar)
        }
        bigType(bigSize)
        type(kwP, SEMIBOLD, if (compact) 16f else 24f); kwP.color = t.ink2
        type(footP, BOLD, 14f, 0.08f); footP.color = t.ink3
        regenLabel = str(R.string.glass_card_regen).uppercase()
        driveLabel = str(R.string.glass_card_drive).uppercase()
        val l = pad
        val r = if (shape == GlassShape.STRIP) w - pad else w - pad
        val zero = l + (r - l) * ZERO
        driveShader = LinearGradient(zero, 0f, r, 0f, t.partner, t.glow, Shader.TileMode.CLAMP)
        regenShader = LinearGradient(l, 0f, zero, 0f, CardColor.alpha(t.regen, .7f), t.regen, Shader.TileMode.CLAMP)
        glowFull.set(zero, barT, r, barB)
        driveGlow.layout(glowFull, (barB - barT) / 2f, 28f * u, CardColor.alpha(t.glow, .6f))
        glowFull.set(l, barT, zero, barB)
        regenGlow.layout(glowFull, (barB - barT) / 2f, 28f * u, CardColor.alpha(t.regen, .6f))
        shownKw = Int.MIN_VALUE - 1
        format()
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.MOTION)
        if (n == m) return false
        m = n
        return format()
    }

    override fun sample(uptimeMs: Long, kmh: Float, kw: Float): Boolean {
        this.kw = kw
        return format()
    }

    private fun format(): Boolean {
        val k = if (kw.isNaN()) Int.MIN_VALUE else kw.roundToInt()
        val miles = m?.miles == true
        // primitives only: a safe-call chain on an Int boxes it (above 127) at the feed rate
        val mm = m
        val cd = if (mm == null) NONE else mm.consumptionDeci
        val cn = if (cd == NONE) Int.MIN_VALUE else (GlassUnits.consumptionValue(cd / 10f, miles) * 10f).roundToInt()
        if (k == shownKw && cn == shownCons) return false
        shownKw = k
        shownCons = cn
        power.clear()
        if (k == Int.MIN_VALUE) power.add('–') else power.int(k)
        cons.clear()
        if (cn != Int.MIN_VALUE) cons.fixed(cn / 10f, 1).add(if (miles) " kWh/100mi" else " kWh/100")
        frac = if (k == Int.MIN_VALUE) 0f else if (k >= 0) min(1f, k / DRIVE_KW) else max(-1f, k / REGEN_KW)
        layoutFill()
        return true
    }

    private fun layoutFill() {
        if (w <= 0f) return
        val l = pad
        val r = w - pad
        val zero = l + (r - l) * ZERO
        if (frac >= 0f) barRect.set(zero, barT, zero + (r - l) * (1f - ZERO) * frac, barB) else barRect.set(zero + (r - l) * ZERO * frac, barT, zero, barB)
        fillShader = if (frac >= 0f) driveShader else regenShader
    }

    override fun describe(): CharSequence = labelText + " " + power + " kW"

    override fun draw(c: Canvas) {
        if (shape == GlassShape.STRIP || !compact) drawLabel(c, false)
        val bs = big.textSize
        val numBase = if (compact) barT - 12f * u else bigBaseline(st.top(iBig), bs)
        power.draw(c, pad, numBase, big)
        c.drawText(KW, pad + power.width(big) + 10f * u, numBase - if (compact) 0f else 4f * u, kwP)
        if (shape == GlassShape.STRIP && !cons.isEmpty) cons.draw(c, w - pad - cons.width(footP), numBase, footP)
        val l = pad
        val r = w - pad
        fill.shader = null
        fill.color = t.ink4
        val rad = (barB - barT) / 2f
        c.drawRoundRect(l, barT, r, barB, rad, rad, fill)
        if (barRect.width() > 1f) {
            if (!t.flat) (if (frac >= 0f) driveGlow else regenGlow).drawStretched(c, barRect)
            fill.color = 0xFF000000.toInt()
            fill.shader = fillShader
            c.drawRoundRect(barRect, rad, rad, fill)
            fill.shader = null
        }
        val zero = l + (r - l) * ZERO
        fill.color = t.ink3
        c.drawRect(zero, barT - 6f * u, zero + 2f * u, barB + 6f * u, fill)
        if (iFoot >= 0) {
            val fb = st.top(iFoot) + 14f * u
            footP.color = t.regen
            c.drawText(regenLabel, l, fb, footP)
            footP.color = t.ink3
            if (!cons.isEmpty) cons.draw(c, (w - cons.width(footP)) / 2f, fb, footP)
            c.drawText(driveLabel, r - footP.measureText(driveLabel), fb, footP)
        }
    }

    private companion object {
        const val ZERO = .38f
        const val DRIVE_KW = 70f
        const val REGEN_KW = 40f
        const val KW = "kW"
    }
}

// ── Live drive (trace) ───────────────────────────────────────────────────────────────────────

/**
 * Live drive: the speed and kW now over the last minute's trace (power filled, regen below the zero line, speed as
 * a line), one sample a second, so the trace moves like the glass drive widget's.
 */
class DriveFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.POWER or GlassDataSource.TRIP
    override val labelRes = R.string.glass_card_drive_live
    // lv2-fixmisc: the card opens the trips page
    override fun onTapCard(): Boolean = open(CardAction(CardAction.OPEN_CORE, text = "trips"))

    private var m: CardMotion? = null
    private val speed = CardTxt(4)
    private val power = CardTxt(6)
    private var unitText = "km/h"
    private val st = VStack()
    private var iBig = 0
    private var iTrace = 0
    private var bigSize = 72f
    private val kwP = textPaint()
    // one sample a second over the last minute, in a ring
    private val kwA = FloatArray(CAP)
    private val kmhA = FloatArray(CAP)
    private var next = 0
    private var count = 0
    private var lastAt = 0L
    private var kmhNow = Float.NaN
    private var kwNow = Float.NaN
    private var shownKmh = Int.MIN_VALUE
    private var shownKw = Int.MIN_VALUE
    private val traceRect = RectF()
    private val kwPath = Path()
    private val kmhPath = Path()
    private val kwPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val regenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val kmhPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val zeroPaint = Paint()
    private var hint = ""

    override fun hasData(data: GlassDataSource) = true

    override fun layout() {
        st.reset()
        if (compact) {
            bigSize = min(48f, h / u * .44f)
            traceRect.set(if (shape == GlassShape.STRIP) w * .5f else pad, padY, w - pad, h - padY)
        } else {
            st.add(14f * u, 6f * u, .5f)
            iBig = st.add(64.8f * u, 44f * u)
            st.add(12f * u, 6f * u, .5f)
            iTrace = st.add(60f * u, 30f * u, 2f)
            st.solve(padY + headerH(false), h - padY * 2 - headerH(false))
            bigSize = 72f * min(1f, st.scale(iBig))
            traceRect.set(pad, st.top(iTrace), w - pad, st.bottom(iTrace))
        }
        bigType(bigSize)
        type(kwP, SEMIBOLD, if (compact) 16f else 22f); kwP.color = t.ink2
        type(faint, SEMIBOLD, 15f); faint.color = t.ink3
        kwPaint.shader = LinearGradient(0f, traceRect.top, 0f, traceRect.bottom, CardColor.alpha(t.glow, .55f), CardColor.alpha(t.glow, .05f), Shader.TileMode.CLAMP)
        regenPaint.color = CardColor.alpha(t.regen, .5f)
        kmhPaint.color = t.ink2
        kmhPaint.strokeWidth = 2f * u
        zeroPaint.color = t.ink4
        hint = str(R.string.glass_card_trace_hint)
        shownKmh = Int.MIN_VALUE - 1
        format()
        buildTrace()
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.MOTION)
        if (n == m) return false
        m = n
        unitText = GlassUnits.speedUnit(n?.miles == true)
        shownKmh = Int.MIN_VALUE - 1
        return format()
    }

    override fun sample(uptimeMs: Long, kmh: Float, kw: Float): Boolean {
        kmhNow = kmh
        kwNow = kw
        var changed = format()
        // the trace moves only with live readings: a figure handed in again while core is away (a card made, the home
        // shown) never adds a step, so the trace holds still where the drive left it
        if (env.carLive && (uptimeMs - lastAt >= SAMPLE_MS || uptimeMs < lastAt)) {
            lastAt = uptimeMs
            kwA[next] = kw; kmhA[next] = kmh
            next = (next + 1) % CAP
            if (count < CAP) count++
            buildTrace()
            changed = true
        }
        return changed
    }

    private fun format(): Boolean {
        val miles = m?.miles == true
        val sp = if (kmhNow.isNaN()) Int.MIN_VALUE else GlassUnits.speed(kmhNow, miles).roundToInt()
        val k = if (kwNow.isNaN()) Int.MIN_VALUE else kwNow.roundToInt()
        if (sp == shownKmh && k == shownKw) return false
        shownKmh = sp; shownKw = k
        speed.clear(); if (sp == Int.MIN_VALUE) speed.add('–') else speed.int(sp)
        power.clear(); if (k == Int.MIN_VALUE) power.add('–') else power.int(k)
        return true
    }

    /** Rebuilds the paths in place (rewind keeps their storage), once a second at most. */
    private fun buildTrace() {
        kwPath.rewind(); kmhPath.rewind()
        if (count < 2 || traceRect.width() <= 0f) return
        val r = traceRect
        val zeroY = r.top + r.height() * .72f
        val up = zeroY - r.top
        val down = r.bottom - zeroY
        var maxKw = 30f
        var maxKmh = 60f
        for (i in 0 until count) {
            val k = kwA[i]; if (!k.isNaN()) maxKw = max(maxKw, abs(k))
            val s = kmhA[i]; if (!s.isNaN()) maxKmh = max(maxKmh, s)
        }
        val start = (next - count + CAP) % CAP
        val step = r.width() / (CAP - 1)
        val x0 = r.right - step * (count - 1)
        kwPath.moveTo(x0, zeroY)
        var started = false
        for (j in 0 until count) {
            val i = (start + j) % CAP
            val x = x0 + step * j
            val k = kwA[i]
            val y = if (k.isNaN()) zeroY else if (k >= 0f) zeroY - k / maxKw * up else zeroY - k / maxKw * down
            kwPath.lineTo(x, y)
            val s = kmhA[i]
            if (!s.isNaN()) {
                val ys = r.bottom - s / maxKmh * r.height() * .95f
                if (!started) { kmhPath.moveTo(x, ys); started = true } else kmhPath.lineTo(x, ys)
            }
        }
        kwPath.lineTo(r.right, zeroY)
        kwPath.close()
    }

    override fun describe(): CharSequence = labelText + " " + speed + " " + unitText

    override fun draw(c: Canvas) {
        val r = traceRect
        if (!compact || shape == GlassShape.STRIP) drawLabel(c, false)
        val base = if (compact) h - padY else bigBaseline(st.top(iBig), bigSize * u)
        val right = drawBig(c, pad, base, speed, unitText)
        if (!compact || shape == GlassShape.STRIP) {
            val x = right + 22f * u
            if (x + kwP.measureText("000 kW") < (if (compact) r.left else w - pad)) {
                power.draw(c, x, base, kwP)
                c.drawText(KW, x + power.width(kwP) + 5f * u, base, kwP)
            }
        }
        if (shape == GlassShape.PILL) return
        val zeroY = r.top + r.height() * .72f
        c.drawRect(r.left, zeroY, r.right, zeroY + max(1f, u), zeroPaint)
        if (count < 2) {
            if (!compact) c.drawText(hint, r.centerX() - faint.measureText(hint) / 2f, r.top + r.height() * .45f, faint)
            return
        }
        c.save()
        c.clipRect(r.left, r.top, r.right, zeroY)
        c.drawPath(kwPath, kwPaint)
        c.restore()
        c.save()
        c.clipRect(r.left, zeroY, r.right, r.bottom)
        c.drawPath(kwPath, regenPaint)
        c.restore()
        c.drawPath(kmhPath, kmhPaint)
    }

    private companion object {
        const val CAP = 60
        const val SAMPLE_MS = 1000L
        const val KW = "kW"
    }
}

// ── Dynamics ─────────────────────────────────────────────────────────────────────────────────

/**
 * Drive dynamics: a g-ring with the dot moving to the car's acceleration (from the speed samples) and its peak,
 * and the longitudinal g as a figure.
 */
class DynamicsFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.POWER
    override val labelRes = R.string.glass_card_dynamics

    private val gTxt = CardTxt(8)
    private val peakTxt = CardTxt(16)
    private var g = 0f
    private var peak = 0f
    private var lastKmh = Float.NaN
    private var lastAt = 0L
    private var shownG = Int.MIN_VALUE
    private var shownPeak = Int.MIN_VALUE
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dotFill = GlowDot()
    private var cx = 0f
    private var cy = 0f
    private var ringR = 0f
    private var baseY = 0f
    private var peakY = 0f
    private var peakPrefix = ""

    override fun hasData(data: GlassDataSource) = true

    override fun layout() {
        type(faint, SEMIBOLD, if (compact) 13f else 16f); faint.color = t.ink3
        when (shape) {
            // the ring over the figure, both centred: a one-cell tile has no room side by side
            GlassShape.PILL -> {
                ringR = min(w * .28f, (h - padY * 2) * .3f)
                cx = w / 2f
                cy = padY + ringR
                bigType(min(28f, (h - padY * 2) / u * .32f))
                baseY = h - padY
            }
            GlassShape.STRIP -> {
                ringR = (h - padY * 2) / 2f
                cx = w - pad - ringR
                cy = h / 2f
                bigType(min(40f, h / u * .36f))
                baseY = h / 2f + big.textSize * .35f
            }
            // the figure and its peak under the label, the ring centred in what is left
            GlassShape.SQUARE -> {
                bigType(min(52f, (w - pad * 2) / u * .22f))
                baseY = padY + headerH(false) + 14f * u + big.textSize
                val top = baseY + faint.textSize * 1.6f + 18f * u
                val room = max(0f, h - padY - top)
                ringR = min((w - pad * 2) / 2f, room / 2f)
                cx = w / 2f
                cy = top + room / 2f
            }
            else -> {
                ringR = min((h - padY * 2 - headerH(false) - 10f * u) / 2f, w * .22f)
                cx = w - pad - ringR
                cy = padY + headerH(false) + 10f * u + ringR
                bigType(64f)
                baseY = padY + headerH(false) + 20f * u + big.textSize
            }
        }
        peakY = baseY + faint.textSize * 1.6f
        ringPaint.color = t.ink4
        ringPaint.strokeWidth = max(1.5f, 2f * u)
        dotFill.set(t.fuel, t.fuel, (if (compact || ringR < 60f * u) 6f else 9f) * u, if (t.flat) 0f else 14f * u)
        peakPrefix = str(R.string.glass_card_peak)
        shownG = Int.MIN_VALUE - 1
        format()
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean = false

    override fun sample(uptimeMs: Long, kmh: Float, kw: Float): Boolean {
        if (kmh.isNaN()) { lastKmh = Float.NaN; return false }
        if (!lastKmh.isNaN() && uptimeMs > lastAt) {
            val dt = (uptimeMs - lastAt) / 1000f
            if (dt in 0.02f..1.5f) {
                val a = (kmh - lastKmh) / 3.6f / dt / 9.81f
                // a light low-pass: the samples are 20 Hz and noisy
                g += (a - g) * min(1f, dt * 4f)
                if (abs(g) > abs(peak)) peak = g
            }
        }
        lastKmh = kmh
        lastAt = uptimeMs
        return format()
    }

    private fun format(): Boolean {
        val gi = (g * 100f).roundToInt()
        val pi = (abs(peak) * 100f).roundToInt()
        if (gi == shownG && pi == shownPeak) return false
        shownG = gi; shownPeak = pi
        gTxt.clear().fixed(abs(gi) / 100f, 2).add(" g")
        peakTxt.clear().add(peakPrefix).add(' ').fixed(pi / 100f, 2).add(" g")
        return true
    }

    override fun describe(): CharSequence = labelText + " " + gTxt

    override fun draw(c: Canvas) {
        if (!compact) drawLabel(c, false)
        c.drawCircle(cx, cy, ringR, ringPaint)
        c.drawCircle(cx, cy, ringR * .55f, ringPaint)
        c.drawLine(cx - ringR, cy, cx + ringR, cy, ringPaint)
        c.drawLine(cx, cy - ringR, cx, cy + ringR, ringPaint)
        // forward acceleration moves the dot up, braking down; full ring = 0.6 g
        val k = (-g / MAX_G).coerceIn(-1f, 1f)
        dotFill.draw(c, cx, cy + k * ringR * .9f)
        if (shape == GlassShape.PILL) {
            gTxt.draw(c, (w - gTxt.width(big)) / 2f, baseY, big)
        } else {
            gTxt.draw(c, pad, baseY, big)
            peakTxt.draw(c, pad, peakY, faint)
        }
    }

    private companion object { const val MAX_G = .6f }
}
