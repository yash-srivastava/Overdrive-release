package com.overdrive.app.navmap.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import com.overdrive.app.overlay.glass.GlassColor
import kotlin.math.abs
import kotlin.math.max

/**
 * The Re-centre pill (SPEC §6, sized by [HudMetrics]): lit accent glass with a halo, the location arrow ringed by the
 * auto-return countdown (track white α .26, progress white, from 12 o'clock clockwise), and the label.
 */
class RecenterPillView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : HudPanelView(context, attrs) {

    override val shell = HudShell(HudShadows.PILL).apply {
        body = HudShell.Body.CTA; halo = 6f; radiusTop = 24f; radiusBottom = 24f
    }

    private var icon: Drawable? = null
    private var label = ""
    private var labelW = 0f
    private var progress = 0f
    private val labelPaint = HudType.paint(context, 600, 17f, 0.005f).apply { color = HudColors.WHITE }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2.2f; strokeCap = Paint.Cap.ROUND
        color = GlassColor.alpha(HudColors.WHITE, 0.26f)
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2.2f; strokeCap = Paint.Cap.ROUND; color = HudColors.WHITE
    }
    private val ringOval = RectF()

    init {
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        visibility = GONE
    }

    internal fun setup(label: String, icon: Drawable, description: String) {
        this.label = label
        labelW = labelPaint.measureText(label)
        this.icon = icon.also { it.setTint(HudColors.WHITE) }
        contentDescription = description
        requestLayout()
    }

    /** Idle time over the auto-return delay, 0…1; redraws in 1/720 steps. */
    internal fun setProgress(fraction: Float): Boolean {
        val f = (fraction.coerceIn(0f, 1f) * 720f).toInt() / 720f
        if (abs(f - progress) < 1e-6f) return false
        progress = f
        if (visibility == VISIBLE) invalidate()
        return true
    }

    // the mock's 66 dp pill, scaled to the size class's height
    private val h get() = metrics.pillH
    private val iconSize get() = h * (36f / 66f)
    private val padL get() = if (labelled) h * (15f / 66f) else (h - iconSize) / 2f
    private val padR get() = h * (22f / 66f)
    private val gap get() = h * (10f / 66f)
    /** Without a label (small windows) the pill is a round key. */
    private val labelled get() = metrics.pillLabelSp > 0f && label.isNotEmpty()

    override fun onMetricsChanged() {
        labelPaint.textSize = max(1f, metrics.pillLabelSp)
        if (label.isNotEmpty()) labelW = labelPaint.measureText(label)
        shell.radiusTop = h / 2f; shell.radiusBottom = h / 2f
        val sw = max(1.6f, 2.2f * h / 66f)
        track.strokeWidth = sw; arc.strokeWidth = sw
    }

    override fun computePanel() {
        panelH = h
        panelW = if (labelled) padL + iconSize + gap + labelW + padR else h
    }

    override fun drawContent(c: Canvas) {
        val ic = iconSize
        val inset = ic / 12f
        val top = (h - ic) / 2f
        ringOval.set(padL + inset, top + inset, padL + ic - inset, top + ic - inset)
        c.drawOval(ringOval, track)
        if (progress > 0f) c.drawArc(ringOval, -90f, 360f * progress, false, arc)
        icon?.let {
            it.setBounds(padL.toInt(), top.toInt(), (padL + ic).toInt(), (top + ic).toInt())
            it.draw(c)
        }
        if (!labelled) return
        val lh = HudType.normal(metrics.pillLabelSp)
        c.drawText(label, padL + ic + gap, HudType.baseline(labelPaint, (h - lh) / 2f, lh), labelPaint)
    }
}
