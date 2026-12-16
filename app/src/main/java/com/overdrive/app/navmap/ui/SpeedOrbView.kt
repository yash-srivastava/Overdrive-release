package com.overdrive.app.navmap.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import kotlin.math.max
import kotlin.math.roundToInt

/** The current-speed orb (SPEC §6): opaque glass, so no map label ghosts behind the digits. */
class SpeedOrbView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : HudPanelView(context, attrs) {

    override val shell = HudShell(HudShadows.PANEL).apply { tint = 1f; radiusTop = 32f; radiusBottom = 32f }
    override val round get() = true

    private val valuePaint = HudType.paint(context, 700, 26f).apply { textAlign = Paint.Align.CENTER }
    private val unitPaint = HudType.paint(context, 600, 11f, 0.02f).apply { textAlign = Paint.Align.CENTER }
    private var labels: HudLabels? = null
    private var mps: Double? = null
    private var imperial = false
    private var shown = Int.MIN_VALUE
    private var value = ""
    private var unit = ""

    init { applyColors() }

    internal fun setup(labels: HudLabels) { this.labels = labels; unit = labels.s.unitKmh }

    /** Whole km/h or mph; null shows a dash. */
    internal fun bind(mps: Double?, imperial: Boolean): Boolean {
        val l = labels ?: return false
        this.mps = mps; this.imperial = imperial
        val v = if (mps == null || mps.isNaN()) -1 else (mps.coerceAtLeast(0.0) * (if (imperial) MPH else KMH)).roundToInt()
        val key = if (imperial) v or (1 shl 30) else v
        if (key == shown) return false
        shown = key
        value = if (v < 0) "–" else v.toString()
        unit = if (imperial) l.s.unitMph else l.s.unitKmh
        invalidate()
        return true
    }

    internal fun setImperial(imperial: Boolean) { if (imperial != this.imperial) bind(mps, imperial) }

    /** 0 when the size class has no speed orb: it takes no room and draws nothing. */
    private val size get() = metrics.speedSize

    override fun computePanel() { panelW = size; panelH = size }

    override fun onMetricsChanged() {
        val m = metrics
        valuePaint.textSize = max(1f, m.speedSp)
        unitPaint.textSize = max(1f, m.speedUnitSp)
        shell.radiusTop = size / 2f; shell.radiusBottom = size / 2f
    }

    override fun onThemeChanged() = applyColors()

    private fun applyColors() {
        valuePaint.color = theme.text
        unitPaint.color = theme.text2
    }

    override fun drawContent(c: Canvas) {
        val m = metrics
        if (size <= 0f) return
        val vh = m.speedSp * 0.9f
        val uh = HudType.normal(m.speedUnitSp)
        val gap = m.speedSp * 0.07f
        val top = (size - (vh + gap + uh)) / 2f
        c.drawText(value, size / 2f, HudType.baseline(valuePaint, top, vh), valuePaint)
        c.drawText(unit, size / 2f, HudType.baseline(unitPaint, top + vh + gap, uh), unitPaint)
    }

    companion object {
        private const val KMH = 3.6
        private const val MPH = 2.2369362920544
    }
}
