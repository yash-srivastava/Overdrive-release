package com.overdrive.glasskit.card

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import com.overdrive.app.overlay.glass.GlassUnits
import com.overdrive.glasskit.GlassDataSource
import com.overdrive.glasskit.GlassShape
import com.overdrive.glasskit.R
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val PCT = "%"

/** "€11.08": the currency's symbol and two decimals, into [out]; "11,08 €" where the locale writes the symbol after. */
internal fun CardTxt.money(cents: Int, currency: String?): CardTxt {
    if (cents == NONE) return add('–')
    val after = CardTxt.currencyAfter
    if (!after && !currency.isNullOrEmpty()) add(currency)
    int(cents / 100).add(CardTxt.decimalSeparator).two(abs(cents % 100))
    if (after && !currency.isNullOrBlank()) add('\u00A0').add(currency.trim())
    return this
}

private fun abs(v: Int) = if (v < 0) -v else v

/** Tenths as "12.3" (a dash for NONE). */
internal fun CardTxt.deci(v: Int): CardTxt = if (v == NONE) add('–') else fixed(v / 10f, 1)

/** A distance in km shown in the trip unit ("412" km or "256" mi). */
/** lv2-fixmisc: a hybrid's fuel level at or below which its battery card says "Refuel soon" (the glass widget's). */
private const val REFUEL_PCT = 12

internal fun CardTxt.dist(km: Int, miles: Boolean): CardTxt = if (km == NONE) add('–') else int(GlassUnits.dist(km.toFloat(), miles).roundToInt())

// ── Battery ──────────────────────────────────────────────────────────────────────────────────

