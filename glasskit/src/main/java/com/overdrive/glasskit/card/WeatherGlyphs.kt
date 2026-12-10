package com.overdrive.glasskit.card

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF

/**
 * The weather card's small condition icons (the hourly strip, the pill): sun, moon, clouds, rain, snow, storm, fog,
 * in colour, on a 32-unit grid. Paths are built once; [draw] only moves the canvas and sets paint colours, so it
 * allocates nothing. [light] draws them for a pale sky: deeper colours and outlined clouds.
 */
object WeatherGlyph {
    const val SUN = 0
    const val MOON = 1
    const val SUN_CLOUD = 2
    const val MOON_CLOUD = 3
    const val CLOUD = 4
    const val FOG = 5
    const val DRIZZLE = 6
    const val RAIN = 7
    const val SUN_RAIN = 8
    const val MOON_RAIN = 9
    const val SLEET = 10
    const val SNOW = 11
    const val STORM = 12
    const val HAIL = 13

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val sunRays: Path by lazy(LazyThreadSafetyMode.NONE) {
        Path().apply {
            for (i in 0 until 8) {
                val a = Math.toRadians(i * 45.0)
                val c = Math.cos(a).toFloat()
                val s = Math.sin(a).toFloat()
                moveTo(16f + c * 9.6f, 16f + s * 9.6f)
                lineTo(16f + c * 12.6f, 16f + s * 12.6f)
            }
        }
    }

    private val moon: Path by lazy(LazyThreadSafetyMode.NONE) {
        val disc = Path().apply { addCircle(16f, 16f, 8.5f, Path.Direction.CW) }
        val bite = Path().apply { addCircle(20.5f, 12.5f, 7.2f, Path.Direction.CW) }
        Path().apply { op(disc, bite, Path.Op.DIFFERENCE) }
    }

    /** A cumulus: three puffs on a flat, rounded base. */
    private val cloud: Path by lazy(LazyThreadSafetyMode.NONE) {
        val p = Path().apply { addCircle(11.2f, 18.6f, 5.6f, Path.Direction.CW) }
        p.op(Path().apply { addCircle(17.4f, 14.6f, 7.4f, Path.Direction.CW) }, Path.Op.UNION)
        p.op(Path().apply { addCircle(23.6f, 18.8f, 5.2f, Path.Direction.CW) }, Path.Op.UNION)
        p.op(Path().apply { addRoundRect(RectF(5.6f, 18.2f, 28.8f, 24.2f), 3f, 3f, Path.Direction.CW) }, Path.Op.UNION)
        p
    }

    /** The cloud lifted and shrunk, to leave room for what falls below it. */
    private val highCloud: Path by lazy(LazyThreadSafetyMode.NONE) {
        Path(cloud).apply { transform(Matrix().apply { setScale(0.9f, 0.9f, 17f, 6f) }) }
    }

    /** The cloud moved to the lower right, in front of a sun or moon. */
    private val frontCloud: Path by lazy(LazyThreadSafetyMode.NONE) {
        Path(cloud).apply { transform(Matrix().apply { setScale(0.82f, 0.82f); postTranslate(6.4f, 7.4f) }) }
    }

    private val smallMoon: Path by lazy(LazyThreadSafetyMode.NONE) {
        Path(moon).apply { transform(Matrix().apply { setScale(0.72f, 0.72f, 16f, 16f); postTranslate(-4.6f, -4.4f) }) }
    }

    private val bolt: Path by lazy(LazyThreadSafetyMode.NONE) {
        Path().apply {
            moveTo(17.6f, 19.4f); lineTo(12.6f, 26.4f); lineTo(16.4f, 26.4f); lineTo(14.6f, 31f)
            lineTo(20.4f, 23.4f); lineTo(16.6f, 23.4f); lineTo(18.8f, 19.4f); close()
        }
    }

    private val fogLines: Path by lazy(LazyThreadSafetyMode.NONE) {
        Path().apply {
            moveTo(6f, 13f); lineTo(26f, 13f)
            moveTo(4f, 18f); lineTo(22f, 18f)
            moveTo(9f, 23f); lineTo(28f, 23f)
        }
    }

    private val drops: Path by lazy(LazyThreadSafetyMode.NONE) {
        Path().apply {
            moveTo(12f, 24.4f); lineTo(10.6f, 28.6f)
            moveTo(17.4f, 24.4f); lineTo(16f, 28.6f)
            moveTo(22.8f, 24.4f); lineTo(21.4f, 28.6f)
        }
    }

