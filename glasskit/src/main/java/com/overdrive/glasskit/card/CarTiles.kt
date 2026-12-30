package com.overdrive.glasskit.card

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import com.overdrive.app.overlay.glass.GlassStrings
import com.overdrive.glasskit.GlassDataSource
import com.overdrive.glasskit.GlassShape
import com.overdrive.glasskit.R
import com.overdrive.glasskit.car.CarControls
import com.overdrive.glasskit.car.CarSignals
import com.overdrive.glasskit.car.CarValueFormat
import kotlin.math.max
import kotlin.math.min

// ── Car value ────────────────────────────────────────────────────────────────────────────────

/**
 * A Car value tile: one car reading ([CarSignals], key [key]) with its name, in the owner's style ([CardTile.style]):
 * a large figure with its unit, a gauge or a bar through the reading's range (or the tile's own), an on/off light, or a
 * line of text; boxed, or round at a square span ([CardTile.circle]). The units are the car's unless the tile picked
 * its own ([CardTile.unit]); past the tile's warning bounds the figure takes the warning colour. A reading the car
 * hasn't given shows a dash beside its name, never an empty tile; while core is away the header says when the readings
 * are from, as every card's does. Nothing moves: it redraws only when what it shows changes.
 */
class ValueFace(ctx: Context, private val key: String) : CardFace(ctx) {
    private val signal = CarSignals.of(key)
    override val parts = GlassDataSource.VALUES or GlassDataSource.CAR
    override val labelRes = signal?.labelRes ?: R.string.glass_card_car_value

    private var raw: Any? = UNSET
    private var currency = ""
    private var shown = CarValueFormat.Shown(CarValueFormat.DASH, "", false, Float.NaN, 0.0, 1.0, null)
    private var style = CarValueFormat.STYLE_NUMBER
    private var round = false
    private var glyph: CardIcon? = null
    private val valueFit = Fit()
    private val unitFit = Fit()
    private val labelFit = Fit()
    private val track = RectF()
    private val arc = RectF()
    private val ring = RectF()
    /** A round tile's circle (the cell's centred square). */
    private val disc = RectF()
    private val valueP = textPaint()
    private val unitP = textPaint()
    private val nameP = textPaint()
    private val arcP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private var bigSize = 44f
    private var iconSize = 0f
    // the bar's fills, made with its track (never per frame)
    private var glowShader: android.graphics.Shader? = null
    private var warnShader: android.graphics.Shader? = null

    override fun hasData(data: GlassDataSource) = true

    override fun layout() {
        clearRegions()
        val s = signal
        val tile = cardStyle.tile
        style = if (s == null) CarValueFormat.STYLE_TEXT else CarValueFormat.styleOf(s, tile.style)
        round = tile.circle && cols == rows && com.overdrive.glasskit.car.CarTileSpans.roundSuits(style)
        tile.label?.trim()?.takeIf { it.isNotEmpty() }?.let { labelText = it.uppercase(GlassStrings.locale) }
        glyph = if (tile.iconHidden || s == null) null else iconOf(s)
        val one = shape == GlassShape.PILL || shape == GlassShape.STRIP
        val d = min(w, h)
        disc.set(w / 2f - d / 2f, h / 2f - d / 2f, w / 2f + d / 2f, h / 2f + d / 2f)
        bigSize = when {
            round -> if (cols <= 1) 22f else if (style == CarValueFormat.STYLE_GAUGE) 34f else if (style == CarValueFormat.STYLE_ONOFF) 26f else 40f
            shape == GlassShape.PILL && cols <= 1 -> 24f
            one -> 30f
            shape == GlassShape.SQUARE -> if (style == CarValueFormat.STYLE_GAUGE) 38f else 46f
            else -> if (style == CarValueFormat.STYLE_GAUGE) 46f else 54f
        }
        iconSize = if (round) (if (cols <= 1) 0f else 18f * u) else if (one) 18f * u else 20f * u
        type(nameP, BOLD, if ((shape == GlassShape.PILL && cols <= 1) || (round && cols <= 1)) 10f else 12f, 0.12f); nameP.color = t.ink3
        val th = 10f * u
        arcP.strokeWidth = (if (round && cols <= 1) 6f else 9f) * u
        when {
            round -> {
                track.setEmpty()
                if (style == CarValueFormat.STYLE_GAUGE) {
                    val inset = d * .12f
                    arc.set(disc.left + inset, disc.top + inset, disc.right - inset, disc.bottom - inset)
                } else arc.setEmpty()
            }
            one -> {
                track.set(pad, h - padY - th * .6f, w - pad, h - padY)
                arc.setEmpty()
            }
            else -> {
                val top = padY + headerH(false) + 10f * u
                if (style == CarValueFormat.STYLE_GAUGE) {
                    // the dial as large as the room under the name allows, centred
                    val room = min(w - pad * 2, (h - top - padY) * 1.6f)
                    val dd = min(room, h - top - padY + room * .1f).coerceAtLeast(20f * u)
                    val cx = w / 2f
                    arc.set(cx - dd / 2f, top, cx + dd / 2f, top + dd)
                    track.setEmpty()
                } else {
                    track.set(pad, h - padY - th, w - pad, h - padY)
                    arc.setEmpty()
                }
            }
        }
        val inset = arcP.strokeWidth / 2f
        if (arc.isEmpty) ring.setEmpty() else ring.set(arc.left + inset, arc.top + inset, arc.right - inset, arc.bottom - inset)
        if (track.isEmpty) { glowShader = null; warnShader = null } else {
            glowShader = partnerGlowShader(track.left, track.right)
            warnShader = android.graphics.LinearGradient(track.left, 0f, track.right, 0f, CardColor.alpha(t.warn, .7f), t.warn,
                android.graphics.Shader.TileMode.CLAMP)
        }
        reformat()
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val vals = data.card(CardKeys.VALUES) ?: CardValues.EMPTY
        val v = vals[key]
        val cur = vals.currency
        if (v == raw && cur == currency) return false
        raw = v
        currency = cur
        val before = shown
        reformat()
        // a reading that moved under what the tile shows (a speed's decimals) draws nothing new
        return !sameLook(before, shown)
    }

