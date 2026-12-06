package com.overdrive.glasskit.card

import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * A card's glass, the home grid's `.glass` recipe: the frosted backdrop, a vertical glass gradient, the 160° sheen,
 * a 1 px edge (lit top, etched sides, dark bottom) and two soft drop shadows below it. Shaders are built in
 * [layout] (size, theme or wallpaper change); [drawShadow] and [drawBody] allocate nothing, and the fill is one
 * draw with frost, glass and sheen composed into a single shader.
 */
class CardGlass {
    val rect = RectF()
    var radius = 0f
        private set

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val frostMatrix = Matrix()
    private var far: CardMasks.Mask? = null
    private var near: CardMasks.Mask? = null
    private val farDst = RectF()
    private val nearDst = RectF()
    private val farSlices = Slices()
    private val nearSlices = Slices()
    private var farColor = 0
    private var nearColor = 0
    private var edgeInset = 0.5f

    /**
     * Sizes the panel to [w]×[h] device px with corner [r] for [t], [u] device px per design px, frosting
     * [backdrop] as seen from the panel's window position ([screenX], [screenY]); null [backdrop] is plain glass.
     */
    fun layout(w: Float, h: Float, r: Float, t: GlassCardTokens, u: Float, backdrop: GlassBackdrop?, screenX: Float, screenY: Float) {
        rect.set(0f, 0f, w, h)
        radius = min(r, min(w, h) / 2f)
        if (w <= 0f || h <= 0f) return

        val glass = LinearGradient(0f, 0f, 0f, h, t.glassTop, t.glassBot, Shader.TileMode.CLAMP)
        var shader: Shader = glass
        if (backdrop != null && !t.flat && !backdrop.bitmap.isRecycled) {
            val bs = BitmapShader(backdrop.bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            frostMatrix.setScale(backdrop.screenW / backdrop.bitmap.width.toFloat(), backdrop.screenH / backdrop.bitmap.height.toFloat())
            frostMatrix.postTranslate(-screenX, -screenY)
            bs.setLocalMatrix(frostMatrix)
            shader = ComposeShader(bs, glass, PorterDuff.Mode.SRC_OVER)
        }
        if ((t.sheen ushr 24) != 0) {
            shader = ComposeShader(shader, sheen(w, h, CardColor.fade(t.sheen, t.depth), t.sheenStop), PorterDuff.Mode.SRC_OVER)
        }
        fill.shader = shader

        val sw = max(1f, u)
        edge.strokeWidth = sw
        edgeInset = sw / 2f
        val k = min(0.45f, radius * 0.7f / h)
        val top = CardColor.over(CardColor.fade(t.edgeHi, t.depth), t.etch)
        val bottom = CardColor.over(t.edgeLo, t.etch)
        edge.shader = LinearGradient(0f, 0f, 0f, h, intArrayOf(top, t.etch, t.etch, bottom), floatArrayOf(0f, k, 1f - k, 1f), Shader.TileMode.CLAMP)

        far = shadowMask(t.shadowFar, u, w, h, farDst, farSlices)
        farColor = CardColor.alpha(t.shadowColor, t.shadowFar.alpha)
        near = shadowMask(t.shadowNear, u, w, h, nearDst, nearSlices)
        nearColor = CardColor.alpha(t.shadowColor, t.shadowNear.alpha)
    }

    private fun shadowMask(s: GlassCardTokens.Shadow, u: Float, w: Float, h: Float, dst: RectF, slices: Slices): CardMasks.Mask {
        val inset = -s.spread * u
        val dy = s.dy * u
        val sw = max(1f, w - inset * 2f)
        val sh = max(1f, h - inset * 2f)
        val sr = max(0f, radius - inset)
        val m = CardMasks.get(sw, sh, sr, s.blur * u, holeDx = -inset, holeDy = -inset - dy, holeW = w, holeH = h, holeR = radius)
        dst.set(inset - m.pad, inset + dy - m.pad, inset + sw + m.pad, inset + dy + sh + m.pad)
        slices.set(m, dst, radius, radius, w - radius, h - radius)
        return m
    }

    /** The drop shadows, outside the panel: the parent must not clip its children. */
    fun drawShadow(c: Canvas) {
        // a packed colour, never setAlpha: on API 29 setAlpha allocates (ColorSpace.get)
        far?.let { shadowPaint.color = farColor; farSlices.draw(c, it, shadowPaint) }
        near?.let { shadowPaint.color = nearColor; nearSlices.draw(c, it, shadowPaint) }
    }

    /** The panel body and its edge. */
    fun drawBody(c: Canvas) {
        if (rect.isEmpty) return
        c.drawRoundRect(rect, radius, radius, fill)
        drawEdge(c)
    }

    /** lv2-weather: the edge alone (lit top, etched sides, dark bottom), over a face that paints the whole panel. */
    fun drawEdge(c: Canvas) {
        if (rect.isEmpty) return
        val i = edgeInset
        c.drawRoundRect(i, i, rect.right - i, rect.bottom - i, radius - i, radius - i, edge)
    }

    /**
     * A shadow mask drawn as the eight slices around its middle: CSS clips an outer shadow to outside the box, so
     * the middle is clear and filling it would only cost GPU time. Slice edges sit on whole mask pixels.
     */
    private class Slices {
        private val src = Array(8) { Rect() }
        private val dst = Array(8) { RectF() }
        private var n = 0

        fun set(m: CardMasks.Mask, full: RectF, il: Float, it: Float, ir: Float, ib: Float) {
            val bw = m.bitmap.width
            val bh = m.bitmap.height
            val kx = full.width() / bw
            val ky = full.height() / bh
            val xs = intArrayOf(0, floor((il - full.left) / kx).toInt().coerceIn(0, bw), ceil((ir - full.left) / kx).toInt().coerceIn(0, bw), bw)
            val ys = intArrayOf(0, floor((it - full.top) / ky).toInt().coerceIn(0, bh), ceil((ib - full.top) / ky).toInt().coerceIn(0, bh), bh)
            if (xs[2] < xs[1]) xs[2] = xs[1]
            if (ys[2] < ys[1]) ys[2] = ys[1]
            n = 0
            for (j in 0 until 3) for (i in 0 until 3) {
                if (i == 1 && j == 1) continue
                if (xs[i + 1] <= xs[i] || ys[j + 1] <= ys[j]) continue
                src[n].set(xs[i], ys[j], xs[i + 1], ys[j + 1])
                dst[n].set(full.left + xs[i] * kx, full.top + ys[j] * ky, full.left + xs[i + 1] * kx, full.top + ys[j + 1] * ky)
                n++
            }
        }

        fun draw(c: Canvas, m: CardMasks.Mask, p: Paint) {
            for (i in 0 until n) c.drawBitmap(m.bitmap, src[i], dst[i], p)
        }
    }

    companion object {
        /** CSS `linear-gradient(160deg, c, transparent stop)` over a [w]×[h] box. */
        fun sheen(w: Float, h: Float, c: Int, stop: Float): Shader {
            val a = Math.toRadians(160.0)
            val dx = sin(a).toFloat()
            val dy = -cos(a).toFloat()
            val len = abs(w * dx) + abs(h * dy)
            val cx = w / 2f
            val cy = h / 2f
            return LinearGradient(cx - dx * len / 2f, cy - dy * len / 2f, cx + dx * len / 2f, cy + dy * len / 2f,
                intArrayOf(c, CardColor.clear(c)), floatArrayOf(0f, max(0.01f, stop)), Shader.TileMode.CLAMP)
        }

        /**
         * [v]'s top-left in its window from the laid-out frames, ignoring animated translation (so the frost stays
         * put while a card animates in). Writes x, y into [out].
         */
        fun windowOffset(v: View, out: FloatArray) {
            var x = 0f
            var y = 0f
            var cur: View = v
            while (true) {
                x += cur.left
                y += cur.top
                val p = cur.parent as? View ?: break
                x -= p.scrollX
                y -= p.scrollY
                cur = p
            }
            out[0] = x
            out[1] = y
        }
    }
}