/** Battery and range (`batteryW`): charge, range, the 12 V battery, cells, pack temperature and health. */
class BatteryFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.BATTERY
    override val labelRes = R.string.glass_card_battery

    private var s: CardBattery? = null
    private val chip = CardTxt(16)
    private var chipWarn = false
    private val soc = CardTxt(4)
    private val range = CardTxt(8)
    private var distUnit = "km"
    private var rangeLine = ""
    private var foot = arrayOf("", "", "")
    private var lit = 0
    private var cellCount = 20
    private val st = VStack()
    private var iBig = 0
    private var iCells = 0
    private var iFoot = -1
    private var iRange = -1
    private var footMiddle = true
    private var bigSize = 104f
    private val cellFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = SoftGlow()
    private val glowRect = RectF()
    private val secondary = textPaint()
    private val secondaryUnit = textPaint()
    private val footP = textPaint()
    private var cellsTop = 0f
    private var cellsBottom = 0f
    // lv2-fixmisc: a plug-in hybrid shows its electric range beside the charge (tagged EV) and its fuel under it: the
    // level and the fuel range (the figure beside the charge was the car's whole range, electric plus fuel)
    private var phev = false
    private var evTag = ""
    private val fuelKm = CardTxt(8)
    private val fuelKmUnit = CardTxt(12)
    private var fuelWarn = false
    private val fuelFaint = textPaint()
    private val fuelSecondary = textPaint()
    private val fuelDot = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun hasData(data: GlassDataSource) = data.card(CardKeys.BATTERY) != null

    override fun layout() {
        st.reset()
        iFoot = -1
        when (shape) {
            GlassShape.PILL -> {
                bigType(min(44f, h / u * .34f))
                type(faint, SEMIBOLD, 15f); faint.color = t.ink3
                cellCount = 0
            }
            GlassShape.STRIP -> {
                bigType(min(46f, h / u * .42f))
                type(secondary, SEMIBOLD, 22f); secondary.color = t.ink
                type(secondaryUnit, SEMIBOLD, 15f); secondaryUnit.color = t.ink2
                type(faint, SEMIBOLD, 14f); faint.color = t.ink3
                cellCount = 10
                cellsTop = h / 2f - 11f * u
                cellsBottom = h / 2f + 11f * u
            }
            else -> {
                val square = shape == GlassShape.SQUARE
                val large = shape == GlassShape.LARGE
                st.add(18f * u, 8f * u, 1f)
                iBig = st.add(93.6f * u * (if (square) .78f else 1f), 60f * u)
                iRange = if (square) { st.add(6f * u, 2f * u); st.add(30f * u, 24f * u) } else -1
                st.add(20f * u, 8f * u, 1f)
                // the cells grow a little with a tall card, the gaps take the rest
                iCells = st.add(44f * u, 24f * u, if (large) .35f else if (square) 1f else 2f)
                if (!square) {
                    st.add(12f * u, 6f * u, .5f)
                    iFoot = st.add(18f * u)
                }
                st.solve(padY + headerH(true), h - padY * 2 - headerH(true))
                val k = min(1f, st.scale(iBig))
                bigSize = (if (square) 80f else 104f) * k
                bigType(bigSize, (if (square) 32f else 40f) * k)
                type(secondary, SEMIBOLD, if (square) 26f else 34f); secondary.color = t.ink
                type(secondaryUnit, SEMIBOLD, if (square) 16f else 20f); secondaryUnit.color = t.ink2
                type(faint, SEMIBOLD, 17f); faint.color = t.ink3
                type(footP, BOLD, 15f, 0.08f); footP.color = t.ink3
                cellCount = if (square) 10 else 20
                cellsTop = st.top(iCells)
                cellsBottom = st.bottom(iCells)
            }
        }
        if (cellCount > 0) cellFill.shader = LinearGradient(0f, cellsTop, 0f, cellsBottom, t.glow, t.partner, Shader.TileMode.CLAMP)
        fuelFaint.set(faint)
        fuelSecondary.set(secondary)
        rebuild()
    }

    private fun cellsLeft() = if (shape == GlassShape.STRIP) w * .52f else pad
    private fun cellGap() = (if (shape == GlassShape.STRIP) 4f else 6f) * u
    private fun cellW(): Float = (w - pad - cellsLeft() - cellGap() * (cellCount - 1)) / cellCount

    private fun layoutGlow() {
        if (lit <= 0 || cellCount <= 0 || w <= 0f) { glow.clear(); return }
        val cw = cellW()
        val l = cellsLeft()
        glowRect.set(l, cellsTop, l + lit * cw + (lit - 1) * cellGap(), cellsBottom)
        glow.layout(glowRect, 6f * u, 24f * u, CardColor.alpha(t.glow, .35f))
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.BATTERY)
        if (n == s && n != null) return false
        s = n
        keepShown()
        rebuild()
        // a reading the card doesn't show (a cell's millivolt, the 12 V battery's tenth of a volt, which a parked car's
        // feed moves many times a second) draws nothing
        return shownChanged()
    }

    // what the card showed before the last rebuild, for [bind]
    private val wasChip = CardTxt(16)
    private val wasSoc = CardTxt(4)
    private val wasRange = CardTxt(8)
    private val wasFuelKm = CardTxt(8)
    private val wasFuelKmUnit = CardTxt(12)
    private val wasFoot = arrayOf("", "", "")
    private var wasRangeLine = ""
    private var wasEvTag = ""
    private var wasDistUnit = ""
    private var wasLit = -1
    private var wasFlags = -1

    private fun shownFlags(): Int = (if (chipWarn) 1 else 0) or (if (phev) 2 else 0) or (if (fuelWarn) 4 else 0) or
        (if (footMiddle) 8 else 0)

    private fun keepShown() {
        wasChip.set(chip); wasSoc.set(soc); wasRange.set(range); wasFuelKm.set(fuelKm); wasFuelKmUnit.set(fuelKmUnit)
        for (i in foot.indices) wasFoot[i] = foot[i]
        wasRangeLine = rangeLine; wasEvTag = evTag; wasDistUnit = distUnit; wasLit = lit; wasFlags = shownFlags()
    }

    private fun shownChanged(): Boolean = !chip.contentEquals(wasChip) || !soc.contentEquals(wasSoc) ||
        !range.contentEquals(wasRange) || !fuelKm.contentEquals(wasFuelKm) || !fuelKmUnit.contentEquals(wasFuelKmUnit) ||
        foot[0] != wasFoot[0] || foot[1] != wasFoot[1] || foot[2] != wasFoot[2] || rangeLine != wasRangeLine ||
        evTag != wasEvTag || distUnit != wasDistUnit || lit != wasLit || shownFlags() != wasFlags

    private fun rebuild() {
        val b = s ?: CardBattery()
        val miles = env.miles
        distUnit = GlassUnits.distUnit(miles)
        chip.clear()
        chipWarn = b.aux12v == NO
        if (b.aux12v != NONE) chip.set(str(if (chipWarn) R.string.glass_card_12v_low else R.string.glass_card_12v_ok).uppercase())
        if (shape == GlassShape.SQUARE && !chip.isEmpty) chip.set(str(R.string.glass_card_12v).uppercase())
        soc.clear(); if (b.socPct == NONE) soc.add('–') else soc.int(b.socPct)
        // lv2-fixmisc: a hybrid's electric range: the whole range less the fuel's, as the launcher's status strip works
        // it out (so the two never disagree), else core's electric figure; the whole range only when neither says how
        // it splits, and then not tagged EV
        phev = b.phev
        val evKm = when {
            !phev -> b.rangeKm
            b.rangeKm != NONE && b.fuelRangeKm != NONE -> (b.rangeKm - b.fuelRangeKm).coerceAtLeast(0)
            b.elecRangeKm != NONE -> b.elecRangeKm
            else -> NONE
        }
        range.clear().dist(if (evKm == NONE && phev) b.rangeKm else evKm, miles)
        evTag = if (phev && evKm != NONE) str(R.string.glass_card_ev) else ""
        fuelKm.clear(); if (phev && b.fuelRangeKm != NONE) fuelKm.dist(b.fuelRangeKm, miles)
        fuelKmUnit.clear(); if (!fuelKm.isEmpty) fuelKmUnit.dist(b.fuelRangeKm, miles).add(' ').add(distUnit)
        fuelWarn = phev && b.fuelPct != NONE && b.fuelPct <= REFUEL_PCT
        val fuelColor = if (fuelWarn) t.warn else t.fuel
        fuelFaint.color = fuelColor
        fuelSecondary.color = fuelColor
        fuelDot.color = fuelColor
        rangeLine = when {
            phev -> fuelLine(b, miles)
            b.rangeAtDrivingKm != NONE -> str(R.string.glass_card_at_driving, GlassUnits.dist(b.rangeAtDrivingKm.toFloat(), miles).roundToInt(), distUnit)
            // "Charging now" only while the readings are live; with core away, as it was ("Charging")
            b.charging -> str(if (env.carLive) R.string.glass_card_charging_now else R.string.glass_card_charging)
            else -> ""
        }
        val newLit = if (b.socPct == NONE || cellCount <= 0) 0 else (b.socPct * cellCount / 100f).roundToInt().coerceIn(0, cellCount)
        if (newLit != lit) lit = newLit
        foot[0] = if (b.cellMinMv == NONE || b.cellMaxMv == NONE) "" else str(R.string.glass_card_cells,
            CardTxt().fixed(b.cellMinMv / 1000f, 2).add('–').fixed(b.cellMaxMv / 1000f, 2).toString()).uppercase()
        foot[1] = if (b.packTempC == NONE) "" else str(R.string.glass_card_pack, degreesOf(b.packTempC, env.fahrenheit)).uppercase() // lv2-units
        foot[2] = if (b.sohPct == NONE) "" else str(R.string.glass_card_soh, b.sohPct).uppercase()
        // the middle figure only where all three keep clear of each other
        val total = footP.measureText(foot[0]) + footP.measureText(foot[1]) + footP.measureText(foot[2])
        footMiddle = total + 64f * u <= w - pad * 2
        layoutGlow()
    }

    /** lv2-fixmisc: a hybrid's fuel line: "Fuel 64% · 540 km" ("Refuel soon · …" when low); empty when unreported. */
    private fun fuelLine(b: CardBattery, miles: Boolean): String {
        val head = when {
            fuelWarn -> str(R.string.glass_refuel_soon)
            b.fuelPct != NONE -> str(R.string.glass_card_fuel, b.fuelPct)
            b.fuelRangeKm != NONE -> str(R.string.glass_card_fuel_tank)
            else -> return ""
        }
        return if (b.fuelRangeKm == NONE) head else head + " · " + GlassUnits.dist(b.fuelRangeKm.toFloat(), miles).roundToInt() + " " + distUnit
    }

    override fun describe(): CharSequence = labelText + " " + soc + PCT + ", " + range + " " + distUnit +
        (if (evTag.isEmpty()) "" else " $evTag") + (if (phev && rangeLine.isNotEmpty()) ", " + str(R.string.glass_card_fuel_described, rangeLine) else "")

    // lv2-fixmisc: the card opens the main app's charging and battery page
    override fun onTapCard(): Boolean = open(CardAction(CardAction.OPEN_CORE, text = "battery"))

    override fun carLiveChanged(): Boolean {
        rebuild() // "Charging now"
        return true
    }

    override fun draw(c: Canvas) {
        when (shape) {
            GlassShape.PILL -> drawPill(c)
            GlassShape.STRIP -> drawStrip(c)
            else -> drawCard(c)
        }
    }

    private fun drawPill(c: Canvas) {
        icon.color = if (chipWarn) t.warn else t.accent
        CardIcons.bolt.draw(c, pad, padY, 24f * u, icon)
        val base = h - padY - faint.textSize * 1.25f
        drawBig(c, pad, base, soc, PCT)
        range.draw(c, pad, h - padY, faint)
        val ux = pad + range.width(faint) + 4f * u
        c.drawText(distUnit, ux, h - padY, faint)
        // lv2-fixmisc: a hybrid's fuel range after it, in the fuel colour, where it fits
        drawFuelKm(c, ux + faint.measureText(distUnit) + 10f * u, h - padY, fuelFaint, w - pad)
    }

    /**
     * lv2-fixmisc: the fuel colour's dot and the fuel range at ([x], [base]) in [p]: with its unit where that ends
     * before [limit], else the figure alone, else nothing.
     */
    private fun drawFuelKm(c: Canvas, x: Float, base: Float, p: Paint, limit: Float) {
        if (!phev || fuelKm.isEmpty) return
        val r = 3.5f * u
        val tx = x + r * 2 + 6f * u
        val t = if (tx + fuelKmUnit.width(p) <= limit) fuelKmUnit else if (tx + fuelKm.width(p) <= limit) fuelKm else return
        c.drawCircle(x + r, base - p.textSize * .36f, r, fuelDot)
        t.draw(c, tx, base, p)
    }

    private fun drawStrip(c: Canvas) {
        drawLabel(c, false)
        val base = h - padY
        val r = drawBig(c, pad, base, soc, PCT)
        val x = r + 18f * u
        if (x + secondary.textSize * 2 < cellsLeft()) {
            range.draw(c, x, base - 2f * u, secondary)
            val ux = x + range.width(secondary) + 4f * u
            c.drawText(distUnit, ux, base - 2f * u, secondaryUnit)
            drawFuelKm(c, ux + secondaryUnit.measureText(distUnit) + 12f * u, base - 2f * u, fuelSecondary, cellsLeft() - 12f * u) // lv2-fixmisc
        }
        drawCells(c)
    }

    private fun drawCard(c: Canvas) {
        drawLabel(c, true)
        drawHeaderChip(c, chip, CardIcons.bolt, if (chipWarn) Tone.WARN else Tone.ACCENT)
        val rowBottom = st.bottom(iBig)
        val base = bigBaseline(st.top(iBig), bigSize * u)
        val right = drawBig(c, pad, base, soc, PCT)
        val square = shape == GlassShape.SQUARE
        if (square && iRange >= 0) {
            // the range on its own line under the charge
            val y = st.top(iRange) + secondary.textSize * .9f
            range.draw(c, pad, y, secondary)
            val ux = pad + range.width(secondary) + 5f * u
            c.drawText(distUnit, ux, y, secondaryUnit)
            drawFuelKm(c, ux + secondaryUnit.measureText(distUnit) + 12f * u, y, fuelSecondary, w - pad) // lv2-fixmisc
        } else {
            val x = right + 26f * u
            val ry = rowBottom - 41.2f * u
            range.draw(c, x, ry, secondary)
            val ux = x + range.width(secondary) + 6f * u
            c.drawText(distUnit, ux, ry, secondaryUnit)
            // lv2-fixmisc: a hybrid's range is tagged EV; its fuel line has the fuel colour's dot
            if (evTag.isNotEmpty()) c.drawText(evTag, ux + secondaryUnit.measureText(distUnit) + 8f * u, ry, faint)
            // lv2-car2: the line only where it fits whole (a narrow portrait card cut "at your driving" mid-word)
            val lineX = if (phev) x + 4f * u * 2 + 8f * u else x
            if (rangeLine.isNotEmpty() && lineX + faint.measureText(rangeLine) <= w - pad) {
                val ly = rowBottom - 13.4f * u
                if (phev) {
                    val r = 4f * u
                    c.drawCircle(x + r, ly - faint.textSize * .36f, r, fuelDot)
                    c.drawText(rangeLine, lineX, ly, if (fuelWarn) fuelFaint else faint)
                } else {
                    c.drawText(rangeLine, x, ly, faint)
                }
            }
        }
        drawCells(c)
        if (iFoot >= 0) {
            val fb = st.top(iFoot) + 15f * u
            if (foot[0].isNotEmpty()) c.drawText(foot[0], pad, fb, footP)
            if (foot[1].isNotEmpty() && footMiddle) c.drawText(foot[1], (w - footP.measureText(foot[1])) / 2f, fb, footP)
            if (foot[2].isNotEmpty()) c.drawText(foot[2], w - pad - footP.measureText(foot[2]), fb, footP)
        }
    }

    private fun drawCells(c: Canvas) {
        if (cellCount <= 0) return
        val gap = cellGap()
        val cw = cellW()
        if (cw <= 0f) return
        if (lit > 0 && !t.flat) glow.draw(c)
        val r = min(6f * u, cw / 2f)
        var cx = cellsLeft()
        for (i in 0 until cellCount) {
            if (i < lit) {
                c.drawRoundRect(cx, cellsTop, cx + cw, cellsBottom, r, r, cellFill)
            } else {
                fill.color = t.ink4
                c.drawRoundRect(cx, cellsTop, cx + cw, cellsBottom, r, r, fill)
            }
            cx += cw + gap
        }
    }
}

