package com.overdrive.glasskit.card

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import androidx.annotation.StringRes
import com.overdrive.app.overlay.glass.GlassEnv
import com.overdrive.app.overlay.glass.GlassFonts
import com.overdrive.app.overlay.glass.GlassStrings
import com.overdrive.glasskit.GlassDataSource
import com.overdrive.glasskit.GlassShape
import com.overdrive.glasskit.R
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Chip tones (`.chip`, `.chip.warn`, `.chip.red`). */
enum class Tone { ACCENT, WARN, RED, MUTED }

/**
 * One card kind's drawing. A face lays out in [layout] (size, span, theme or locale change), binds its state in
 * [bind] (returning true to redraw) and draws from what it cached in [draw], allocating nothing there. Sizes are
 * design px (the mocks' px) times [u]; the face picks its arrangement from the span's [shape] and fills the rest of
 * the room continuously ([VStack]).
 *
 * Interactive parts register tap regions while laying out ([region]); a tap calls [onTap], which usually asks the
 * host for an action through [act]. While the action is out its control shows as pending, and a refusal flashes it.
 */
abstract class CardFace(protected val ctx: Context) {
    protected var t: GlassCardTokens = GlassCardTokens.NIGHT
    protected var w = 0f
    protected var h = 0f
    /** Device px per design px. */
    protected var u = 1f
    protected var shape = GlassShape.CARD
    protected var cols = 3
    protected var rows = 2
    protected lateinit var env: GlassEnv
    internal var view: GlassCardView? = null
    /** The owner's style for this card ([CardStyle]); a face reads the options its kind lists. */
    protected var cardStyle = CardStyle.DEFAULT
    /** No glass behind the card: its content is on the wallpaper, in [CardBare]'s inks, with a halo under it. */
    protected var bare = false
    /**
     * The card glass's corner radius in px. The glass keeps the host's unit while a big card's contents grow ([u],
     * [CardScale]): whatever follows the glass's own corners (a press over the whole card, a sky clipped to it) uses this.
     */
    protected var cardRadius = 0f

    /** The [GlassDataSource] parts this face reads. */
    abstract val parts: Int

    /** The header label's string. */
    @get:StringRes
    abstract val labelRes: Int

    /** The card's data is the host's own (its media session, call log, apps): a missing core doesn't make it stale. */
    open val ownData: Boolean get() = false

    /**
     * The face shows the car's readings now (a charge, a lock, a temperature): while core is away and they are old, the
     * header says when they are from, after the card's name ([GlassEnv.readingsCaption]). The host's own data, keys and
     * lists (shortcuts, seats, places) and what carries its own time (a finished trip, the forecast) say no.
     */
    open val carReadings: Boolean get() = !ownData

    protected var labelText = ""

    protected val label = textPaint()
    protected val chipText = textPaint()
    protected val chipFill = Paint(Paint.ANTI_ALIAS_FLAG)
    protected val chipRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    protected val big = textPaint()
    protected val unit = textPaint()
    protected val text = textPaint()
    protected val faint = textPaint()
    protected val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    protected val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    protected val icon = iconPaint()
    protected val dot = GlowDot()

    protected val pad get() = (if (compact) 18f else 28f) * u
    protected val padY get() = (if (compact) 16f else 26f) * u
    /** A one-row shape (pill or strip): smaller padding, no header row. */
    protected val compact get() = shape == GlassShape.PILL || shape == GlassShape.STRIP

    /**
     * Lays the face out for a [w]×[h] px card of [cols]×[rows] cells at [u] px per design px (the host's unit times the
     * card's [CardScale]); [radius] is the glass's corner radius in px (the host's unit's: [cardRadius]).
     */
    fun configure(view: GlassCardView, w: Float, h: Float, cols: Int, rows: Int, tokens: GlassCardTokens, u: Float, env: GlassEnv,
                  cardStyle: CardStyle = CardStyle.DEFAULT, bare: Boolean = false, radius: Float = tokens.radius * u) {
        this.view = view
        this.w = w; this.h = h; this.cols = cols; this.rows = rows; this.t = tokens; this.u = u; this.env = env
        this.cardStyle = cardStyle; this.bare = bare
        cardRadius = radius
        shape = shapeOf(cols, rows)
        labelText = str(labelRes).uppercase()
        type(label, BOLD, 13f, 0.16f); label.color = t.ink3
        type(chipText, BOLD, 14f, 0.08f)
        chipRing.strokeWidth = max(1f, u)
        stroke.strokeWidth = max(1f, u)
        dot.set(t.accent, t.glow, 3f * u, if (t.flat) 0f else 10f * u)
        captionKey = "" // the header's words again, in the language and look laid out now
        regionCount = 0
        if (w > 0f && h > 0f) layout()
    }