    // ── colours: [0] for a dark sky, [1] for a pale one ─────────────────────────────────────
    private val SUN_CORE = intArrayOf(0xFFFFD54A.toInt(), 0xFFF5B400.toInt())
    private val SUN_RAY = intArrayOf(0xFFFFC23A.toInt(), 0xFFE89A00.toInt())
    private val MOON_C = intArrayOf(0xFFF4ECCB.toInt(), 0xFF8E8A7A.toInt())
    private val CLOUD_C = intArrayOf(0xFFF1F4F8.toInt(), 0xFFFFFFFF.toInt())
    private val DARK_CLOUD_C = intArrayOf(0xFFB8C3D0.toInt(), 0xFFB9C4D1.toInt())
    private val OUTLINE = intArrayOf(0x40000000, 0xFF8796A8.toInt())
    private val RAIN_C = intArrayOf(0xFF6CC2FF.toInt(), 0xFF2F84D8.toInt())
    private val SNOW_C = intArrayOf(0xFFFFFFFF.toInt(), 0xFF7FA6CC.toInt())
    private val BOLT_C = intArrayOf(0xFFFFD34D.toInt(), 0xFFF0A800.toInt())
    private val FOG_C = intArrayOf(0xFFDCE2E8.toInt(), 0xFF8592A0.toInt())

    /** Draws icon [kind] with its top-left at ([x], [y]), [size] px square. */
    fun draw(c: Canvas, kind: Int, x: Float, y: Float, size: Float, light: Boolean, alpha: Float = 1f) {
        val k = size / 32f
        val m = if (light) 1 else 0
        val save = c.save()
        c.translate(x, y)
        c.scale(k, k)
        val a = alpha.coerceIn(0f, 1f)
        when (kind) {
            SUN -> sun(c, m, a, 0f, 0f, 1f)
            MOON -> moon(c, m, a, moon)
            SUN_CLOUD -> { sunSmall(c, m, a); cloud(c, m, a, frontCloud, false) }
            MOON_CLOUD -> { moon(c, m, a, smallMoon); cloud(c, m, a, frontCloud, false) }
            CLOUD -> cloud(c, m, a, cloud, false)
            FOG -> { cloud(c, m, a * 0.55f, highCloud, false); stroke(c, fogLines, FOG_C[m], a, 2.2f) }
            DRIZZLE -> { cloud(c, m, a, highCloud, false); dots(c, RAIN_C[m], a, 1.15f) }
            RAIN -> { cloud(c, m, a, highCloud, true); stroke(c, drops, RAIN_C[m], a, 2.1f) }
            SUN_RAIN -> { sunSmall(c, m, a); cloud(c, m, a, highCloud, false); stroke(c, drops, RAIN_C[m], a, 2.1f) }
            MOON_RAIN -> { moon(c, m, a, smallMoon); cloud(c, m, a, highCloud, false); stroke(c, drops, RAIN_C[m], a, 2.1f) }
            SLEET -> { cloud(c, m, a, highCloud, true); stroke(c, drops, RAIN_C[m], a, 2f); dots(c, SNOW_C[m], a, 1.3f, 2.2f) }
            SNOW -> { cloud(c, m, a, highCloud, false); dots(c, SNOW_C[m], a, 1.5f) }
            STORM -> { cloud(c, m, a, highCloud, true); fillPath(c, bolt, BOLT_C[m], a) }
            HAIL -> { cloud(c, m, a, highCloud, true); fillPath(c, bolt, BOLT_C[m], a); dots(c, SNOW_C[m], a, 1.4f, -3.6f) }
            else -> cloud(c, m, a, cloud, false)
        }
        c.restoreToCount(save)
    }

    private fun sun(c: Canvas, m: Int, a: Float, dx: Float, dy: Float, k: Float) {
        val s = c.save()
        if (dx != 0f || dy != 0f || k != 1f) { c.translate(dx, dy); c.scale(k, k, 16f, 16f) }
        stroke(c, sunRays, SUN_RAY[m], a, 2.2f)
        fill.color = CardColor.fade(SUN_CORE[m], a)
        c.drawCircle(16f, 16f, 6.6f, fill)
        c.restoreToCount(s)
    }

    /** The sun, smaller, at the upper left (behind a cloud). */
    private fun sunSmall(c: Canvas, m: Int, a: Float) = sun(c, m, a, -4.8f, -4.6f, 0.74f)

    private fun moon(c: Canvas, m: Int, a: Float, p: Path) {
        fill.color = CardColor.fade(MOON_C[m], a)
        c.drawPath(p, fill)
    }

    private fun cloud(c: Canvas, m: Int, a: Float, p: Path, dark: Boolean) {
        fill.color = CardColor.fade(if (dark) DARK_CLOUD_C[m] else CLOUD_C[m], a)
        c.drawPath(p, fill)
        stroke(c, p, OUTLINE[m], a, if (m == 1) 1.2f else 0.8f)
    }

    private fun stroke(c: Canvas, p: Path, color: Int, a: Float, width: Float) {
        line.color = CardColor.fade(color, a)
        line.strokeWidth = width
        c.drawPath(p, line)
    }

    private fun fillPath(c: Canvas, p: Path, color: Int, a: Float) {
        fill.color = CardColor.fade(color, a)
        c.drawPath(p, fill)
    }

    /** Three dots below the cloud (drizzle, snow); [dy] lifts or drops them. */
    private fun dots(c: Canvas, color: Int, a: Float, r: Float, dy: Float = 0f) {
        fill.color = CardColor.fade(color, a)
        c.drawCircle(11.4f, 26.4f + dy, r, fill)
        c.drawCircle(17f, 28.4f + dy, r, fill)
        c.drawCircle(22.6f, 26.4f + dy, r, fill)
    }
}