// ── Charging (the DC/AC session hero) ───────────────────────────────────────────────────────────

/**
 * The charging session (`DC charging`): the charge, minutes to the target, what it has added, the power curve so far
 * with its projection, and the progress bar with the target mark.
 */
class ChargingFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.CHARGING or GlassDataSource.BATTERY
    override val labelRes = R.string.glass_card_dc_charging

    /** A host's light over the charging bar (a launcher's charging flow), drawn over the bar while set; null: none. */
    var flow: CardChargeFlow? = null
        set(v) { if (field !== v) { field = v; view?.invalidate() } }
    private val trackRect = RectF()

    private var s: CardCharge? = null
    private var curve: CardSeries? = null
    private val chip = CardTxt(12)
    private val soc = CardTxt(4)
    private val minutes = CardTxt(6)
    private var minutesTail = ""
    private var soFar = ""
    private var soFarShown = ""
    private var frac = 0f
    private var target = 1f
    private val st = VStack()
    private var iBig = 0
    private var iMid = -1
    private var iBar = 0
    private var bigSize = 150f
    private val midBig = textPaint()
    private val midTail = textPaint()
    private val nowP = textPaint()
    private var nowLabel = ""
    private val curveRect = RectF()
    private val curvePath = Path()
    private val curveArea = Path()
    private val curveLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val curveFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val now = GlowDot()
    private var nowX = Float.NaN
    private var nowY = 0f
    private var projX = 0f
    private var projY = 0f
    private var showCurve = false
    private var curveRoom = false
    private val barGlow = SoftGlow()
    private var barShader: Shader? = null
    private val marker = Paint()
    private val barRect = RectF()
    private var barT = 0f
    private var barB = 0f

    override fun hasData(data: GlassDataSource) = data.card(CardKeys.CHARGE) != null

    override fun layout() {
        st.reset()
        when (shape) {
            GlassShape.PILL, GlassShape.STRIP -> {
                bigType(min(if (shape == GlassShape.PILL) 44f else 46f, h / u * .4f))
                type(midBig, SEMIBOLD, 22f); midBig.color = t.ink
                type(midTail, SEMIBOLD, 15f); midTail.color = t.ink2
                type(faint, SEMIBOLD, 14f); faint.color = t.ink3
                barT = h - padY - 8f * u; barB = h - padY
                curveRoom = false; showCurve = false
            }
            else -> {
                val square = shape == GlassShape.SQUARE
                st.add(20f * u, 10f * u, 1f)
                iBig = st.add(135f * u * (if (square) .62f else 1f), 70f * u)
                // a square has no room beside the figure: the minutes get their own row under it
                iMid = if (square) { st.add(6f * u, 2f * u); st.add(30f * u, 24f * u) } else -1
                st.add(26f * u, 12f * u, 1f)
                iBar = st.add(22f * u, 14f * u)
                st.solve(padY + headerH(true), h - padY * 2 - headerH(true))
                val k = min(1f, st.scale(iBig))
                bigSize = (if (square) 92f else 150f) * k
                bigType(bigSize, (if (square) 34f else 52f) * k)
                type(midBig, SEMIBOLD, if (square) 26f else 40f); midBig.color = t.ink
                type(midTail, SEMIBOLD, if (square) 16f else 24f); midTail.color = t.ink2
                type(faint, SEMIBOLD, 19f); faint.color = t.ink3
                type(nowP, BOLD, 14f); nowP.color = t.ink2
                nowLabel = str(R.string.glass_card_now).uppercase()
                barT = st.top(iBar); barB = st.bottom(iBar)
                // the curve sits at the right of the big row when there is room for it beside the figures
                val cw = min(360f * u, w * .34f)
                curveRoom = !square && w - pad * 2 >= 640f * u
                val ch = min(140f * u, st.height(iBig))
                curveRect.set(w - pad - cw, st.bottom(iBig) - ch, w - pad, st.bottom(iBig))
                curveFill.shader = LinearGradient(0f, curveRect.top, 0f, curveRect.bottom, CardColor.alpha(t.glow, .35f), CardColor.clear(t.glow), Shader.TileMode.CLAMP)
                curveLine.color = t.accent; curveLine.strokeWidth = 3f * u
                dash.color = t.ink3; dash.strokeWidth = 2f * u
                dash.pathEffect = DashPathEffect(floatArrayOf(6f * u, 6f * u), 0f)
                now.set(t.glow, t.glow, 7f * u, if (t.flat) 0f else 10f * u)
            }
        }
        barShader = partnerGlowShader(pad, w - pad)
        marker.color = t.ink
        rebuild()
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.CHARGE)
        val cv = data.card(CardKeys.CHARGE_CURVE)
        if (n == s && cv == curve && n != null) return false
        s = n
        curve = cv
        rebuild()
        return true
    }

    private fun rebuild() {
        val c = s ?: CardCharge()
        labelText = str(when (c.dc) { YES -> R.string.glass_card_dc_charging; NO -> R.string.glass_card_ac_charging; else -> R.string.glass_card_charging }).uppercase()
        if (!c.active) labelText = str(if (c.plugged) R.string.glass_card_plugged_in else R.string.glass_card_charging).uppercase()
        chip.clear()
        if (c.active && c.kwDeci != NONE) {
            val kw = c.kwDeci / 10f
            if (kw >= 20f) chip.int(kw.roundToInt()) else chip.fixed(kw, 1)
            chip.add(" KW")
        }
        soc.clear(); if (c.socPct == NONE) soc.add('–') else soc.int(c.socPct)
        frac = if (c.socPct == NONE) 0f else c.socPct / 100f
        target = if (c.targetPct != NONE && c.targetPct > 0) c.targetPct / 100f else 1f
        minutes.clear()
        minutesTail = ""
        if (c.active && c.minutesLeft != NONE) {
            minutes.int(c.minutesLeft)
            minutesTail = " " + if (c.targetPct != NONE) str(R.string.glass_card_min_to, c.targetPct) else str(R.string.glass_card_min_to_full)
        } else if (!c.active) {
            minutesTail = str(if (c.plugged) R.string.glass_card_not_charging else R.string.glass_card_unplugged)
        }
        // the curve and its "now" only while a session runs
        showCurve = curveRoom && c.active
        val parts = ArrayList<String>(3)
        if (c.addedKm != NONE) parts.add(str(R.string.glass_card_km_so_far, "+" + GlassUnits.dist(c.addedKm.toFloat(), env.miles).roundToInt(), GlassUnits.distUnit(env.miles)))
        if (c.addedKwhDeci != NONE) parts.add(CardTxt().deci(c.addedKwhDeci).add(" kWh").toString())
        if (c.costCents != NONE) parts.add(CardTxt().money(c.costCents, c.currency).toString())
        soFar = parts.joinToString(" · ")
        soFarShown = ""
        if (soFar.isNotEmpty() && shape != GlassShape.PILL && shape != GlassShape.STRIP && shape != GlassShape.SQUARE) {
            // fitted here, not in draw: beside the figure, up to the curve or the edge
            val right = pad + soc.width(big) + unit.textSize * .12f + unit.measureText(PCT) + 40f * u
            val room = (if (showCurve) curveRect.left - 16f * u else w - pad) - right
            if (room > 0f) soFarShown = ellipsize(soFar, faint, room).toString()
        }
        barRect.set(pad, barT, max(pad + 1f, pad + (w - pad * 2) * frac), barB)
        barGlow.layout(barRect, (barB - barT) / 2f, 44f * u, CardColor.alpha(t.glow, .55f))
        buildCurve()
    }

    /** The session's power so far, scaled into [curveRect], and the projection to the end at a gentle taper. */
    private fun buildCurve() {
        curvePath.reset(); curveArea.reset(); nowX = Float.NaN
        if (!showCurve) return
        val cv = curve
        val r = curveRect
        val n = cv?.count ?: 0
        if (cv == null || n < 2) {
            // no samples yet: the typical DC taper, faint, so the card is never empty
            curvePath.moveTo(r.left, r.top + r.height() * .86f)
            curvePath.cubicTo(r.left + r.width() * .08f, r.top + r.height() * .21f, r.left + r.width() * .17f, r.top + r.height() * .16f, r.left + r.width() * .31f, r.top + r.height() * .14f)
            curvePath.cubicTo(r.left + r.width() * .47f, r.top + r.height() * .13f, r.left + r.width() * .58f, r.top + r.height() * .29f, r.left + r.width() * .69f, r.top + r.height() * .5f)
            nowX = r.left + r.width() * .69f; nowY = r.top + r.height() * .5f
        } else {
            var mx = 1f
            for (i in 0 until n) mx = max(mx, cv.values[i])
            mx *= 1.12f
            // the samples so far fill the first part of the width; the rest is the projection
            val span = r.width() * (frac / target).coerceIn(.25f, .9f)
            for (i in 0 until n) {
                val x = r.left + span * i / (n - 1)
                val y = r.bottom - (cv.values[i] / mx) * r.height()
                if (i == 0) curvePath.moveTo(x, y) else curvePath.lineTo(x, y)
            }
            nowX = r.left + span
            nowY = r.bottom - (cv.values[n - 1] / mx) * r.height()
        }
        curveArea.set(curvePath)
        projX = r.right
        projY = min(r.bottom - 4f * u, nowY + (r.bottom - nowY) * .55f)
        curveArea.lineTo(projX, projY)
        curveArea.lineTo(projX, r.bottom)
        curveArea.lineTo(r.left, r.bottom)
        curveArea.close()
    }

    override fun describe(): CharSequence = labelText + " " + soc + PCT

    // lv2-fixmisc: the card opens the main app's charging page
    override fun onTapCard(): Boolean = open(CardAction(CardAction.OPEN_CORE, text = "charging"))

    override fun draw(c: Canvas) {
        when (shape) {
            GlassShape.PILL -> {
                icon.color = t.accent
                CardIcons.bolt.draw(c, pad, padY, 24f * u, icon)
                drawBig(c, pad, barT - 12f * u, soc, PCT)
                drawTrack(c, pad, barT, w - pad, barB, frac, null, barShader)
                drawFlow(c)
            }
            GlassShape.STRIP -> {
                drawLabel(c, false)
                val base = barT - 12f * u
                val r = drawBig(c, pad, base, soc, PCT)
                if (!minutes.isEmpty) {
                    val x = r + 18f * u
                    minutes.draw(c, x, base, midBig)
                    c.drawText(minutesTail, x + minutes.width(midBig), base, midTail)
                }
                drawNote(c, chip, false, faint)
                drawTrack(c, pad, barT, w - pad, barB, frac, null, barShader)
                drawFlow(c)
                drawTarget(c)
            }
            else -> drawCard(c)
        }
    }

    private fun drawCard(c: Canvas) {
        drawLabel(c, true)
        drawHeaderChip(c, chip, CardIcons.bolt)
        val rowBottom = st.bottom(iBig)
        val right = drawBig(c, pad, bigBaseline(st.top(iBig), bigSize * u), soc, PCT)
        val square = shape == GlassShape.SQUARE
        val x = if (square) pad else right + 40f * u
        val b1 = if (square && iMid >= 0) st.bottom(iMid) - 6f * u else rowBottom - 54.8f * u
        if (!minutes.isEmpty) {
            minutes.draw(c, x, b1, midBig)
            c.drawText(minutesTail, x + minutes.width(midBig), b1, midTail)
        } else if (minutesTail.isNotEmpty()) {
            c.drawText(minutesTail, x, b1, midTail)
        }
        if (!square && soFarShown.isNotEmpty()) c.drawText(soFarShown, x, rowBottom - 21.8f * u, faint)
        if (showCurve && !curvePath.isEmpty) {
            c.drawPath(curveArea, curveFill)
            c.drawPath(curvePath, curveLine)
            if (!nowX.isNaN()) {
                c.drawLine(nowX, nowY, projX, projY, dash)
                now.draw(c, nowX, nowY)
                c.drawText(nowLabel, nowX - 18f * u, nowY - 14f * u, nowP)
            }
        }
        drawTrack(c, pad, barT, w - pad, barB, frac, barGlow, barShader)
        drawFlow(c)
        drawTarget(c)
    }

    private fun drawFlow(c: Canvas) {
        val f = flow ?: return
        trackRect.set(pad, barT, w - pad, barB)
        f.draw(c, barRect, trackRect, s ?: CardCharge())
    }

    private fun drawTarget(c: Canvas) {
        if (target >= 1f) return
        val mx = pad + (w - pad * 2) * target
        c.drawRect(mx, barT, mx + 3f * u, barB, marker)
    }
}

