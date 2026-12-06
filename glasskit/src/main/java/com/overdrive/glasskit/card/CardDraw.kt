package com.overdrive.glasskit.card

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import com.overdrive.app.overlay.glass.GlassStrings
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A reusable text buffer for figures that change often (speed, power, temperatures, times): formatting into it and
 * drawing it allocate nothing. Digits are always Latin, like the big Barlow figures.
 */
class CardTxt(capacity: Int = 24) {
    var buf = CharArray(capacity)
        private set
    var len = 0
        private set

    val isEmpty get() = len == 0

    fun clear(): CardTxt { len = 0; return this }

    fun set(s: CharSequence?): CardTxt { len = 0; return if (s == null) this else add(s) }

    fun add(s: CharSequence): CardTxt {
        val n = s.length
        ensure(len + n)
        var i = 0
        while (i < n) buf[len++] = s[i++]
        return this
    }

    fun add(c: Char): CardTxt { ensure(len + 1); buf[len++] = c; return this }

    fun int(v: Int): CardTxt {
        if (v < 0) add('-')
        var n = abs(v.toLong())
        if (n == 0L) return add('0')
        val start = len
        while (n > 0) { add('0' + (n % 10).toInt()); n /= 10 }
        var i = start
        var j = len - 1
        while (i < j) { val t = buf[i]; buf[i] = buf[j]; buf[j] = t; i++; j-- }
        return this
    }

    /** [v] with [decimals] places and the locale's decimal separator; a dash for NaN. */
    fun fixed(v: Float, decimals: Int): CardTxt {
        if (v.isNaN()) return add('–')
        if (decimals <= 0) return int(v.roundToInt())
        var scale = 1
        repeat(decimals) { scale *= 10 }
        val scaled = (abs(v) * scale).roundToInt()
        if (v < 0 && scaled != 0) add('-')
        int(scaled / scale)
        add(decimalSeparator)
        val frac = scaled % scale
        var div = scale / 10
        while (div > 0) { add('0' + (frac / div) % 10); div /= 10 }
        return this
    }

    /** Two digits, zero-padded (clock fields). */
    fun two(v: Int): CardTxt { if (v in 0..9) add('0'); return int(v) }

    /** HH:MM for minutes after midnight; nothing for a negative value. */
    fun hhmm(minutes: Int): CardTxt { if (minutes >= 0) two(minutes / 60 % 24).add(':').two(minutes % 60); return this }

    /** M:SS for seconds. */
    fun mss(seconds: Int): CardTxt { if (seconds >= 0) int(seconds / 60).add(':').two(seconds % 60); return this }

    fun width(p: Paint): Float = if (len == 0) 0f else p.measureText(buf, 0, len)

    fun draw(c: Canvas, x: Float, y: Float, p: Paint) { if (len > 0) c.drawText(buf, 0, len, x, y, p) }

    fun contentEquals(o: CardTxt): Boolean {
        if (o.len != len) return false
        for (i in 0 until len) if (buf[i] != o.buf[i]) return false
        return true
    }

    override fun toString() = String(buf, 0, len)

    private fun ensure(n: Int) {
        if (n > buf.size) buf = buf.copyOf(maxOf(n, buf.size * 2))
    }

    companion object {
        /** Refreshed by [localeChanged]; the host calls it on a configuration change. */
        @JvmStatic var decimalSeparator: Char = DecimalFormatSymbols.getInstance(Locale.getDefault()).decimalSeparator
            private set

        /** Whether the locale writes a cost's currency after the amount ("11,08 €" in French); refreshed with [decimalSeparator]. */
        @JvmStatic var currencyAfter: Boolean = GlassStrings.currencyAfter(Locale.getDefault())
            private set

        fun localeChanged(locale: Locale) {
            decimalSeparator = DecimalFormatSymbols.getInstance(locale).decimalSeparator
            currencyAfter = GlassStrings.currencyAfter(locale)
        }
    }
}

/** Reused by [baselineFor]: `Paint.getFontMetrics()` allocates on every call. Main thread only. */
private val sharedMetrics = Paint.FontMetrics()

/** The baseline that centres a paint's caps on [cy]. Allocates nothing. */
fun Paint.baselineFor(cy: Float): Float {
    getFontMetrics(sharedMetrics)
    return cy - (sharedMetrics.ascent + sharedMetrics.descent) / 2f
}

/**
 * A vertical stack of blocks with natural and minimum heights: it shrinks toward the minimums when a card is short
 * and spreads extra height by weight when it is tall, so a card's content follows its size. Device px.
 */
class VStack {
    private val nat = FloatArray(16)
    private val min = FloatArray(16)
    private val grow = FloatArray(16)
    private val top = FloatArray(16)
    private val size = FloatArray(16)
    private var n = 0

    fun reset() { n = 0 }