    private fun sameLook(a: CarValueFormat.Shown, b: CarValueFormat.Shown): Boolean {
        if (a.text != b.text || a.unit != b.unit || a.known != b.known || a.on != b.on || a.warn != b.warn) return false
        if (style != CarValueFormat.STYLE_BAR && style != CarValueFormat.STYLE_GAUGE) return true
        return quarter(a.fraction) == quarter(b.fraction)
    }

    /** A fraction to a quarter of a percent (below a pixel on a tile's bar or dial). */
    private fun quarter(f: Float): Int = if (f.isNaN()) -1 else Math.round(f * 400f)

    override fun unitsChanged() { raw = UNSET }

    private fun reformat() {
        val s = signal
        val tile = cardStyle.tile
        val value = if (raw === UNSET) null else raw
        shown = if (s == null) CarValueFormat.Shown(CarValueFormat.DASH, "", false, Float.NaN, 0.0, 1.0, null)
        else {
            val units = CarValueFormat.unitsFor(s, CarValueFormat.Units(env.miles, env.fahrenheit, env.units, currency), tile.unit)
            CarValueFormat.format(s, value, units, { str(it) }, tile.decimals, GlassStrings.decimalSeparator,
                CarValueFormat.Bounds(tile.min, tile.max, tile.warnBelow, tile.warnAbove))
        }
        val text = style == CarValueFormat.STYLE_TEXT
        type(valueP, if (text) SEMIBOLD else MEDIUM, if (text) min(bigSize, 24f) else bigSize, if (text) 0f else -0.02f)
        valueP.color = when {
            !shown.known -> t.ink3
            shown.warn -> t.warn
            cardStyle.accent -> t.accent
            else -> t.ink
        }
        type(unitP, SEMIBOLD, max(10f, (if (text) 18f else bigSize) * .38f), 0.02f); unitP.color = t.ink2
    }

    /** The figure's colour on a bar or dial: the warning's past its bounds, else the accent. */
    private fun fillColor(): Int = if (shown.warn) t.warn else t.accent

    override fun draw(c: Canvas) {
        when {
            round -> drawRound(c)
            shape == GlassShape.PILL || shape == GlassShape.STRIP -> drawRow(c)
            else -> drawCard(c)
        }
    }

    /** One row: the name at the start, the reading at the end (a pill one cell wide stacks them). */
    private fun drawRow(c: Canvas) {
        val narrow = shape == GlassShape.PILL && cols <= 1
        val bar = style == CarValueFormat.STYLE_BAR || style == CarValueFormat.STYLE_GAUGE
        if (narrow) {
            val cy = if (bar) h * .42f else h * .46f
            val room = w - pad * 2
            if (shown.known && shown.unit.isNotEmpty() && bigWidthOf() < room) {
                // the reading and its unit, centred
                drawValue(c, w / 2f - bigWidthOf() / 2f, valueP.baselineFor(cy), room)
            } else {
                val vt = valueFit.of(shown.text, valueP, room)
                c.drawText(vt, 0, vt.length, w / 2f - valueFit.width / 2f, valueP.baselineFor(cy), valueP)
            }
            val nm = labelFit.of(labelText, nameP, w - pad * 1.2f)
            c.drawText(nm, 0, nm.length, w / 2f - labelFit.width / 2f, nameP.baselineFor(h - padY - nameP.textSize * .3f), nameP)
            return
        }
        val cy = if (bar) (padY + track.top) / 2f else h / 2f
        var nameX = pad
        if (style == CarValueFormat.STYLE_ONOFF) {
            drawLight(c, pad + 7f * u, cy, 7f * u)
            nameX += 22f * u
        } else {
            val g = glyph
            if (g != null && cols >= 3) {
                icon.color = t.ink3
                g.drawCentered(c, pad + iconSize / 2f, cy, iconSize, icon)
                nameX += iconSize + 10f * u
            }
        }
        val valueW = bigWidthOf()
        val nameRoom = w - pad - nameX - valueW - 12f * u
        val nm = labelFit.of(labelText, nameP, max(0f, nameRoom))
        c.drawText(nm, 0, nm.length, nameX, nameP.baselineFor(cy), nameP)
        drawValue(c, w - pad - valueW, valueP.baselineFor(cy), w - pad - nameX - labelFit.width - 12f * u)
        if (bar) drawBar(c)
    }

    /** A card: the name on top (its glyph at the other end), the reading large, and its gauge or bar. */
    private fun drawCard(c: Canvas) {
        drawLabel(c, false)
        glyph?.let { g ->
            icon.color = t.ink3
            g.drawCentered(c, w - pad - iconSize / 2f, padY + headerH(false) / 2f, iconSize, icon)
        }
        val top = padY + headerH(false)
        when (style) {
            CarValueFormat.STYLE_GAUGE -> {
                drawGauge(c)
                val cy = arc.centerY() + arc.height() * .06f
                val vw = bigWidthOf()
                drawValue(c, w / 2f - vw / 2f, valueP.baselineFor(cy), w - pad * 2)
            }
            CarValueFormat.STYLE_ONOFF -> {
                // at the foot, as the other readings sit: the light centred on the word's capitals
                val base = h - padY - valueP.textSize * .08f
                val r = min(12f * u, (h - top - padY) * .18f)
                drawLight(c, pad + r, base - valueP.textSize * .36f, r)
                drawValue(c, pad + r * 2f + 14f * u, base, w - pad * 2 - r * 2f - 14f * u)
            }
            CarValueFormat.STYLE_BAR -> {
                val base = track.top - 14f * u
                drawValue(c, pad, base, w - pad * 2)
                drawBar(c)
            }
            CarValueFormat.STYLE_TEXT -> {
                val cy = (top + h - padY) / 2f + 6f * u
                drawValue(c, pad, valueP.baselineFor(cy), w - pad * 2)
            }
            else -> {
                val base = h - padY - valueP.textSize * .08f
                drawValue(c, pad, base, w - pad * 2)
            }
        }
    }