// ── This session (totals) ────────────────────────────────────────────────────────────────────

/** The session's totals: peak power, battery temperature, energy added, cost and range added. */
class SessionFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.CHARGING
    override val labelRes = R.string.glass_card_session
    // lv2-fixmisc: the card opens the main app's charging page
    override fun onTapCard(): Boolean = open(CardAction(CardAction.OPEN_CORE, text = "charging"))

    private var s: CardCharge? = null
    private val note = CardTxt(24)
    private val values = Array(5) { CardTxt(10) }
    private val units = arrayOf("kW", "", "kWh", "", "km")
    private val labels = arrayOfNulls<String>(5)
    private val st = VStack()
    private var iVal = 0
    private var iLab = 0
    private val x = FloatArray(5)
    private var shown = 5
    private var valueSize = 52f

    override fun hasData(data: GlassDataSource) = data.card(CardKeys.CHARGE) != null

    override fun unitsChanged() { s = null } // lv2-units: the figures format in bind

    override fun layout() {
        st.reset()
        if (compact) {
            valueSize = min(36f, h / u * .3f)
            st.add(0f, 0f, 1f)
            iVal = st.add(valueSize * .9f * u)
            st.add(6f * u)
            iLab = st.add(13f * u)
            st.add(0f, 0f, 1f)
            st.solve(padY, h - padY * 2)
        } else {
            st.add(22f * u, 10f * u, 1f)
            iVal = st.add(46.8f * u, 34f * u)
            st.add(10f * u, 6f * u)
            iLab = st.add(15.6f * u)
            st.add(0f, 0f, 1f)
            st.solve(padY + headerH(false), h - padY * 2 - headerH(false))
            valueSize = 52f * min(1f, st.scale(iVal))
        }
        bigType(valueSize)
        type(faint, BOLD, 15f, 0.08f); faint.color = t.ink3
        type(label, BOLD, if (compact) 11f else 13f, 0.16f); label.color = t.ink3
        labels[0] = str(R.string.glass_card_peak_power).uppercase()
        labels[1] = str(R.string.glass_card_battery).uppercase()
        labels[2] = str(R.string.glass_card_added).uppercase()
        labels[3] = str(R.string.glass_card_cost).uppercase()
        labels[4] = str(R.string.glass_card_range_added).uppercase()
        units[4] = GlassUnits.distUnit(env.miles)
        spread()
    }

    /** Spreads the figures evenly; a narrow card shows the first ones that fit. */
    private fun spread() {
        val widths = FloatArray(5)
        var total = 0f
        shown = 0
        val gapMin = 24f * u
        for (i in 0 until 5) {
            val vw = bigWidth(values[i], units[i])
            widths[i] = max(vw, label.measureText(labels[i] ?: ""))
            if (total + widths[i] + (if (shown > 0) gapMin else 0f) > w - pad * 2) break
            total += widths[i] + if (shown > 0) gapMin else 0f
            shown++
        }
        val used = widths.take(shown).sum()
        val gap = if (shown > 1) (w - pad * 2 - used) / (shown - 1) else 0f
        var cx = pad
        for (i in 0 until shown) { x[i] = cx; cx += widths[i] + gap }
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.CHARGE)
        if (n == s && n != null) return false
        s = n
        val c = n ?: CardCharge()
        note.clear()
        if (c.startedMin != NONE) note.set(str(R.string.glass_card_started, CardTxt().hhmm(c.startedMin).toString()).uppercase())
        values[0].clear().let { if (c.peakKwDeci == NONE) it.add('–') else it.int((c.peakKwDeci / 10f).roundToInt()) }
        values[1].clear().let { if (c.batteryTempC == NONE) it.add('–') else it.int(degreesOf(c.batteryTempC, env.fahrenheit)).add('°') } // lv2-units
        values[2].clear().deci(c.addedKwhDeci)
        values[3].clear().money(c.costCents, c.currency)
        values[4].clear().let { if (c.addedKm == NONE) it.add('–') else it.add('+').dist(c.addedKm, env.miles) }
        if (w > 0f) spread()
        return true
    }

    override fun draw(c: Canvas) {
        if (!compact) {
            drawLabel(c, false)
            drawNote(c, note, false)
        }
        val base = bigBaseline(st.top(iVal), valueSize * u)
        val lb = st.top(iLab) + (if (compact) 11f else 13f) * u
        for (i in 0 until shown) {
            drawBig(c, x[i], base, values[i], units[i])
            labels[i]?.let { c.drawText(it, x[i], lb, label) }
        }
    }
}

