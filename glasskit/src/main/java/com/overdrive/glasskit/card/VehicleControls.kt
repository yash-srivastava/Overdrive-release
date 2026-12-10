package com.overdrive.glasskit.card

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import androidx.core.graphics.PathParser
import com.overdrive.app.overlay.glass.Spring
import com.overdrive.glasskit.GlassDataSource
import com.overdrive.glasskit.GlassShape
import com.overdrive.glasskit.R
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// ── The vehicle controls' shared logic ───────────────────────────────────────────────────────

/**
 * What the vehicle controls share: each control's state from the car (the lock, the climate, the boot, the windows,
 * sentry, the lights and the horn), its glyph eased to that state, its action, and the feedback: the word for what it
 * is doing while its command is out ("Locking…"), the outcome's flash, and a short note when it did not happen ("Not
 * confirmed", "Not on this car"). The car's own controls rest out of P or while moving, drawn faded, and a tap on one
 * only says "Parked only"; the climate and sentry stay. A tap is a whole tap on one key: a swipe, a long press or a
 * second finger never sends anything ([GlassCardView]).
 *
 * The state a key shows is the car's, except while its command is out and just after the car confirmed it: then it
 * shows what was asked, so it never flickers back before the next snapshot.
 */
abstract class CtlFace(ctx: Context) : CardFace(ctx) {

    protected inner class Key(val kind: Int) {
        val glyph: CardGlyph = when (kind) {
            LOCK -> CarGlyphs.lock
            CLIMATE -> CarGlyphs.fan
            BOOT -> CarGlyphs.boot
            WINDOWS -> CarGlyphs.window
            SENTRY -> CarGlyphs.sentry
            FLASH -> CarGlyphs.flash
            else -> CarGlyphs.find
        }
        // the glass slides slowly, the shackle snaps home, the lid and the fan in between
        val spring = when (kind) {
            LOCK -> Spring(0f, 13f, .62f)
            WINDOWS -> Spring(0f, 6.5f, 1f)
            BOOT -> Spring(0f, 9f, .8f)
            CLIMATE -> Spring(0f, 8f, .9f)
            else -> Spring(0f, 12f, .9f)
        }
        var shown = true
        var known = false
        /** On as shown: locked, climate on, boot open, windows open or vented, sentry armed, a signal going out. */
        var on = false
        var enabled = true
        var name = ""
        var word = ""
        /** The state asked for while the command is out and until the car shows it (1 on, 0 off, -1 none). */
        var want = -1
        var heldAt = 0L
        var note = ""
        var noteUntil = 0L
        /** [note] says its command wasn't sent while core is away (its short form where the full one doesn't fit). */
        var waiting = false
        /** The look the key was last drawn in (an icon alone has no line for a note). */
        var look: Look? = null
        var laidOut = false
        val rect = RectF()
        val nameFit = Fit()
        val wordFit = Fit()

        /** A command for it goes to the car itself, so it waits for P. */
        val parkedOnly get() = kind != CLIMATE && kind != SENTRY
        val momentary get() = kind == FLASH || kind == FIND
    }

    protected val keys = Array(KINDS) { Key(it) }

    /** The kinds this face shows (all of them, or a single tile's one). */
    protected open fun usedKinds(): IntArray = ALL

    private val used by lazy(LazyThreadSafetyMode.NONE) { usedKinds() }

    protected var body: CardBody? = null
    protected var climateState: CardClimate? = null
    protected var sentryState: CardSentry? = null
    /** The board's own word that the car is driving. */
    protected var drivingNow = false

    private val nameP = textPaint()
    private val wordP = textPaint()
    private var lastTick = 0L
    private var laid = false

    /** The tap-region id of [k] (its slot too). */
    protected abstract fun idOf(k: Key): Int

    /** The car's own controls rest: out of P, moving, or the board says it drives. */
    protected val resting: Boolean get() = (body?.resting ?: false) || drivingNow

    override fun hasData(data: GlassDataSource) = data.card(CardKeys.BODY) != null

    /** Reads the states this face shows; true when one of them changed. */
    protected fun read(data: GlassDataSource): Boolean {
        val b = data.card(CardKeys.BODY)
        val cl = data.card(CardKeys.CLIMATE)
        val se = data.card(CardKeys.SENTRY)
        val dr = data.driving()
        if (b == body && cl == climateState && se == sentryState && dr == drivingNow && b != null) return false
        body = b; climateState = cl; sentryState = se; drivingNow = dr
        return true
    }

    /**
     * The state the car has confirmed for [k]: its reading, or what it confirmed a moment ago and the next snapshot
     * will bring. Never what is still only asked: the card's state line and its car show this, the key shows the ask.
     */
    protected fun confirmed(k: Key): Int =
        if (k.want >= 0 && k.heldAt > 0L) (if (k.want == 1) YES else NO) else carState(k)

    /** The car's own reading of [k]: YES, NO or NONE (a signal is never on by itself). */
    private fun carState(k: Key): Int {
        val b = body ?: CardBody()
        return when (k.kind) {
            LOCK -> if (b.locked != NONE) b.locked else b.driverLocked
            CLIMATE -> climateState?.on ?: NONE
            BOOT -> b.bootOpen
            WINDOWS -> if (b.windows == NONE) NONE else if (b.windows > 0) YES else NO
            SENTRY -> sentryState?.armed ?: NONE
            else -> NO
        }
    }

