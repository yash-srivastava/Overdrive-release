package com.overdrive.app.navmap.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.text.format.DateFormat
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewGroup
import com.overdrive.app.overlay.glass.GlassColor
import com.overdrive.app.overlay.glass.GlassTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * A trip-bar key (SPEC §6, sized by [HudMetrics]): neutral key glass, the End key's red glass, or lit accent glass
 * while selected. Glass smaller than 48 dp still takes touches over 48 dp (HudPanelView.inGlass).
 */
class HudKeyView internal constructor(context: Context, private val endKey: Boolean) : HudPanelView(context) {

    override val shell = HudShell(HudShadows.KEY).apply {
        radiusTop = 16f; radiusBottom = 16f
        front = HudShell.Front.KEY
        body = if (endKey) HudShell.Body.END else HudShell.Body.KEY
    }

    private var icon: Drawable? = null
    private var label = ""
    private var labelW = 0f
    private val labelPaint = HudType.paint(context, 700, 17f, 0.01f).apply { color = HudColors.WHITE }

    /** Selected (Overview while the overview is up): lit accent glass with a white icon. */
    var lit = false
        internal set(v) {
            if (field == v || endKey) return
            field = v
            shell.body = if (v) HudShell.Body.CTA else HudShell.Body.KEY
            tintIcon(); invalidate()
        }

    init {
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    internal fun setIcon(d: Drawable?) { icon = d; tintIcon(); invalidate() }

    internal fun setLabel(text: String) {
        label = text; labelW = labelPaint.measureText(text)
        requestLayout(); invalidate()
    }

    override fun onThemeChanged() = tintIcon()

    override fun onMetricsChanged() {
        val m = metrics
        labelPaint.textSize = max(1f, m.endLabelSp)
        if (label.isNotEmpty()) labelW = labelPaint.measureText(label)
        val r = m.keySize / 3f
        shell.radiusTop = r; shell.radiusBottom = r
    }

    private fun tintIcon() { icon?.setTint(if (endKey || lit) HudColors.WHITE else theme.text) }

    private val endIcon get() = metrics.keyIcon * 0.8f
    private val endGap get() = metrics.keySize * 0.13f
    private val endPad get() = metrics.keySize * 0.3f
    private val showLabel get() = endKey && metrics.endLabelSp > 0f && label.isNotEmpty()

    override fun computePanel() {
        val k = metrics.keySize
        panelH = k
        panelW = if (showLabel) max(k * 1.85f, endPad * 2f + endIcon + endGap + labelW) else k
    }

    override fun drawContent(c: Canvas) {
        val ic = icon
        val k = metrics.keySize
        if (!showLabel) {
            val s = if (endKey) endIcon else metrics.keyIcon
            ic?.let { val o = (k - s) / 2f; val x = (panelW - s) / 2f; it.setBounds(x.toInt(), o.toInt(), (x + s).toInt(), (o + s).toInt()); it.draw(c) }
            return
        }
        val x = (panelW - (endIcon + endGap + labelW)) / 2f
        val iy = (k - endIcon) / 2f
        ic?.let { it.setBounds(x.toInt(), iy.toInt(), (x + endIcon).toInt(), (iy + endIcon).toInt()); it.draw(c) }
        val lh = HudType.normal(metrics.endLabelSp)
        c.drawText(label, x + endIcon + endGap, HudType.baseline(labelPaint, (k - lh) / 2f, lh), labelPaint)
    }
}

/**
 * The trip bar (SPEC §6, sized by [HudMetrics]): ARRIVE time, remaining time · distance, the traffic delay pill, and
 * the Mute, Overview and End keys. Its glass is as wide as its content (the layout may give less: the gaps tighten,
 * then the remaining line shrinks). [compact] (the cluster) drops the label and the keys and sizes the glass to its
 * text.
 */
class TripBarView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ViewGroup(context, attrs) {