    /** The card's env, from the card's making on: a sample may come before the first [configure]. */
    internal fun attachEnv(env: GlassEnv) { this.env = env }

    protected abstract fun layout()

    /** Reads this face's state from [data] for the [parts] that changed; true to redraw. */
    abstract fun bind(data: GlassDataSource, parts: Int): Boolean

    /** A live sample (see [com.overdrive.glasskit.GlassDataListener.onSample]); true to redraw. */
    open fun sample(uptimeMs: Long, kmh: Float, kw: Float): Boolean = false

    abstract fun draw(c: Canvas)

    /** Whether [data] has the state this face shows; without it the card shows its empty face. */
    abstract fun hasData(data: GlassDataSource): Boolean

    /** A frame while something moves; true while it still needs frames. */
    open fun animate(nowMs: Long): Boolean = pendingId >= 0 || flashUntil > nowMs ||
        (pressedId >= 0 && holdMs(pressedId) > 0L)

    /** A short description for accessibility, from the bound state. */
    open fun describe(): CharSequence = labelText

    /** The card went out of sight (true) or came back; a face with a clock stops it while hidden. */
    open fun onHidden(hidden: Boolean) {}

    /**
     * The car's readings came live or stopped coming ([GlassEnv.carLive]): a face whose words say "live" or "now" lays
     * them again; true to redraw.
     */
    open fun carLiveChanged(): Boolean = false

    /**
     * lv2-weather: a face with its own slow loop (the weather sky) asks for a frame this many ms after each one it
     * draws; 0 (the default) when nothing of its own moves now. The card schedules those frames itself, off the shared
     * ticker, only while it is attached, in sight and not stale.
     */
    open fun frameIntervalMs(): Long = 0L

    /** lv2-weather: the face paints over the whole glass (the weather sky): the card draws the glass's edge again on top. */
    open val coversGlass: Boolean get() = false

    /**
     * lv2-units: the env's units changed (km or miles, °C or °F). A face that formats its figures only in [bind]
     * forgets its state here, so the rebind that follows formats them again; one that formats in [layout] needs nothing.
     */
    open fun unitsChanged() {}

    // ── taps ─────────────────────────────────────────────────────────────────

    private val regions = Array(MAX_REGIONS) { RectF() }
    private val regionIds = IntArray(MAX_REGIONS)
    private var regionCount = 0
    /** The control under the finger, or -1. */
    var pressedId = -1
        internal set

    /** When the finger went down on [pressedId] (uptime ms): a hold's ring fills from it ([holdMs]). */
    var pressedAt = 0L
        internal set

    /**
     * Car controls: control [id] confirms with a hold of this many ms instead of a tap (0: a tap): the card fires
     * [onLongPress] once held that long, and frames run meanwhile so its ring can fill ([holdProgress]).
     */
    open fun holdMs(id: Int): Long = 0L

    /** How far a hold on [id] has come now (0..1), 0 while it isn't held. */
    protected fun holdProgress(id: Int, nowMs: Long): Float {
        if (pressedId != id) return 0f
        val ms = holdMs(id)
        if (ms <= 0L || pressedAt <= 0L) return 0f
        return ((nowMs - pressedAt).toFloat() / ms).coerceIn(0f, 1f)
    }

    /** Registers a tap target with [id] (≥ 0), in view px; call from [layout]. */
    protected fun region(id: Int, r: RectF) = region(id, r.left, r.top, r.right, r.bottom)

    protected fun region(id: Int, l: Float, t: Float, r: Float, b: Float) {
        if (regionCount >= MAX_REGIONS || r <= l || b <= t) return
        // a little slop around small controls, as fingers on a moving car are imprecise
        val slop = 6f * u
        regions[regionCount].set(l - slop, t - slop, r + slop, b + slop)
        regionIds[regionCount++] = id
    }

