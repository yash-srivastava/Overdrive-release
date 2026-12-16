package com.overdrive.glasskit.card

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import com.overdrive.app.overlay.glass.GlassEnv
import com.overdrive.app.overlay.glass.GlassTicker
import com.overdrive.app.overlay.glass.GlassWidgetView
import com.overdrive.glasskit.GlassDataSource
import com.overdrive.glasskit.GlassShape
import com.overdrive.glasskit.GlassSpan
import kotlin.math.abs
import kotlin.math.min

/**
 * A home grid card: one widget kind laid out for its span ([span]) in the grid's own glass ([GlassCardTokens],
 * frosted by [backdrop]), drawn by its [face]. The view is exactly its cell area; the shadows fall outside it, so the
 * grid must not clip. Nothing redraws while idle: a data change invalidates once, and frames run only while a
 * control's action is out or its outcome flashes, through the host's ticker (and its frame cap).
 *
 * It is a [GlassWidgetView], so a [com.overdrive.glasskit.GlassHost] makes, feeds, pauses and releases it like any
 * glass widget; only its look is the grid's. It never fogs: with core away it keeps its look and stays tappable, its
 * face holds still what would say the car is doing something now, refuses car commands in place, and says after the
 * card's name when old readings are from ([CardFace.drawCaption]). Main thread.
 *
 * Its [style] is the owner's pick for it ([CardStyle]). With the glass off ([bare]) it draws no panel and no shadows:
 * its face draws straight on the wallpaper in [CardBare]'s inks, light or dark by the frost under it, over a halo
 * ([CardHalo]) baked from what the face draws.
 */