    private val density = resources.displayMetrics.density
    internal var uiScale = 1f
        private set
    private val u get() = density * uiScale
    private var theme: GlassTheme = GlassTheme.NIGHT
    internal var metrics: HudMetrics = HudMetrics.EXPANDED
        private set
    private var metricsSet = false

    internal val shell = HudShell(HudShadows.PANEL).apply { tint = 0.88f; radiusTop = 20f; radiusBottom = 20f }
    val muteKey = HudKeyView(context, false)
    val overviewKey = HudKeyView(context, false)
    val endKey = HudKeyView(context, true)

    internal var compact = false
        set(v) {
            if (field == v) return
            field = v
            val vis = if (v) GONE else VISIBLE
            muteKey.visibility = vis; overviewKey.visibility = vis; endKey.visibility = vis
            applySizes(); shell.invalidate(); requestLayout(); invalidate()
        }

    private val arrivePaint = HudType.paint(context, 600, 11f, 0.1f)
    private val timePaint = HudType.paint(context, 600, 26f, -0.005f)
    private val ampmPaint = HudType.paint(context, 600, 13f)
    private val mainPaint = HudType.paint(context, 600, 19f)
    private val dotPaint = HudType.paint(context, 600, 19f)
    private val delayPaint = HudType.paint(context, 700, 13f)
    private val pillFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pillRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f }
    private val pillDot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pillDotRing = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sepPaint = Paint()
    private val pillRect = RectF()

    private var labels: HudLabels? = null
    private var arriveLabel = ""
    private var dotText = ""

    // last bound values (re-formatted on a unit or clock-format change) and the keys of what is shown
    private var arriveAt = 0L
    private var remainS = 0.0
    private var remainM = 0.0
    private var delayS: Double? = null
    private var imperial = false
    private var bound = false
    private var arriveMinute = Long.MIN_VALUE
    private var remainMin = Long.MIN_VALUE
    private var distKey = Long.MIN_VALUE
    private var delayMin = Long.MIN_VALUE
    private var clock24: Boolean? = null

    private var timeText = ""
    private var ampm = ""
    private var ampmFirst = false
    private var durText = ""
    private var distText = ""
    private var delayText = ""

    // layout in dp, from the glass's top-left
    private var panelW = 560f
    private var panelH = 64f
    private var etaX = 20f
    private var etaW = 0f
    private var timeW = 0f
    private var ampmW = 0f
    private var sepX = 0f
    private var sepMargin = 16f
    private var remainX = 0f
    private var durW = 0f
    private var dotW = 0f
    private var distW = 0f
    private var mainScale = 1f
    private var showDist = true
    private var showRemain = true
    private var pillW = 0f
    private var keysW = 0f
    /** The glass width the content wants, from the last measure (dp). */
    internal var contentWidthDp = 0f
        private set

    init {
        setWillNotDraw(false)
        clipChildren = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        addView(muteKey); addView(overviewKey); addView(endKey)
        applySizes()
        applyColors()
    }

    internal fun setup(labels: HudLabels, mute: Drawable, overview: Drawable, end: Drawable) {
        this.labels = labels
        arriveLabel = labels.s.arrive.uppercase(Locale.getDefault())
        dotText = "·"
        muteKey.setIcon(mute)
        overviewKey.setIcon(overview)
        endKey.setIcon(end)
        endKey.setLabel(labels.s.end)
        endKey.contentDescription = labels.s.cdEnd
        overviewKey.contentDescription = labels.s.cdOverview
        muteKey.contentDescription = labels.s.cdMute
    }

    internal fun applyScale(s: Float): Boolean {
        if (s == uiScale) return false
        uiScale = s
        shell.invalidate()
        muteKey.applyScale(s); overviewKey.applyScale(s); endKey.applyScale(s)
        invalidate()
        return true
    }

