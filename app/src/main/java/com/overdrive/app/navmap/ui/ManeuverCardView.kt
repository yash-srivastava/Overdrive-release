package com.overdrive.app.navmap.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import com.overdrive.app.overlay.glass.GlassColor
import com.overdrive.app.overlay.glass.GlassFonts
import com.overdrive.app.overlay.glass.unitOval
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * The maneuver card (SPEC §6, sized by [HudMetrics]): angle-true glass turn glyph, distance, verb, street (up to the
 * class's line count), the Towards / exit line and the recessed lane tray. Text is prepared on bind and on a size
 * change; a draw only blits the glyph sprite and draws prepared strings.
 */
class ManeuverCardView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : HudPanelView(context, attrs) {

    override val shell = HudShell(HudShadows.PANEL).apply { tint = 0.9f; radiusTop = 22f; radiusBottom = 22f }

    private var labels: HudLabels? = null
    private var towardsIcon: Drawable? = null

    private val distPaint = HudType.paint(context, 600, 44f, -0.01f)
    private val unitPaint = HudType.paint(context, 500, 20f)
    private val verbPaint = HudType.paint(context, 500, 17f, 0.005f)
    private val streetPaint = HudType.paint(context, 700, 26f, -0.005f)
    private val towPaint = HudType.paint(context, 500, 16f)
    private val towBoldPaint = HudType.paint(context, 600, 16f)
    private val labelFace = GlassFonts.get(context, 700)
    private val spritePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val glyphDst = RectF()

    private var maneuver: HudManeuver? = null
    private var spec: GlyphSpec? = null
    private var sprite: GlyphSprite? = null

    /** The widest glass the layout allows (dp); the card is [HudMetrics.cardW] at most. */
    internal var maxCardW = Float.MAX_VALUE
        set(v) { if (field != v) { field = v; prepareText(); invalidate() } }
    /** Short windows drop the lane tray (MapGeometry.lanesFit). */
    internal var lanesAllowed = true
        set(v) { if (field != v) { field = v; relayoutRows(); invalidate() } }

    private var meters = Double.NaN
    private var imperial = false
    private var distKey = Long.MIN_VALUE
    private var distNum = ""
    private var distUnit = ""
    private var distNumW = 0f

    // the bound texts before fitting, and what is drawn
    private var verbFull = ""
    private var mainFull: String? = null
    private var exitFull = ""
    private var namesFull = ""
    private var verb: CharSequence = ""
    private var street: CharSequence = ""
    private val streetLines = arrayOfNulls<String>(MAX_STREET_LINES)
    private var streetLineCount = 0
    private var towLead = ""
    private var towWord = ""
    private var towNames: CharSequence = ""
    private var towLeadW = 0f
    private var towWordW = 0f

    // lanes, left to right: every arrow drawn, the lit arrows, and 0 dim / 1 usable / 2 best
    private var laneCount = 0
    private val laneDirs = IntArray(MAX_LANES)
    private val laneLit = IntArray(MAX_LANES)
    private val laneLevel = IntArray(MAX_LANES)
    private var lht = false

    // glass width and rows in dp from the glass top
    private var cardW = HudMetrics.EXPANDED.cardW
    private var showStreet = false
    private var showTowards = false
    private var showLanes = false
    private var streetTop = 0f
    private var towardsTop = 0f
    private var trayTop = 0f

    private val trayRect = RectF()
    private val trayPath = Path()
    private val trayEdge = Path()
    private val trayMoved = Path()
    private val trayFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trayShade = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trayLine = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dash = Paint()
    private val pool = Paint(Paint.ANTI_ALIAS_FLAG)
    private var poolShader: RadialGradient? = null
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG)
    private val markRect = RectF()
    private val laneStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 5.2f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val laneHead = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL_AND_STROKE; strokeWidth = 1.6f; strokeJoin = Paint.Join.ROUND
    }
    private var trayPrepared = false

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        applyType()
        applyColors()
    }

    internal fun setup(labels: HudLabels, towardsIcon: Drawable) {
        this.labels = labels
        this.towardsIcon = towardsIcon
    }

    /** Returns false when [m] equals what is already shown. */
    internal fun bind(m: HudManeuver?): Boolean {
        if (m == maneuver) return false
        maneuver = m
        val l = labels
        if (m == null || l == null) { contentDescription = null; invalidate(); return true }
        val newSpec = GlyphSpec.of(m)
        if (newSpec != spec) { spec = newSpec; sprite = null }
        verbFull = l.verb(m)
        mainFull = l.mainLine(m)
        exitFull = l.exitLabel(m)
        namesFull = l.towardsNames(m)
        lht = m.leftHandTraffic
        laneCount = min(m.lanes.size, MAX_LANES)
        var anyBest = false
        for (i in 0 until laneCount) if (m.lanes[i].active != 0) anyBest = true
        for (i in 0 until laneCount) {
            val lane = m.lanes[i]
            val lit = lane.active or lane.valid
            val dirs = (lane.directions or lit) and LaneGlyphs.ALL
            laneDirs[i] = if (dirs == 0) LaneGlyphs.NONE else dirs
            laneLit[i] = lit and LaneGlyphs.ALL
            laneLevel[i] = when {
                lit == 0 -> 0
                lane.active != 0 || !anyBest -> 2
                else -> 1
            }
        }
        contentDescription = buildString {
            append(verbFull)
            mainFull?.let { append(' ').append(it) }
            if (exitFull.isNotEmpty()) append(". ").append(exitFull)
            if (namesFull.isNotEmpty()) append(". ").append(l.s.towards).append(' ').append(namesFull)
        }
        prepareText()
        invalidate()
        return true
    }

    /** ≤ 4 Hz from the frame loop; redraws only when the rounded text changes. */
    internal fun bindDistance(meters: Double, imperial: Boolean): Boolean {
        this.meters = meters; this.imperial = imperial
        val key = HudFormat.distanceKey(meters, imperial)
        if (key == distKey) return false
        distKey = key
        val l = labels ?: return false
        distNum = HudFormat.number(key)
        distUnit = l.distanceUnit(HudFormat.unit(key))
        distNumW = distPaint.measureText(distNum)
        invalidate()
        return true
    }

    internal fun setImperial(imperial: Boolean) {
        if (imperial != this.imperial && !meters.isNaN()) bindDistance(meters, imperial) else this.imperial = imperial
    }

    override fun onMetricsChanged() {
        sprite = null
        trayPrepared = false
        applyType()
        if (distNum.isNotEmpty()) distNumW = distPaint.measureText(distNum)
        prepareText()
    }

    private fun applyType() {
        val m = metrics
        distPaint.textSize = m.distSp
        unitPaint.textSize = m.unitSp
        verbPaint.textSize = max(1f, m.verbSp)
        streetPaint.textSize = m.streetSp
        towPaint.textSize = max(1f, m.towardsSp)
        towBoldPaint.textSize = max(1f, m.towardsSp)
        shell.radiusTop = m.cardR
        shell.radiusBottom = m.cardR
    }

    private val textColX get() = metrics.cardPadX + metrics.glyph + metrics.glyphGap
    private val textColW get() = cardW - metrics.cardPadX - textColX
    private val innerW get() = cardW - 2f * metrics.cardPadX

    // fits the bound texts to the current glass width and tokens
    private fun prepareText() {
        val m = metrics
        cardW = max(MapGeometry.CARD_MIN_W, min(m.cardW, maxCardW))
        streetLineCount = 0
        street = ""
        if (maneuver == null || labels == null) { relayoutRows(); return }
        verb = if (m.verbSp > 0f) ellipsize(verbFull, verbPaint, textColW) else ""
        val main = mainFull
        if (main != null) {
            when {
                m.streetInline -> street = ellipsize(main, streetPaint, textColW)
                m.streetLines <= 1 -> street = ellipsize(main, streetPaint, innerW)
                else -> breakStreet(main, m.streetLines)
            }
        }
        if (m.towardsSp > 0f) {
            val l = labels!!
            towLead = if (exitFull.isNotEmpty() && namesFull.isNotEmpty()) "$exitFull  ·  " else exitFull
            towWord = if (namesFull.isNotEmpty()) l.s.towards + " " else ""
            towLeadW = towBoldPaint.measureText(towLead)
            towWordW = towPaint.measureText(towWord)
            val namesRoom = innerW - towTextX + m.cardPadX - towLeadW - towWordW
            towNames = if (namesFull.isEmpty()) "" else ellipsize(namesFull, towBoldPaint, namesRoom)
        } else {
            towLead = ""; towWord = ""; towNames = ""
        }
        relayoutRows()
    }

    private val towTextX get() = metrics.cardPadX + metrics.towardsIcon + max(6f, metrics.towardsIcon * 0.45f)

    // word-wraps the street over up to [lines] lines, the last one ellipsized
    private fun breakStreet(text: String, lines: Int) {
        val width = ceil(innerW).toInt().coerceAtLeast(1)
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, streetPaint, width)
            .setMaxLines(lines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .setIncludePad(false)
            .build()
        val n = min(layout.lineCount, min(lines, MAX_STREET_LINES))
        for (i in 0 until n) {
            val start = layout.getLineStart(i)
            val end = layout.getLineEnd(i)
            val cut = layout.getEllipsisCount(i)
            streetLines[i] = if (cut > 0) text.substring(start, start + layout.getEllipsisStart(i)).trimEnd() + "…"
            else text.substring(start, end).trimEnd()
        }
        streetLineCount = n
        street = if (n > 0) streetLines[0]!! else ""
    }

    private fun relayoutRows() {
        val m = metrics
        val man = maneuver
        showStreet = street.isNotEmpty()
        showTowards = m.towardsSp > 0f && (towLead.isNotEmpty() || towNames.isNotEmpty())
        showLanes = man != null && laneCount > 0 && lanesAllowed
        var y = m.cardPadY + m.rowH
        if (showStreet && !m.streetInline) {
            streetTop = y + m.streetGap
            y = streetTop + max(1, streetLineCount) * m.streetLh
        }
        if (showTowards) {
            towardsTop = y + m.towardsGap
            y = towardsTop + m.towardsLh
        }
        if (showLanes) {
            trayTop = y + m.trayGap
            y = trayTop + m.trayH
        }
        val h = y + m.cardPadY
        trayPrepared = false
        if (h != panelH || cardW != panelW) requestLayout()
    }

    override fun computePanel() {
        val m = metrics
        panelW = cardW
        if (maneuver == null) { panelH = m.cardPadY * 2f + m.rowH; return }
        var y = m.cardPadY + m.rowH
        if (showStreet && !m.streetInline) y += m.streetGap + max(1, streetLineCount) * m.streetLh
        if (showTowards) y += m.towardsGap + m.towardsLh
        if (showLanes) y += m.trayGap + m.trayH
        panelH = y + m.cardPadY
    }

    override fun onThemeChanged() { sprite = null; trayPrepared = false; applyColors() }
    override fun onScaleChanged() { sprite = null }

    private fun applyColors() {
        val t = theme
        distPaint.color = t.text
        unitPaint.color = GlassColor.alpha(t.text, 0.5f)
        verbPaint.color = t.text2
        streetPaint.color = t.text
        towPaint.color = t.text2
        towBoldPaint.color = t.text
        towardsIcon?.setTint(t.text2)
        mark.color = t.glowAccent
        dash.color = GlassColor.alpha(t.text3, (t.text3 ushr 24) / 255f * 0.7f)
    }

    private fun prepareTray() {
        if (trayPrepared) return
        trayPrepared = true
        val t = theme
        val m = metrics
        val k = m.trayH / BASE_TRAY_H
        trayRect.set(m.cardPadX, trayTop, m.cardPadX + innerW, trayTop + m.trayH)
        trayPath.rewind()
        trayPath.addRoundRect(trayRect, m.trayR, m.trayR, Path.Direction.CW)
        trayFill.color = if (t.night) GlassColor.alpha(0xFF000000.toInt(), 0.32f) else GlassColor.alpha(t.ink, 0.07f)
        val shadeA = t.thickA * 0.9f
        trayShade.shader = LinearGradient(0f, trayTop, 0f, trayTop + 7f * k,
            intArrayOf(GlassColor.alpha(t.edgeDark, shadeA), GlassColor.alpha(t.edgeDark, shadeA * 0.55f), GlassColor.clear(t.edgeDark)),
            floatArrayOf(0f, 0.3f, 1f), Shader.TileMode.CLAMP)
        trayMoved.set(trayPath); trayMoved.offset(0f, -1f)
        trayEdge.set(trayPath); trayEdge.op(trayMoved, Path.Op.DIFFERENCE)
        trayLine.color = if (t.night) GlassColor.alpha(0xFFFFFFFF.toInt(), 0.07f) else GlassColor.alpha(0xFFFFFFFF.toInt(), 0.9f)
        poolShader = RadialGradient(0f, 0f, 1f, intArrayOf(GlassColor.alpha(t.glowAccent, 0.34f), GlassColor.clear(t.glowAccent)),
            floatArrayOf(0f, 0.7f), Shader.TileMode.CLAMP)
    }

    private fun ensureSprite(): GlyphSprite? {
        val s = spec ?: return null
        sprite?.let { return it }
        return GlyphSprites.get(s, metrics.glyph, u, theme, 1f, labelFace).also { sprite = it }
    }

    override fun drawContent(c: Canvas) {
        if (maneuver == null) return
        val t = theme
        val m = metrics
        val rowTop = m.cardPadY
        ensureSprite()?.let { s ->
            val gy = rowTop + (m.rowH - m.glyph) / 2f
            glyphDst.set(m.cardPadX - s.padDp, gy - s.padDp, m.cardPadX - s.padDp + s.boxDp, gy - s.padDp + s.boxDp)
            c.drawBitmap(s.bitmap, null, glyphDst, spritePaint)
        }
        val second = when {
            m.streetInline -> if (showStreet) m.verbGap + m.streetLh else 0f
            m.verbSp > 0f -> m.verbGap + m.verbLh
            else -> 0f
        }
        val colTop = rowTop + (m.rowH - (m.distLh + second)) / 2f
        val x = textColX
        if (distNum.isNotEmpty()) {
            val base = HudType.baseline(distPaint, colTop, m.distLh)
            c.drawText(distNum, x, base, distPaint)
            c.drawText(distUnit, x + distNumW + m.unitSp * 0.14f, base, unitPaint)
        }
        val below = colTop + m.distLh + m.verbGap
        if (m.streetInline) {
            if (showStreet) c.drawText(street, 0, street.length, x, HudType.baseline(streetPaint, below, m.streetLh), streetPaint)
        } else {
            if (m.verbSp > 0f) c.drawText(verb, 0, verb.length, x, HudType.baseline(verbPaint, below, m.verbLh), verbPaint)
            if (showStreet) {
                if (streetLineCount > 0) {
                    for (i in 0 until streetLineCount) {
                        val line = streetLines[i] ?: continue
                        c.drawText(line, m.cardPadX, HudType.baseline(streetPaint, streetTop + i * m.streetLh, m.streetLh), streetPaint)
                    }
                } else {
                    c.drawText(street, 0, street.length, m.cardPadX, HudType.baseline(streetPaint, streetTop, m.streetLh), streetPaint)
                }
            }
        }
        if (showTowards) {
            val icon = m.towardsIcon
            towardsIcon?.let { ic ->
                val iy = towardsTop + (m.towardsLh - icon) / 2f
                ic.setBounds(m.cardPadX.toInt(), iy.toInt(), (m.cardPadX + icon).toInt(), (iy + icon).toInt())
                ic.draw(c)
            }
            val base = HudType.baseline(towPaint, towardsTop, m.towardsLh)
            var tx = towTextX
            if (towLead.isNotEmpty()) { c.drawText(towLead, tx, base, towBoldPaint); tx += towLeadW }
            if (towWord.isNotEmpty()) { c.drawText(towWord, tx, base, towPaint); tx += towWordW }
            if (towNames.isNotEmpty()) c.drawText(towNames, 0, towNames.length, tx, base, towBoldPaint)
        }
        if (showLanes) drawLanes(c, t.text, t.text3)
    }

    private fun drawLanes(c: Canvas, lit: Int, dim: Int) {
        prepareTray()
        val m = metrics
        val k = m.trayH / BASE_TRAY_H
        val trayH = m.trayH
        c.drawPath(trayPath, trayFill)
        c.save()
        c.clipPath(trayPath)
        c.drawRect(trayRect.left, trayTop, trayRect.right, trayTop + 7f * k, trayShade)
        val n = laneCount
        val cellW = innerW / n
        val gs = min(m.laneGlyph, cellW - 6f)
        val shader = poolShader
        val markH = max(2.5f, 4f * k)
        val markGap = max(4f, 6f * k)
        for (i in 0 until n) {
            val x0 = m.cardPadX + cellW * i
            val cx = x0 + cellW / 2f
            val level = laneLevel[i]
            if (level > 0) {
                if (shader != null) {
                    val boxW = cellW * 0.8f
                    c.unitOval(pool, shader, cx, trayTop + trayH, boxW * 0.6f, trayH * 0.75f, if (level == 2) 255 else 128)
                }
                markRect.set(x0 + cellW * 0.26f, trayTop + trayH - markGap - markH, x0 + cellW * 0.74f, trayTop + trayH - markGap)
                mark.alpha = if (level == 2) 255 else 140
                c.drawRoundRect(markRect, markH / 2f, markH / 2f, mark)
            }
            val dirs = laneDirs[i]
            val litMask = laneLit[i]
            val litColor = if (level == 2) lit else GlassColor.alpha(lit, 0.78f)
            c.save()
            c.translate(cx, trayTop + trayH / 2f)
            c.scale(gs / 40f, gs / 40f)
            c.translate(-20f + LaneGlyphs.nudge(dirs, lht), -20f)
            drawArrows(c, dirs, if (level > 0) litMask else 0, dim)
            if (level > 0) drawArrows(c, dirs and litMask, 0, litColor)
            c.restore()
            if (i > 0) {
                val inset = max(6f, 12f * k)
                val on = max(4f, 7f * k)
                val step = max(7f, 13f * k)
                var y = trayTop + inset
                val end = trayTop + trayH - inset
                while (y < end) {
                    c.drawRect(x0 - 1f, y, x0 + 1f, min(y + on, end), dash)
                    y += step
                }
            }
        }
        c.restore()
        c.drawPath(trayEdge, trayLine)
    }

    // every bit of [bits] not in [skip], so dim arrows draw first and lit ones once, on top
    private fun drawArrows(c: Canvas, bits: Int, skip: Int, color: Int) {
        if (bits == 0) return
        laneStroke.color = color; laneHead.color = color
        for (bit in LaneGlyphs.BITS) {
            if (bits and bit == 0 || skip and bit != 0) continue
            val a = LaneGlyphs.arrow(bit, lht)
            c.drawPath(a.stem, laneStroke)
            a.head?.let { c.drawPath(it, laneHead) }
        }
    }

    private fun ellipsize(s: String, p: TextPaint, width: Float): CharSequence =
        TextUtils.ellipsize(s, p, max(1f, width), TextUtils.TruncateAt.END)

    companion object {
        const val MAX_LANES = 16
        private const val MAX_STREET_LINES = 3
        /** The mock's tray height; the tray's dashes, mark and shade scale from it. */
        private const val BASE_TRAY_H = 70f
    }
}
