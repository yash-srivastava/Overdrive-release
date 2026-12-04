package com.overdrive.glasskit.card

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import android.os.SystemClock
import com.overdrive.glasskit.GlassDataSource
import com.overdrive.glasskit.GlassShape
import com.overdrive.glasskit.R
import kotlin.math.min

private const val DEG = "°"

// ── Climate ──────────────────────────────────────────────────────────────────────────────────

/**
 * Climate (`climateW`): the set temperature, cabin and outside, and the quick controls: fan, seat heat, steering
 * heat and both defrosts. Each control sends its command and shows the requested state until the car confirms it;
 * the header chip switches the climate on or off.
 */
class ClimateFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.CLIMATE
    override val labelRes = R.string.glass_card_climate

    private var s: CardClimate? = null
    private val chip = CardTxt(14)
    private val temp = CardTxt(6)
    private var cabin = ""
    private var outside = ""
    private val fanTxt = CardTxt(2)
    private val st = VStack()
    private var iBig = 0
    private var iBtn = 0
    private var bigSize = 72f
    private val cabinP = textPaint()
    private val btns = Array(5) { RectF() }
    private val chipRect = RectF()
    private val whole = RectF()
    private var shownBtns = 5
    // the state each control asked for, while its command is out (-1: none)
    private val want = IntArray(6) { -1 }
    // lv2-car2: a confirmed value outlasts the car's lagging reading (until the reading moves, or HOLD_MS)
    private val wantUntil = LongArray(6)
    private val wantFrom = IntArray(6) { NONE }

    override fun hasData(data: GlassDataSource) = data.card(CardKeys.CLIMATE) != null

    override fun layout() {
        st.reset()
        when (shape) {
            GlassShape.PILL -> {
                bigType(min(40f, h / u * .32f), 18f)
                type(faint, BOLD, 13f, 0.1f); faint.color = t.ink3
                clearRegions()
                whole.set(0f, 0f, w, h)
                region(ID_POWER, whole)
            }
            GlassShape.STRIP -> {
                bigType(min(46f, h / u * .42f), 20f)
                type(text, SEMIBOLD, 16f)
                type(faint, SEMIBOLD, 14f); faint.color = t.ink3
                val bh = min(52f * u, h - padY * 2)
                val gap = 8f * u
                val bw = min(56f * u, bh * 1.1f)
                // fan, seat and steering at the right, as many as the strip has room for
                val room = w - pad - (pad + 150f * u)
                shownBtns = ((room + gap) / (bw + gap)).toInt().coerceIn(0, 3)
                clearRegions()
                var x = w - pad
                for (i in shownBtns - 1 downTo 0) {
                    btns[i].set(x - bw, (h - bh) / 2f, x, (h + bh) / 2f)
                    region(i, btns[i])
                    x -= bw + gap
                }
                for (i in shownBtns until 5) btns[i].setEmpty()
            }
            else -> {
                val square = shape == GlassShape.SQUARE
                st.add(16f * u, 8f * u, 1f)
                iBig = st.add(64.8f * u * (if (square) .85f else 1f), 44f * u)
                st.add(18f * u, 8f * u, 1f)
                iBtn = st.add(56f * u, 40f * u, .4f)
                st.solve(padY + headerH(true), h - padY * 2 - headerH(true))
                val k = min(1f, st.scale(iBig))
                bigSize = (if (square) 60f else if (shape == GlassShape.LARGE) 86f else 72f) * k
                bigType(bigSize, (if (square) 28f else 34f) * k)
                type(cabinP, SEMIBOLD, 19f); cabinP.color = t.ink2
                type(faint, SEMIBOLD, 16f); faint.color = t.ink3
                type(text, SEMIBOLD, 18f)
                layoutButtons()
            }
        }
        rebuild()
    }

    private fun layoutButtons() {
        val inner = w - pad * 2
        val gap = 10f * u
        val bh = min(56f * u, st.height(iBtn))
        val fanW = (14f + 28f + 8f + 14f) * u + text.measureText("7")
        // the mock's flex row: buttons shrink to fit, and drop off the end below 40 px
        var n = 5
        var bw = 60f * u
        while (n > 1) {
            bw = min(60f * u, (inner - fanW - gap * (n - 1)) / (n - 1))
            if (bw >= 40f * u) break
            n--
        }
        shownBtns = n
        val top = st.top(iBtn) + (st.height(iBtn) - bh) / 2f
        clearRegions()
        btns[0].set(pad, top, pad + fanW, top + bh)
        region(0, btns[0])
        var x = pad + fanW + gap
        for (i in 1 until 5) {
            if (i < n) { btns[i].set(x, top, x + bw, top + bh); region(i, btns[i]); x += bw + gap } else btns[i].setEmpty()
        }
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.CLIMATE)
        if (n == s && n != null) return false
        s = n
        rebuild()
        return true
    }

    private fun rebuild() {
        val c = s ?: CardClimate()
        expireHolds(c) // lv2-car2
        chip.clear()
        val on = if (want[ID_POWER] >= 0) want[ID_POWER] == 1 else c.on == YES
        when {
            c.on == NONE && want[ID_POWER] < 0 -> Unit
            on -> chip.set(str(if (c.auto == YES) R.string.glass_card_on_auto else R.string.glass_card_on).uppercase())
            else -> chip.set(str(R.string.glass_card_off).uppercase())
        }
        // lv2-units: in the car's own °C or °F (a °F dial's setpoint comes back whole, as the car shows it)
        val f = env.fahrenheit
        temp.clear().tempDeci(c.driverDeci, f)
        cabin = if (c.cabinDeci == NONE) "" else str(R.string.glass_card_cabin, CardTxt().tempDeci(c.cabinDeci, f).toString())
        outside = if (c.outsideDeci == NONE) "" else str(R.string.glass_card_outside, degreesOfDeci(c.outsideDeci, f))
        fanTxt.clear()
        val fan = if (want[0] >= 0) want[0] else c.fan
        if (fan != NONE && fan >= 0) fanTxt.int(fan)
        if (shape != GlassShape.PILL && shape != GlassShape.STRIP && w > 0f) {
            chipRect.set(w - pad - (24f * u + chip.width(chipText)), padY, w - pad, padY + 30f * u)
            region(ID_POWER, chipRect)
        }
    }

    override fun describe(): CharSequence = labelText + " " + temp + DEG + " " + chip

    override fun onTap(id: Int) {
        val c = s ?: return
        when (id) {
            ID_POWER -> {
                // lv2-car2: the full card's ON/OFF chip reads as its status, so it opens the climate panel (whose power
                // chip says it is a switch) rather than turning the climate off in one tap. The pill and strip stay switches.
                if (shape != GlassShape.PILL && shape != GlassShape.STRIP) { onTapCard(); return }
                if (isBusy(id)) return
                val next = if (c.on == YES) 0 else 1
                asking(ID_POWER)
                want[ID_POWER] = next
                act(id, CardAction(CardAction.CLIMATE_POWER, next)) { settled(ID_POWER, it) }
                rebuild()
            }
            0 -> {
                if (c.on != YES) {
                    if (isBusy(ID_POWER)) return
                    asking(ID_POWER)
                    want[ID_POWER] = 1
                    act(id, CardAction(CardAction.CLIMATE_POWER, 1), slot = ID_POWER) { settled(ID_POWER, it) }
                    rebuild()
                    return
                }
                val cur = if (want[0] >= 0) want[0] else c.fan
                asking(0)
                want[0] = if (cur >= FAN_MAX) 1 else (cur + 1).coerceAtLeast(1)
                // the display steps at once; the car gets the latest level, once per outcome
                actLatest(0) {
                    val level = want[0]
                    if (level >= 1) act(0, CardAction(CardAction.FAN_SET, level)) { settled(0, it) }
                }
                rebuild()
            }
            1 -> {
                val cur = if (want[1] >= 0) want[1] else c.seatHeatDriver.coerceAtLeast(0)
                val next = if (cur >= SEAT_MAX) 0 else cur + 1
                asking(1)
                want[1] = next
                actLatest(1) {
                    val level = want[1]
                    if (level >= 0) act(1, CardAction(CardAction.SEAT_HEAT, 0, level)) { settled(1, it) }
                }
                invalidate()
            }
            2 -> toggle(id, c.steering, CardAction.STEERING_HEAT, 0)
            3 -> toggle(id, c.defrostFront, CardAction.DEFROST, 0)
            4 -> toggle(id, c.defrostRear, CardAction.DEFROST, 1)
        }
    }

    /** lv2-car2: the car's reading behind key [id] now. */
    private fun reading(id: Int, c: CardClimate): Int = when (id) {
        0 -> c.fan
        1 -> c.seatHeatDriver
        2 -> c.steering
        3 -> c.defrostFront
        4 -> c.defrostRear
        ID_POWER -> c.on
        else -> NONE
    }

    /** lv2-car2: remembers the reading behind [id] before its ask (a hold already running keeps its own). */
    private fun asking(id: Int) {
        val c = s ?: return
        if (wantUntil[id] == 0L && want[id] < 0) wantFrom[id] = reading(id, c)
        wantUntil[id] = 0L
    }

    /** lv2-car2: an outcome for [id]: a confirmed ask keeps showing until the car's reading moves off what it was. */
    private fun settled(id: Int, outcome: CardOutcome) {
        if (outcome == CardOutcome.CONFIRMED && want[id] >= 0) wantUntil[id] = android.os.SystemClock.uptimeMillis() + HOLD_MS
        else { want[id] = -1; wantUntil[id] = 0L }
        rebuild()
    }

    /** lv2-car2: holds that are over (the reading moved, or the time ran out) let the reading show. */
    private fun expireHolds(c: CardClimate) {
        val now = android.os.SystemClock.uptimeMillis()
        for (id in want.indices) {
            if (wantUntil[id] == 0L) continue
            if (now >= wantUntil[id] || reading(id, c) != wantFrom[id]) { want[id] = -1; wantUntil[id] = 0L }
        }
    }

    private fun toggle(id: Int, state: Int, type: Int, side: Int) {
        if (isBusy(id)) return
        val cur = if (want[id] >= 0) want[id] == 1 else state == YES
        val next = if (cur) 0 else 1
        asking(id)
        want[id] = next
        val a = if (type == CardAction.DEFROST) CardAction(type, side, next) else CardAction(type, next)
        act(id, a) { settled(id, it) }
    }

    override fun onTapCard(): Boolean = open(CardAction(CardAction.OPEN_CORE, text = "climate"))

    override fun draw(c: Canvas) {
        val cs = s ?: CardClimate()
        val nowMs = SystemClock.uptimeMillis()
        // settings other than switching on need the car on; a car that is off shows them resting
        val live = cs.powered != NO || cs.on == YES
        when (shape) {
            GlassShape.PILL -> {
                drawFeedback(c, whole, t.radius * u, ID_POWER, nowMs)
                val on = if (want[ID_POWER] >= 0) want[ID_POWER] == 1 else cs.on == YES
                icon.color = if (on) t.accent else t.ink3
                CardIcons.fan.draw(c, pad, padY, 24f * u, icon)
                drawBig(c, pad, h - padY - faint.textSize * 1.4f, temp, DEG)
                faint.color = if (on) t.accent else t.ink3
                chip.draw(c, pad, h - padY, faint)
            }
            GlassShape.STRIP -> {
                drawLabel(c, false)
                drawBig(c, pad, h - padY, temp, DEG)
                drawButtons(c, cs, nowMs, live)
            }
            else -> {
                drawLabel(c, true)
                if (!chip.isEmpty) {
                    drawHeaderChip(c, chip, null, if (cs.on == YES || want[ID_POWER] == 1) Tone.ACCENT else Tone.MUTED)
                    drawFeedback(c, chipRect, 15f * u, ID_POWER, nowMs)
                }
                val rowBottom = st.bottom(iBig)
                val right = drawBig(c, pad, bigBaseline(st.top(iBig), bigSize * u), temp, DEG)
                val r = w - pad
                if (cabin.isNotEmpty() && r - cabinP.measureText(cabin) > right + 8f * u) {
                    c.drawText(cabin, r - cabinP.measureText(cabin), rowBottom - 35f * u, cabinP)
                }
                if (outside.isNotEmpty() && r - faint.measureText(outside) > right + 8f * u) {
                    c.drawText(outside, r - faint.measureText(outside), rowBottom - 11.2f * u, faint)
                }
                drawButtons(c, cs, nowMs, live)
            }
        }
    }

    private fun drawButtons(c: Canvas, cs: CardClimate, nowMs: Long, live: Boolean) {
        val fan = if (want[0] >= 0) want[0] else cs.fan
        val climateOn = if (want[ID_POWER] >= 0) want[ID_POWER] == 1 else cs.on == YES
        drawCbtn(c, btns[0], CardIcons.fan, climateOn && fan > 0, warm = false, id = 0, nowMs = nowMs, label = if (climateOn) fanTxt else null, enabled = live || !climateOn)
        val seat = if (want[1] >= 0) want[1] else cs.seatHeatDriver
        if (!btns[1].isEmpty) drawCbtn(c, btns[1], CardIcons.seatHeat, seat > 0, warm = true, id = 1, nowMs = nowMs, level = seat.coerceAtLeast(0), levels = 3, enabled = live)
        if (!btns[2].isEmpty) drawCbtn(c, btns[2], CardIcons.steer, on(2, cs.steering), warm = true, id = 2, nowMs = nowMs, enabled = live)
        if (!btns[3].isEmpty) drawCbtn(c, btns[3], CardIcons.defrostF, on(3, cs.defrostFront), warm = true, id = 3, nowMs = nowMs, enabled = live)
        if (!btns[4].isEmpty) drawCbtn(c, btns[4], CardIcons.defrostR, on(4, cs.defrostRear), warm = true, id = 4, nowMs = nowMs, enabled = live)
    }

    private fun on(id: Int, state: Int) = if (want[id] >= 0) want[id] == 1 else state == YES

    private companion object {
        const val ID_POWER = 5
        /** lv2-car2: how long a confirmed value outlasts a reading that hasn't caught up. */
        const val HOLD_MS = 8_000L
        const val FAN_MAX = 7
        const val SEAT_MAX = 2
    }
}