    /** Returns true if the tokens changed; the caller lays out again. */
    internal fun applyMetrics(m: HudMetrics): Boolean {
        if (metricsSet && m === metrics) return false
        metricsSet = true
        metrics = m
        shell.shadowScale = m.shadowScale
        shell.invalidate()
        muteKey.applyMetrics(m); overviewKey.applyMetrics(m); endKey.applyMetrics(m)
        applySizes()
        requestLayout(); invalidate()
        return true
    }

    fun setNight(night: Boolean) = setTheme(GlassTheme.of(night))

    /** The map's glass ([HudPanelView.setTheme]); the delay pill in its slow colour ([com.overdrive.app.navmap.glass.TrafficColours]). */
    fun setTheme(t: GlassTheme) {
        if (theme === t) return
        theme = t
        shell.invalidate()
        muteKey.setTheme(t); overviewKey.setTheme(t); endKey.setTheme(t)
        applyColors(); invalidate()
    }

    internal fun setMuted(muted: Boolean, icon: Drawable) {
        muteKey.setIcon(icon)
        labels?.let { muteKey.contentDescription = if (muted) it.s.cdUnmute else it.s.cdMute }
    }

    internal fun setOverview(active: Boolean) {
        overviewKey.lit = active
        labels?.let { overviewKey.contentDescription = if (active) it.s.cdOverviewExit else it.s.cdOverview }
    }

    internal fun setImperial(imperial: Boolean) {
        if (imperial == this.imperial) return
        this.imperial = imperial
        if (bound) bind(arriveAt, remainS, remainM, delayS, imperial)
    }

    /** Returns false when every shown string is unchanged. */
    internal fun bind(arriveAtMs: Long, remainingS: Double, remainingM: Double, delay: Double?, imperial: Boolean): Boolean {
        val l = labels ?: return false
        arriveAt = arriveAtMs; remainS = remainingS; remainM = remainingM; delayS = delay; this.imperial = imperial; bound = true
        val minute = Math.floorDiv(arriveAtMs, 60_000L)
        val rm = HudFormat.minutes(remainingS)
        val dk = HudFormat.distanceKey(remainingM, imperial)
        val dm = if (delay == null || delay < 30.0) 0L else HudFormat.minutes(delay)
        val is24 = DateFormat.is24HourFormat(context)
        if (minute == arriveMinute && rm == remainMin && dk == distKey && dm == delayMin && is24 == clock24) return false
        if (minute != arriveMinute || is24 != clock24) formatClock(arriveAtMs, is24)
        arriveMinute = minute; remainMin = rm; distKey = dk; delayMin = dm; clock24 = is24
        durText = l.duration(rm)
        distText = l.distance(dk)
        delayText = if (dm > 0) String.format(l.s.delay, l.duration(dm)) else ""
        contentDescription = buildString {
            append(String.format(l.s.cdTrip, if (ampm.isEmpty()) timeText else if (ampmFirst) "$ampm $timeText" else "$timeText $ampm", durText, distText))
            if (dm > 0) append(", ").append(String.format(l.s.cdDelay, l.duration(dm)))
        }
        requestLayout()
        invalidate()
        return true
    }

    private fun formatClock(ms: Long, is24: Boolean) {
        val locale = Locale.getDefault()
        val date = Date(ms)
        try {
            val pattern = DateFormat.getBestDateTimePattern(locale, if (is24) "Hm" else "hm")
            val main = stripDayPeriod(pattern)
            timeText = SimpleDateFormat(main, locale).format(date)
            ampm = if (is24) "" else SimpleDateFormat("a", locale).format(date)
            ampmFirst = pattern.trim().let { it.startsWith("a") || it.startsWith("B") || it.startsWith("b") }
        } catch (_: RuntimeException) {
            timeText = SimpleDateFormat(if (is24) "HH:mm" else "h:mm", locale).format(date)
            ampm = if (is24) "" else SimpleDateFormat("a", locale).format(date)
            ampmFirst = false
        }
    }

