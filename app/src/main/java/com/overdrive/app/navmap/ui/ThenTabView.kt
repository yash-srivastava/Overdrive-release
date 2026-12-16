package com.overdrive.app.navmap.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import com.overdrive.app.overlay.glass.GlassColor
import com.overdrive.app.overlay.glass.GlassFonts
import kotlin.math.max

/**
 * The "Then" tab hanging under the card (SPEC §6, sized by [HudMetrics]): label, the next turn's glyph (glow × .55)
 * and its distance, centred in the part below the card's edge.
 */
class ThenTabView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : HudPanelView(context, attrs) {

    override val shell = HudShell(HudShadows.PANEL).apply { tint = 0.92f; radiusTop = 0f; radiusBottom = 20f }

    private var labels: HudLabels? = null
    private val labelPaint = HudType.paint(context, 500, 15f)
    private val valuePaint = HudType.paint(context, 600, 21f)
    private val unitPaint = HudType.paint(context, 500, 12f)
    private val labelFace = GlassFonts.get(context, 700)
    private val spritePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val glyphDst = RectF()

    /** False when the window is too short for the tab under the card: it takes no room and draws nothing. */
    internal var room = true
        set(v) { if (field != v) { field = v; requestLayout(); invalidate() } }

    private var next: HudManeuver? = null
    private var spec: GlyphSpec? = null
    private var sprite: GlyphSprite? = null
    private var gap = Double.NaN
    private var imperial = false
    private var key = Long.MIN_VALUE
    private var label = ""
    private var labelW = 0f
    private var num = ""
    private var numW = 0f
    private var unit = ""
    private var unitW = 0f

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        applyType()
        applyColors()
    }

    internal fun setup(labels: HudLabels) {
        this.labels = labels
        label = labels.s.then
        labelW = labelPaint.measureText(label)
    }

    /** Returns false when nothing shown changed. */
    internal fun bind(m: HudManeuver?, gapMeters: Double, imperial: Boolean): Boolean {
        val l = labels ?: return false
        val k = HudFormat.distanceKey(gapMeters, imperial)
        if (m == next && k == key) return false
        val widthBefore = panelW
        next = m; gap = gapMeters; this.imperial = imperial; key = k
        if (m == null) { contentDescription = null; return true }
        val s = GlyphSpec.of(m)
        if (s != spec) { spec = s; sprite = null }
        num = HudFormat.number(k)
        unit = l.distanceUnit(HudFormat.unit(k))
        numW = valuePaint.measureText(num)
        unitW = unitPaint.measureText(unit)
        contentDescription = String.format(l.s.cdThen, l.verb(m, false), "$num $unit")
        computePanel()
        if (panelW != widthBefore) requestLayout()
        invalidate()
        return true
    }

    internal fun setImperial(imperial: Boolean) {
        if (imperial != this.imperial && next != null) bind(next, gap, imperial) else this.imperial = imperial
    }

    private val glyphGap get() = metrics.thenGap

    override fun computePanel() {
        val m = metrics
        if (!room) { panelW = 0f; panelH = 0f; return }
        panelH = m.thenH
        val valueX = m.cardPadX + labelW + glyphGap + m.thenGlyph + glyphGap
        panelW = max(m.thenMinW, valueX + numW + m.thenValueSp * 0.14f * 0.56f + unitW + m.cardPadX)
    }

    override fun onThemeChanged() { sprite = null; applyColors() }
    override fun onScaleChanged() { sprite = null }

    override fun onMetricsChanged() {
        sprite = null
        applyType()
        if (label.isNotEmpty()) labelW = labelPaint.measureText(label)
        if (num.isNotEmpty()) { numW = valuePaint.measureText(num); unitW = unitPaint.measureText(unit) }
    }

    private fun applyType() {
        val m = metrics
        labelPaint.textSize = m.thenSp
        valuePaint.textSize = m.thenValueSp
        unitPaint.textSize = m.thenValueSp * 0.56f
        shell.radiusBottom = max(8f, m.cardR - 4f)
    }

    private fun applyColors() {
        labelPaint.color = theme.text2
        valuePaint.color = theme.text
        unitPaint.color = GlassColor.alpha(theme.text, 0.5f)
    }

    override fun drawContent(c: Canvas) {
        val s = spec ?: return
        if (!room) return
        val m = metrics
        // centre of the part below the card's edge
        val cy = m.thenTuck + (m.thenH - m.thenTuck) / 2f
        val labelLh = HudType.normal(m.thenSp)
        c.drawText(label, m.cardPadX, HudType.baseline(labelPaint, cy - labelLh / 2f, labelLh), labelPaint)
        val gx = m.cardPadX + labelW + glyphGap
        val sp = sprite ?: GlyphSprites.get(s, m.thenGlyph, u, theme, 0.55f, labelFace).also { sprite = it }
        val gy = cy - m.thenGlyph / 2f
        glyphDst.set(gx - sp.padDp, gy - sp.padDp, gx - sp.padDp + sp.boxDp, gy - sp.padDp + sp.boxDp)
        c.drawBitmap(sp.bitmap, null, glyphDst, spritePaint)
        val vx = gx + m.thenGlyph + glyphGap
        val lh = m.thenValueSp
        val base = HudType.baseline(valuePaint, cy - lh / 2f, lh)
        c.drawText(num, vx, base, valuePaint)
        c.drawText(unit, vx + numW + m.thenValueSp * 0.14f * 0.56f, base, unitPaint)
    }
}