// ── While you wait ───────────────────────────────────────────────────────────────────────────

/** Three toggles to use while charging: climate, battery pre-heat and sentry. */
class WaitFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.CHARGING or GlassDataSource.CLIMATE or GlassDataSource.SENTRY
    override val labelRes = R.string.glass_card_wait

    private var s: CardCharge? = null
    private var climate: CardClimate? = null
    private var sentry: CardSentry? = null
    private val texts = arrayOfNulls<String>(3)
    /** The labels as drawn: one size for all three that fits the narrowest tile, ellipsized only at the smallest. */
    private val shownTexts = arrayOfNulls<String>(3)
    private val shownWidths = FloatArray(3)
    private val on = BooleanArray(3)
    private val known = BooleanArray(3)
    /** A toggle's requested state while its action is out, or -1. */
    private val wanted = IntArray(3) { -1 }
    private val st = VStack()
    private var iTog = 0
    private val rects = Array(3) { RectF() }
    private val glows = Array(3) { SoftGlow() }
    private var batteryTemp = NONE
    private var showText = true

    override fun hasData(data: GlassDataSource) = data.card(CardKeys.CHARGE) != null || data.card(CardKeys.CLIMATE) != null

    override fun layout() {
        st.reset()
        if (compact) {
            st.add(0f, 0f, 1f)
            iTog = st.add(h - padY * 2, 40f * u)
            st.add(0f, 0f, 1f)
            st.solve(padY, h - padY * 2)
        } else {
            st.add(22f * u, 10f * u, .5f)
            iTog = st.add(110f * u, 64f * u, 1f)
            st.add(0f, 0f, .4f)
            st.solve(padY + headerH(false), h - padY * 2 - headerH(false))
        }
        val gap = (if (compact) 10f else 14f) * u
        val tw = (w - pad * 2 - gap * 2) / 3f
        showText = st.height(iTog) >= 64f * u && tw >= 96f * u
        clearRegions()
        for (i in 0 until 3) {
            val l = pad + i * (tw + gap)
            rects[i].set(l, st.top(iTog), l + tw, st.bottom(iTog))
            glows[i].layout(rects[i], 22f * u, 48f * u, CardColor.alpha(t.glow, .12f))
            region(i, rects[i])
        }
        labelsFor()
    }

    private fun labelsFor() {
        texts[0] = str(R.string.glass_card_climate_on).uppercase()
        texts[1] = (if (batteryTemp == NONE) str(R.string.glass_card_battery_warm)
            else str(R.string.glass_card_battery_warm_t, degreesOf(batteryTemp, env.fahrenheit))).uppercase() // lv2-units
        texts[2] = str(R.string.glass_card_sentry_armed).uppercase()
        val room = rects[0].width() - 12f * u
        val sizes = if (compact) SIZES_COMPACT else SIZES
        for ((k, sz) in sizes.withIndex()) {
            type(text, BOLD, sz, if (k == 0) 0.1f else 0.06f)
            var fits = true
            for (i in 0 until 3) { val tx = texts[i] ?: continue; if (text.measureText(tx) > room) { fits = false; break } }
            if (fits) break
        }
        for (i in 0 until 3) {
            val tx = texts[i]
            shownTexts[i] = if (tx == null || room <= 0f) null else ellipsize(tx, text, room).toString()
            shownWidths[i] = shownTexts[i]?.let { text.measureText(it) } ?: 0f
        }
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.CHARGE)
        val cl = data.card(CardKeys.CLIMATE)
        val se = data.card(CardKeys.SENTRY)
        if (n == s && cl == climate && se == sentry && (n != null || cl != null)) return false
        s = n; climate = cl; sentry = se
        val climateOn = cl?.on ?: n?.climateOn ?: NONE
        val warming = n?.batteryWarming ?: NONE
        val armed = se?.armed ?: n?.sentryArmed ?: NONE
        on[0] = climateOn == YES; known[0] = climateOn != NONE
        on[1] = warming == YES; known[1] = warming != NONE
        on[2] = armed == YES; known[2] = armed != NONE
        batteryTemp = n?.batteryTempC ?: NONE
        labelsFor()
        return true
    }

    override fun onTap(id: Int) {
        if (isBusy(id)) return
        val want = if (wanted[id] >= 0) wanted[id] == 0 else !on[id]
        wanted[id] = if (want) 1 else 0
        val a = when (id) {
            0 -> CardAction(CardAction.CLIMATE_POWER, if (want) 1 else 0)
            1 -> CardAction(CardAction.BATTERY_WARM, if (want) 1 else 0)
            else -> CardAction(CardAction.SENTRY, if (want) 1 else 0)
        }
        act(id, a) { wanted[id] = -1 }
    }

    override fun draw(c: Canvas) {
        if (!compact) drawLabel(c, false)
        val nowMs = SystemClock.uptimeMillis()
        for (i in 0 until 3) {
            val r = rects[i]
            val active = if (wanted[i] >= 0) wanted[i] == 1 else on[i]
            if (active && !t.flat) glows[i].draw(c)
            val radius = (if (compact) 16f else 22f) * u
            fill.color = if (active) CardColor.alpha(t.accent, .10f) else t.fillTog
            c.drawRoundRect(r, radius, radius, fill)
            stroke.color = if (active) CardColor.alpha(t.accent, .3f) else t.etch
            c.drawRoundRect(r.left + .5f, r.top + .5f, r.right - .5f, r.bottom - .5f, radius, radius, stroke)
            drawFeedback(c, r, radius, i, nowMs)
            val color = if (!known[i] && wanted[i] < 0) t.ink3 else if (active) t.accent else t.ink2
            icon.color = color
            val ic = when (i) { 0 -> CardIcons.fan; 1 -> CardIcons.thermo; else -> CardIcons.shield }
            val iconS = min(30f * u, r.height() * .4f)
            val txt = shownTexts[i]
            if (!showText || txt == null) {
                ic.drawCentered(c, r.centerX(), r.centerY(), iconS, icon)
                continue
            }
            val blockH = iconS + 6f * u + text.textSize
            val top = r.centerY() - blockH / 2f
            ic.drawCentered(c, r.centerX(), top + iconS / 2f, iconS, icon)
            text.color = color
            c.drawText(txt, r.centerX() - shownWidths[i] / 2f, top + iconS + 6f * u + text.textSize * .8f, text)
        }
    }

    private companion object {
        val SIZES = floatArrayOf(15f, 13.5f, 12f, 11f)
        val SIZES_COMPACT = floatArrayOf(12f, 11f, 10f)
    }
}