    protected fun clearRegions() { regionCount = 0 }

    /**
     * audiosrc: moves tap target [id] to the box given (added when it isn't there yet), for a control whose size follows
     * its data (a chip whose text changes), between layouts.
     */
    protected fun moveRegion(id: Int, l: Float, t: Float, r: Float, b: Float) {
        for (i in 0 until regionCount) {
            if (regionIds[i] != id) continue
            if (r <= l || b <= t) { regions[i].setEmpty(); return }
            val slop = 6f * u
            regions[i].set(l - slop, t - slop, r + slop, b + slop)
            return
        }
        region(id, l, t, r, b)
    }

    internal fun hit(x: Float, y: Float): Int {
        for (i in 0 until regionCount) if (regions[i].contains(x, y)) return regionIds[i]
        return -1
    }

    internal val interactive get() = regionCount > 0

    /** A tap on control [id]. */
    open fun onTap(id: Int) {}

    /** A tap on the card outside its controls: open what it is about; false when there is nothing to open. */
    open fun onTapCard(): Boolean = false

    /**
     * lv2-fixmisc: a long press on control [id]; true when the face took it (the Shortcuts card edits a key), false
     * to let the card's own long press go on (the home's edit mode).
     */
    open fun onLongPress(id: Int): Boolean = false

    /** lv2-fixmisc: control [id] takes its own long press: the card keeps the gesture from the home's edit mode. */
    open fun takesLongPress(id: Int): Boolean = false

    // ── actions ──────────────────────────────────────────────────────────────

    protected var pendingId = -1
        private set
    private var pendingAt = 0L
    protected var flashId = -1
        private set
    private var flashUntil = 0L
    protected var flashGood = false
        private set

    // a control's action that is still out, per slot: a repeated tap waits for its outcome instead of racing it
    private val busy = BooleanArray(SLOTS)
    private val busyAt = LongArray(SLOTS)
    private val queued = arrayOfNulls<() -> Unit>(SLOTS)

    /** True while slot [slot]'s last action has no outcome yet (bounded, should an outcome never come). */
    protected fun isBusy(slot: Int): Boolean =
        slot in 0 until SLOTS && busy[slot] && SystemClock.uptimeMillis() - busyAt[slot] < BUSY_MAX_MS

    /**
     * For a control whose taps move a target (a level, a limit): [send] runs now, or, while the slot's action is out,
     * once that has its outcome, and then only the latest tap's; it reads the target when it runs. Rapid taps neither
     * race one another into core's busy gate nor undo each other.
     */
    protected fun actLatest(slot: Int, send: () -> Unit) {
        if (isBusy(slot)) { queued[slot] = send; return }
        send()
    }

    /**
     * Asks the host for [action] on behalf of control [id]: the control shows pending until the outcome, then
     * flashes a refusal. [onOutcome] hears the outcome on the main thread (an optimistic value is dropped there).
     */
    protected fun act(id: Int, action: CardAction, slot: Int = id, onOutcome: ((CardOutcome) -> Unit)? = null) {
        val v = view ?: return
        // nothing goes to a car whose readings aren't live: refused here, in place, and never sent later
        if (action.toCar && !env.carLive) {
            waiting(id)
            onOutcome?.invoke(CardOutcome.WAITING)
            return
        }
        val actions = v.actions
        if (actions == null) {
            flash(id, good = false)
            onOutcome?.invoke(CardOutcome.UNAVAILABLE)
            return
        }
        pendingId = id
        pendingAt = SystemClock.uptimeMillis()
        val tracked = slot in 0 until SLOTS
        if (tracked) { busy[slot] = true; busyAt[slot] = pendingAt }
        v.frames()
        actions.act(action) { outcome ->
            if (outcome == CardOutcome.REQUESTED) return@act
            if (tracked) {
                busy[slot] = false
                val next = queued[slot]
                queued[slot] = null
                // a later tap waited for this: it goes out now and this outcome is superseded (no flash, no reset)
                if (next != null) { next(); return@act }
            }
            if (pendingId == id) pendingId = -1
            when (outcome) {
                CardOutcome.CONFIRMED -> flash(id, good = true)
                CardOutcome.WAITING -> waiting(id)
                else -> flash(id, good = false)
            }
            onOutcome?.invoke(outcome)
            v.invalidate()
        }
        v.invalidate()
    }