    /** A round tile: the figure (its dial or light) in the middle, the name under it, the glyph over it. */
    private fun drawRound(c: Canvas) {
        val d = disc.width()
        val cx = disc.centerX()
        val cy = disc.centerY()
        val small = cols <= 1
        when (style) {
            CarValueFormat.STYLE_GAUGE -> drawGauge(c)
            CarValueFormat.STYLE_ONOFF -> {
                val r = d * (if (small) .16f else .085f)
                drawLight(c, cx, cy - d * (if (small) .08f else .17f), r)
            }
        }
        val nameY = cy + d * (if (small) .26f else .25f)
        if (style != CarValueFormat.STYLE_ONOFF || !small) {
            val vy = if (style == CarValueFormat.STYLE_ONOFF) cy + d * .06f else cy
            val vw = bigWidthOf(d * .74f)
            drawValue(c, cx - vw / 2f, valueP.baselineFor(vy), d * .74f)
        }
        val nm = labelFit.of(labelText, nameP, d * (if (small) .78f else .62f))
        c.drawText(nm, 0, nm.length, cx - labelFit.width / 2f, nameP.baselineFor(nameY), nameP)
        val g = glyph
        if (g != null && iconSize > 0f && style != CarValueFormat.STYLE_ONOFF) {
            icon.color = t.ink3
            g.drawCentered(c, cx, cy - d * .27f, iconSize, icon)
        }
    }

    /** The width the reading and its unit take (fitted to [room], the tile's own by default). */
    private fun bigWidthOf(room: Float = w - pad * 2): Float {
        val vw = valueP.measureText(shown.text)
        return min(vw + unitWidth(), room)
    }

    /** A degree unit (°, °C, °F) rides high against the figure, as the bar's temperatures do; others follow a space. */
    private val raisedUnit: Boolean get() = shown.unit.startsWith("\u00B0")

    private fun unitGap() = if (raisedUnit) unitP.textSize * .06f else unitP.textSize * .2f

    private fun unitWidth() = if (shown.unit.isEmpty()) 0f else unitP.measureText(shown.unit) + unitGap()

    /** The reading at [x] on [baseline], its unit after it (a currency before it), within [room]. */
    private fun drawValue(c: Canvas, x: Float, baseline: Float, room: Float) {
        val unit = shown.unit
        val uw = unitWidth()
        val vt = valueFit.of(shown.text, valueP, max(0f, room - uw))
        if (shown.unitFirst && unit.isNotEmpty()) {
            val ut = unitFit.of(unit, unitP, uw)
            c.drawText(ut, 0, ut.length, x, baseline, unitP)
            c.drawText(vt, 0, vt.length, x + uw, baseline, valueP)
        } else {
            c.drawText(vt, 0, vt.length, x, baseline, valueP)
            if (unit.isNotEmpty() && shown.known) {
                val ut = unitFit.of(unit, unitP, uw)
                // a degree's top meets the figure's: both by their capitals (about .7 of the size)
                val ub = if (raisedUnit) baseline - (valueP.textSize - unitP.textSize) * .7f else baseline
                c.drawText(ut, 0, ut.length, x + valueFit.width + unitGap(), ub, unitP)
            }
        }
    }

    private fun drawBar(c: Canvas) {
        if (track.isEmpty) return
        val f = if (shown.fraction.isNaN()) 0f else shown.fraction
        drawTrack(c, track.left, track.top, track.right, track.bottom, f, null, if (shown.warn) warnShader else glowShader)
    }

    private fun drawGauge(c: Canvas) {
        if (ring.isEmpty) return
        arcP.shader = null
        arcP.color = t.ink4
        c.drawArc(ring, START, SWEEP, false, arcP)
        val f = if (shown.fraction.isNaN()) 0f else shown.fraction
        if (f > 0f) {
            arcP.color = fillColor()
            c.drawArc(ring, START, SWEEP * f, false, arcP)
        }
    }

    /** The on/off light: lit in the accent while yes, a ring while no, faint while unknown. */
    private fun drawLight(c: Canvas, cx: Float, cy: Float, r: Float) {
        val on = shown.on
        if (on == true) {
            if (!t.flat) { fill.color = CardColor.alpha(t.accent, .22f); c.drawCircle(cx, cy, r * 1.7f, fill) }
            fill.color = t.accent
            c.drawCircle(cx, cy, r, fill)
        } else {
            stroke.color = if (on == false) t.ink2 else t.ink4
            val sw = stroke.strokeWidth
            stroke.strokeWidth = max(1.5f * u, r * .22f)
            c.drawCircle(cx, cy, r - stroke.strokeWidth / 2f, stroke)
            stroke.strokeWidth = sw
        }
    }

    override fun describe(): CharSequence = labelText + " " + shown.text + (if (shown.known && shown.unit.isNotEmpty()) " " + shown.unit else "")