    /**
     * Brings every key up to date with the car and what was asked: shown, on, enabled, its word and its glyph's
     * target (eased unless [instant]). Bind and outcome time only (it allocates its words).
     */
    protected fun refresh(instant: Boolean = !laid) {
        val now = SystemClock.uptimeMillis()
        val b = body ?: CardBody()
        val rest = resting
        var due = Long.MAX_VALUE
        for (i in used) {
            val k = keys[i]
            val car = carState(k)
            // a confirmed request is let go once the car reads it, or after a while (the car then has the word)
            if (k.heldAt > 0L && k.want >= 0 && ((car == YES) == (k.want == 1) || now - k.heldAt > HOLD_MS)) { k.want = -1; k.heldAt = 0L }
            if (k.heldAt > 0L) due = min(due, k.heldAt + HOLD_MS)
            if (k.noteUntil in 1..now) { k.note = ""; k.noteUntil = 0L; k.waiting = false }
            if (k.noteUntil > 0L) due = min(due, k.noteUntil)
            val busy = isBusy(idOf(k))
            // a command whose outcome never came (its slot freed itself): the car has the word again
            if (k.want >= 0 && k.heldAt == 0L && !busy) k.want = -1
            k.known = car != NONE || k.momentary
            k.on = if (k.momentary) busy else if (k.want >= 0) k.want == 1 else car == YES
            k.shown = k.kind != SENTRY || car != NONE || k.want >= 0
            k.enabled = !(k.parkedOnly && rest)
            k.name = str(nameOf(k.kind))
            k.word = when {
                busy && !k.momentary -> str(verbOf(k))
                busy -> str(R.string.glass_card_sending)
                k.note.isNotEmpty() -> k.note
                else -> stateWord(k, b)
            }
            val target = when (k.kind) {
                LOCK -> if (k.on || !k.known) 1f else 0f
                WINDOWS -> windowsT(k, b)
                else -> if (k.on) 1f else 0f
            }
            if (k.spring.target != target || instant) {
                k.spring.set(target, instant || !k.laidOut || env.reduceMotion)
                if (k.spring.moving) view?.frames()
            }
            k.laidOut = laid
        }
        view?.let { v ->
            v.removeCallbacks(tick)
            if (due != Long.MAX_VALUE) v.postDelayed(tick, (due - now).coerceAtLeast(16L))
        }
        changed()
    }

    /** The keys' states were brought up to date ([refresh]): a face re-reads what it derives from them. */
    protected open fun changed() {}

    // a note runs out, or a held request is let go
    private val tick = Runnable { refresh(); invalidate() }

    /** How open the window glyph is: closed 0, vented a crack, open all the way. */
    private fun windowsT(k: Key, b: CardBody): Float {
        val level = if (k.want >= 0) (if (k.want == 1) 1 else 0) else if (b.windows == NONE) 0 else b.windows
        return when (level) { 0 -> 0f; 1 -> .38f; else -> 1f }
    }

    private fun stateWord(k: Key, b: CardBody): String = when (k.kind) {
        LOCK -> if (!k.known) DASH else str(if (k.on) R.string.glass_card_locked else R.string.glass_card_unlocked)
        CLIMATE -> if (!k.known) DASH else str(if (k.on) R.string.glass_card_on else R.string.glass_card_off)
        BOOT -> if (!k.known) DASH else str(if (k.on) R.string.glass_card_open else R.string.glass_card_closed)
        WINDOWS -> {
            val level = if (k.want >= 0) k.want else b.windows
            when (level) { NONE -> DASH; 0 -> str(R.string.glass_card_windows_closed_word); 1 -> str(R.string.glass_card_windows_vented_word); else -> str(R.string.glass_card_windows_open_word) }
        }
        SENTRY -> str(if (k.on) R.string.glass_card_armed else R.string.glass_card_sentry_off)
        FLASH -> str(R.string.glass_card_lights)
        // the single tile has room for "Flash and horn"; a key says what it adds to Flash
        else -> str(if (keyed) R.string.glass_card_with_horn else R.string.glass_card_find_hint)
    }

    /** The face shows several keys (their words are short). */
    protected open val keyed: Boolean get() = true

    private fun verbOf(k: Key): Int {
        val on = k.want == 1
        return when (k.kind) {
            LOCK -> if (on) R.string.glass_card_locking else R.string.glass_card_unlocking
            CLIMATE -> if (on) R.string.glass_card_turning_on else R.string.glass_card_turning_off
            BOOT -> if (on) R.string.glass_card_opening else R.string.glass_card_closing
            WINDOWS -> if (on) R.string.glass_card_venting else R.string.glass_card_closing
            else -> if (on) R.string.glass_card_arming else R.string.glass_card_turning_off
        }
    }

    protected fun nameOf(kind: Int): Int = when (kind) {
        LOCK -> R.string.glass_card_lock
        CLIMATE -> R.string.glass_card_climate_word
        BOOT -> R.string.glass_card_boot
        WINDOWS -> R.string.glass_card_windows
        SENTRY -> R.string.glass_card_sentry
        FLASH -> R.string.glass_card_flash
        else -> R.string.glass_card_find_car
    }

    /**
     * A tap on [k]: its action goes out, unless the key rests (a refusal flash, and "Parked only") or its last command
     * is still out (the tap waits for nothing: it is dropped, so a double tap never sends twice).
     */
    protected fun press(k: Key) {
        val id = idOf(k)
        // The Climate key opens the climate panel (the bar's), whose power chip is the switch: no one-tap climate off
        if (k.kind == CLIMATE) {
            open(CardAction(CardAction.OPEN_CORE, text = "climate"))
            return
        }
        if (!k.enabled) {
            note(k, str(R.string.glass_card_parked_only))
            refuse(id)
            refresh()
            return
        }
        if (isBusy(id)) return
        // from what the key shows: the car's state, or what was just asked and confirmed
        val next = if (k.on) 0 else 1
        val a = when (k.kind) {
            LOCK -> CardAction(if (k.on) CardAction.UNLOCK else CardAction.LOCK)
            CLIMATE -> CardAction(CardAction.CLIMATE_POWER, next)
            BOOT -> CardAction(if (k.on) CardAction.TRUNK_CLOSE else CardAction.TRUNK_OPEN)
            WINDOWS -> CardAction(if (k.on) CardAction.WINDOWS_CLOSE else CardAction.WINDOWS_VENT)
            SENTRY -> CardAction(CardAction.SENTRY, next)
            FLASH -> CardAction(CardAction.FLASH_LIGHTS)
            else -> CardAction(CardAction.FIND_CAR)
        }
        k.note = ""; k.noteUntil = 0L; k.waiting = false
        k.want = if (k.momentary) -1 else next
        k.heldAt = 0L
        act(id, a) { outcome ->
            when (outcome) {
                CardOutcome.CONFIRMED -> if (k.want >= 0) k.heldAt = SystemClock.uptimeMillis()
                CardOutcome.UNSUPPORTED -> { k.want = -1; note(k, str(R.string.glass_card_not_on_car)) }
                CardOutcome.UNAVAILABLE -> { k.want = -1; note(k, str(R.string.glass_card_not_connected)) }
                // not sent (core away): the key says so on its own line; the card's header only for an icon alone
                CardOutcome.WAITING -> {
                    k.want = -1
                    note(k, str(R.string.glass_card_waiting_core))
                    k.waiting = true
                    if (k.look != Look.ICON) noticeOff()
                }
                else -> { k.want = -1; note(k, str(R.string.glass_card_not_confirmed)) }
            }
            refresh()
        }
        refresh()
        invalidate()
    }

