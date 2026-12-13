package com.overdrive.glasskit.card

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The legibility halo of a card with no glass behind it ([CardBare]): a soft shadow of the other tone around
 * everything its face draws, so the text stays legible on any wallpaper without a plate. Two ALPHA_8 masks, baked on
 * the CPU from the face's own drawing (BlurMaskFilter draws wrong on the head unit's GPU and API 29 has no live blur)
 * and drawn stretched in the halo's colour:
 *
 * - **tight**, near full size: the stronger of a crisp rim (a little blur, spread far) and a soft shadow (more blur,
 *   spread a little), so it is at full strength ([CardBare.edgeAlpha]) right at each glyph's edge, even a small
 *   label's, and then fades softly over several px rather than ending in an outline;
 * - **glow**, at a sixth: wide and faint ([CardBare.glowAlpha]), the lock screen's soft shadow.
 *
 * The card bakes again when its face draws something new ([GlassCardView]); the bitmaps and buffers are kept between
 * bakes (the scratch arrays are shared: bakes run on the main thread). Main thread.
 */
internal class CardHalo {
    private val tight = Mask()
    private val glow = Mask()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var tightColor = 0
    private var glowColor = 0

    /** Bakes the halo of [face] as it draws now in a [w]×[h] px card, [u] px per design px, behind [light] ink. */
    fun bake(face: CardFace, w: Int, h: Int, u: Float, light: Boolean) {
        if (w <= 0 || h <= 0) return
        val color = CardBare.haloColor(light)
        tightColor = CardColor.alpha(color, CardBare.edgeAlpha(light))
        glowColor = CardColor.alpha(color, CardBare.glowAlpha(light))
        // a finer mask for a smaller card; a big one's is at most TIGHT_PX pixels
        val s = min(1f, sqrt(TIGHT_PX / (w.toFloat() * h)))
        tight.bake(face, w, h, s, CardBare.boxRadius(RIM_SIGMA * u * s), RIM_SPREAD, CardBare.boxRadius(SOFT_SIGMA * u * s), SOFT_SPREAD)
        glow.bake(face, w, h, GLOW_SCALE, CardBare.boxRadius(GLOW_SIGMA * u * GLOW_SCALE), GLOW_SPREAD)
    }

    fun draw(c: Canvas) {
        glow.draw(c, paint, glowColor)
        tight.draw(c, paint, tightColor)
    }

    /** Lets the bitmaps go (the card left the grid, or went back to its glass). */
    fun release() {
        tight.release()
        glow.release()
    }

    private class Mask {
        private var bitmap: Bitmap? = null
        private var canvas: Canvas? = null
        private var bytes: ByteBuffer? = null
        private val dst = RectF()

        /**
         * Bakes [face] at [s] of its size: its coverage blurred by box radius [r] and spread [k]; with [r2], the stronger
         * of that and the coverage blurred by [r2] and spread [k2] (one mask, so the two never add up).
         */
        fun bake(face: CardFace, w: Int, h: Int, s: Float, r: Int, k: Float, r2: Int = 0, k2: Float = 1f) {
            val pad = max(r, r2) * 3 + 2
            val mw = ceil(w * s).toInt() + pad * 2
            val mh = ceil(h * s).toInt() + pad * 2
            var b = bitmap
            if (b == null || b.width != mw || b.height != mh || b.isRecycled) {
                // never recycled: a frame being drawn may still hold the old one; the collector takes it
                b = Bitmap.createBitmap(mw, mh, Bitmap.Config.ALPHA_8)
                bitmap = b
                canvas = Canvas(b)
            }
            val cv = canvas ?: return
            b.eraseColor(0)
            val save = cv.save()
            cv.translate(pad.toFloat(), pad.toFloat())
            cv.scale(s, s)
            // what the card draws: the face and its header's words
            face.beginDraw()
            face.draw(cv)
            face.drawCaption(cv)
            cv.restoreToCount(save)
            // the coverage, blurred and spread on the CPU, back into the bitmap
            val stride = b.rowBytes
            val size = stride * mh
            val buf = bytes?.takeIf { it.capacity() >= size } ?: ByteBuffer.allocate(size).also { bytes = it }
            buf.rewind()
            b.copyPixelsToBuffer(buf)
            val raw = buf.array()
            val n = mw * mh
            val a = scratch(n, 0)
            val tmp = scratch(n, 1)
            for (y in 0 until mh) {
                val row = y * stride
                val out = y * mw
                for (x in 0 until mw) a[out + x] = raw[row + x].toInt() and 0xFF
            }
            if (r2 > 0) {
                val soft = scratch(n, 2)
                System.arraycopy(a, 0, soft, 0, n)
                CardBare.blur(soft, tmp, mw, mh, r2)
                CardBare.spread(soft, n, k2)
                CardBare.blur(a, tmp, mw, mh, r)
                CardBare.spread(a, n, k)
                for (i in 0 until n) if (soft[i] > a[i]) a[i] = soft[i]
            } else {
                CardBare.blur(a, tmp, mw, mh, r)
                CardBare.spread(a, n, k)
            }
            for (y in 0 until mh) {
                val row = y * stride
                val src = y * mw
                for (x in 0 until mw) raw[row + x] = a[src + x].toByte()
            }
            buf.rewind()
            b.copyPixelsFromBuffer(buf)
            dst.set(-pad / s, -pad / s, (mw - pad) / s, (mh - pad) / s)
        }

        fun draw(c: Canvas, p: Paint, color: Int) {
            val b = bitmap ?: return
            if (b.isRecycled) return
            p.color = color // a packed colour: setAlpha allocates on API 29
            c.drawBitmap(b, null, dst, p)
        }

        fun release() {
            bitmap = null
            canvas = null
            bytes = null
        }
    }

    companion object {
        /** The tight mask's most pixels (a 6×2 card's is about two thirds of its size). */
        private const val TIGHT_PX = 120_000f
        /** The rim's blur, design px (σ; at least a mask px), and how far it stays at full strength: to where it falls to 1/4. */
        private const val RIM_SIGMA = 1.6f
        private const val RIM_SPREAD = 4f
        /** The soft shadow's blur, design px (σ), at 0.8 of full strength at an edge and fading from there. */
        private const val SOFT_SIGMA = 5f
        private const val SOFT_SPREAD = 1.6f
        private const val GLOW_SCALE = 1f / 6f
        /** The glow's blur, design px (σ). */
        private const val GLOW_SIGMA = 15f
        private const val GLOW_SPREAD = 1.6f

        private val scratch = arrayOf(IntArray(0), IntArray(0), IntArray(0))

        private fun scratch(n: Int, i: Int): IntArray {
            if (scratch[i].size < n) scratch[i] = IntArray(n)
            return scratch[i]
        }

        /** Memory is short: the shared scratch goes (a bake makes it again). */
        fun trimMemory() {
            for (i in scratch.indices) scratch[i] = IntArray(0)
        }
    }
}
