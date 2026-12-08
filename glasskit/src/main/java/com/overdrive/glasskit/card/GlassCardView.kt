package com.overdrive.glasskit.card

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import com.overdrive.app.overlay.glass.GlassEnv
import com.overdrive.app.overlay.glass.GlassFonts
import com.overdrive.app.overlay.glass.GlassTicker
import com.overdrive.app.overlay.glass.GlassWidgetView
import com.overdrive.glasskit.GlassDataSource
import com.overdrive.glasskit.GlassShape
import com.overdrive.glasskit.GlassSpan
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * A home grid card: one widget kind laid out for its span ([span]) in the grid's own glass ([GlassCardTokens],
 * frosted by [backdrop]), drawn by its [face]. The view is exactly its cell area; the shadows fall outside it, so the
 * grid must not clip. Nothing redraws while idle: a data change invalidates once, and frames run only while a
 * control's action is out or its outcome flashes, through the host's ticker (and its frame cap).
 *
 * It is a [GlassWidgetView], so a [com.overdrive.glasskit.GlassHost] makes, feeds, pauses, fogs and releases it
 * like any glass widget; only its look is the grid's. Main thread.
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

    var span: GlassSpan = span
        set(v) { if (field != v) { field = v; relayout() } }

    val shape: GlassShape get() = CardFace.shapeOf(span.cols, span.rows)

    var tokens: GlassCardTokens = GlassCardTokens.NIGHT
        set(v) { if (field !== v) { field = v; relayout() } }

    var backdrop: GlassBackdrop? = null
        set(v) { if (field !== v) { field = v; relayout() } }

    /** Device px per design px (the launcher's mock-to-screen scale). */
    var unit: Float = resources.displayMetrics.density
        set(v) { if (field != v && v > 0f) { field = v; relayout() } }

    /** Where the controls' actions go; null shows them but refuses every press. */
    var actions: GlassCardActions? = null

    /** lv2-weather: hears the card come into sight or leave it (its own visibility or an ancestor's, attachment). */
    var onSight: ((Boolean) -> Unit)? = null

    private val glass = CardGlass()
    private val pos = FloatArray(2)
    private var laidX = Float.NaN
    private var laidY = Float.NaN
    private var laidW = 0
    private var laidH = 0
    private var data: GlassDataSource? = null

    init {
        face.view = this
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
        if (width != laidW || height != laidH || pos[0] != laidX || pos[1] != laidY) relayout()
    }

    private fun relayout() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        CardGlass.windowOffset(this, pos)
        laidW = w; laidH = h; laidX = pos[0]; laidY = pos[1]
        val t = tokens
        glass.layout(w.toFloat(), h.toFloat(), t.radius * unit, t, unit, backdrop, pos[0], pos[1])
        face.configure(this, w.toFloat(), h.toFloat(), span.cols, span.rows, t, unit, cardEnv)
        data?.let { face.bind(it, GlassDataSource.ALL) }
        fogReady = false
        contentDescription = face.describe()
        invalidate()
    }

    override fun onThemeChanged() = relayout()

    override fun envChanged() {
        face.onHidden(cardEnv.hidden || !inSight)
        super.envChanged()
        if (cardEnv.hidden) scheduleFaceFrame() // lv2-weather: the face's own loop stops with the host
    }

    // ── drawing ──────────────────────────────────────────────────────────────

    override fun animate(nowMs: Long, dt: Float): Boolean = face.animate(nowMs)

    // a card draws itself in onDraw; the glass widget's baked passes are not used
    override fun drawBack(c: Canvas) {}
    override fun drawLive(c: Canvas, nowMs: Long) {}
    override fun drawFront(c: Canvas) {}

    override fun onDraw(c: Canvas) {
        glass.drawShadow(c)
        glass.drawBody(c)
        if (fogged) {
            val save = c.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), stalePaint)
            face.draw(c)
            if (face.coversGlass) glass.drawEdge(c)
            c.restoreToCount(save)
            drawFog(c)
        } else {
            face.draw(c)
            if (face.coversGlass) glass.drawEdge(c)
        }
        scheduleFaceFrame()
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
        val ms = if (isAttachedToWindow && inSight && !cardEnv.hidden && !fogged) face.frameIntervalMs() else 0L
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

    /** Stale and showing it: a card on the host's own data stays live when core is away. */
    private val fogged get() = stale && !face.ownData

    // stale: the content dims and desaturates under fogged glass, with when it was last seen
    private val stalePaint = Paint().apply {
        colorFilter = ColorMatrixColorFilter(ColorMatrix().apply {
            setSaturation(0.08f)
            postConcat(ColorMatrix(floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 0.42f, 0f)))
        })
    }
    private val fogPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fogPlate = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fogText = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val fogIcon = iconPaint()
    private val fogRect = RectF()
    private var fogReady = false
    private var fogMin = Int.MIN_VALUE
    private var fogLabel = ""

    private fun drawFog(c: Canvas) {
        val t = tokens
        val w = width.toFloat()
        val h = height.toFloat()
        if (!fogReady) {
            fogReady = true
            val fog = if (t.light) 0xFFFFFFFF.toInt() else t.tint(0xFFB2C2BC.toInt())
            fogPlate.color = CardColor.alpha(if (t.light) 0xFFFFFFFF.toInt() else t.tint(0xFF08100D.toInt()), .84f)
            val a = if (t.light) .5f else .26f
            fogPaint.shader = RadialGradient(w * .3f, h * .2f, max(w, h) * 1.1f,
                intArrayOf(CardColor.alpha(fog, a * .8f), CardColor.alpha(fog, a * 1.2f)), null, Shader.TileMode.CLAMP)
            fogText.typeface = GlassFonts.get(context, 600)
            fogText.textSize = 16f * unit
            fogText.fontFeatureSettings = "'tnum' 1"
            fogIcon.strokeWidth = 1.8f * unit
        }
        c.drawRoundRect(0f, 0f, w, h, glass.radius, glass.radius, fogPaint)
        if (cardEnv.lastSeenMin != fogMin) { fogMin = cardEnv.lastSeenMin; fogLabel = lastSeenText(fogMin) }
        // the plate: a clock and "Last seen …", low in the card (centred on a one-row card)
        val tw = fogText.measureText(fogLabel)
        val ph = min(34f * unit, h - 8f * unit)
        val pw = min(w - 16f * unit, tw + (12f + 16f + 8f + 14f) * unit)
        val cy = if (shape == GlassShape.PILL || shape == GlassShape.STRIP) h / 2f else h - 14f * unit - ph / 2f
        fogRect.set(w / 2f - pw / 2f, cy - ph / 2f, w / 2f + pw / 2f, cy + ph / 2f)
        c.drawRoundRect(fogRect, ph / 2f, ph / 2f, fogPlate)
        fogIcon.color = CardColor.alpha(t.ink, .75f)
        val ix = fogRect.left + 12f * unit + 8f * unit
        c.drawCircle(ix, cy, 7.5f * unit, fogIcon)
        c.drawLine(ix, cy - 4.2f * unit, ix, cy, fogIcon)
        c.drawLine(ix, cy, ix + 3f * unit, cy + 2f * unit, fogIcon)
        fogText.color = t.ink
        val avail = fogRect.right - 12f * unit - (ix + 16f * unit)
        if (avail > 0f) c.drawText(fogLabel, ix + 16f * unit, fogText.baselineFor(cy), fogText)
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
        if (id >= 0 && !fogged && face.onLongPress(id)) { performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); invalidate(); return@Runnable }
        performLongClick()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; downAt = SystemClock.uptimeMillis()
                downId = if (fogged) -1 else face.hit(e.x, e.y)
                tracking = true
                longFired = false
                if (downId >= 0) { face.pressedId = downId; invalidate() }
                // lv2-fixmisc: a key with its own long press keeps the gesture (the home's edit mode stands down)
                if (downId >= 0 && face.takesLongPress(downId)) parent?.requestDisallowInterceptTouchEvent(true)
                postDelayed(longPress, longPressMs)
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
                } else if (id < 0 && !fogged) {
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
        if (face.pressedId >= 0) { face.pressedId = -1; invalidate() }
        downId = -1
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(longPress)
        removeCallbacks(faceFrame) // lv2-weather
        faceFrameQueued = false
        tracking = false
        clearPress()
        super.onDetachedFromWindow()
    }

    companion object {
        // the nominal design size the glass engine keeps for a card; the card itself is its cell area
        private const val DESIGN_W = 272f
        private const val DESIGN_H = 184f
    }
}