    private fun note(k: Key, text: String) {
        k.note = text
        k.waiting = false
        k.noteUntil = SystemClock.uptimeMillis() + NOTE_MS
    }

    /** [k]'s word for a line [room] px wide in [p]: a waiting note's short form where the full one doesn't fit. */
    protected fun wordOf(k: Key, p: android.graphics.Paint, room: Float): String =
        if (k.waiting && p.measureText(k.word) > room) waitingShort else k.word

    private val waitingShort by lazy(LazyThreadSafetyMode.NONE) { str(R.string.glass_card_waiting_short) }

    override fun animate(nowMs: Long): Boolean {
        val dt = if (lastTick == 0L) 1f / 60f else ((nowMs - lastTick) / 1000f).coerceIn(0f, .05f)
        lastTick = nowMs
        var busy = false
        for (i in used) {
            val k = keys[i]
            if (k.spring.step(dt)) busy = true
            // every key whose command is out keeps its ring going, not only the latest one
            if (isBusy(idOf(k))) busy = true
        }
        if (stepMore(dt)) busy = true
        val more = super.animate(nowMs)
        if (!busy && !more) lastTick = 0L
        return busy || more
    }

    /** A face's own motion beside its keys' (the car's doors); true while it moves. */
    protected open fun stepMore(dt: Float): Boolean = false

    override fun onHidden(hidden: Boolean) {
        // a note or a held request that ran out while hidden is let go when the card shows again
        if (hidden) view?.removeCallbacks(tick) else if (laid) refresh()
    }

    /** Call at the end of [layout]: from now on state changes ease. */
    protected fun laidOut() {
        laid = true
        for (k in keys) k.laidOut = true
    }

    /** The colour a key wears while on: the secure states mint, the open ones amber. */
    protected fun toneOf(k: Key): Int = when (k.kind) {
        BOOT, WINDOWS -> t.warn
        else -> t.accent
    }

    // ── drawing ──────────────────────────────────────────────────────────────

    /** How a key arranges itself: icon left of its words, above them, above its word alone, or the icon alone. */
    protected enum class Look { ROW, STACK, ICON_WORD, ICON }

    /**
     * How keys of [kw]×[kh] px arrange themselves, and the type they use: a wide key puts its icon beside its words, a
     * taller one above them (in smaller type when it is short), a short one keeps only its state word, a tiny one only
     * its icon.
     */
    protected fun lookFor(kw: Float, kh: Float): Look {
        val look = when {
            kh < 56f * u || kw < 60f * u -> Look.ICON
            kw >= kh * 1.45f && kw >= 100f * u && kh < 100f * u -> Look.ROW
            kh >= 66f * u -> Look.STACK
            else -> Look.ICON_WORD
        }
        val small = (look == Look.STACK && kh < 96f * u) || (look == Look.ROW && (kh < 64f * u || kw < 140f * u)) || look == Look.ICON_WORD
        type(nameP, SEMIBOLD, if (small) 13f else 15f)
        type(wordP, SEMIBOLD, if (small) 12f else 13f)
        return look
    }

    /** One key in [r]: its glass, the press, its command's ring and outcome, the glyph at its state and its words. */
    protected fun drawKey(c: Canvas, k: Key, r: RectF, look: Look, nowMs: Long) {
        val id = idOf(k)
        k.look = look
        val radius = min(18f * u, r.height() / 3f)
        val tone = toneOf(k)
        val tinted = k.on && k.enabled
        val pressing = pressedId == id
        val save = c.save()
        if (pressing) c.scale(.97f, .97f, r.centerX(), r.centerY())
        fill.color = if (tinted) CardColor.alpha(tone, if (t.light) .10f else .12f) else t.fillTog
        c.drawRoundRect(r, radius, radius, fill)
        stroke.color = if (tinted) CardColor.alpha(tone, .32f) else t.etch
        c.drawRoundRect(r.left + .5f, r.top + .5f, r.right - .5f, r.bottom - .5f, radius, radius, stroke)
        drawFeedback(c, r, radius, id, nowMs)
        // a command still out on a key that isn't the latest one keeps its own ring
        if (pendingId != id && isBusy(id)) busyRing(c, r, radius, nowMs)
        val ink = if (!k.enabled) CardColor.fade(t.ink3, .8f) else if (tinted) tone else t.ink2
        icon.color = ink
        nameP.color = if (!k.enabled) CardColor.fade(t.ink3, .8f) else t.ink
        wordP.color = when {
            !k.enabled -> CardColor.fade(t.ink3, .7f)
            k.note.isNotEmpty() -> t.warn
            tinted -> tone
            else -> t.ink3
        }
        val tv = k.spring.value
        when (look) {
            Look.ICON -> {
                val s = min(30f * u, min(r.width(), r.height()) * .46f)
                k.glyph.drawCentered(c, r.centerX(), r.centerY(), s, icon, tv)
            }
            Look.ROW -> {
                // narrower keys tighten the icon and its margins so the name keeps its room
                val narrow = r.width() < 140f * u
                val tight = r.width() < 120f * u
                val s = min(if (tight) 24f * u else if (narrow) 26f * u else 30f * u, r.height() * .44f)
                val ix = r.left + min(if (tight) 11f * u else if (narrow) 13f * u else 18f * u, r.height() * .24f)
                k.glyph.draw(c, ix, r.centerY() - s / 2f, s, icon, tv)
                val tx = ix + s + (if (tight) 8f else if (narrow) 9f else 12f) * u
                val room = r.right - (if (tight) 6f else 10f) * u - tx
                val nm = k.nameFit.of(k.name, nameP, room)
                c.drawText(nm, 0, nm.length, tx, r.centerY() - 3f * u, nameP)
                val wd = k.wordFit.of(wordOf(k, wordP, room), wordP, room)
                c.drawText(wd, 0, wd.length, tx, r.centerY() + wordP.textSize + 1f * u, wordP)
            }
            Look.STACK -> {
                // the icon takes what the words leave, between 20 and 34 px
                val words = nameP.textSize + 4f * u + wordP.textSize
                val s = (r.height() - 14f * u - words - 8f * u).coerceIn(20f * u, 34f * u).coerceAtMost(r.width() * .42f)
                val block = s + 8f * u + words
                val top = r.centerY() - block / 2f
                k.glyph.drawCentered(c, r.centerX(), top + s / 2f, s, icon, tv)
                val room = r.width() - 12f * u
                val nm = k.nameFit.of(k.name, nameP, room)
                c.drawText(nm, 0, nm.length, r.centerX() - k.nameFit.width / 2f, top + s + 8f * u + nameP.textSize * .82f, nameP)
                val wd = k.wordFit.of(wordOf(k, wordP, room), wordP, room)
                c.drawText(wd, 0, wd.length, r.centerX() - k.wordFit.width / 2f, top + block, wordP)
            }
            Look.ICON_WORD -> {
                val s = min(30f * u, r.height() * .38f)
                val block = s + 8f * u + wordP.textSize
                val top = r.centerY() - block / 2f
                k.glyph.drawCentered(c, r.centerX(), top + s / 2f, s, icon, tv)
                val wd = k.wordFit.of(wordOf(k, wordP, r.width() - 8f * u), wordP, r.width() - 8f * u)
                c.drawText(wd, 0, wd.length, r.centerX() - k.wordFit.width / 2f, top + block, wordP)
            }
        }
        c.restoreToCount(save)
    }

