package com.overdrive.app.navmap.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.util.AttributeSet

/** A round glass key in the compass's glass (the size class's orb, tint .92) with an icon in the text colour: the HUD's Back. */
class HudOrbKeyView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : HudPanelView(context, attrs) {

    override val shell = HudShell(HudShadows.PANEL).apply { tint = 0.92f; radiusTop = 24f; radiusBottom = 24f }
    override val round get() = true

    private var icon: Drawable? = null

    init {
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    internal fun setup(icon: Drawable, description: String) {
        this.icon = icon.also { it.setTint(theme.text) }
        contentDescription = description
        invalidate()
    }

    override fun computePanel() { panelW = metrics.orbSize; panelH = metrics.orbSize }

    override fun onMetricsChanged() { shell.radiusTop = metrics.orbSize / 2f; shell.radiusBottom = metrics.orbSize / 2f }

    override fun onThemeChanged() { icon?.setTint(theme.text) }

    override fun drawContent(c: Canvas) {
        icon?.let {
            val size = metrics.orbSize
            val ic = size * ICON_K
            val o = (size - ic) / 2f
            it.setBounds(o.toInt(), o.toInt(), (o + ic).toInt(), (o + ic).toInt())
            it.draw(c)
        }
    }

    companion object {
        /** Icon over orb, as in the mock (28 in 64). */
        private const val ICON_K = 0.4375f
    }
}