    /** Asks for [action] with no control to mark (opening an app). */
    protected fun open(action: CardAction): Boolean {
        val actions = view?.actions ?: return false
        actions.act(action) {}
        return true
    }

    /** Flashes control [id] as refused without asking the host (it is resting: the car is moving, say). */
    protected fun refuse(id: Int) {
        flash(id, good = false)
        invalidate()
    }

    private fun flash(id: Int, good: Boolean) {
        flashId = id
        flashGood = good
        flashWait = false
        flashUntil = SystemClock.uptimeMillis() + if (good) FLASH_GOOD_MS else FLASH_BAD_MS
        view?.frames()
    }

    /**
     * Says in place, gently, that control [id]'s action was not sent because the car's readings aren't live: a soft
     * neutral flash on the control (not a refusal's red) and, after the card's name, "Waiting for OverDrive…" for a
     * moment ([drawCaption]). A face with a word line of its own for the control says it there as well.
     */
    protected fun waiting(id: Int) {
        val now = SystemClock.uptimeMillis()
        flashId = id
        flashGood = false
        flashWait = true
        flashUntil = now + FLASH_BAD_MS
        noticeUntil = now + NOTICE_MS
        val v = view ?: return
        v.removeCallbacks(noticeOver)
        v.postDelayed(noticeOver, NOTICE_MS)
        v.frames()
        v.invalidate()
    }

    /** "Waiting for OverDrive…" shows after the card's name now (a refused tap, [waiting]). */
    protected val noticing: Boolean get() = noticeUntil > SystemClock.uptimeMillis()

    /** The control said it on its own line: the header keeps its caption (the flash stays). */
    protected fun noticeOff() {
        noticeUntil = 0L
        invalidate()
    }

    private var flashWait = false
    private var noticeUntil = 0L
    private val noticeOver = Runnable { invalidate() }

    /** How strongly control [id] shows its pending ring now (0..1), allocation-free. */
    protected fun pendingAlpha(id: Int, nowMs: Long): Float {
        if (pendingId != id) return 0f
        if (env.reduceMotion) return 0.8f
        val t = ((nowMs - pendingAt) % PULSE_MS) / PULSE_MS.toFloat()
        return 0.45f + 0.4f * (0.5f + 0.5f * sin(t * Math.PI.toFloat() * 2f))
    }

    /** How strongly control [id] flashes its outcome now (0..1). */
    protected fun flashAlpha(id: Int, nowMs: Long): Float {
        if (flashId != id || nowMs >= flashUntil) return 0f
        val total = if (flashGood) FLASH_GOOD_MS else FLASH_BAD_MS
        return ((flashUntil - nowMs).toFloat() / total).coerceIn(0f, 1f)
    }

    // ── type ─────────────────────────────────────────────────────────────────

    /** Sets [p]'s face, size ([sizeDesign] design px) and tracking ([tracking] em). */
    protected fun type(p: Paint, weight: Int, sizeDesign: Float, tracking: Float = 0f) {
        p.typeface = face(weight)
        p.textSize = sizeDesign * u
        p.letterSpacing = tracking
        if (p.fontFeatureSettings != FEATURES) p.fontFeatureSettings = FEATURES
    }

    /**
     * The look's face at [weight]: 500, 600 or 700, and [LIGHT] where the host's faces have a fourth (the launcher's
     * light face, for the Clock's Light; without one it is the 500).
     */
    protected fun face(weight: Int): Typeface {
        val f = t.faces
        if (f != null && f.size >= 3) return when {
            weight >= BOLD -> f[2]
            weight >= SEMIBOLD -> f[1]
            weight >= MEDIUM || f.size < 4 -> f[0]
            else -> f[3]
        }
        return GlassFonts.get(ctx, weight)
    }

    // ── shared drawing ───────────────────────────────────────────────────────

    /** Header height: the chip row is 30 tall, a bare label 18. */
    protected fun headerH(withChip: Boolean) = (if (withChip) 30f else 18f) * u

