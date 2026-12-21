package com.overdrive.app.navmap.glass

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import com.overdrive.app.navmap.ui.HudColors
import com.overdrive.app.navmap.ui.HudPaint
import com.overdrive.app.overlay.glass.GlassColor
import com.overdrive.app.overlay.glass.GlassTheme
import kotlin.math.max
import kotlin.math.min

/**
 * The HUD's glass (HudShell, SPEC §6) as a background for the map's floating controls: the tinted
 * glassTop → glassBot body under its top-left sheen, then the front glass (top highlight, edge bands, a graded
 * 1 dp rim). The soft shadow is the view's own elevation over [getOutline] (MapGlassChrome sets it), so nothing
 * draws outside the view. A [Kind.PANEL] or [Kind.FIELD] lies on the map, so its glass stands on an opaque ground
 * ([MapGlassColors.surface], the glass's own colour): it looks as the HUD's glass does over the map, yet nothing
 * under it (the map's arrow, its labels) reads through. A [Kind.KEY] (a key on a sheet) keeps its own key glass.
 * States (the view's drawable state):
 * - selected, checked or activated: a [Kind.KEY] turns into the lit accent glass of the HUD's selected key; a
 *   [Kind.PANEL] (a chosen card) gets the accent wash under its front glass and a 1 dp accent rim;
 * - pressed: a [Kind.PANEL] or [Kind.KEY] takes a soft wash (the ripple colour) while held;
 * - focused: a [Kind.FIELD] gets a 1.5 dp accent rim (with addStatesFromChildren, while its input is focused).
 * Baked into one bitmap per size, theme and state, as the HUD bakes its panels (the pressed wash is drawn live).
 *
 * Radii are in dp; [PILL] rounds the short side fully.
 */