    /** Adds a block; returns its index. */
    fun add(natural: Float, minimum: Float = natural, weight: Float = 0f): Int {
        nat[n] = natural; min[n] = min(minimum, natural); grow[n] = weight
        return n++
    }

    fun solve(start: Float, available: Float) {
        var total = 0f
        var shrinkable = 0f
        var weights = 0f
        for (i in 0 until n) { total += nat[i]; shrinkable += nat[i] - min[i]; weights += grow[i] }
        val diff = available - total
        var y = start
        for (i in 0 until n) {
            size[i] = when {
                diff < 0f && shrinkable > 0f -> nat[i] - (nat[i] - min[i]) * min(1f, -diff / shrinkable)
                diff > 0f && weights > 0f -> nat[i] + diff * grow[i] / weights
                else -> nat[i]
            }
            top[i] = y
            y += size[i]
        }
    }

    fun top(i: Int) = top[i]
    fun height(i: Int) = size[i]
    fun bottom(i: Int) = top[i] + size[i]
    /** How much block [i] shrank (1 = natural). */
    fun scale(i: Int) = if (nat[i] > 0f) size[i] / nat[i] else 1f
}

/** A glowing dot (label dots, live markers): a solid core with a radial halo. [draw] allocates nothing. */
class GlowDot {
    private val core = Paint(Paint.ANTI_ALIAS_FLAG)
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG)
    private var r = 0f
    private var haloR = 0f

    /** Core [radius] and halo [glow] in device px. */
    fun set(color: Int, glowColor: Int, radius: Float, glow: Float, glowAlpha: Float = 0.9f) {
        r = radius
        haloR = if (glow > 0f) radius + glow else 0f
        core.color = color
        halo.shader = if (haloR > 0f) RadialGradient(0f, 0f, 1f,
            intArrayOf(CardColor.alpha(glowColor, glowAlpha), CardColor.alpha(glowColor, glowAlpha * 0.35f), CardColor.clear(glowColor)),
            floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP) else null
    }

    fun draw(c: Canvas, cx: Float, cy: Float) {
        if (haloR > 0f) {
            val s = c.save()
            c.translate(cx, cy)
            c.scale(haloR, haloR)
            c.drawCircle(0f, 0f, 1f, halo)
            c.restoreToCount(s)
        }
        c.drawCircle(cx, cy, r, core)
    }
}

/** A soft glow around a rounded rect (`box-shadow: 0 0 Npx`), from the shared [CardMasks]. [draw] allocates nothing. */
class SoftGlow {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var mask: CardMasks.Mask? = null
    private val dst = RectF()
    private val stretched = RectF()

    fun layout(rect: RectF, radius: Float, blur: Float, color: Int) {
        if (rect.width() <= 0f || rect.height() <= 0f || (color ushr 24) == 0) { mask = null; return }
        val m = CardMasks.get(rect.width(), rect.height(), radius, blur)
        mask = m
        dst.set(rect.left - m.pad, rect.top - m.pad, rect.right + m.pad, rect.bottom + m.pad)
        paint.color = color
    }

    fun clear() { mask = null }

    fun draw(c: Canvas) {
        val m = mask ?: return
        c.drawBitmap(m.bitmap, null, dst, paint)
    }

    /** Drawn around [rect] instead of the rect it was laid out for (a growing bar). */
    fun drawStretched(c: Canvas, rect: RectF) {
        val m = mask ?: return
        stretched.set(rect.left - m.pad, rect.top - m.pad, rect.right + m.pad, rect.bottom + m.pad)
        c.drawBitmap(m.bitmap, null, stretched, paint)
    }
}