    private val nameX get() = pad + if (t.flat) 0f else 14f * u
    /** Where the card's name ends on the header row ([drawLabel]). */
    protected val nameEnd get() = nameX + label.measureText(labelText)

    /**
     * The dotted label at the top-left (`.label .dot`). For a moment after a refused tap its words wait for [drawCaption],
     * which says there that the tap waits for OverDrive (the name comes back after).
     */
    protected fun drawLabel(c: Canvas, withChip: Boolean) {
        val cy = padY + headerH(withChip) / 2f
        if (!t.flat) dot.draw(c, pad + 3f * u, cy)
        val x = nameX
        labelX = x
        headerCy = cy
        labelEnd = nameEnd
        labelDeferred = noticing
        if (!labelDeferred) c.drawText(labelText, x, label.baselineFor(cy), label)
    }

    /** A right-aligned faint note on the header row ("TODAY 18:05"). */
    protected fun drawNote(c: Canvas, note: CardTxt, withChip: Boolean, p: Paint = faint) {
        val cy = padY + headerH(withChip) / 2f
        val l = w - pad - note.width(p)
        note.draw(c, l, p.baselineFor(cy), p)
        if (!note.isEmpty) headerRight = if (headerRight.isNaN()) l else min(headerRight, l)
    }

    /** A chip ending at [right] with its top at [top]; returns its width. */
    protected fun drawChip(c: Canvas, right: Float, top: Float, txt: CardTxt, ic: CardIcon?, tone: Tone, height: Float = 30f,
                           trail: CardIcon? = null): Float {
        val hgt = height * u
        val iconS = min(20f * u, hgt * .66f)
        val cw = chipWidth(txt, ic, height, trail)
        val l = right - cw
        // a chip on the header row ends the room the caption after the name has ([drawCaption])
        if (top < padY + headerH(true) && top + hgt > padY) headerRight = if (headerRight.isNaN()) l else min(headerRight, l)
        val color = toneColor(tone)
        chipFill.color = when (tone) {
            Tone.ACCENT -> t.chipFill
            Tone.MUTED -> t.fillCtl
            else -> CardColor.alpha(color, .10f)
        }
        chipRing.color = when (tone) {
            Tone.ACCENT -> t.chipRing
            Tone.MUTED -> t.etch
            else -> CardColor.alpha(color, .25f)
        }
        c.drawRoundRect(l, top, right, top + hgt, hgt / 2f, hgt / 2f, chipFill)
        val i = chipRing.strokeWidth / 2f
        c.drawRoundRect(l + i, top + i, right - i, top + hgt - i, hgt / 2f, hgt / 2f, chipRing)
        var x = l + if (txt.isEmpty && ic != null) (cw - iconS) / 2f else 12f * u
        if (ic != null) {
            icon.color = color
            ic.draw(c, x, top + (hgt - iconS) / 2f, iconS, icon)
            x += iconS + 6f * u
        }
        chipText.color = color
        txt.draw(c, x, chipText.baselineFor(top + hgt / 2f), chipText)
        // audiosrc: a trailing glyph (the source chip's chevron: it opens a choice)
        if (trail != null) {
            val ts = iconS * .72f
            icon.color = color
            trail.draw(c, right - 10f * u - ts, top + (hgt - ts) / 2f, ts, icon, 2.2f)
        }
        return cw
    }

    /** The width [drawChip] takes for [txt] with [ic] and [trail]; without words, a round chip of [ic] alone. */
    protected fun chipWidth(txt: CardTxt, ic: CardIcon?, height: Float = 30f, trail: CardIcon? = null): Float {
        val hgt = height * u
        if (txt.isEmpty && ic != null) return hgt
        val iconS = min(20f * u, hgt * .66f)
        return 12f * u * 2 + txt.width(chipText) + (if (ic != null) iconS + 6f * u else 0f) +
            (if (trail != null) iconS * .72f + 4f * u else 0f)
    }

    /** The chip at the header's right end. */
    protected fun drawHeaderChip(c: Canvas, txt: CardTxt, ic: CardIcon?, tone: Tone = Tone.ACCENT) {
        if (!txt.isEmpty) drawChip(c, w - pad, padY, txt, ic, tone)
    }