    private fun busyRing(c: Canvas, r: RectF, radius: Float, nowMs: Long) {
        val a = if (env.reduceMotion) .8f else .45f + .4f * (.5f + .5f * sin(((nowMs % PULSE) / PULSE.toFloat()) * Math.PI.toFloat() * 2f))
        stroke.color = CardColor.alpha(t.accent, a)
        val sw = stroke.strokeWidth
        stroke.strokeWidth = 2f * u
        c.drawRoundRect(r.left + u, r.top + u, r.right - u, r.bottom - u, radius, radius, stroke)
        stroke.strokeWidth = sw
    }

    override fun describe(): CharSequence {
        val sb = StringBuilder(labelText)
        for (k in keys) if (k.shown && k.rect.width() > 0f) sb.append(". ").append(k.name).append(' ').append(k.word)
        return sb.toString()
    }

    companion object {
        const val LOCK = 0
        const val CLIMATE = 1
        const val BOOT = 2
        const val WINDOWS = 3
        const val SENTRY = 4
        const val FLASH = 5
        const val FIND = 6
        const val KINDS = 7
        private const val NOTE_MS = 3_000L
        /** After the car confirmed, how long a key shows the asked state while the next snapshot is awaited. */
        private const val HOLD_MS = 6_000L
        private const val PULSE = 1100L
        private const val DASH = "–"
        private val ALL = IntArray(KINDS) { it }
    }
}

// ── The Vehicle controls card ────────────────────────────────────────────────────────────────

/**
 * Vehicle controls: the car's state at a glance ("Locked · windows closed · boot shut", warnings first) over a grid of
 * keys: lock, climate, boot, windows, sentry, flash and find car, as many as the span holds well. The medium and large
 * spans add the car from above, its doors swinging open, the boot lid raised and the lock on its roof. A strip is a
 * row of keys with the state at its start. While driving the car's own controls rest and the card says why.
 */
class ControlsFace(ctx: Context) : CtlFace(ctx) {
    override val parts = GlassDataSource.CONTROLS or GlassDataSource.CLIMATE or GlassDataSource.SENTRY or GlassDataSource.CAR
    override val labelRes = R.string.glass_card_controls

    // the keys in the order they are laid out
    private val order = IntArray(KINDS)
    private var count = 0
    private var gridCols = 1
    private var gridRows = 1
    private var shownMask = -1
    private var look = Look.STACK
    private val area = RectF()
    private val carBox = RectF()
    private var withCar = false
    private val car = CarDiagram()
    private val sumP = textPaint()
    private val subP = textPaint()
    private var line = ""
    private var line2 = ""
    private val lineFit = Fit()
    private val line2Fit = Fit()
    private var lineTone = 0
    private var sumX = 0f
    private var sumY = 0f
    private var sumW = 0f
    private var sumH = 0f
    private var chipFits = false
    private val chip = CardTxt(32)
    private var lockedNow = false
    private var lockKnown = false
    private var laidOutOnce = false

    override fun idOf(k: Key) = k.kind

    override fun layout() {
        clearRegions()
        type(sumP, SEMIBOLD, if (compact) 18f else 16f)
        type(subP, SEMIBOLD, 13f)
        chip.set(str(R.string.glass_card_when_parked).uppercase())
        if (compact) layoutStrip() else layoutGrid()
        car.layout(if (withCar) carBox else null)
        car.set(body ?: CardBody(), true)
        shownMask = -1
        // places the keys and words the state line (changed())
        refresh(instant = true)
        laidOut()
        laidOutOnce = true
    }

    override fun changed() {
        place()
        summarize()
    }

    private fun layoutGrid() {
        val top = padY + headerH(false) + 14f * u
        val bottom = h - padY
        val inner = w - pad * 2
        val tall = bottom - top
        withCar = tall >= 150f * u && ((shape == GlassShape.LARGE && inner >= 360f * u) || (shape == GlassShape.CARD && inner >= 460f * u))
        var x = pad
        if (withCar) {
            val cw = min(tall * CarDiagram.W / CarDiagram.H, inner * .34f)
            val ch = cw * CarDiagram.H / CarDiagram.W
            carBox.set(pad, top + (tall - ch) / 2f, pad + cw, top + (tall + ch) / 2f)
            x = carBox.right + 24f * u
        }
        sumX = x
        sumY = top
        sumW = w - pad - x
        sumH = 22f * u
        area.set(x, top + sumH + 14f * u, w - pad, bottom)
        val labelW = label.measureText(labelText) + if (t.flat) 0f else 14f * u
        chipFits = w - pad * 2 - labelW - 24f * u >= chip.width(chipText) + 24f * u
    }