@SuppressLint("ViewConstructor")
class GlassCardView internal constructor(
    context: Context,
    private val cardEnv: GlassEnv,
    ticker: GlassTicker,
    /** The kind's id ([CardCatalog]). */
    val kind: String,
    val face: CardFace,
    span: GlassSpan,
) : GlassWidgetView(context, cardEnv, ticker, DESIGN_W, DESIGN_H) {

    /**
     * The cells it spans. A new span lays the face out at the card's next layout, at the size that comes with it (a grid
     * moves a card to a new span and a new size together): never first at the old size.
     */
    var span: GlassSpan = span
        set(v) {
            if (field == v) return
            field = v
            spanChanged = true
            requestLayout()
            invalidate()
        }

    val shape: GlassShape get() = CardFace.shapeOf(span.cols, span.rows)

    private val kindInfo = CardCatalog.kind(kind)

    /** How much its face's contents grow at its [span] ([CardScale]): 1 at and below its kind's design size. */
    val contentScale: Float get() = CardScale.of(kindInfo, span.cols, span.rows)

    var tokens: GlassCardTokens = GlassCardTokens.NIGHT
        set(v) { if (field !== v) { field = v; relayout() } }

    var backdrop: GlassBackdrop? = null
        set(v) { if (field !== v) { field = v; relayout() } }

    /** The owner's style for this card ([CardStyle]); the default draws it as it always was. */
    var style: CardStyle = CardStyle.DEFAULT
        set(v) { if (field != v) { field = v; relayout() } }

    /**
     * The frosted wallpaper a [bare] card reads its ink's tone from ([com.overdrive.glasskit.GlassHost.cardTone]): a
     * host whose own glass draws under the cards leaves [backdrop] null. Null: [backdrop].
     */
    var tone: GlassBackdrop? = null
        set(v) { if (field !== v) { field = v; if (laidBare) relayout() } }

    /**
     * Drawn with no glass behind it: its style's glass is off, its kind allows that ([CardCatalog.Kind.styles]) and its
     * look isn't Clear's flat one (there the card is a flat panel over Clear's own backdrop, not glass over the
     * wallpaper).
     */
    val bare: Boolean get() = !style.glass && bareAllowed && !tokens.flat

    private val bareAllowed = kindInfo?.styles?.contains(CardStyle.Option.GLASS) == true

    /** Device px per design px (the launcher's mock-to-screen scale). */
    var unit: Float = resources.displayMetrics.density
        set(v) { if (field != v && v > 0f) { field = v; relayout() } }

    /** Where the controls' actions go; null shows them but refuses every press. */
    var actions: GlassCardActions? = null

    /** lv2-weather: hears the card come into sight or leave it (its own visibility or an ancestor's, attachment). */
    var onSight: ((Boolean) -> Unit)? = null

    private val glass = CardGlass()
    private val halo = CardHalo()
    /** The bare card's ink is light (on a dark photo) or dark, as last laid out. */
    private var bareLight = true
    private var laidBare = false
    private var layoutGen = 0
    private var haloGen = -1
    private var haloAt = 0L
    private var haloQueued = false
    private val pos = FloatArray(2)
    private var laidX = Float.NaN
    private var laidY = Float.NaN
    private var laidW = 0
    private var laidH = 0
    private var spanChanged = false
    /** Device px per design px for the face as last laid out: [unit] times [contentScale]. */
    private var faceUnit = unit
    private var data: GlassDataSource? = null

    init {
        face.view = this
        face.attachEnv(cardEnv)
        isClickable = false
        isLongClickable = true
    }

    // ── data ─────────────────────────────────────────────────────────────────

    /** Binds what [source] has for the [parts] that changed. */
    internal fun bindData(source: GlassDataSource, parts: Int) {
        data = source
        if (parts and face.parts == 0 && parts != GlassDataSource.ALL) return
        if (width <= 0 || height <= 0) return
        if (face.bind(source, parts)) {
            invalidate()
            contentDescription = face.describe()
        }
    }

    internal fun sample(uptimeMs: Long, kmh: Float, kw: Float) {
        // lv2-fixmisc: a card not laid out yet keeps the sample too (its face formats when laid out). It was dropped,
        // so a card made after the last sample (the Drive layout while parked: no new one comes) showed "–" for 0.
        if (face.sample(uptimeMs, kmh, kw) && width > 0) invalidate()
    }

    internal fun hasData(source: GlassDataSource) = face.hasData(source)

    /** The language changed: labels are looked up again. */
    internal fun relocalize() = relayout()

    /** lv2-units: the host's display units changed: the face forgets what it bound and formats it all again. */
    internal fun unitsChanged() {
        face.unitsChanged()
        relayout()
    }

    /** Asks the ticker for frames (a face's action went out). */
    fun frames() = requestFrames()

    // ── layout ───────────────────────────────────────────────────────────────

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(getDefaultSize(suggestedMinimumWidth, widthMeasureSpec), getDefaultSize(suggestedMinimumHeight, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        CardGlass.windowOffset(this, pos)
        if (spanChanged || width != laidW || height != laidH || pos[0] != laidX || pos[1] != laidY) relayout()
    }

    private fun relayout() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        CardGlass.windowOffset(this, pos)
        laidW = w; laidH = h; laidX = pos[0]; laidY = pos[1]
        spanChanged = false
        var t = tokens
        // car values: a round tile's glass is the circle in the middle of its cells
        val round = style.tile.circle && span.cols == span.rows && (kindInfo === CardCatalog.VALUE || kindInfo === CardCatalog.CONTROL)
        val d = min(w, h).toFloat()
        roundDx = if (round) (w - d) / 2f else 0f
        roundDy = if (round) (h - d) / 2f else 0f
        val radius = if (round) d / 2f else t.radius * unit
        if (round) glass.layout(d, d, radius, t, unit, backdrop, pos[0] + roundDx, pos[1] + roundDy)
        else glass.layout(w.toFloat(), h.toFloat(), radius, t, unit, backdrop, pos[0], pos[1])
        val bare = this.bare
        if (bare) {
            bareLight = CardBare.lightInk(luminanceUnder(w, h), t)
            t = CardBare.tokens(t, bareLight)
        } else if (laidBare) {
            halo.release()
        }
        laidBare = bare
        layoutGen++
        // the face's contents grow with a card past its kind's design size; its glass keeps the host's unit
        faceUnit = unit * contentScale
        face.configure(this, w.toFloat(), h.toFloat(), span.cols, span.rows, t, faceUnit, cardEnv, style, bare, radius)
        data?.let { face.bind(it, GlassDataSource.ALL) }
        contentDescription = face.describe()
        invalidate()
    }

    override fun onThemeChanged() = relayout()

    // the env's carLive the face last heard
    private var faceLive = cardEnv.carLive

    /**
     * The mean luminance (0..1) of the frost under this [w]×[h] card at its window position ([pos]), from a few dozen of
     * its pixels; NaN without a frost to read.
     */
    private fun luminanceUnder(w: Int, h: Int): Float {
        val b = tone ?: backdrop ?: return Float.NaN
        val bmp = b.bitmap
        if (bmp.isRecycled || bmp.config == Bitmap.Config.HARDWARE || b.screenW <= 0 || b.screenH <= 0) return Float.NaN
        val sx = bmp.width / b.screenW.toFloat()
        val sy = bmp.height / b.screenH.toFloat()
        var sum = 0f
        var n = 0
        for (j in 0 until SAMPLE_ROWS) for (i in 0 until SAMPLE_COLS) {
            val x = ((pos[0] + (i + .5f) * w / SAMPLE_COLS) * sx).toInt()
            val y = ((pos[1] + (j + .5f) * h / SAMPLE_ROWS) * sy).toInt()
            if (x < 0 || y < 0 || x >= bmp.width || y >= bmp.height) continue
            sum += CardColor.luminance(bmp.getPixel(x, y))
            n++
        }
        return if (n == 0) Float.NaN else sum / n
    }

    override fun envChanged() {
        face.onHidden(cardEnv.hidden || !inSight)
        if (faceLive != cardEnv.carLive) {
            faceLive = cardEnv.carLive
            if (width > 0 && height > 0 && face.carLiveChanged()) contentDescription = face.describe()
        }
        super.envChanged()
        if (cardEnv.hidden) scheduleFaceFrame() // lv2-weather: the face's own loop stops with the host
    }

    // ── drawing ──────────────────────────────────────────────────────────────

    override fun animate(nowMs: Long, dt: Float): Boolean = face.animate(nowMs)

    // a card draws itself in onDraw; the glass widget's baked passes are not used
    override fun drawBack(c: Canvas) {}
    override fun drawLive(c: Canvas, nowMs: Long) {}
    override fun drawFront(c: Canvas) {}

    // a round tile's circle offset in its cells
    private var roundDx = 0f
    private var roundDy = 0f

    override fun onDraw(c: Canvas) {
        val bare = laidBare
        if (bare) {
            bakeHalo()
            halo.draw(c)
        } else {
            if (roundDx != 0f || roundDy != 0f) {
                c.save(); c.translate(roundDx, roundDy)
                glass.drawShadow(c)
                glass.drawBody(c)
                c.restore()
            } else {
                glass.drawShadow(c)
                glass.drawBody(c)
            }
        }
        face.beginDraw()
        face.draw(c)
        face.drawCaption(c)
        if (face.coversGlass && !bare) {
            if (roundDx != 0f || roundDy != 0f) { c.save(); c.translate(roundDx, roundDy); glass.drawEdge(c); c.restore() }
            else glass.drawEdge(c)
        }
        scheduleFaceFrame()
    }

    // ── a card with no glass: its halo ─────────────────────────────────────────────────────

    /**
     * The halo of what the face draws now: baked at once after a layout, else at most every [HALO_MIN_MS] (a speed
     * that changes several times a second redraws its figures at once and its halo a moment later).
     */
    private fun bakeHalo() {
        val now = SystemClock.uptimeMillis()
        val since = now - haloAt
        if (haloGen == layoutGen && since in 0 until HALO_MIN_MS) {
            if (!haloQueued) {
                haloQueued = true
                postDelayed(haloAgain, HALO_MIN_MS - since)
            }
            return
        }
        halo.bake(face, width, height, faceUnit, bareLight)
        haloGen = layoutGen
        haloAt = now
    }

    private val haloAgain = Runnable {
        haloQueued = false
        haloAt = 0L
        invalidate()
    }

    // ── lv2-weather: a face's own slow loop, off the shared ticker ───────────────────────────

    private val faceFrame = Runnable {
        faceFrameQueued = false
        invalidate()
    }
    private var faceFrameQueued = false
    private var inSight = true

    /** The next frame of the face's own loop, at its interval, while the card is attached, in sight and live. */
    private fun scheduleFaceFrame() {
        val ms = if (isAttachedToWindow && inSight && !cardEnv.hidden) face.frameIntervalMs() else 0L
        if (ms <= 0L) {
            if (faceFrameQueued) { removeCallbacks(faceFrame); faceFrameQueued = false }
            return
        }
        if (!faceFrameQueued) {
            faceFrameQueued = true
            postOnAnimationDelayed(faceFrame, ms)
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (inSight == isVisible) return
        inSight = isVisible
        face.onHidden(!isVisible || cardEnv.hidden)
        if (isVisible) invalidate() else scheduleFaceFrame()
        onSight?.invoke(isVisible)
    }

    /** Fades apply alpha per draw: no offscreen layer, and the shadows fade with the card. */
    override fun hasOverlappingRendering() = false

    // ── touch ────────────────────────────────────────────────────────────────

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var downId = -1
    private var tracking = false
    private var longFired = false
    private val longPress = Runnable {
        if (!tracking) return@Runnable
        longFired = true
        val id = downId
        clearPress()
        // lv2-fixmisc: a control can take its own long press (a shortcut key's edit); elsewhere the card's goes on
        if (id >= 0 && face.onLongPress(id)) { performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); invalidate(); return@Runnable }
        performLongClick()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; downAt = SystemClock.uptimeMillis()
                downId = face.hit(e.x, e.y)
                tracking = true
                longFired = false
                if (downId >= 0) { face.pressedId = downId; face.pressedAt = downAt; invalidate() }
                // lv2-fixmisc: a key with its own long press keeps the gesture (the home's edit mode stands down)
                if (downId >= 0 && face.takesLongPress(downId)) parent?.requestDisallowInterceptTouchEvent(true)
                // car controls: a hold to confirm runs its own time, and its ring fills meanwhile
                val hold = if (downId >= 0) face.holdMs(downId) else 0L
                if (hold > 0L) frames()
                postDelayed(longPress, if (hold > 0L) hold else longPressMs)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (tracking && (abs(e.x - downX) > slop || abs(e.y - downY) > slop)) {
                    tracking = false
                    removeCallbacks(longPress)
                    clearPress()
                }
                return tracking
            }
            // a second finger (a palm, a hand brushing the screen) is not a tap: nothing fires when they lift
            MotionEvent.ACTION_POINTER_DOWN -> {
                tracking = false
                removeCallbacks(longPress)
                clearPress()
                return true
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                val was = tracking && !longFired
                tracking = false
                val id = downId
                clearPress()
                if (!was) return true
                if (id >= 0 && face.hit(e.x, e.y) == id) {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    face.onTap(id)
                    invalidate()
                } else if (id < 0) {
                    if (face.onTapCard()) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                tracking = false
                clearPress()
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    private fun clearPress() {
        if (face.pressedId >= 0) { face.pressedId = -1; face.pressedAt = 0L; invalidate() }
        downId = -1
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(longPress)
        removeCallbacks(faceFrame) // lv2-weather
        faceFrameQueued = false
        removeCallbacks(haloAgain)
        haloQueued = false
        tracking = false
        clearPress()
        super.onDetachedFromWindow()
    }

    companion object {
        // the nominal design size the glass engine keeps for a card; the card itself is its cell area
        private const val DESIGN_W = 272f
        private const val DESIGN_H = 184f
        /** The frost read under a bare card for its ink: this many columns and rows of pixels. */
        private const val SAMPLE_COLS = 12
        private const val SAMPLE_ROWS = 5
        /** A bare card's halo bakes again at most this often while its face keeps changing, ms. */
        private const val HALO_MIN_MS = 250L
    }
}