    protected fun toneColor(tone: Tone) = when (tone) {
        Tone.ACCENT -> t.accent
        Tone.WARN -> t.warn
        Tone.RED -> t.dangerGlow
        Tone.MUTED -> t.ink2
    }

    /** Sets [big] to [size] design px (`.big`) and [unit] to [unitSize]. */
    protected fun bigType(size: Float, unitSize: Float = size * .38f) {
        type(big, MEDIUM, size, -0.02f); big.color = t.ink
        type(unit, SEMIBOLD, unitSize, 0.02f); unit.color = t.ink2
    }

    /** Draws a big value and its unit; returns the right edge. */
    protected fun drawBig(c: Canvas, x: Float, baseline: Float, value: CardTxt, unitText: CharSequence?): Float {
        value.draw(c, x, baseline, big)
        var r = x + value.width(big)
        if (!unitText.isNullOrEmpty()) {
            r += unit.textSize * 0.12f
            c.drawText(unitText, 0, unitText.length, r, baseline, unit)
            r += unit.measureText(unitText, 0, unitText.length)
        }
        return r
    }

    /** The width [drawBig] takes. */
    protected fun bigWidth(value: CardTxt, unitText: CharSequence?): Float =
        value.width(big) + if (unitText.isNullOrEmpty()) 0f else unit.textSize * 0.12f + unit.measureText(unitText, 0, unitText.length)

    /** `.big` baseline for a line box starting at [top] (Barlow: ascent 1.0 em, line-height .9). */
    protected fun bigBaseline(top: Float, sizePx: Float) = top + 0.85f * sizePx

    /**
     * A `.cbtn` control in [r]: tinted when [on] (warm amber, else mint), with level pips or a label, the pending
     * ring while its action is out and the outcome flash after. [id] ties it to its tap region; -1 for none.
     */
    protected fun drawCbtn(c: Canvas, r: RectF, ic: CardIcon, on: Boolean, warm: Boolean, id: Int = -1, nowMs: Long = 0L,
                           level: Int = -1, levels: Int = 0, label: CardTxt? = null, enabled: Boolean = true) {
        val base = if (!on) t.ink2 else if (warm) t.warn else t.accent
        val color = if (enabled) base else CardColor.fade(t.ink3, .8f)
        if (on && enabled) {
            fill.color = CardColor.alpha(if (warm) t.warn else t.accent, .10f)
            c.drawRoundRect(r, 16f * u, 16f * u, fill)
        }
        if (id >= 0) drawFeedback(c, r, 16f * u, id, nowMs)
        icon.color = color
        val iconS = min(28f * u, r.height() * .5f)
        if (label != null && !label.isEmpty) {
            val tw = label.width(text)
            val total = iconS + 8f * u + tw
            val x = r.centerX() - total / 2f
            ic.draw(c, x, r.centerY() - iconS / 2f, iconS, icon)
            text.color = color
            label.draw(c, x + iconS + 8f * u, text.baselineFor(r.centerY()), text)
            return
        }
        val iy = if (levels > 0) r.centerY() - 3f * u else r.centerY()
        ic.drawCentered(c, r.centerX(), iy, iconS, icon)
        if (levels > 0) {
            val total = levels * 6f * u + (levels - 1) * 3f * u
            var x = r.centerX() - total / 2f
            val y = r.bottom - 10f * u
            for (k in 0 until levels) {
                fill.color = if (k < level) color else t.ink4
                c.drawRoundRect(x, y, x + 6f * u, y + 3f * u, 2f * u, 2f * u, fill)
                x += 9f * u
            }
        }
    }