/** Colour maths on packed ARGB ints. */
object CardColor {
    fun alpha(c: Int, a: Float): Int = (c and 0x00FFFFFF) or ((a.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 24)

    /** Multiplies the colour's own alpha by [k]. */
    fun fade(c: Int, k: Float): Int = alpha(c, (c ushr 24) / 255f * k)

    /** Fully transparent [c]: Android interpolates unpremultiplied, so gradients fade to this, never to 0. */
    fun clear(c: Int): Int = c and 0x00FFFFFF

    /** Source-over of [top] on [bottom], both possibly translucent. */
    fun over(top: Int, bottom: Int): Int {
        val ta = (top ushr 24) / 255f
        val ba = (bottom ushr 24) / 255f
        val oa = ta + ba * (1f - ta)
        if (oa <= 0f) return 0
        fun ch(shift: Int): Int {
            val t = (top shr shift and 0xFF) / 255f
            val b = (bottom shr shift and 0xFF) / 255f
            return (((t * ta + b * ba * (1f - ta)) / oa) * 255f + 0.5f).toInt().coerceIn(0, 255)
        }
        return ((oa * 255f + 0.5f).toInt() shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }
}

/**
 * Soft masks for drop shadows and glows: a blurred rounded rectangle as an ALPHA_8 bitmap at a fraction of its
 * size, drawn stretched with a tinted paint. A CPU box blur, once per size: BlurMaskFilter draws wrong on the head
 * unit's GPU and API 29 has no live blur. Cached by size, so cards of one size share their masks. Main thread.
 */
object CardMasks {
    /** One baked mask, covering the shape grown by [pad] on every side (device px). */
    class Mask internal constructor(val bitmap: Bitmap, val pad: Float, private val key: Long, private val blurKey: Int, private val holeKey: Int) {
        internal fun matches(k: Long, b: Int, h: Int) = key == k && blurKey == b && holeKey == h && !bitmap.isRecycled
    }

    private val cache = ArrayList<Mask>(96)

    private fun key(w: Int, h: Int, r: Int): Long = (w.toLong() shl 40) or (h.toLong() shl 20) or r.toLong()

    /**
     * A [w]×[h] rounded rect of radius [r], blurred by a CSS blur radius [blur] (σ = blur / 2), device px. With
     * [holeDx] set, the unblurred box at that offset is cut out, as CSS clips an outer shadow to outside its box.
     */
    fun get(w: Float, h: Float, r: Float, blur: Float, holeDx: Float = Float.NaN, holeDy: Float = 0f, holeW: Float = 0f, holeH: Float = 0f, holeR: Float = 0f): Mask {
        val k = key(w.roundToInt(), h.roundToInt(), r.roundToInt())
        val bk = blur.roundToInt()
        val hk = if (holeDx.isNaN()) -1 else (holeDx.roundToInt() * 4099 + holeDy.roundToInt() * 31 + holeW.roundToInt() * 7 + holeH.roundToInt())
        for (m in cache) if (m.matches(k, bk, hk)) return m
        // wide blurs are smooth: a coarse mask stretched up loses nothing and costs far less
        val down = when {
            blur >= 48f -> 8f
            blur >= 16f -> 4f
            else -> 2f
        }
        val sigma = blur / 2f / down
        val box = max(1, ((sqrt(4f * sigma * sigma + 1f) - 1f) / 2f).roundToInt())
        val spread = box * 3 + 2
        val mw = ceil(w / down).toInt() + spread * 2
        val mh = ceil(h / down).toInt() + spread * 2
        val src = Bitmap.createBitmap(mw.coerceAtLeast(1), mh.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(src)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF000000.toInt() }
        canvas.drawRoundRect(spread.toFloat(), spread.toFloat(), spread + w / down, spread + h / down, r / down, r / down, p)
        val px = IntArray(mw * mh)
        src.getPixels(px, 0, mw, 0, 0, mw, mh)
        for (i in px.indices) px[i] = px[i] ushr 24
        blurAlpha(px, mw, mh, box)
        for (i in px.indices) px[i] = px[i].coerceIn(0, 255) shl 24
        src.setPixels(px, 0, mw, 0, 0, mw, mh)
        if (!holeDx.isNaN()) {
            val clear = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
            val l = spread + holeDx / down + 0.25f
            val t = spread + holeDy / down + 0.25f
            canvas.drawRoundRect(l, t, l + holeW / down - 0.5f, t + holeH / down - 0.5f, holeR / down, holeR / down, clear)
        }
        val alpha = src.extractAlpha()
        src.recycle()
        // views keep their own reference, so an evicted mask is only dropped, never recycled under them
        if (cache.size >= MAX) cache.removeAt(0)
        return Mask(alpha, spread * down, k, bk, hk).also { cache.add(it) }
    }

    /** Drops every mask (memory pressure); views holding one keep drawing it. */
    fun clear() = cache.clear()

    private const val MAX = 96

    /** Three box passes approximate a gaussian; [a] holds one alpha 0..255 per pixel, row-major. */
    private fun blurAlpha(a: IntArray, w: Int, h: Int, radius: Int) {
        val tmp = IntArray(a.size)
        repeat(3) {
            boxH(a, tmp, w, h, radius)
            boxV(tmp, a, w, h, radius)
        }
    }

    private fun boxH(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val div = r * 2 + 1
        for (y in 0 until h) {
            val row = y * w
            var sum = 0
            for (i in -r..r) sum += src[row + i.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                dst[row + x] = sum / div
                sum += src[row + (x + r + 1).coerceAtMost(w - 1)] - src[row + (x - r).coerceAtLeast(0)]
            }
        }
    }

    private fun boxV(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val div = r * 2 + 1
        for (x in 0 until w) {
            var sum = 0
            for (i in -r..r) sum += src[i.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                dst[y * w + x] = sum / div
                sum += src[(y + r + 1).coerceAtMost(h - 1) * w + x] - src[(y - r).coerceAtLeast(0) * w + x]
            }
        }
    }
}