    companion object {
        /** A reading drawn for nothing yet: the first bind formats it. */
        private val UNSET = Any()
        private const val START = 150f
        private const val SWEEP = 240f

        /** A reading's glyph: its own where it has one, else its group's. */
        fun iconOf(s: CarSignals.Signal): CardIcon {
            val k = s.key
            return when {
                k == "locked" || k.startsWith("child_lock") -> CardIcons.lock
                k.startsWith("window") -> CardIcons.window
                k.startsWith("sunroof") || k.startsWith("sunshade") -> CardIcons.sunroof
                k == "boot" -> CardIcons.trunk
                k.startsWith("mirror") -> CardIcons.mirror
                k.startsWith("fan") -> CardIcons.fan
                k.startsWith("seat_heat") -> CardIcons.seatHeat
                k.startsWith("seat_vent") -> CardIcons.seatVent
                k.startsWith("steering") -> CardIcons.steer
                k == "defrost_front" -> CardIcons.defrostF
                k == "defrost_rear" -> CardIcons.defrostR
                k == "recirculation" -> CardIcons.recirc
                k == "sync" -> CardIcons.sync
                k == "climate_auto" -> CardIcons.auto
                k.startsWith("pm25") -> CardIcons.leaf
                k.startsWith("sentry") -> CardIcons.shield
                k.startsWith("bt_") -> CardIcons.bt
                k.startsWith("regen") -> CardIcons.regen
                k.startsWith("location") -> CardIcons.pin
                k.startsWith("hazard") -> CardIcons.warn
                k == "gear" || k == "power_state" -> CardIcons.car
                else -> when (s.group) {
                    CarSignals.Group.BATTERY -> CardIcons.bolt
                    CarSignals.Group.CHARGING -> CardIcons.plug
                    CarSignals.Group.DRIVING -> CardIcons.gauge
                    CarSignals.Group.CLIMATE, CarSignals.Group.OUTSIDE -> CardIcons.thermo
                    CarSignals.Group.SEATS -> CardIcons.seat
                    CarSignals.Group.BODY -> CardIcons.car
                    CarSignals.Group.LIGHTS -> CardIcons.beam
                    CarSignals.Group.TYRES -> CardIcons.gauge
                    CarSignals.Group.SAFETY -> CardIcons.shield
                    CarSignals.Group.ROAD -> CardIcons.road
                    CarSignals.Group.TRIP -> CardIcons.route
                    CarSignals.Group.SECURITY -> CardIcons.shield
                    CarSignals.Group.CONNECTIONS -> CardIcons.phone
                }
            }
        }
    }
}

// ── Car control ──────────────────────────────────────────────────────────────────────────────

/**
 * A Car control tile: one vehicle control ([CarControls], id [id]): its glyph, its name and the car's state of it (the
 * catalog's live reading), and a tap that runs it through core. While its command is out it shows what was asked with
 * the bar's pending ring, then the outcome's flash; a refusal says why in place ("Parked only", "Locked by a mode", "Not
 * on this car"). A risky direction (unlocking, opening, anything that moves, the horn) needs a hold, its ring filling
 * under the finger; the owner can make every press a hold ([CardTile.hold]). A step control (the temperature, the fan,
 * the charge limit) has − and + keys around its value. A control the car's core can't do shows faded and says so.
 */
class ControlFace(ctx: Context, private val id: String) : CardFace(ctx) {
    private val control = CarControls.of(id)
    private val signal = control?.state?.let { CarSignals.of(it) }
    override val parts = GlassDataSource.VALUES or GlassDataSource.CAR or GlassDataSource.CONTROLS
    override val labelRes = control?.labelRes ?: R.string.glass_card_car_control

    private var values: CardValues = CardValues.EMPTY
    private var caps: CardControls = CardControls()
    private var resting = false
    private var currency = ""

    // what was asked while its command is out, and after the car confirmed it until the reading shows it
    private var wantArg = Int.MIN_VALUE
    private var heldAt = 0L
    /** A stateless control's last asked state (its tile flips from it). */
    private var lastArg = Int.MIN_VALUE

    private var note = ""
    private var noteUntil = 0L
    private var stateText = ""
    private var on = false
    private val main = RectF()
    private val minus = RectF()
    private val plus = RectF()
    private val nameFit = Fit()
    private val stateFit = Fit()
    private val nameP = textPaint()
    private val stateP = textPaint()
    private val stepP = textPaint()
    private val capsP = textPaint()
    private val capsFit = Fit()
    private val glyph: CardIcon = iconOf(control?.icon)
    private var name = ""
    /** Drawn round ([CardTile.circle] at a square span): [main] is then the cell's centred square. */
    private var round = false
    private var keyRadius = 0f
    private var showGlyph = true

    override fun hasData(data: GlassDataSource) = true

    override fun layout() {
        clearRegions()
        round = cardStyle.tile.circle && cols == rows && com.overdrive.glasskit.car.CarTileSpans.roundSuits(control)
        showGlyph = !cardStyle.tile.iconHidden
        if (round) {
            val d = min(w, h)
            main.set(w / 2f - d / 2f, h / 2f - d / 2f, w / 2f + d / 2f, h / 2f + d / 2f)
            keyRadius = d / 2f
        } else {
            main.set(0f, 0f, w, h)
            keyRadius = cardRadius
        }
        val own = cardStyle.tile.label?.trim()?.takeIf { it.isNotEmpty() }
        name = own ?: str(labelRes)
        if (own != null) labelText = own.uppercase(GlassStrings.locale)
        val small = shape == GlassShape.PILL && cols <= 1
        type(nameP, SEMIBOLD, if (small) 13f else 16f); nameP.color = t.ink
        type(stateP, SEMIBOLD, if (small) 12f else 14f); stateP.color = t.ink3
        val one = shape == GlassShape.PILL || shape == GlassShape.STRIP
        if (one) type(stepP, SEMIBOLD, if (shape == GlassShape.PILL) 16f else 20f) else type(stepP, MEDIUM, 30f, -0.02f)
        // a step in one row names itself over its value, as the value tiles' names read
        type(capsP, BOLD, 10f, 0.12f); capsP.color = t.ink3
        if (control?.kind == CarControls.Kind.STEP) {
            val k = min(h - padY * 2, 56f * u).coerceAtLeast(28f * u)
            val top = h - padY - k
            minus.set(pad, top, pad + k, top + k)
            plus.set(w - pad - k, top, w - pad, top + k)
            if (shape == GlassShape.PILL || shape == GlassShape.STRIP) {
                minus.offsetTo(minus.left, (h - k) / 2f)
                plus.offsetTo(plus.left, (h - k) / 2f)
            }
            region(ID_MINUS, minus)
            region(ID_PLUS, plus)
        } else {
            region(ID_MAIN, main)
        }
        refresh()
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val v = data.card(CardKeys.VALUES) ?: CardValues.EMPTY
        val cp = data.card(CardKeys.CONTROLS) ?: CardControls()
        val rest = data.card(CardKeys.BODY)?.resting == true || data.driving()
        val key = control?.state
        val changed = cp != caps || rest != resting || (key != null && v[key] != values[key]) || v.currency != currency
        val wasText = stateText
        val wasOn = on
        val wasEnabled = enabled()
        val wasCaps = caps
        values = v; caps = cp; resting = rest; currency = v.currency
        if (!changed) return false
        refresh()
        // redrawn only when what it shows changed; seat bars can change count when caps change (2 to 3 levels)
        return stateText != wasText || on != wasOn || enabled() != wasEnabled || (wasCaps != caps && seatBars() != null)
    }