    private fun layoutStrip() {
        val inner = w - pad * 2
        // the state at the start when the strip has room for it beside its keys
        val lead = if (inner >= 520f * u) min(230f * u, inner * .3f) else 0f
        sumX = pad
        sumY = padY
        sumW = lead
        sumH = h - padY * 2
        area.set(pad + if (lead > 0f) lead + 16f * u else 0f, padY, w - pad, h - padY)
        withCar = false
        chipFits = false
    }

    /** Lays the shown keys out in the grid that holds the most of them well (whole rows, no gaps). */
    private fun place() {
        var mask = 0
        for (kind in PRIORITY) if (keys[kind].shown) { mask = mask or (1 shl kind) }
        if (mask == shownMask) return
        shownMask = mask
        var avail = 0
        for (kind in PRIORITY) if (mask and (1 shl kind) != 0) order[avail++] = kind
        val gap = (if (compact) 8f else 10f) * u
        val aw = area.width()
        val ah = area.height()
        var bestN = 0
        var bestC = 1
        var bestR = 1
        var bestMin = 0f
        if (compact) {
            // one row; a key needs 70 px
            bestR = 1
            bestC = ((aw + gap) / (70f * u + gap)).toInt().coerceIn(1, avail)
            bestN = bestC
        } else {
            for (passes in 0 until 2) {
                // keys of at least 88×62 px first; a narrow card (one column) takes what it can
                val minW = if (passes == 0) 88f * u else 40f * u
                val minH = if (passes == 0) 62f * u else 40f * u
                for (r in 1..4) for (c in 1..KINDS) {
                    val n = r * c
                    if (n > avail || (n < avail && n < 4 && avail >= 4)) continue
                    val kw = (aw - gap * (c - 1)) / c
                    val kh = (ah - gap * (r - 1)) / r
                    if (kw < minW || kh < minH || kw > kh * 3.2f || kh > kw * 2.2f) continue
                    val m = min(kw, kh)
                    if (n > bestN || (n == bestN && m > bestMin)) { bestN = n; bestC = c; bestR = r; bestMin = m }
                }
                if (bestN > 0) break
            }
            if (bestN == 0) { bestC = 1; bestR = min(avail, max(1, (ah / (44f * u)).toInt())); bestN = bestR }
        }
        count = bestN
        gridCols = bestC
        gridRows = bestR
        val kw = (aw - gap * (gridCols - 1)) / gridCols
        val kh = (ah - gap * (gridRows - 1)) / gridRows
        for (kk in keys) kk.rect.setEmpty()
        clearRegions()
        for (i in 0 until count) {
            val key = keys[order[i]]
            val col = i % gridCols
            val row = i / gridCols
            val l = area.left + col * (kw + gap)
            val tp = area.top + row * (kh + gap)
            key.rect.set(l, tp, l + kw, tp + kh)
            region(key.kind, key.rect)
        }
        look = lookFor(kw, kh)
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        if (!read(data)) return false
        car.set(body ?: CardBody(), !withCar)
        if (car.moving) view?.frames()
        refresh()
        return true
    }

    override fun stepMore(dt: Float): Boolean = car.step(dt)

    override fun onTap(id: Int) {
        if (id in 0 until KINDS) press(keys[id])
    }

    /** The state line: warnings first, then the lock, the boot and the windows; a short form when it doesn't fit. */
    private fun summarize() {
        val b = body ?: CardBody()
        val lk = keys[LOCK]
        val warn = ArrayList<String>(4)
        val open = b.doorsOpen and b.doorsKnown
        val doors = open and CardBody.DOOR_BONNET.inv()
        when (Integer.bitCount(doors)) {
            0 -> Unit
            1 -> warn.add(str(when (doors) {
                CardBody.DOOR_FL -> R.string.glass_card_door_fl_open
                CardBody.DOOR_FR -> R.string.glass_card_door_fr_open
                CardBody.DOOR_RL -> R.string.glass_card_door_rl_open
                else -> R.string.glass_card_door_rr_open
            }))
            else -> warn.add(str(R.string.glass_card_doors_open))
        }
        if (open and CardBody.DOOR_BONNET != 0) warn.add(str(R.string.glass_card_bonnet_open))
        val bootOpen = confirmed(keys[BOOT]) == YES
        if (bootOpen) warn.add(str(R.string.glass_card_boot_open))
        val wk = keys[WINDOWS]
        val win = if (wk.want >= 0 && wk.heldAt > 0L) wk.want else b.windows
        if (win == 1) warn.add(str(R.string.glass_card_windows_vented)) else if (win != NONE && win > 1) warn.add(str(R.string.glass_card_windows_open))
        if (b.chargePortOpen == YES) warn.add(str(R.string.glass_card_port_open))
        val lockState = confirmed(lk)
        lockedNow = lockState == YES
        lockKnown = lockState != NONE
        val lockWord = if (!lockKnown) null else str(if (lockedNow) R.string.glass_card_locked else R.string.glass_card_unlocked)
        val calm = ArrayList<String>(2)
        if (!bootOpen && b.bootOpen == NO) calm.add(str(R.string.glass_card_boot_shut))
        if (win == 0) calm.add(str(R.string.glass_card_windows_closed))
        val allShut = warn.isEmpty() && b.bootOpen == NO && win == 0
        val calmShort = if (allShut) listOf(str(R.string.glass_card_all_shut)) else emptyList()
        // the first warning and how many more ("+2"), when the warnings don't fit one by one
        val more = if (warn.size > 1) listOf(warn[0] + " +" + (warn.size - 1)) else warn
        lineTone = when {
            warn.isNotEmpty() -> 2
            lockedNow -> 1
            else -> 0
        }
        // the car eases only where it is drawn (a span without it asks for no frames)
        car.lock(lockedNow, !laidOutOnce || !withCar)
        if (car.moving) view?.frames()
        val rest = resting
        if (compact) {
            // the strip's start: the lock (or the first warning) big, the rest under it
            line = cap(lockWord ?: warn.firstOrNull() ?: str(R.string.glass_card_controls))
            val tail = if (lockWord != null) warn else warn.drop(1)
            val tailMore = if (tail.size > 1) listOf(tail[0] + " +" + (tail.size - 1)) else tail
            line2 = when {
                rest && warn.isEmpty() -> str(R.string.glass_card_when_parked)
                tail.isEmpty() -> fitting(subP, sumW, join(null, emptyList(), calm), join(null, emptyList(), calmShort))
                else -> fitting(subP, sumW, join(null, tail, emptyList()), join(null, tailMore, emptyList()))
            }
            return
        }
        line = if (rest && !chipFits && warn.isEmpty()) str(R.string.glass_card_when_parked)
            else fitting(sumP, sumW - 16f * u, join(lockWord, warn, calm), join(lockWord, warn, calmShort),
                join(lockWord, more, emptyList()), join(null, more, emptyList()))
        line2 = ""
    }