    /** The press, pending and outcome feedback over a control's [r]. */
    protected fun drawFeedback(c: Canvas, r: RectF, radius: Float, id: Int, nowMs: Long) {
        if (pressedId == id) {
            fill.color = if (t.light) 0x14000000 else 0x1FFFFFFF
            c.drawRoundRect(r, radius, radius, fill)
        }
        val pa = pendingAlpha(id, nowMs)
        if (pa > 0f) {
            stroke.color = CardColor.alpha(t.accent, pa)
            val sw = stroke.strokeWidth
            stroke.strokeWidth = 2f * u
            c.drawRoundRect(r.left + u, r.top + u, r.right - u, r.bottom - u, radius, radius, stroke)
            stroke.strokeWidth = sw
        }
        val fa = flashAlpha(id, nowMs)
        if (fa > 0f) {
            fill.color = when {
                flashGood -> CardColor.alpha(t.accent, fa * .16f)
                // not sent while core is away: a soft neutral glow and ring, never a refusal's red
                flashWait -> CardColor.alpha(t.ink, fa * if (t.light) .08f else .12f)
                else -> CardColor.alpha(t.dangerGlow, fa * .28f)
            }
            c.drawRoundRect(r, radius, radius, fill)
            if (flashWait) {
                stroke.color = CardColor.alpha(t.ink2, fa * .9f)
                val sw = stroke.strokeWidth
                stroke.strokeWidth = 1.5f * u
                c.drawRoundRect(r.left + u, r.top + u, r.right - u, r.bottom - u, radius, radius, stroke)
                stroke.strokeWidth = sw
            }
        }
    }

    // ── the caption after the card's name ───────────────────────────────────────

    // where this frame's header row put the name and its right-hand chip or note (NaN: none this frame)
    private var labelX = 0f
    private var labelEnd = Float.NaN
    private var labelDeferred = false
    private var headerRight = Float.NaN
    private var headerCy = 0f
    private val captionP = textPaint()
    private var captionKey = ""
    private var captionFull = ""
    private var captionShort = ""
    private var captionFor: GlassCardTokens? = null
    private var captionU = 0f

    /** A new frame: the header row is laid again by this frame's [draw]. */
    internal fun beginDraw() {
        labelEnd = Float.NaN
        labelDeferred = false
        headerRight = Float.NaN
    }

    /**
     * The header row's quiet words, in the name's own small capitals, where they fit before the row's chip or note:
     * - for a moment after a refused tap, in the name's place, that it waits for OverDrive ([waiting]): "Waiting for
     *   OverDrive…", or "Waiting…" where that doesn't fit (else the name stays);
     * - else, while core is away and the readings are old, after the name, when they are from
     *   ([GlassEnv.readingsCaption]): "· As of 18:42", or the time alone ("· 18:42"), or nothing where neither fits.
     * Nothing on a card without a name (a pill). Allocates only when the words or the look changed.
     */
    internal fun drawCaption(c: Canvas) {
        if (labelEnd.isNaN()) return
        var limit = if (headerRight.isNaN()) w - pad else headerRight - 12f * u
        // a strip is one row: its right half holds the face's own content (cells, a trace, keys) at the name's height
        if (shape == GlassShape.STRIP) limit = min(limit, w * .5f)
        if (labelDeferred) {
            words(NOTICE)
            captionP.color = t.warn
            val text = when {
                labelX + captionP.measureText(captionFull) <= limit -> captionFull
                labelX + captionP.measureText(captionShort) <= limit -> captionShort
                else -> null
            }
            if (text != null) c.drawText(text, labelX, captionP.baselineFor(headerCy), captionP)
            else c.drawText(labelText, labelX, label.baselineFor(headerCy), label)
            return
        }
        if (!carReadings || env.readingsCaption.isEmpty()) return
        words(env.readingsCaption)
        captionP.color = t.ink3
        val x = labelEnd + 8f * u
        val text = when {
            x + captionP.measureText(captionFull) <= limit -> captionFull
            x + captionP.measureText(captionShort) <= limit -> captionShort
            else -> return
        }
        c.drawText(text, x, captionP.baselineFor(headerCy), captionP)
    }

    /** The full and short forms of the header's words for [key] ([NOTICE], or the readings' caption), in capitals. */
    private fun words(key: String) {
        if (key == captionKey && captionFor === t && captionU == u) return
        captionKey = key; captionFor = t; captionU = u
        captionP.set(label)
        if (key == NOTICE) {
            captionFull = str(R.string.glass_card_waiting_core).uppercase()
            captionShort = str(R.string.glass_card_waiting_short).uppercase()
        } else {
            captionFull = SEP + key.uppercase()
            captionShort = SEP + env.readingsCaptionShort.ifEmpty { key }.uppercase()
        }
    }