    // ── state ───────────────────────────────────────────────────────────────────────────

    /** The car's state now: a yes/no reading as 1 or 0, an option's index, a number as it is; null unknown. */
    private fun carState(): Double? {
        val c = control ?: return null
        val s = signal ?: return null
        val v = values[s.key] ?: return null
        return when (c.kind) {
            CarControls.Kind.TOGGLE, CarControls.Kind.TAP -> (v as? Boolean)?.let { if (it) 1.0 else 0.0 }
            CarControls.Kind.CYCLE -> {
                val word = s.option(v)?.value ?: return null
                val i = c.options.indexOfFirst { it.value == word }
                if (i >= 0) i.toDouble() else -1.0
            }
            CarControls.Kind.STEP -> (v as? Number)?.toDouble()
        }
    }

    /** What the tile shows: what was asked while out or just confirmed, else the car's state, else the last asked. */
    private fun shownState(): Double? {
        val c = control ?: return null
        if (wantArg != Int.MIN_VALUE && c.kind != CarControls.Kind.STEP && c.kind != CarControls.Kind.TAP) return wantArg.toDouble()
        carState()?.let { return it }
        return if (lastArg != Int.MIN_VALUE && c.kind != CarControls.Kind.STEP) lastArg.toDouble() else null
    }

    private fun refresh() {
        val c = control
        val now = SystemClock.uptimeMillis()
        // a confirmed ask is let go once the car reads it, or after a while (the car then has the word)
        val car = carState()
        if (heldAt > 0L && (car == wantArg.toDouble() || now - heldAt > HOLD_STATE_MS)) { wantArg = Int.MIN_VALUE; heldAt = 0L }
        if (noteUntil in 1..now) { note = ""; noteUntil = 0L }
        val st = shownState()
        on = when (c?.kind) {
            CarControls.Kind.TOGGLE, CarControls.Kind.TAP -> st == 1.0
            CarControls.Kind.CYCLE -> st != null && st > 0.0
            else -> false
        }
        stateText = when {
            c == null -> str(R.string.glass_card_not_on_car)
            note.isNotEmpty() -> note
            isBusy(ID_MAIN) || isBusy(ID_MINUS) || isBusy(ID_PLUS) -> str(R.string.glass_card_sending)
            else -> stateWord(c, st)
        }
        val v = view
        v?.removeCallbacks(tick)
        val due = min(if (heldAt > 0L) heldAt + HOLD_STATE_MS else Long.MAX_VALUE, if (noteUntil > 0L) noteUntil else Long.MAX_VALUE)
        if (due != Long.MAX_VALUE) v?.postDelayed(tick, (due - now).coerceAtLeast(16L))
        stateP.color = when {
            note.isNotEmpty() -> t.warn
            !enabled() -> CardColor.fade(t.ink3, .8f)
            on -> toneColor()
            else -> t.ink3
        }
    }

    private val tick = Runnable { refresh(); invalidate() }

    /** The state as the tile says it: the reading's word, the option's, the value with its unit; a dash unknown. */
    private fun stateWord(c: CarControls.Control, st: Double?): String {
        val s = signal
        return when (c.kind) {
            CarControls.Kind.TAP -> if (s != null && st != null) str(if (st == 1.0) s.yesRes else s.noRes) else ""
            CarControls.Kind.TOGGLE -> when {
                // a control the car reports no state of says nothing until it was used (never a dash)
                st == null -> if (s == null) "" else CarValueFormat.DASH
                s != null && s.type == CarSignals.Type.BOOL -> str(if (st == 1.0) s.yesRes else s.noRes)
                else -> str(if (st == 1.0) R.string.glass_card_on else R.string.glass_card_off)
            }
            CarControls.Kind.CYCLE -> {
                val i = st?.toInt() ?: -1
                when {
                    i >= 0 && i < c.options.size -> str(c.options[i].labelRes)
                    // a state outside the control's own choices (the car in Forced EV, say): the reading's word
                    s != null && values[s.key] != null -> s.option(values[s.key])?.let { str(it.labelRes) } ?: CarValueFormat.DASH
                    s == null -> ""
                    else -> CarValueFormat.DASH
                }
            }
            CarControls.Kind.STEP -> {
                if (s == null) return CarValueFormat.DASH
                val f = CarValueFormat.format(s, values[s.key], CarValueFormat.Units(env.miles, env.fahrenheit, env.units, currency),
                    { str(it) }, -1, GlassStrings.decimalSeparator)
                // a degree sits against its figure ("21.5°C"), other units after a space
                if (!f.known || f.unit.isEmpty()) f.text else if (f.unit.startsWith("\u00B0")) f.text + f.unit else f.text + " " + f.unit
            }
        }
    }

    private fun enabled(): Boolean {
        val c = control ?: return false
        if (!caps.available || id in caps.unsupported || id in caps.locked) return false
        return !(c.parkedOnly && resting)
    }