    /** The first of [options] that fits [width] in [p], else the last (ellipsized when drawn). */
    private fun fitting(p: Paint, width: Float, vararg options: String): String {
        for (o in options) if (o.isNotEmpty() && p.measureText(o) <= width) return o
        return options.last()
    }

    private fun join(first: String?, warn: List<String>, calm: List<String>): String {
        val sb = StringBuilder()
        if (first != null) sb.append(first)
        for (s in warn) { if (sb.isNotEmpty()) sb.append(SEP); sb.append(s) }
        for (s in calm) { if (sb.isNotEmpty()) sb.append(SEP); sb.append(s) }
        return cap(sb.toString())
    }

    private fun cap(s: String): String = if (s.isEmpty()) s else s.substring(0, 1).uppercase() + s.substring(1)

    override fun draw(c: Canvas) {
        val nowMs = SystemClock.uptimeMillis()
        val tone = when (lineTone) { 2 -> t.warn; 1 -> t.accent; else -> t.ink3 }
        if (compact) {
            if (sumW > 0f) {
                sumP.color = t.ink
                val cy = h / 2f
                fill.color = tone
                c.drawCircle(sumX + 4f * u, cy - 10f * u, 4f * u, fill)
                val l1 = lineFit.of(line, sumP, sumW - 16f * u)
                c.drawText(l1, 0, l1.length, sumX + 16f * u, cy - 10f * u + sumP.textSize * .36f, sumP)
                subP.color = t.ink3
                val l2 = line2Fit.of(line2, subP, sumW)
                c.drawText(l2, 0, l2.length, sumX, cy + 16f * u, subP)
            }
        } else {
            drawLabel(c, false)
            if (resting && chipFits) drawChip(c, w - pad, padY + headerH(false) / 2f - 13f * u, chip, null, Tone.MUTED, 26f)
            if (line.isNotEmpty()) {
                sumP.color = if (lineTone == 2) t.warn else t.ink2
                val cy = sumY + sumH / 2f
                fill.color = tone
                c.drawCircle(sumX + 4f * u, cy, 4f * u, fill)
                val l1 = lineFit.of(line, sumP, sumW - 16f * u)
                c.drawText(l1, 0, l1.length, sumX + 16f * u, sumP.baselineFor(cy), sumP)
            }
            if (withCar) car.draw(c, t, u, body ?: CardBody(), lockKnown, lockedNow && lineTone != 2, fill, stroke, icon)
        }
        for (i in 0 until count) {
            val k = keys[order[i]]
            drawKey(c, k, k.rect, look, nowMs)
        }
    }

    override fun describe(): CharSequence = labelText + ". " + line + (if (line2.isNotEmpty()) ". $line2" else "") + super.describe().removePrefix(labelText)

    private companion object {
        /** The order keys are offered in: the first ones stay when a span holds fewer. */
        val PRIORITY = intArrayOf(LOCK, CLIMATE, BOOT, WINDOWS, SENTRY, FLASH, FIND)
        const val SEP = " · "
    }
}

// ── One car control (lock, boot, windows, find car) ──────────────────────────────────────────

/**
 * A single car-control tile. [control] picks it: the lock, the boot, the windows or find car (flash and horn). A tap
 * sends the command; the tile says what it is doing ("Locking…") until the car confirms, then shows the car's state, or
 * flashes and says why it did not happen. Its glyph moves with the state (the shackle drops, the glass slides, the lid
 * lifts). It rests out of P, like the car's own controls.
 */
class CarControlFace(ctx: Context, private val control: Int) : CtlFace(ctx) {
    override val parts = GlassDataSource.CONTROLS or GlassDataSource.CAR
    override val labelRes = when (control) {
        LOCK -> R.string.glass_card_lock
        TRUNK -> R.string.glass_card_boot
        WINDOWS -> R.string.glass_card_windows
        else -> R.string.glass_card_find_car
    }

    private val key = keys[when (control) {
        LOCK -> CtlFace.LOCK
        TRUNK -> CtlFace.BOOT
        WINDOWS -> CtlFace.WINDOWS
        else -> CtlFace.FIND
    }]
    private var actionWord = ""
    private val stateWordFit = Fit()
    private val actionWordFit = Fit()
    private val whole = RectF()
    private val button = RectF()
    private val stateP = textPaint()
    private val actionP = textPaint()

    override fun idOf(k: Key) = 0

    override fun usedKinds() = intArrayOf(key.kind)

    override val keyed: Boolean get() = false

    override fun hasData(data: GlassDataSource) = control == FIND || data.card(CardKeys.BODY) != null

    override fun layout() {
        clearRegions()
        whole.set(0f, 0f, w, h)
        type(stateP, SEMIBOLD, if (compact) 17f else 26f); stateP.color = t.ink
        type(actionP, BOLD, if (compact) 12f else 14f, 0.08f)
        if (shape == GlassShape.PILL || shape == GlassShape.SQUARE) {
            region(0, whole)
            button.set(whole)
        } else {
            // a button at the right end; the rest of the tile shows the state
            val bh = min(56f * u, h - padY * 2)
            val bw = min(160f * u, w * .4f)
            button.set(w - pad - bw, h / 2f - bh / 2f, w - pad, h / 2f + bh / 2f)
            if (!compact) button.offsetTo(button.left, h - padY - bh)
            region(0, button)
        }
        refresh(instant = true)
        laidOut()
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        if (!read(data)) return false
        refresh()
        return true
    }