// ── Charge target ────────────────────────────────────────────────────────────────────────────

/** The charge limit as a segmented control, when it is reached, and what happens after. */
class TargetFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.CHARGING or GlassDataSource.DEPART
    override val labelRes = R.string.glass_card_target

    private var s: CardCharge? = null
    private val note = CardTxt(24)
    private var options = DEFAULT_TARGETS
    private val optionText = Array(6) { CardTxt(5) }
    private var selected = -1
    /** The segment asked for while its action is out, or -1. */
    private var requested = -1
    private var keep = ""
    private var until = ""
    private val st = VStack()
    private var iRow = 0
    private val seg = RectF()
    private val spans = Array(6) { RectF() }
    private val segText = textPaint()
    private val keepP = textPaint()
    private var enabled = false
    // lv2-fixmisc: a limit the car doesn't report, on a car core can't set one for, shows a dash and says so
    // instead of a row of unselected pills
    private var unknown = false
    private val dash = CardTxt(2).add('–')
    private var unknownText = ""
    private var bigSize = 72f

    override fun hasData(data: GlassDataSource) = data.card(CardKeys.CHARGE) != null

    override fun unitsChanged() { s = null } // lv2-units: the cabin's figure formats in bind

    override fun layout() {
        st.reset()
        if (compact) {
            st.add(0f, 0f, 1f)
            iRow = st.add(min(49f * u, h - padY * 2))
            st.add(0f, 0f, 1f)
            st.solve(padY, h - padY * 2)
        } else {
            st.add(24f * u, 10f * u, .5f)
            iRow = st.add(49f * u, 40f * u)
            st.add(0f, 0f, 1f)
            st.solve(padY + headerH(false), h - padY * 2 - headerH(false))
        }
        type(segText, BOLD, 16f, 0.08f)
        type(keepP, SEMIBOLD, 18f); keepP.color = t.ink2
        type(faint, SEMIBOLD, 15f); faint.color = t.ink3
        bigSize = if (compact) min(48f, h / u * .5f) else min(72f, st.height(iRow) / u * 1.3f)
        bigType(bigSize)
        unknownText = str(R.string.glass_card_target_unknown)
        layoutSegments()
    }

    private fun layoutSegments() {
        val n = options.size.coerceAtMost(spans.size)
        for (i in 0 until n) optionText[i].clear().int(options[i]).add('%')
        val top = st.top(iRow)
        val hh = st.height(iRow)
        // segments keep their natural width when the card is roomy, and share it evenly when it is not
        var natural = 0f
        for (i in 0 until n) natural += optionText[i].width(segText) + 40f * u
        natural += 4f * u * (n - 1) + 10f * u
        val room = w - pad * 2
        val segW = min(natural, room)
        val each = (segW - 10f * u - 4f * u * (n - 1)) / n
        var x = pad + 5f * u
        clearRegions()
        if (unknown) { seg.setEmpty(); return }
        for (i in 0 until n) {
            val tw = if (natural <= room) optionText[i].width(segText) + 40f * u else each
            spans[i].set(x, top + 5f * u, x + tw, top + hh - 5f * u)
            region(i, spans[i])
            x += tw + 4f * u
        }
        seg.set(pad, top, x + 1f * u, top + hh)
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.CHARGE)
        if (n == s && n != null) return false
        s = n
        val c = n ?: CardCharge()
        val base = c.targets?.takeIf { it.isNotEmpty() } ?: DEFAULT_TARGETS
        // lv2-fixmisc: the car's own limit is one of the choices, so the one shown is the one set (85 % shows 85 %)
        val opts = if (c.targetPct == NONE || c.targetPct in base || base.size >= optionText.size) base
            else (base + c.targetPct).also { it.sort() }
        val changedOptions = !opts.contentEquals(options)
        options = opts
        val wasUnknown = unknown
        unknown = c.targetPct == NONE && c.targets == null
        note.clear()
        if (c.active && c.doneMin != NONE) note.set(str(R.string.glass_card_reached_by, CardTxt().hhmm(c.doneMin).toString()).uppercase())
        selected = -1
        if (c.targetPct != NONE) {
            var best = Int.MAX_VALUE
            for (i in options.indices) {
                val d = kotlin.math.abs(options[i] - c.targetPct)
                if (d < best) { best = d; selected = i }
            }
        }
        enabled = c.targetPct != NONE
        keep = if (c.keepCabinDeci == NONE) "" else str(R.string.glass_card_keep_cabin, degreesOfDeci(c.keepCabinDeci, env.fahrenheit)) // lv2-units
        until = if (keep.isEmpty()) "" else str(R.string.glass_card_until_back)
        if ((changedOptions || wasUnknown != unknown) && w > 0f) layoutSegments()
        return true
    }

    override fun onTap(id: Int) {
        if (unknown || id !in options.indices || (id == selected && requested < 0)) return
        requested = id
        // one limit at a time goes to core: taps while one is out move the choice, and the latest goes out after
        actLatest(SLOT_TARGET) {
            val r = requested
            if (r in options.indices && r != selected) {
                act(r, CardAction(CardAction.CHARGE_TARGET, options[r]), slot = SLOT_TARGET) { requested = -1 }
            } else {
                requested = -1
            }
        }
        invalidate()
    }

    override fun draw(c: Canvas) {
        if (!compact) {
            drawLabel(c, false)
            drawNote(c, note, false)
        }
        if (unknown) { drawUnknown(c); return }
        val nowMs = SystemClock.uptimeMillis()
        fill.color = t.fillCtl
        val sr = 18f * u
        c.drawRoundRect(seg, sr, sr, fill)
        stroke.color = t.etch
        c.drawRoundRect(seg.left + .5f, seg.top + .5f, seg.right - .5f, seg.bottom - .5f, sr, sr, stroke)
        val on = if (requested >= 0) requested else selected
        for (i in 0 until options.size.coerceAtMost(spans.size)) {
            val r = spans[i]
            if (i == on) {
                fill.color = t.accent
                c.drawRoundRect(r, 13f * u, 13f * u, fill)
                segText.color = t.onAccent
            } else {
                segText.color = if (enabled) t.ink3 else CardColor.fade(t.ink3, .6f)
            }
            drawFeedback(c, r, 13f * u, i, nowMs)
            val tx = optionText[i]
            tx.draw(c, r.centerX() - tx.width(segText) / 2f, segText.baselineFor(r.centerY()), segText)
        }
        if (keep.isNotEmpty() && w - pad - seg.right > keepP.measureText(keep) + 16f * u) {
            val r = w - pad
            val cy = seg.centerY()
            c.drawText(keep, r - keepP.measureText(keep), cy - 2f * u, keepP)
            c.drawText(until, r - faint.measureText(until), cy + 19f * u, faint)
        }
    }

    /** lv2-fixmisc: "– %" and why, where the segmented control would be. */
    private fun drawUnknown(c: Canvas) {
        val base = if (compact) h / 2f + bigSize * u * .32f else st.top(iRow) + st.height(iRow) * .78f
        val r = drawBig(c, pad, base, dash, null)
        c.drawText("%", r + 6f * u, base, keepP)
        val room = w - pad - (r + 6f * u + keepP.measureText("%") + 18f * u)
        if (room > faint.measureText(unknownText)) {
            c.drawText(unknownText, w - pad - faint.measureText(unknownText), base, faint)
        } else if (!compact) {
            c.drawText(unknownText, pad, base + faint.textSize * 1.6f, faint)
        }
    }

    override fun describe(): CharSequence = if (unknown) "$labelText – %, $unknownText" else labelText

    // lv2-fixmisc: the card itself opens the main app's charging page, where the limit and its schedule live
    override fun onTapCard(): Boolean = open(CardAction(CardAction.OPEN_CORE, text = "charging"))

    private companion object {
        val DEFAULT_TARGETS = intArrayOf(60, 80, 90, 100)
        /** The segmented control's one action slot, apart from the segments' own ids. */
        const val SLOT_TARGET = 15
    }
}

/**
 * A host's moving light over the charging card's bar (the launcher's charging flow, on its own frame clock): the card
 * calls it after drawing the bar, in the card's px. [ChargingFace.flow].
 */
fun interface CardChargeFlow {
    /** Draws over the bar: [fill] its charged part, [track] the whole bar, for the session [charge] the card shows. */
    fun draw(c: Canvas, fill: RectF, track: RectF, charge: CardCharge)
}