    private fun toneColor(): Int = when (control?.icon) {
        CarControls.Icon.BOOT, CarControls.Icon.WINDOW, CarControls.Icon.SUNROOF, CarControls.Icon.UNLOCK, CarControls.Icon.HAZARD -> t.warn
        else -> t.accent
    }

    // ── taps and holds ──────────────────────────────────────────────────────────────────

    /** The arg a press of region [region] sends now, or null when it can't send (a step whose value isn't known). */
    private fun argFor(region: Int): Int? {
        val c = control ?: return null
        // the owner's one-shot: a tap that only ever sends its one choice
        val once = cardStyle.tile.tap
        return when (c.kind) {
            CarControls.Kind.TAP -> 1
            CarControls.Kind.TOGGLE -> when (once) {
                "on" -> 1
                "off" -> 0
                else -> if (shownState() == 1.0) 0 else 1
            }
            CarControls.Kind.CYCLE -> {
                // seat-levels: only the choices this car has (a seat's third level where it has one)
                val n = caps.choices(c)
                val pick = once?.let { o -> c.options.indexOfFirst { it.value == o } } ?: -1
                if (pick >= 0) return if (pick < n) pick else null
                val i = shownState()?.toInt() ?: -1
                if (i < 0) 0 else (i + 1) % n
            }
            CarControls.Kind.STEP -> {
                val dir = if (region == ID_PLUS) 1 else -1
                if (c.relative) dir else {
                    val now = carState() ?: return null
                    val next = (Math.round(now / c.step) * c.step + dir * c.step).toInt()
                    if (next < c.min || next > c.max) null else next
                }
            }
        }
    }

    /** A press of [id] now asks for a hold: the control's risky direction, or every press when the owner chose so. */
    private fun wantsHold(id: Int): Boolean {
        val c = control ?: return false
        val arg = argFor(id) ?: return false
        return cardStyle.tile.hold || c.needsHold(arg)
    }

    // a refused press says why at once (no ring to fill first)
    override fun holdMs(id: Int): Long = if (enabled() && wantsHold(id)) HOLD_MS else 0L

    // the hold stays the tile's even while it can't send (driving, say): it says why, and Edit home doesn't open
    override fun takesLongPress(id: Int): Boolean = wantsHold(id)

    override fun onTap(id: Int) {
        if (holdMs(id) > 0L) {
            say(str(R.string.ct_hold_to_confirm), refused = false)
            return
        }
        press(id)
    }

    override fun onLongPress(id: Int): Boolean {
        if (!wantsHold(id)) return false
        press(id)
        return true
    }

    private fun press(region: Int) {
        val c = control ?: return
        when {
            !caps.available -> { say(str(if (caps.older) R.string.ct_needs_newer else R.string.glass_card_not_connected)); return }
            id in caps.unsupported -> { say(str(R.string.glass_card_not_on_car)); return }
            // a Launcher Mode locks it: said here, nothing sent
            id in caps.locked -> { say(str(R.string.ct_locked)); return }
            c.parkedOnly && resting -> { say(str(R.string.glass_card_parked_only)); return }
        }
        if (isBusy(region)) return
        val arg = argFor(region) ?: run {
            say(str(when {
                c.kind == CarControls.Kind.STEP && carState() != null -> R.string.ct_at_limit
                c.kind == CarControls.Kind.CYCLE -> R.string.glass_card_not_on_car // seat-levels: a one-shot choice it hasn't
                else -> R.string.ct_not_known
            }))
            return
        }
        note = ""; noteUntil = 0L
        wantArg = if (c.kind == CarControls.Kind.TOGGLE || c.kind == CarControls.Kind.CYCLE) arg else Int.MIN_VALUE
        heldAt = 0L
        val action = CardAction(CardAction.CONTROL, arg, text = id)
        act(region, action) { outcome ->
            when (outcome) {
                CardOutcome.CONFIRMED -> {
                    if (wantArg != Int.MIN_VALUE) heldAt = SystemClock.uptimeMillis()
                    if (signal == null && (c.kind == CarControls.Kind.TOGGLE || c.kind == CarControls.Kind.CYCLE)) lastArg = arg
                }
                CardOutcome.WAITING -> { wantArg = Int.MIN_VALUE; say(str(R.string.glass_card_waiting_core), refused = false); noticeOff() }
                CardOutcome.REQUESTED -> {}
                else -> { wantArg = Int.MIN_VALUE; say(noteOf(outcome, action.reply) { str(it) }, flash = false) }
            }
            refresh()
        }
        refresh()
        invalidate()
    }

    /** Says [text] on the state line for a moment ([flash]: with the refusal's flash on the tile). */
    private fun say(text: String, refused: Boolean = true, flash: Boolean = true) {
        note = text
        noteUntil = SystemClock.uptimeMillis() + NOTE_MS
        if (flash && refused) refuse(ID_MAIN)
        refresh()
        invalidate()
    }

    override fun animate(nowMs: Long): Boolean = super.animate(nowMs) || isBusy(ID_MAIN) || isBusy(ID_MINUS) || isBusy(ID_PLUS)

    override fun onHidden(hidden: Boolean) {
        if (hidden) view?.removeCallbacks(tick) else refresh()
    }

    // ── drawing ─────────────────────────────────────────────────────────────────────────

    override fun draw(c: Canvas) {
        val nowMs = SystemClock.uptimeMillis()
        val en = enabled()
        val tone = toneColor()
        val tinted = on && en
        if (tinted) {
            fill.color = CardColor.alpha(tone, if (t.light) .08f else .10f)
            c.drawRoundRect(main, keyRadius, keyRadius, fill)
        }
        val ink = if (!en) CardColor.fade(t.ink3, .8f) else if (tinted) tone else if (cardStyle.accent) t.accent else t.ink2
        nameP.color = if (!en) CardColor.fade(t.ink3, .9f) else t.ink
        if (control?.kind == CarControls.Kind.STEP) drawStep(c, nowMs, ink) else drawKey(c, nowMs, ink)
    }