// ── Departure ────────────────────────────────────────────────────────────────────────────────

/** The next scheduled departure, and the cabin and battery readiness it was scheduled with. */
class DepartureFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.DEPART
    override val labelRes = R.string.glass_card_departure

    private var s: CardDepart? = null
    private val chip = CardTxt(16)
    private val time = CardTxt(6)
    private var day = ""
    private val cabin = CardTxt(16)
    private val warm = CardTxt(20)
    private var showWarm = false
    private var showCabin = false
    private val st = VStack()
    private var iBig = 0
    private var iChips = 0
    private val dayP = textPaint()
    private val r1 = RectF()
    private val r2 = RectF()
    private var bigSize = 58f

    override fun hasData(data: GlassDataSource) = data.card(CardKeys.DEPART) != null

    override fun layout() {
        st.reset()
        if (compact) {
            bigSize = min(if (shape == GlassShape.PILL) 38f else 44f, h / u * .36f)
            bigType(bigSize)
            type(dayP, SEMIBOLD, 15f); dayP.color = t.ink2
            type(text, SEMIBOLD, 15f)
        } else {
            st.add(14f * u, 8f * u, 1f)
            iBig = st.add(52.2f * u, 40f * u)
            st.add(16f * u, 8f * u, 1f)
            iChips = st.add(46f * u, 36f * u)
            st.solve(padY + headerH(true), h - padY * 2 - headerH(true))
            bigSize = (if (shape == GlassShape.LARGE) 72f else 58f) * min(1f, st.scale(iBig))
            bigType(bigSize)
            type(dayP, SEMIBOLD, 19f); dayP.color = t.ink2
            type(text, SEMIBOLD, 17f)
        }
        layoutChips()
    }

    private fun layoutChips() {
        val top: Float
        val bottom: Float
        if (shape == GlassShape.STRIP) {
            top = h / 2f - 20f * u; bottom = h / 2f + 20f * u
        } else if (shape == GlassShape.PILL) {
            r1.setEmpty(); r2.setEmpty(); return
        } else {
            top = st.top(iChips); bottom = st.bottom(iChips)
        }
        val w1 = (14f + 28f + 8f + 14f) * u + cabin.width(text)
        val w2 = (14f + 28f + 8f + 14f) * u + warm.width(text)
        if (shape == GlassShape.STRIP) {
            // right-aligned, as room allows
            var x = w - pad
            if (showWarm) { r2.set(x - w2, top, x, bottom); x -= w2 + 10f * u } else r2.setEmpty()
            if (showCabin) r1.set(x - w1, top, x, bottom) else r1.setEmpty()
            val minX = pad + time.width(big) + 12f * u + dayP.measureText(day) + 16f * u
            if (!r1.isEmpty && r1.left < minX) r1.setEmpty()
            if (!r2.isEmpty && r2.left < minX) r2.setEmpty()
            return
        }
        r1.set(pad, top, pad + w1, bottom)
        r2.set(r1.right + 10f * u, top, r1.right + 10f * u + w2, bottom)
        if (!showCabin) r2.offsetTo(pad, top)
        if (r2.right > w - pad) r2.setEmpty()
        if (r1.right > w - pad) r1.setEmpty()
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.DEPART)
        if (n == s && n != null) return false
        s = n
        val d = n ?: CardDepart()
        chip.set(str(if (d.scheduled) R.string.glass_card_scheduled else R.string.glass_card_not_scheduled).uppercase())
        time.clear()
        if (d.scheduled && d.minute != NONE) time.hhmm(d.minute) else time.add("––:––")
        day = if (!d.scheduled || d.minute == NONE) "" else str(if (d.tomorrow) R.string.glass_card_tomorrow else R.string.glass_card_today)
        showCabin = d.scheduled && d.cabinDeci != NONE
        cabin.set(if (showCabin) str(R.string.glass_card_cabin_short, degreesOfDeci(d.cabinDeci, env.fahrenheit)) else "") // lv2-units
        showWarm = d.scheduled && (d.batteryWarm || d.chargeScheduled)
        warm.set(when {
            !showWarm -> ""
            d.batteryWarm -> str(R.string.glass_card_battery_warm_short)
            d.chargeTargetPct != NONE -> str(R.string.glass_card_charged_to, d.chargeTargetPct)
            else -> str(R.string.glass_card_charged)
        })
        if (w > 0f) layoutChips()
        return true
    }

    override fun unitsChanged() { s = null } // lv2-units: the cabin's figure formats in bind

    override fun describe(): CharSequence = labelText + " " + time + " " + day

    override fun onTapCard(): Boolean = open(CardAction(CardAction.OPEN_CORE, text = "departure"))

    override fun draw(c: Canvas) {
        val scheduled = s?.scheduled == true
        when (shape) {
            GlassShape.PILL -> {
                icon.color = if (scheduled) t.accent else t.ink3
                CardIcons.clock.draw(c, pad, padY, 24f * u, icon)
                drawBig(c, pad, h - padY - dayP.textSize * 1.3f, time, null)
                if (day.isNotEmpty()) c.drawText(day, pad, h - padY, dayP)
            }
            GlassShape.STRIP -> {
                drawLabel(c, false)
                val r = drawBig(c, pad, h - padY, time, null)
                if (day.isNotEmpty()) c.drawText(day, r + 12f * u, h - padY - 4f * u, dayP)
                if (showCabin && !r1.isEmpty) drawCbtn(c, r1, CardIcons.thermo, true, warm = true, label = cabin)
                if (showWarm && !r2.isEmpty) drawCbtn(c, r2, CardIcons.bolt, true, warm = false, label = warm)
            }
            else -> {
                drawLabel(c, true)
                drawHeaderChip(c, chip, null, if (scheduled) Tone.ACCENT else Tone.MUTED)
                val rowBottom = st.bottom(iBig)
                val right = drawBig(c, pad, bigBaseline(st.top(iBig), bigSize * u), time, null)
                if (day.isNotEmpty()) c.drawText(day, right + 16f * u, rowBottom - 9.8f * u, dayP)
                if (showCabin && !r1.isEmpty) drawCbtn(c, r1, CardIcons.thermo, true, warm = true, label = cabin)
                if (showWarm && !r2.isEmpty) drawCbtn(c, r2, CardIcons.bolt, true, warm = false, label = warm)
            }
        }
    }
}