    // the day period is drawn smaller beside the time; quoted literals are kept as they are
    private fun stripDayPeriod(pattern: String): String {
        val out = StringBuilder()
        var quoted = false
        for (ch in pattern) {
            if (ch == '\'') quoted = !quoted
            if (!quoted && (ch == 'a' || ch == 'b' || ch == 'B')) continue
            out.append(ch)
        }
        return out.toString().trim()
    }

    private fun applyColors() {
        val t = theme
        arrivePaint.color = t.text2
        timePaint.color = t.text
        ampmPaint.color = t.text2
        mainPaint.color = t.text
        dotPaint.color = t.text3
        // the traffic delay: slow's colours, as its stretch of the route shows them (out of the accent's way)
        val slow = com.overdrive.app.navmap.glass.MapGlassPalette.of(t).traffic
        delayPaint.color = slow.slowTone
        pillFill.color = GlassColor.alpha(slow.slowGlow, 0.17f)
        pillRing.color = GlassColor.alpha(slow.slowGlow, 0.42f)
        pillDot.color = slow.slowGlow
        pillDotRing.color = GlassColor.alpha(slow.slowGlow, 0.25f)
        sepPaint.shader = null
    }

    // the cluster summary keeps its own sizes; the head-unit bar follows the size class
    private val legacyCompact get() = compact && metrics === HudMetrics.CLUSTER
    private val timeSp get() = if (legacyCompact) 30f else metrics.etaSp
    private val remainSp get() = if (legacyCompact) 22f else metrics.remainSp
    private val delaySp get() = if (legacyCompact) 15f else metrics.delaySp
    private val barH get() = if (!compact) metrics.barH else if (legacyCompact) COMPACT_H else max(36f, metrics.barH * 0.8f)
    private val labelShown get() = !compact && metrics.etaLabelSp > 0f
    private val stackedPill get() = !compact && metrics.barH >= 56f

    private fun applySizes() {
        val m = metrics
        timePaint.textSize = timeSp
        ampmPaint.textSize = if (legacyCompact) 15f else m.ampmSp
        mainPaint.textSize = remainSp
        dotPaint.textSize = mainPaint.textSize
        delayPaint.textSize = delaySp
        arrivePaint.textSize = max(1f, m.etaLabelSp)
        val r = if (legacyCompact) COMPACT_R else if (compact) barH * 0.4f else m.barR
        shell.radiusTop = r; shell.radiusBottom = r
        sepPaint.shader = null
    }

    // positions every part in dp; [width] is the glass width the parent gave, or 0 to size to the text
    private fun layoutContent(width: Float) {
        val m = metrics
        panelH = barH
        timeW = timePaint.measureText(timeText)
        ampmW = if (ampm.isEmpty()) 0f else ampmPaint.measureText(ampm) + 0.15f * timeSp
        etaW = if (labelShown) max(arrivePaint.measureText(arriveLabel), timeW + ampmW) else timeW + ampmW
        mainPaint.textSize = remainSp
        dotPaint.textSize = mainPaint.textSize
        durW = mainPaint.measureText(durText)
        dotW = dotPaint.measureText(dotText) + 2f * 0.22f * mainPaint.textSize
        distW = mainPaint.measureText(distText)
        pillW = if (delayText.isEmpty()) 0f else pillWidth()
        keysW = if (compact) 0f else muteKey.glassWidthPx / u + overviewKey.glassWidthPx / u + endKey.glassWidthPx / u + 2f * m.keyGap
        etaX = if (legacyCompact) 20f else if (compact) m.cardPadX + 2f else m.cardPadX + 4f
        sepMargin = if (legacyCompact) 14f else m.gap
        val padR = if (legacyCompact) 20f else if (compact) etaX else (barH - m.keySize) / 2f
        showDist = true
        showRemain = true
        mainScale = 1f
        val spacer = if (compact) 0f else m.gap
        fun need(): Float {
            val rest = if (showRemain) sepMargin * 2f + SEP_W + remainWidth() * mainScale else 0f
            return etaX + etaW + rest + spacer + keysW + padR
        }
        contentWidthDp = need()
        if (compact) {
            panelW = contentWidthDp
        } else {
            panelW = if (width > 0f) width else contentWidthDp
            // too narrow: the gaps tighten, the remaining line shrinks, then the distance and the time left go
            if (need() > panelW) sepMargin -= min((need() - panelW) / 2f, sepMargin - 6f)
            if (need() > panelW) {
                val line = remainWidth()
                mainScale = max(0.8f, 1f - (need() - panelW) / max(1f, line))
            }
            if (need() > panelW) { showDist = false; mainScale = 1f }
            if (need() > panelW) showRemain = false
        }
        sepX = etaX + etaW + sepMargin
        remainX = sepX + SEP_W + sepMargin
    }