    /** Seat heating/ventilation level bars: the shown level and how many bars this car has (2, or 3 with a third level). */
    private fun seatBars(): Pair<Int, Int>? {
        if (!cardStyle.tile.showLevels) return null
        val c = control ?: return null
        if (c.kind != CarControls.Kind.CYCLE || !id.startsWith("seat_")) return null
        val level = shownState()?.toInt() ?: -1
        if (level < 0) return null
        val maxBars = (caps.choices(c) - 1).coerceAtLeast(1)
        return Pair(level.coerceIn(0, maxBars), maxBars)
    }

    private fun drawSeatBars(c: Canvas, cx: Float, cy: Float, ink: Int, level: Int, maxBars: Int) {
        val barW = 10f * u
        val gap = 4f * u
        val barH = 6f * u
        var x = cx - (maxBars * barW + (maxBars - 1) * gap) / 2f
        for (i in 0 until maxBars) {
            fill.color = if (i < level) ink else CardColor.fade(t.ink3, .5f)
            c.drawRoundRect(x, cy - barH / 2f, x + barW, cy + barH / 2f, barH / 2f, barH / 2f, fill)
            x += barW + gap
        }
    }

    private fun drawKey(c: Canvas, nowMs: Long, ink: Int) {
        drawFeedback(c, main, keyRadius, ID_MAIN, nowMs)
        drawHold(c, main, keyRadius, ID_MAIN, nowMs)
        icon.color = ink
        when {
            round -> {
                // a round key: its glyph in the middle; a 2×2 one names itself and says its state under it, a 1×1 one
                // only says a note there (its light says the state)
                val d = main.width()
                val cx = main.centerX()
                val cy = main.centerY()
                val big = cols >= 2
                val s = d * (if (big) .26f else .34f)
                if (showGlyph) glyph.drawCentered(c, cx, cy - (if (big) d * .1f else 0f), s, icon)
                if (big) {
                    val nm = nameFit.of(name, nameP, d * .7f)
                    val ny = if (showGlyph) cy + d * .14f else cy - 4f * u
                    c.drawText(nm, 0, nm.length, cx - nameFit.width / 2f, nameP.baselineFor(ny), nameP)
                    if (stateText.isNotEmpty()) {
                        val st = stateFit.of(stateText, stateP, d * .62f)
                        c.drawText(st, 0, st.length, cx - stateFit.width / 2f, stateP.baselineFor(ny + nameP.textSize + 4f * u), stateP)
                    }
                } else if (note.isNotEmpty() || (!showGlyph && seatBars() == null)) {
                    val line = if (note.isNotEmpty()) note else name
                    val p = if (note.isNotEmpty()) stateP else nameP
                    val st = stateFit.of(line, p, d * .8f)
                    val y = if (showGlyph) cy + s * .5f + p.textSize else cy
                    c.drawText(st, 0, st.length, cx - stateFit.width / 2f, p.baselineFor(y), p)
                } else {
                    seatBars()?.let { (level, maxBars) -> drawSeatBars(c, cx, cy + s * .5f + 8f * u, ink, level, maxBars) }
                }
            }
            shape == GlassShape.PILL && cols <= 1 -> {
                // one cell: the glyph and the name (lit while on); a note takes the name's place for a moment
                val s = min(30f * u, min(w, h) * .4f)
                if (showGlyph) glyph.drawCentered(c, w / 2f, h * .42f, s, icon)
                if (note.isEmpty()) seatBars()?.let { (level, maxBars) -> drawSeatBars(c, w / 2f, h * .68f, ink, level, maxBars) }
                val line = if (note.isNotEmpty()) note else name
                val p = if (note.isNotEmpty()) stateP else nameP
                val st = stateFit.of(line, p, w - pad)
                val y = if (showGlyph) h - padY - p.textSize * .2f else h / 2f
                c.drawText(st, 0, st.length, w / 2f - stateFit.width / 2f, p.baselineFor(y), p)
            }
            shape == GlassShape.PILL || shape == GlassShape.STRIP -> {
                val s = min(30f * u, h * .5f)
                if (showGlyph) glyph.draw(c, pad, h / 2f - s / 2f, s, icon)
                val x = if (showGlyph) pad + s + 14f * u else pad
                val nm = nameFit.of(name, nameP, w - x - pad)
                if (stateText.isEmpty()) {
                    c.drawText(nm, 0, nm.length, x, nameP.baselineFor(h / 2f), nameP)
                } else {
                    c.drawText(nm, 0, nm.length, x, h / 2f - 3f * u, nameP)
                    val st = stateFit.of(stateText, stateP, w - x - pad)
                    c.drawText(st, 0, st.length, x, h / 2f + stateP.textSize + 1f * u, stateP)
                }
            }
            else -> {
                val s = min(40f * u, h * .34f)
                if (showGlyph) glyph.draw(c, pad, padY, s, icon)
                val nm = nameFit.of(name, nameP, w - pad * 2)
                val base = h - padY - stateP.textSize - 6f * u
                c.drawText(nm, 0, nm.length, pad, base, nameP)
                val st = stateFit.of(stateText, stateP, w - pad * 2)
                c.drawText(st, 0, st.length, pad, h - padY, stateP)
            }
        }
    }

    private fun drawStep(c: Canvas, nowMs: Long, ink: Int) {
        val en = enabled()
        drawKeyGlass(c, minus, ID_MINUS, CardIcons.minus, en, ink, nowMs)
        drawKeyGlass(c, plus, ID_PLUS, CardIcons.plus, en, ink, nowMs)
        val l = minus.right + 10f * u
        val r = plus.left - 10f * u
        val row = shape == GlassShape.PILL || shape == GlassShape.STRIP
        if (!row) drawLabel(c, false)
        stepP.color = if (note.isNotEmpty()) t.warn else if (en) t.ink else CardColor.fade(t.ink3, .8f)
        val st = stateFit.of(stateText, stepP, max(0f, r - l))
        var cy = minus.centerY()
        if (row) {
            // its name over the value, between the keys
            val nm = capsFit.of(labelText, capsP, max(0f, r - l))
            val gap = 3f * u
            val total = capsP.textSize + gap + stepP.textSize
            val top = minus.centerY() - total / 2f
            c.drawText(nm, 0, nm.length, (l + r) / 2f - capsFit.width / 2f, capsP.baselineFor(top + capsP.textSize / 2f), capsP)
            cy = top + capsP.textSize + gap + stepP.textSize / 2f
        }
        c.drawText(st, 0, st.length, (l + r) / 2f - stateFit.width / 2f, stepP.baselineFor(cy), stepP)
    }