    /** The button's word: what a tap does now. */
    override fun changed() {
        actionWord = when (control) {
            LOCK -> str(if (key.on) R.string.glass_card_unlock else R.string.glass_card_lock)
            TRUNK -> str(if (key.on) R.string.glass_card_close else R.string.glass_card_open_action)
            WINDOWS -> str(if (key.on) R.string.glass_card_close else R.string.glass_card_vent)
            else -> str(R.string.glass_card_find)
        }.uppercase()
    }

    override fun describe(): CharSequence = labelText + " " + key.word

    override fun onTap(id: Int) = press(key)

    override fun draw(c: Canvas) {
        val nowMs = SystemClock.uptimeMillis()
        val on = key.on && key.enabled
        val tint = if (!key.enabled) CardColor.fade(t.ink3, .8f) else if (on) toneOf(key) else t.ink2
        key.look = Look.STACK // a tile always has its state line
        stateP.color = if (!key.enabled) CardColor.fade(t.ink3, .9f) else if (key.note.isNotEmpty()) t.warn else t.ink
        val tv = key.spring.value
        when (shape) {
            GlassShape.PILL, GlassShape.SQUARE -> {
                if (on) {
                    fill.color = CardColor.alpha(toneOf(key), if (t.light) .07f else .08f)
                    c.drawRoundRect(whole, t.radius * u, t.radius * u, fill)
                }
                drawFeedback(c, whole, t.radius * u, 0, nowMs)
                val iconS = min(if (shape == GlassShape.PILL) 36f * u else 60f * u, h * .38f)
                icon.color = tint
                key.glyph.drawCentered(c, w / 2f, h * .42f, iconS, icon, tv)
                val sw = stateWordFit.of(wordOf(key, stateP, w - pad), stateP, w - pad)
                c.drawText(sw, 0, sw.length, w / 2f - stateWordFit.width / 2f, h - padY, stateP)
                if (shape == GlassShape.SQUARE) drawLabel(c, false)
            }
            else -> {
                if (!compact) drawLabel(c, false)
                val iconS = min(42f * u, h * .42f)
                val cy = if (compact) h / 2f else (padY + headerH(false) + button.top) / 2f + 8f * u
                icon.color = tint
                key.glyph.drawCentered(c, pad + iconS / 2f, cy, iconS, icon, tv)
                val x = pad + iconS + 16f * u
                val sw = stateWordFit.of(wordOf(key, stateP, button.left - x - 8f * u), stateP, button.left - x - 8f * u)
                c.drawText(sw, 0, sw.length, x, stateP.baselineFor(cy), stateP)
                val r = button
                val rad = r.height() / 2f
                val live = key.enabled
                fill.color = if (live) CardColor.alpha(t.accent, .12f) else t.fillCtl
                c.drawRoundRect(r, rad, rad, fill)
                stroke.color = if (live) CardColor.alpha(t.accent, .3f) else t.etch
                c.drawRoundRect(r.left + .5f, r.top + .5f, r.right - .5f, r.bottom - .5f, rad, rad, stroke)
                drawFeedback(c, r, rad, 0, nowMs)
                actionP.color = if (live) t.accent else CardColor.fade(t.ink3, .8f)
                val aw = actionWordFit.of(actionWord, actionP, r.width() - 16f * u)
                c.drawText(aw, 0, aw.length, r.centerX() - actionWordFit.width / 2f, actionP.baselineFor(r.centerY()), actionP)
            }
        }
    }

    companion object {
        const val LOCK = 0
        const val TRUNK = 1
        const val WINDOWS = 2
        const val FIND = 3
    }
}

// ── The car from above ───────────────────────────────────────────────────────────────────────

/**
 * The Vehicle controls card's car, seen from above with its front up, in a [W]×[H] unit box: the body (mint while it
 * is locked and shut), its glass, the doors that swing out from their front hinges when open, the bonnet and the boot
 * tinted amber when open (the boot lid raised behind the car), the side glass dashed while the windows are open, and
 * the lock on the roof. Drawn in its own units under a canvas scale; [draw] allocates nothing.
 */
internal class CarDiagram {
    private val box = RectF()
    private var k = 0f
    // the four doors' and the bonnet's and boot's openness, eased; the lock on the roof
    private val open = Array(6) { Spring(0f, 9f, .85f) }
    private val locked = Spring(1f, 13f, .62f)
    private val cut = RectF()

    val moving: Boolean get() { for (s in open) if (s.moving) return true; return locked.moving }

    /** The lock on the roof: as the car confirmed it. */
    fun lock(on: Boolean, instant: Boolean) = locked.set(if (on) 1f else 0f, instant)

    fun layout(b: RectF?) {
        if (b == null) { box.setEmpty(); k = 0f; return }
        box.set(b)
        k = b.width() / W
    }

    /** The doors, bonnet and boot of [b]; eased unless [instant]. */
    fun set(b: CardBody, instant: Boolean) {
        val o = b.doorsOpen and b.doorsKnown
        for (i in 0 until 5) open[i].set(if (o and (1 shl i) != 0) 1f else 0f, instant)
        open[5].set(if (b.bootOpen == YES) 1f else 0f, instant)
    }

    fun step(dt: Float): Boolean {
        var busy = false
        for (s in open) if (s.step(dt)) busy = true
        if (locked.step(dt)) busy = true
        return busy
    }