    private fun remainWidth(): Float {
        val line = durW + (if (showDist) dotW + distW else 0f)
        return when {
            pillW <= 0f -> line
            stackedPill -> max(line, pillW)
            else -> line + pillGap + pillW
        }
    }

    private val pillGap get() = 0.6f * delaySp

    private fun pillWidth(): Float {
        val d = delaySp
        return d * 0.47f + d * 0.47f + d * 0.37f + delayPaint.measureText(delayText) + d * 0.58f
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val padW = (shell.padL + shell.padR) * u
        val specW = MeasureSpec.getSize(widthMeasureSpec)
        val exact = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY
        val keySpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        muteKey.measure(keySpec, keySpec); overviewKey.measure(keySpec, keySpec); endKey.measure(keySpec, keySpec)
        layoutContent(if (!compact && exact) (specW - padW) / u else 0f)
        setMeasuredDimension(
            if (!compact && exact) specW else ceil(panelW * u + padW).toInt(),
            ceil((panelH + shell.padT + shell.padB) * u).toInt()
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        if (compact) return
        val m = metrics
        val gx = shell.padL * u; val gy = shell.padT * u
        var right = panelW - (panelH - m.keySize) / 2f
        for (k in arrayOf(endKey, overviewKey, muteKey)) {
            val kw = k.glassWidthPx / u
            val left = right - kw
            val top = (panelH - m.keySize) / 2f
            val vx = (gx + left * u - k.padLeftPx).toInt()
            val vy = (gy + top * u - k.padTopPx).toInt()
            k.layout(vx, vy, vx + k.measuredWidth, vy + k.measuredHeight)
            right = left - m.keyGap
        }
    }

    override fun onDraw(c: Canvas) {
        shell.update(width, height, panelW, panelH, u, theme)
        shell.drawBack(c)
        c.save()
        c.clipPath(shell.path)
        c.translate(shell.panel.left, shell.panel.top)
        c.scale(u, u)
        drawText(c)
        c.restore()
    }

    override fun dispatchDraw(c: Canvas) {
        c.save()
        c.clipPath(shell.path)
        super.dispatchDraw(c)
        c.restore()
        shell.drawFront(c)
    }

    private fun drawText(c: Canvas) {
        if (timeText.isEmpty()) return
        val h = panelH
        val tsp = timeSp
        if (!labelShown) {
            val lh = tsp * 0.95f
            drawClock(c, etaX, HudType.baseline(timePaint, (h - lh) / 2f, lh))
        } else {
            val lsp = metrics.etaLabelSp
            val lblH = HudType.normal(lsp)
            val timeH = tsp * 0.95f
            val top = (h - (lblH + 1f + timeH)) / 2f
            c.drawText(arriveLabel, etaX, HudType.baseline(arrivePaint, top, lblH), arrivePaint)
            drawClock(c, etaX, HudType.baseline(timePaint, top + lblH + 1f, timeH))
        }
        if (!showRemain) return
        val sepH = h * (if (legacyCompact) 0.56f else 0.5f)
        if (sepPaint.shader == null) {
            val t3 = theme.text3
            sepPaint.shader = LinearGradient(0f, (h - sepH) / 2f, 0f, (h + sepH) / 2f,
                intArrayOf(GlassColor.clear(t3), t3, GlassColor.clear(t3)), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        }
        c.drawRect(sepX, (h - sepH) / 2f, sepX + SEP_W, (h + sepH) / 2f, sepPaint)

        val mainH = mainPaint.textSize
        val pillH = pillHeight()
        val stacked = stackedPill && pillW > 0f
        val pillGapY = 0.28f * mainH
        val mainTop = if (stacked) (h - (mainH + pillGapY + pillH)) / 2f else (h - mainH) / 2f
        val base = HudType.baseline(mainPaint, mainTop, mainH)
        c.save()
        if (mainScale < 1f) { c.translate(remainX, base); c.scale(mainScale, mainScale); c.translate(-remainX, -base) }
        var x = remainX
        c.drawText(durText, x, base, mainPaint); x += durW
        if (showDist) {
            c.drawText(dotText, x + 0.22f * mainPaint.textSize, base, dotPaint); x += dotW
            c.drawText(distText, x, base, mainPaint)
        }
        c.restore()
        if (pillW > 0f) {
            val line = (durW + (if (showDist) dotW + distW else 0f)) * mainScale
            val px = if (stacked) remainX else remainX + line + pillGap
            val py = if (stacked) mainTop + mainH + pillGapY else (h - pillH) / 2f
            drawPill(c, px, py, pillH)
        }
    }

    private fun pillHeight(): Float = delaySp * (1.1f + 0.4f)

    private fun drawClock(c: Canvas, x: Float, base: Float) {
        if (ampm.isEmpty()) { c.drawText(timeText, x, base, timePaint); return }
        if (ampmFirst) {
            c.drawText(ampm, x, base, ampmPaint)
            c.drawText(timeText, x + ampmW, base, timePaint)
        } else {
            c.drawText(timeText, x, base, timePaint)
            c.drawText(ampm, x + timeW + 0.15f * timeSp, base, ampmPaint)
        }
    }

    private fun drawPill(c: Canvas, x: Float, y: Float, ph: Float) {
        val d = delaySp
        pillRect.set(x, y, x + pillW, y + ph)
        c.drawRoundRect(pillRect, ph / 2f, ph / 2f, pillFill)
        pillRect.inset(0.5f, 0.5f)
        c.drawRoundRect(pillRect, ph / 2f, ph / 2f, pillRing)
        val dot = d * 0.47f
        val dotX = x + d * 0.47f + dot / 2f
        val cy = y + ph / 2f
        c.drawCircle(dotX, cy, dot / 2f + d * 0.16f, pillDotRing)
        c.drawCircle(dotX, cy, dot / 2f, pillDot)
        val tx = dotX + dot / 2f + d * 0.37f
        val lh = d * 1.1f
        c.drawText(delayText, tx, HudType.baseline(delayPaint, cy - lh / 2f, lh), delayPaint)
    }

    private fun inGlass(x: Float, y: Float): Boolean {
        shell.place(panelW, panelH, u)
        return shell.panel.contains(x, y)
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN && !inGlass(e.x, e.y)) return false
        return super.dispatchTouchEvent(e)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean = true

    internal fun releaseLayers() {
        shell.release()
        muteKey.releaseLayers(); overviewKey.releaseLayers(); endKey.releaseLayers()
    }

    internal val glassLeftPx get() = shell.padL * u
    internal val glassTopPx get() = shell.padT * u
    internal val glassWidthPx get() = panelW * u
    internal val glassHeightPx get() = panelH * u
    internal val padsWidthPx get() = (shell.padL + shell.padR) * u

    companion object {
        const val COMPACT_H = 50f
        private const val COMPACT_R = 22f
        private const val SEP_W = 1.5f
    }
}