    private fun drawKeyGlass(c: Canvas, r: RectF, rid: Int, ic: CardIcon, en: Boolean, ink: Int, nowMs: Long) {
        val rad = r.height() / 2f
        fill.color = if (en) t.fillTog else t.fillCtl
        c.drawRoundRect(r, rad, rad, fill)
        stroke.color = t.etch
        c.drawRoundRect(r.left + .5f, r.top + .5f, r.right - .5f, r.bottom - .5f, rad, rad, stroke)
        drawFeedback(c, r, rad, rid, nowMs)
        drawHold(c, r, rad, rid, nowMs)
        icon.color = ink
        ic.drawCentered(c, r.centerX(), r.centerY(), min(24f * u, r.height() * .44f), icon)
    }

    /** A hold's ring, filling round [r] while the finger stays down on [rid]. */
    private fun drawHold(c: Canvas, r: RectF, radius: Float, rid: Int, nowMs: Long) {
        val p = holdProgress(rid, nowMs)
        if (p <= 0f) return
        fill.color = CardColor.alpha(toneColor(), .10f + .14f * p)
        val inset = (1f - p) * min(r.width(), r.height()) * .5f
        c.drawRoundRect(r.left + inset, r.top + inset, r.right - inset, r.bottom - inset, radius, radius, fill)
        stroke.color = CardColor.alpha(toneColor(), .35f + .5f * p)
        val sw = stroke.strokeWidth
        stroke.strokeWidth = 2.5f * u
        c.drawRoundRect(r.left + u, r.top + u, r.right - u, r.bottom - u, radius, radius, stroke)
        stroke.strokeWidth = sw
    }

    override fun describe(): CharSequence = labelText + " " + stateText

    companion object {
        const val ID_MAIN = 0
        const val ID_MINUS = 1
        const val ID_PLUS = 2
        /** A hold that confirms: long enough not to be a tap, short enough not to wait. */
        const val HOLD_MS = 650L
        private const val NOTE_MS = 3_000L
        /** After the car confirmed, how long the tile shows what was asked while the next reading is awaited. */
        private const val HOLD_STATE_MS = 6_000L

        /**
         * What a refused control's tile says for [outcome]: the car's own words ([reply]: one line, at most 64
         * characters, no links) when it gave some, else the tile's for that outcome ([words] reads a string resource).
         */
        fun noteOf(outcome: CardOutcome, reply: String?, words: (Int) -> String): String {
            val own = reply?.replace(Regex("\\p{Cc}"), " ")?.trim()
            if (!own.isNullOrEmpty() && own.length <= 64 && !own.contains("://")) return own
            return words(when (outcome) {
                CardOutcome.BLOCKED -> R.string.glass_card_parked_only
                CardOutcome.LOCKED -> R.string.ct_locked
                CardOutcome.UNSUPPORTED -> R.string.glass_card_not_on_car
                CardOutcome.UNAVAILABLE -> R.string.glass_card_not_connected
                else -> R.string.glass_card_not_confirmed
            })
        }

        /** A control's glyph. */
        fun iconOf(i: CarControls.Icon?): CardIcon = when (i) {
            CarControls.Icon.LOCK, CarControls.Icon.CHILD_LOCK -> CardIcons.lock
            CarControls.Icon.UNLOCK -> CardIcons.unlock
            CarControls.Icon.WINDOW -> CardIcons.window
            CarControls.Icon.SUNROOF -> CardIcons.sunroof
            CarControls.Icon.BOOT -> CardIcons.trunk
            CarControls.Icon.MIRROR -> CardIcons.mirror
            CarControls.Icon.FLASH, CarControls.Icon.LIGHT -> CardIcons.beam
            CarControls.Icon.FIND -> CardIcons.locate
            CarControls.Icon.HAZARD -> CardIcons.warn
            CarControls.Icon.AMBIENT -> CardIcons.spark
            CarControls.Icon.POWER -> CardIcons.power
            CarControls.Icon.TEMP -> CardIcons.thermo
            CarControls.Icon.FAN -> CardIcons.fan
            CarControls.Icon.AUTO -> CardIcons.auto
            CarControls.Icon.SYNC -> CardIcons.sync
            CarControls.Icon.RECIRC -> CardIcons.recirc
            CarControls.Icon.DEFROST_FRONT -> CardIcons.defrostF
            CarControls.Icon.DEFROST_REAR -> CardIcons.defrostR
            CarControls.Icon.PURIFY -> CardIcons.leaf
            CarControls.Icon.SNOW -> CardIcons.snow
            CarControls.Icon.STEERING -> CardIcons.steer
            CarControls.Icon.SEAT_HEAT -> CardIcons.seatHeat
            CarControls.Icon.SEAT_VENT -> CardIcons.seatVent
            CarControls.Icon.DRIVE -> CardIcons.gauge
            CarControls.Icon.REGEN -> CardIcons.regen
            CarControls.Icon.PLUG -> CardIcons.plug
            CarControls.Icon.BOLT -> CardIcons.bolt
            CarControls.Icon.CLOCK -> CardIcons.clock
            CarControls.Icon.PHONE -> CardIcons.phone
            CarControls.Icon.SENTRY -> CardIcons.shield
            null -> CardIcons.car
        }
    }
}