class MapGlassDrawable(
    theme: GlassTheme,
    val kind: Kind,
    radiusTopDp: Float,
    radiusBottomDp: Float = radiusTopDp,
    private val density: Float,
) : Drawable() {

    /** PANEL: cards, sheets, capsules (tint .92). KEY: a standalone round key. FIELD: a text field's pill. */
    enum class Kind { PANEL, KEY, FIELD }

    /** The glass it is drawn in: the map's ([MapGlassColors.theme]), day or night, reference or the launcher's look. */
    var theme: GlassTheme = theme
        set(v) { if (field !== v) { field = v; bakedKey = null; invalidateSelf() } }
    val night: Boolean get() = theme.night
    var radiusTopDp: Float = radiusTopDp
        set(v) { if (field != v) { field = v; bakedKey = null; invalidateSelf() } }
    var radiusBottomDp: Float = radiusBottomDp
        set(v) { if (field != v) { field = v; bakedKey = null; invalidateSelf() } }

    private var selected = false
    private var focused = false
    private var pressed = false
    private var baked: Bitmap? = null
    private var bakedKey: BakeKey? = null
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val panel = RectF()
    private val inner = RectF()
    private val path = Path()
    private val outlinePath = Path()

    override fun isStateful() = true

    override fun onStateChange(state: IntArray): Boolean {
        val sel = kind != Kind.FIELD && state.any {
            it == android.R.attr.state_selected || it == android.R.attr.state_checked || it == android.R.attr.state_activated
        }
        val foc = kind == Kind.FIELD && state.any { it == android.R.attr.state_focused }
        val prs = kind != Kind.FIELD && state.any { it == android.R.attr.state_pressed }
        if (sel == selected && foc == focused && prs == pressed) return false
        selected = sel; focused = foc; pressed = prs
        invalidateSelf()
        return true
    }

    private fun radii(w: Float, h: Float): Pair<Float, Float> {
        val half = min(w, h) / 2f
        return min(radiusTopDp * density, half) to min(radiusBottomDp * density, half)
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        if (!baked(b.width(), b.height()) || baked?.isRecycled != false) bake(b.width(), b.height())
        baked?.let { canvas.drawBitmap(it, b.left.toFloat(), b.top.toFloat(), bitmapPaint) }
        if (pressed) {
            // path is the baked shape (origin 0,0)
            fillPaint.color = MapGlassColors.of(theme).ripple
            fillPaint.alpha = fillPaint.alpha * bitmapPaint.alpha / 255
            canvas.save()
            canvas.translate(b.left.toFloat(), b.top.toFloat())
            canvas.drawPath(path, fillPaint)
            canvas.restore()
        }
    }

    // gradient fills only (BlurMaskFilter renders as a box on these head units); shaders allocate, so bake once
    private fun bake(w: Int, h: Int) {
        val bmp = baked?.takeIf { !it.isRecycled && it.width == w && it.height == h }?.also { it.eraseColor(0) }
            ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { baked?.recycle() }
        baked = bmp
        val t = theme
        bakedKey = BakeKey(w, h, t, selected, focused, radiusTopDp, radiusBottomDp)
        val c = Canvas(bmp)
        val roles = MapGlassColors.of(t)
        panel.set(0f, 0f, w.toFloat(), h.toFloat())
        val (rt, rb) = radii(panel.width(), panel.height())
        HudPaint.roundRect(path, panel, rt, rb)
        if (kind != Kind.KEY) {
            fillPaint.color = roles.surface
            c.drawPath(path, fillPaint)
        }
        when {
            kind == Kind.KEY && selected -> HudPaint.linearBody(c, panel, path, 170f, HudColors.ctaTop(t), HudColors.ctaBot(t))
            kind == Kind.KEY -> HudPaint.linearBody(c, panel, path, 170f,
                GlassColor.alpha(HudColors.keyTop(t), 0.96f), GlassColor.alpha(HudColors.keyBot(t), 0.96f))
            else -> HudPaint.glassBody(c, panel, path, t, if (kind == Kind.FIELD) 0.94f else 0.92f)
        }
        if (kind == Kind.PANEL && selected) {
            fillPaint.color = roles.fillSelected
            c.drawPath(path, fillPaint)
        }
        if (kind == Kind.KEY) HudPaint.keyFront(c, panel, path, rt, t, density)
        else HudPaint.panelFront(c, panel, path, rt, rb, t, density)
        when {
            kind == Kind.PANEL && selected -> ring(c, 1f * density, roles.rimSelected, rt, rb)
            focused -> ring(c, 1.5f * density, roles.rimSelected, rt, rb)
        }
    }

    /** What one bake drew: its size, theme (by identity: the same theme is the same instance), state and radii. */
    private class BakeKey(val w: Int, val h: Int, val theme: GlassTheme, val selected: Boolean, val focused: Boolean,
                          val top: Float, val bottom: Float)

    // no key built per draw: the last bake's is compared field by field
    private fun baked(w: Int, h: Int): Boolean {
        val k = bakedKey ?: return false
        return k.w == w && k.h == h && k.theme === theme && k.selected == selected && k.focused == focused &&
            k.top == radiusTopDp && k.bottom == radiusBottomDp
    }

    private fun ring(c: Canvas, sw: Float, color: Int, rt: Float, rb: Float) {
        rimPaint.strokeWidth = sw
        rimPaint.color = color
        inner.set(panel)
        inner.inset(sw / 2f, sw / 2f)
        HudPaint.roundRect(outlinePath, inner, max(0f, rt - sw / 2f), max(0f, rb - sw / 2f))
        c.drawPath(outlinePath, rimPaint)
    }

    override fun getOutline(outline: Outline) {
        val b = bounds
        if (b.isEmpty) return
        val (rt, rb) = radii(b.width().toFloat(), b.height().toFloat())
        if (rt == rb) {
            outline.setRoundRect(b, rt)
        } else {
            inner.set(b)
            HudPaint.roundRect(outlinePath, inner, rt, rb)
            @Suppress("DEPRECATION")
            if (android.os.Build.VERSION.SDK_INT >= 30) outline.setPath(outlinePath) else outline.setConvexPath(outlinePath)
        }
        outline.alpha = 1f
    }

    /** Frees the baked bitmap (the view went away); it bakes again on the next draw. */
    fun release() {
        baked?.recycle(); baked = null; bakedKey = null
    }

    override fun setAlpha(alpha: Int) { bitmapPaint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { bitmapPaint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        /** A radius that rounds the short side fully (search pill, capsules, round keys). */
        const val PILL = 10_000f
    }
}