    /** A track with a gradient fill (`.bar-track` + `.bar-fill`). */
    protected fun drawTrack(c: Canvas, l: Float, top: Float, r: Float, b: Float, fraction: Float, glow: SoftGlow?, fillShader: Shader?) {
        val rad = (b - top) / 2f
        fill.shader = null
        fill.color = t.ink4
        c.drawRoundRect(l, top, r, b, rad, rad, fill)
        val fr = l + (r - l) * fraction.coerceIn(0f, 1f)
        if (fr <= l) return
        if (!t.flat) glow?.draw(c)
        fill.color = 0xFF000000.toInt()
        fill.shader = fillShader
        c.drawRoundRect(l, top, max(fr, l + rad * 2f), b, rad, rad, fill)
        fill.shader = null
    }

    /** An accent bar's fill from [l] to [r]: the accent's partner (Mint's green) brightening to its glow. */
    protected fun partnerGlowShader(l: Float, r: Float): Shader = LinearGradient(l, 0f, r, 0f, t.partner, t.glow, Shader.TileMode.CLAMP)

    /** Fits [s] in [maxW] by trying [sizes] (design px) on [paint], then ellipsizing. Layout and bind only. */
    protected fun fit(s: CharSequence, paint: Paint, weight: Int, maxW: Float, vararg sizes: Float): CharSequence {
        for (sz in sizes) {
            type(paint, weight, sz)
            if (paint.measureText(s, 0, s.length) <= maxW) return s
        }
        return ellipsize(s, paint, maxW)
    }

    /**
     * A line ellipsized to a width, cached by its source (by identity), the width and the paint's size, spacing and
     * face: draw asks every frame and it allocates only when one of those changed.
     */
    protected class Fit {
        private var src: CharSequence? = null
        private var maxW = Float.NaN
        private var size = 0f
        private var spacing = 0f
        private var face: Typeface? = null
        private var out: CharSequence = ""
        /** The fitted line's width in the paint it was fitted with. */
        var width = 0f
            private set

        fun of(s: CharSequence, p: Paint, maxW: Float): CharSequence {
            if (s === src && maxW == this.maxW && p.textSize == size && p.letterSpacing == spacing && p.typeface === face) return out
            src = s; this.maxW = maxW; size = p.textSize; spacing = p.letterSpacing; face = p.typeface
            out = if (maxW <= 0f) "" else if (p.measureText(s, 0, s.length) <= maxW) s
                else TextUtils.ellipsize(s, TextPaint(p), maxW, TextUtils.TruncateAt.END)
            width = p.measureText(out, 0, out.length)
            return out
        }
    }

    protected fun ellipsize(s: CharSequence, paint: Paint, maxW: Float): CharSequence =
        if (maxW <= 0f) "" else if (paint.measureText(s, 0, s.length) <= maxW) s
        else TextUtils.ellipsize(s, TextPaint(paint), maxW, TextUtils.TruncateAt.END)

    protected fun str(@StringRes id: Int): String = GlassStrings.get(id)

    /** Formatted with Latin digits; bind time only (it allocates). */
    protected fun str(@StringRes id: Int, vararg args: Any): String = GlassStrings.get(id, *args)

    protected fun invalidate() { view?.invalidate() }

    companion object {
        const val LIGHT = 300
        const val MEDIUM = 500
        const val SEMIBOLD = 600
        const val BOLD = 700
        private const val FEATURES = "'tnum' 1, 'lnum' 1"
        private const val MAX_REGIONS = 12
        private const val PULSE_MS = 1100L
        private const val FLASH_GOOD_MS = 420L
        private const val FLASH_BAD_MS = 900L
        /** How long "Waiting for OverDrive…" stays after a refused tap. */
        private const val NOTICE_MS = 2_600L
        /** [drawCaption]'s source while a refused tap's notice shows (its words come from the resources). */
        private const val NOTICE = "\u0000notice"
        private const val SEP = "·  "
        /** Control slots a face tracks for repeated taps; ids at or above it aren't tracked. */
        private const val SLOTS = 16
        /** Past the longest outcome wait (the widgets link's 60 s), a slot that never heard back frees itself. */
        private const val BUSY_MAX_MS = 75_000L

        fun textPaint() = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)

        /** The cards' shape of every span the grid offers, one row and two-column spans included. */
        fun shapeOf(cols: Int, rows: Int): GlassShape = GlassShape.forSpan(cols, rows)
    }
}