    fun draw(c: Canvas, t: GlassCardTokens, u: Float, b: CardBody, lockKnown: Boolean, secure: Boolean,
             fill: Paint, stroke: Paint, icon: Paint) {
        if (k <= 0f) return
        val save = c.save()
        c.translate(box.left, box.top)
        c.scale(k, k)
        val sw = 2f * u / k
        val strokeW = stroke.strokeWidth
        val cap = stroke.strokeCap
        val join = stroke.strokeJoin
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.strokeJoin = Paint.Join.ROUND
        // glass
        fill.color = t.ink4
        c.drawPath(SCREEN, fill)
        c.drawPath(ROOF, fill)
        c.drawPath(REAR, fill)
        // the bonnet and the boot, amber as they open
        val bonnet = open[4].value
        if (bonnet > .01f) { fill.color = CardColor.alpha(t.warn, .2f * bonnet.coerceIn(0f, 1f)); c.drawPath(BONNET, fill) }
        val boot = open[5].value.coerceIn(0f, 1.1f)
        if (boot > .01f) {
            fill.color = CardColor.alpha(t.warn, .2f * boot.coerceAtMost(1f))
            c.drawPath(BOOT, fill)
            // the lid, raised behind the car: it slides out from under the rear as it opens
            val s2 = c.save()
            c.translate(0f, (boot - 1f) * 12f)
            fill.color = CardColor.alpha(t.warn, .26f * boot.coerceAtMost(1f))
            c.drawPath(LID, fill)
            stroke.color = CardColor.alpha(t.warn, boot.coerceAtMost(1f))
            stroke.strokeWidth = sw
            c.drawPath(LID, stroke)
            c.restoreToCount(s2)
        }
        // the body, with an open door's edge left out where it swung away
        val tone = if (secure && lockKnown) t.accent else t.ink2
        stroke.color = tone
        stroke.strokeWidth = sw
        val s3 = c.save()
        for (i in 0 until 4) {
            if (open[i].value <= .02f) continue
            val hx = DOORS[i * 4]; val hy = DOORS[i * 4 + 1]; val ln = DOORS[i * 4 + 2]
            cut.set(hx - 4f, hy + 1.5f, hx + 4f, hy + ln - 1.5f)
            c.clipOutRect(cut)
        }
        c.drawPath(BODY, stroke)
        c.drawPath(MIRRORS, stroke)
        c.restoreToCount(s3)
        stroke.color = t.ink3
        stroke.strokeWidth = sw * .8f
        c.drawPath(SEAMS, stroke)
        // the side glass along each door: dashed amber while the windows are open
        if (b.windows != NONE) {
            val openWin = b.windows > 0
            stroke.color = if (openWin) t.warn else t.ink3
            stroke.strokeWidth = sw
            if (openWin) stroke.pathEffect = DASH
            for (i in 0 until 4) {
                val hx = DOORS[i * 4]; val hy = DOORS[i * 4 + 1]; val ln = DOORS[i * 4 + 2]; val side = DOORS[i * 4 + 3]
                val gx = hx - side * 6f
                c.drawLine(gx, hy + 6f, gx, hy + ln - 8f, stroke)
            }
            stroke.pathEffect = null
        }
        // the open doors, swung out from their front hinges
        for (i in 0 until 4) {
            val v = open[i].value
            if (v <= .02f) continue
            val hx = DOORS[i * 4]; val hy = DOORS[i * 4 + 1]; val ln = DOORS[i * 4 + 2]; val side = DOORS[i * 4 + 3]
            val a = Math.toRadians((SWING * v).toDouble())
            stroke.color = t.warn
            stroke.strokeWidth = sw * 1.4f
            c.drawLine(hx, hy, hx + side * ln * sin(a).toFloat(), hy + ln * cos(a).toFloat(), stroke)
        }
        // the lock on the roof
        val lockT = locked.value
        icon.color = if (!lockKnown) t.ink3 else if (lockT >= .5f) t.accent else t.warn
        CarGlyphs.lock.drawCentered(c, W / 2f, 119f, 28f, icon, if (lockKnown) lockT else 1f)
        stroke.strokeWidth = strokeW
        stroke.strokeCap = cap
        stroke.strokeJoin = join
        c.restoreToCount(save)
    }

    companion object {
        const val W = 140f
        const val H = 228f
        /** How far an open door swings out, in degrees. */
        private const val SWING = 28f

        private fun path(d: String): Path = PathParser.createPathFromPathData(d)

        private val BODY by lazy(LazyThreadSafetyMode.NONE) {
            path("M70 8C90 8 103 12 107 24C110 32 111 42 111 54L111 162C111 182 109 194 105 200C99 207 86 210 70 210" +
                "C54 210 41 207 35 200C31 194 29 182 29 162L29 54C29 42 30 32 33 24C37 12 50 8 70 8Z")
        }
        private val MIRRORS by lazy(LazyThreadSafetyMode.NONE) {
            path("M29 66L21 62.5C19.5 64.5 19.5 68.5 21 70.5L29 71M111 66L119 62.5C120.5 64.5 120.5 68.5 119 70.5L111 71")
        }
        private val SCREEN by lazy(LazyThreadSafetyMode.NONE) { path("M41 64C51 58 89 58 99 64L94 86C83 82 57 82 46 86Z") }
        private val ROOF by lazy(LazyThreadSafetyMode.NONE) { path("M54 88H86A8 8 0 0 1 94 96V142A8 8 0 0 1 86 150H54A8 8 0 0 1 46 142V96A8 8 0 0 1 54 88Z") }
        private val REAR by lazy(LazyThreadSafetyMode.NONE) { path("M46 153C57 157 83 157 94 153L98 171C86 175 54 175 42 171Z") }
        private val SEAMS by lazy(LazyThreadSafetyMode.NONE) { path("M29 116H37M103 116H111M33 176C50 180 90 180 107 176") }
        private val BONNET by lazy(LazyThreadSafetyMode.NONE) {
            path("M33 24C37 12 50 8 70 8C90 8 103 12 107 24C110 32 111 42 111 54L102 58C82 52 58 52 38 58L29 54C29 42 30 32 33 24Z")
        }
        private val BOOT by lazy(LazyThreadSafetyMode.NONE) {
            path("M33 177C50 181 90 181 107 177C107 190 105 196 103 200C97 206 86 209 70 209C54 209 43 206 37 200C35 196 33 190 33 177Z")
        }
        private val LID by lazy(LazyThreadSafetyMode.NONE) { path("M40 206C52 214 88 214 100 206L98 220C86 226 54 226 42 220Z") }
        private val DASH = DashPathEffect(floatArrayOf(4f, 3f), 0f)
        /** Per door (front left, front right, rear left, rear right): hinge x, hinge y, length, side (-1 left). */
        private val DOORS = floatArrayOf(29f, 66f, 48f, -1f, 111f, 66f, 48f, 1f, 29f, 118f, 44f, -1f, 111f, 118f, 44f, 1f)
    }
}
