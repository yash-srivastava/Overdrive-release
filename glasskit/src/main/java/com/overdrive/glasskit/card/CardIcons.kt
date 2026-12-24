package com.overdrive.glasskit.card

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import androidx.core.graphics.PathParser

/**
 * A line icon on a 24-unit grid (round caps and joins, 1.8 stroke), parsed once into [Path]s. [draw] only scales
 * the canvas, so drawing allocates nothing.
 */
class CardIcon internal constructor(private val parts: Array<Part>) {
    internal class Part(val path: Path, val fill: Boolean, val width: Float)

    /** Draws with its top-left at ([x], [y]), [size] px square, in [paint]'s colour; [stroke] in grid units. */
    fun draw(c: Canvas, x: Float, y: Float, size: Float, paint: Paint, stroke: Float = 1.8f) {
        val k = size / 24f
        val save = c.save()
        c.translate(x, y)
        c.scale(k, k)
        val style = paint.style
        val width = paint.strokeWidth
        for (p in parts) {
            if (p.fill) {
                paint.style = Paint.Style.FILL
            } else {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = if (p.width > 0f) p.width else stroke
            }
            c.drawPath(p.path, paint)
        }
        paint.style = style
        paint.strokeWidth = width
        c.restoreToCount(save)
    }

    /** Draws centred on ([cx], [cy]). */
    fun drawCentered(c: Canvas, cx: Float, cy: Float, size: Float, paint: Paint, stroke: Float = 1.8f) =
        draw(c, cx - size / 2f, cy - size / 2f, size, paint, stroke)
}

/**
 * A line icon on the same grid and stroke as [CardIcon] whose parts follow a state `t` (0..1): a lock's shackle drops
 * into its body, a window's glass slides down, a boot lid lifts, a fan turns. Each part fades between its opacities at
 * t 0 and 1, and moves by its offset, rotation and vertical scale times t (or 1 - t). Clips are rectangles in grid
 * units. Parsed once; [draw] only transforms the canvas and sets the paint's colour, so it allocates nothing.
 */
class CardGlyph internal constructor(private val parts: Array<Part>) {
    internal class Part(
        val path: Path, val fill: Boolean, val width: Float,
        val a0: Float, val a1: Float,
        val dx: Float, val dy: Float, val rot: Float, val sy: Float, val px: Float, val py: Float,
        /** The motion is the t = 0 pose's (it eases away as t reaches 1). */
        val inv: Boolean,
        /** Drawn only inside this rectangle, or only outside [clipOut]. */
        val clip: RectF?, val clipOut: RectF?,
    )

    /** Draws at state [t] with its top-left at ([x], [y]), [size] px square, in [paint]'s colour. */
    fun draw(c: Canvas, x: Float, y: Float, size: Float, paint: Paint, t: Float, stroke: Float = 1.8f) {
        val k = size / 24f
        val save = c.save()
        c.translate(x, y)
        c.scale(k, k)
        val style = paint.style
        val width = paint.strokeWidth
        val color = paint.color
        val tt = if (t < 0f) 0f else if (t > 1f) 1f else t
        for (p in parts) {
            val a = p.a0 + (p.a1 - p.a0) * tt
            if (a <= 0.004f) continue
            paint.color = if (a >= 0.996f) color else CardColor.fade(color, a)
            val f = if (p.inv) 1f - tt else tt
            val moved = f != 0f && (p.dx != 0f || p.dy != 0f || p.rot != 0f || p.sy != 1f)
            val own = if (moved || p.clip != null || p.clipOut != null) c.save() else -1
            p.clip?.let { c.clipRect(it) }
            p.clipOut?.let { c.clipOutRect(it) }
            if (moved) {
                if (p.dx != 0f || p.dy != 0f) c.translate(p.dx * f, p.dy * f)
                if (p.rot != 0f) c.rotate(p.rot * f, p.px, p.py)
                if (p.sy != 1f) c.scale(1f, 1f + (p.sy - 1f) * f, p.px, p.py)
            }
            if (p.fill) {
                paint.style = Paint.Style.FILL
            } else {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = if (p.width > 0f) p.width else stroke
            }
            c.drawPath(p.path, paint)
            if (own >= 0) c.restoreToCount(own)
        }
        paint.color = color
        paint.style = style
        paint.strokeWidth = width
        c.restoreToCount(save)
    }

    /** Draws centred on ([cx], [cy]). */
    fun drawCentered(c: Canvas, cx: Float, cy: Float, size: Float, paint: Paint, t: Float, stroke: Float = 1.8f) =
        draw(c, cx - size / 2f, cy - size / 2f, size, paint, t, stroke)
}

/**
 * The vehicle controls' icons: one family on the 24-unit grid with the 1.8 stroke and round caps, an outline at rest
 * and a filled or two-tone form when on, and a small motion between the two. `t` is the state each one names; the
 * controls ease it when the car's state changes. Each parses on first use.
 */
object CarGlyphs {
    private class B {
        val parts = ArrayList<CardGlyph.Part>(6)
        fun p(d: String, fill: Boolean = false, width: Float = 0f, a0: Float = 1f, a1: Float = 1f,
              dx: Float = 0f, dy: Float = 0f, rot: Float = 0f, sy: Float = 1f, px: Float = 0f, py: Float = 0f,
              inv: Boolean = false, clip: RectF? = null, clipOut: RectF? = null, evenOdd: Boolean = false) = apply {
            val path = PathParser.createPathFromPathData(d)
            if (evenOdd) path.fillType = Path.FillType.EVEN_ODD
            parts.add(CardGlyph.Part(path, fill, width, a0, a1, dx, dy, rot, sy, px, py, inv, clip, clipOut))
        }
        fun build() = CardGlyph(parts.toTypedArray())
    }

    private fun g(block: B.() -> Unit): Lazy<CardGlyph> = lazy(LazyThreadSafetyMode.NONE) { B().apply(block).build() }

    internal const val LOCK_BODY = "M7.6 10.5h8.8a2.6 2.6 0 0 1 2.6 2.6v4.8a2.6 2.6 0 0 1-2.6 2.6H7.6A2.6 2.6 0 0 1 5 17.9v-4.8a2.6 2.6 0 0 1 2.6-2.6z"
    private const val KEYHOLE = "M12 13.4a1.45 1.45 0 0 1 .75 2.69V17.4a.75.75 0 0 1-1.5 0v-1.31A1.45 1.45 0 0 1 12 13.4z"
    internal const val SHACKLE = "M8.5 10.6V7.9a3.5 3.5 0 0 1 7 0v5.4"
    internal const val BOOT_CAR = "M2.8 16.3v-2.5c0-.8.5-1.4 1.2-1.6l3.5-1 2.5-3.4c.4-.6 1-.9 1.7-.9h3.4"
    internal const val BOOT_TAIL = "M19.9 12.3l.7.3c.6.3 1 .9 1 1.6v2.1"
    internal const val BOOT_SILL = "M2.8 16.3h1.9M9.1 16.3h5.8M19.1 16.3h2.5"
    internal const val BOOT_WHEELS = "M4.9 16.6a2.1 2.1 0 1 0 4.2 0a2.1 2.1 0 1 0-4.2 0M14.9 16.6a2.1 2.1 0 1 0 4.2 0a2.1 2.1 0 1 0-4.2 0"
    internal const val BOOT_LID = "M15.1 6.9l4.8 5.4"
    internal const val DOOR = "M4.5 19.5v-8.6l5.3-6.4h9.7v15z"
    internal const val DOOR_BELT = "M4.5 12.6h15M14.3 15.8h2.6"
    internal const val GLASS = "M6.4 11.2l4.3-5.1h7.2v5.1z"
    private const val GLASS_EDGE = "M10.7 6.1h7.2"
    private const val SHIELD = "M12 3.2 5 6v5.5c0 4.3 3 7.7 7 9.3 4-1.6 7-5 7-9.3V6z"
    private const val BLADES = "M12 10.2c-1-3.5.5-6.2 3-6.2 2 0 2.6 2.5.6 4.2-1.2 1-2.4 1.5-3.6 2" +
        "M13.6 12.9c3.6.8 5.2 3.4 4 5.6-1 1.7-3.5 1-4-1.6-.3-1.5-.2-2.8 0-4" +
        "M10.4 12.9c-2.6 2.6-5.7 2.7-6.9.5-1-1.7.8-3.6 3.3-2.8 1.5.4 2.6 1.2 3.6 2.3"
    private const val LAMP = "M10.6 6.3H9.2a5.7 5.7 0 0 0 0 11.4h1.4z"
    private const val CAR_FACE = "M6.3 17.8v-4.4l1.2-3.5c.3-.8 1-1.3 1.8-1.3h5.4c.8 0 1.5.5 1.8 1.3l1.2 3.5v4.4z"

    /** t 1 locked: the shackle drops into the body and the body fills (keyhole cut out); 0 lifted and swung open. */
    val lock by g {
        p(LOCK_BODY, a0 = 1f, a1 = 0f)
        p(LOCK_BODY + KEYHOLE, fill = true, a0 = 0f, a1 = 1f, evenOdd = true)
        p("M12 14.3v1.9", a0 = 1f, a1 = 0f)
        p(SHACKLE, dy = -2.6f, rot = -14f, px = 15.5f, py = 10.5f, inv = true, clipOut = RectF(5f, 10.5f, 19f, 20.5f))
    }

    /** t 1 open: the tailgate lifts on its hinge at the roof's end, a ghost of it where it closes. */
    val boot by g {
        p(BOOT_CAR)
        p(BOOT_TAIL)
        p(BOOT_SILL)
        p(BOOT_WHEELS)
        p(BOOT_LID, a0 = 0f, a1 = .32f)
        p(BOOT_LID, rot = -78f, px = 15.1f, py = 6.9f)
    }

    /** t 0 closed .. 1 fully open (the vent's crack is about .35): the glass slides down into the door. */
    val window by g {
        p(DOOR)
        p(DOOR_BELT)
        p(GLASS, fill = true, a0 = .3f, a1 = .3f, dy = 5.1f, clip = RectF(0f, 0f, 24f, 11.2f))
        p(GLASS_EDGE, width = 1.6f, dy = 5.1f, clip = RectF(0f, 0f, 24f, 11.2f))
    }

    /** t 1 on: the blades turn a third of a turn as it comes on, and fill. */
    val fan by g {
        p("M10.2 12a1.8 1.8 0 1 0 3.6 0a1.8 1.8 0 1 0-3.6 0")
        p(BLADES, rot = 120f, px = 12f, py = 12f)
        p("${BLADES.replace("M13.6", "zM13.6").replace("M10.4", "zM10.4")}z", fill = true, a0 = 0f, a1 = .28f, rot = 120f, px = 12f, py = 12f)
    }

    /** t 1 armed: the eye in the shield opens, and the shield fills. */
    val sentry by g {
        p(SHIELD)
        p(SHIELD, fill = true, a0 = 0f, a1 = .26f)
        p("M8.2 11.8c2.2-2.8 5.4-2.8 7.6 0-2.2 2.8-5.4 2.8-7.6 0z", sy = .12f, px = 12f, py = 11.8f, inv = true)
        p("M10.8 11.8a1.2 1.2 0 1 0 2.4 0a1.2 1.2 0 1 0-2.4 0", fill = true, a0 = 0f, a1 = 1f)
    }

    /** t 1 flashing: the lamp fills and its beams light and reach out. */
    val flash by g {
        p(LAMP)
        p(LAMP, fill = true, a0 = 0f, a1 = .3f)
        p("M14.2 8.2l5.6-1.5M14.2 12h6.1M14.2 15.8l5.6 1.5", a0 = .55f, a1 = 1f, dx = -.8f, inv = true)
    }

    /** t 1 sounding: the car's face with the horn's waves, a second wave coming in. */
    val find by g {
        p(CAR_FACE)
        p("M6.3 13.4h11.4M8.6 15.6h1.2M14.2 15.6h1.2M7.2 17.8v1.4M16.8 17.8v1.4")
        p("M3.6 9.4a5 5 0 0 0 0 6.4M20.4 9.4a5 5 0 0 1 0 6.4", a0 = .5f, a1 = 1f)
        p("M1.6 7.6a7.6 7.6 0 0 0 0 10M22.4 7.6a7.6 7.6 0 0 1 0 10", a0 = 0f, a1 = .9f)
    }
}

/** A paint for line icons: round caps and joins, anti-aliased. */
fun iconPaint(color: Int = 0xFFFFFFFF.toInt()): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    this.color = color
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
    style = Paint.Style.STROKE
}

/** The cards' icons. Each parses on first use. */
object CardIcons {
    private class B {
        val parts = ArrayList<CardIcon.Part>(4)
        fun p(d: String, fill: Boolean = false, width: Float = 0f) = apply { parts.add(CardIcon.Part(PathParser.createPathFromPathData(d), fill, width)) }
        fun circle(cx: Float, cy: Float, r: Float, fill: Boolean = false) = apply {
            parts.add(CardIcon.Part(Path().apply { addCircle(cx, cy, r, Path.Direction.CW) }, fill, 0f))
        }
        fun rect(x: Float, y: Float, w: Float, h: Float, rx: Float) = apply {
            parts.add(CardIcon.Part(Path().apply { addRoundRect(RectF(x, y, x + w, y + h), rx, rx, Path.Direction.CW) }, false, 0f))
        }
        fun build() = CardIcon(parts.toTypedArray())
    }

    private fun i(block: B.() -> Unit): Lazy<CardIcon> = lazy(LazyThreadSafetyMode.NONE) { B().apply(block).build() }

    val left by i { p("M15 6l-6 6 6 6") }
    val right by i { p("M9 6l6 6-6 6") }
    val up by i { p("M6 15l6-6 6 6") }
    val down by i { p("M6 9l6 6 6-6") }
    val plus by i { p("M12 5v14M5 12h14") }
    val minus by i { p("M5 12h14") }
    val fan by i {
        circle(12f, 12f, 1.8f)
        p("M12 10.2c-1-3.5.5-6.2 3-6.2 2 0 2.6 2.5.6 4.2-1.2 1-2.4 1.5-3.6 2")
        p("M13.6 12.9c3.6.8 5.2 3.4 4 5.6-1 1.7-3.5 1-4-1.6-.3-1.5-.2-2.8 0-4")
        p("M10.4 12.9c-2.6 2.6-5.7 2.7-6.9.5-1-1.7.8-3.6 3.3-2.8 1.5.4 2.6 1.2 3.6 2.3")
    }
    /** lv2-car2: a car seat from the side: headrest, reclined backrest, cushion, on its rail. */
    val seat by i {
        p("M8.9 2.6h2.6c.8 0 1.4.7 1.3 1.5l-.2 1.3c-.1.7-.7 1.2-1.4 1.2H8.6c-.8 0-1.4-.7-1.3-1.5l.2-1.3c.1-.7.7-1.2 1.4-1.2z")
        p("M8.4 8.6c.1-.8.8-1.4 1.6-1.4h1.4c.9 0 1.6.8 1.5 1.7l-.6 5.1h4.6c1.1 0 1.9 1 1.6 2l-.4 1.3c-.2.8-1 1.4-1.8 1.4H8.6c-1.1 0-1.9-.9-1.8-2L8.4 8.6z")
        p("M10 18.7v2.1M15.6 18.7v2.1M8.3 20.9h9.4")
    }

    /** lv2-car2: [seat] moved left with two heat waves: seat heating. */
    val seatHeat by i {
        p("M6.6 2.6h2.6c.8 0 1.4.7 1.3 1.5l-.2 1.3c-.1.7-.7 1.2-1.4 1.2H6.3c-.8 0-1.4-.7-1.3-1.5l.2-1.3c.1-.7.7-1.2 1.4-1.2z")
        p("M6.1 8.6c.1-.8.8-1.4 1.6-1.4h1.4c.9 0 1.6.8 1.5 1.7l-.6 5.1h4.6c1.1 0 1.9 1 1.6 2l-.4 1.3c-.2.8-1 1.4-1.8 1.4H6.3c-1.1 0-1.9-.9-1.8-2L6.1 8.6z")
        p("M7.7 18.7v2.1M13.3 18.7v2.1M6 20.9h9.4")
        p("M16.6 3.2c-.9 1 .9 2 0 3s.9 2 0 3M20 3.2c-.9 1 .9 2 0 3s.9 2 0 3")
    }
    /** seatcaps: [seatHeat]'s seat with a small snowflake for the waves: seat ventilation, as the launcher's bar draws it. */
    val seatVent by i {
        p("M6.6 2.6h2.6c.8 0 1.4.7 1.3 1.5l-.2 1.3c-.1.7-.7 1.2-1.4 1.2H6.3c-.8 0-1.4-.7-1.3-1.5l.2-1.3c.1-.7.7-1.2 1.4-1.2z")
        p("M6.1 8.6c.1-.8.8-1.4 1.6-1.4h1.4c.9 0 1.6.8 1.5 1.7l-.6 5.1h4.6c1.1 0 1.9 1 1.6 2l-.4 1.3c-.2.8-1 1.4-1.8 1.4H6.3c-1.1 0-1.9-.9-1.8-2L6.1 8.6z")
        p("M7.7 18.7v2.1M13.3 18.7v2.1M6 20.9h9.4")
        p("M18.4 2.6v7.2M15.3 4.4l6.2 3.6M15.3 8l6.2-3.6")
    }
    val snow by i { p("M12 3v18M4.2 7.5l15.6 9M4.2 16.5l15.6-9"); p("M9.5 4.5 12 6.5l2.5-2M9.5 19.5 12 17.5l2.5 2") }
    val defrostF by i {
        p("M3.5 15c2.5-6.5 14.5-6.5 17 0")
        p("M8 20c-.8-.8-.8-1.7 0-2.5s.8-1.7 0-2.5M12 20c-.8-.8-.8-1.7 0-2.5s.8-1.7 0-2.5M16 20c-.8-.8-.8-1.7 0-2.5s.8-1.7 0-2.5")
    }
    val defrostR by i {
        rect(4f, 5f, 16f, 9f, 2f)
        p("M8 21c-.8-.8-.8-1.7 0-2.5s.8-1.7 0-2.5M12 21c-.8-.8-.8-1.7 0-2.5s.8-1.7 0-2.5M16 21c-.8-.8-.8-1.7 0-2.5s.8-1.7 0-2.5")
    }
    val recirc by i { p("M4 15h3l1.5-4h7l1.5 4h3v3H4z"); p("M8 7.5a5 5 0 0 1 8.5-1"); p("M16.8 4.2l-.3 2.4-2.4-.2") }
    val steer by i { circle(12f, 12f, 8f); circle(12f, 12f, 2.2f); p("M4.6 10.5l5.3 1M14.1 11.5l5.3-1M12 14.2V20") }
    val power by i { p("M12 3.5v8"); p("M7 6.6a7.5 7.5 0 1 0 10 0") }
    // the vehicle controls' family at rest (CarGlyphs has them with their motion)
    val lock by i { p(CarGlyphs.LOCK_BODY); p("M8.5 10.6V7.9a3.5 3.5 0 0 1 7 0v2.7"); p("M12 14.3v1.9") }
    val unlock by i { p(CarGlyphs.LOCK_BODY); p("M8.5 10.5V7.9a3.5 3.5 0 0 1 6.8-1.2"); p("M12 14.3v1.9") }
    val trunk by i { p(CarGlyphs.BOOT_CAR); p(CarGlyphs.BOOT_TAIL); p(CarGlyphs.BOOT_SILL); p(CarGlyphs.BOOT_WHEELS); p(CarGlyphs.BOOT_LID) }
    val window by i { p(CarGlyphs.DOOR); p(CarGlyphs.DOOR_BELT); p("M10.7 6.1h7.2") }
    val locate by i { circle(12f, 12f, 6.5f); circle(12f, 12f, 2f, fill = true); p("M12 2.5v3M12 18.5v3M2.5 12h3M18.5 12h3") }
    val bt by i { p("M7 7.5l10 9-5 4.5V3l5 4.5-10 9") }
    val bolt by i { p("M13 3 5.5 13.5H12L11 21l7.5-10.5H12z") }
    val thermo by i { p("M10 14.5V5a2 2 0 0 1 4 0v9.5a3.8 3.8 0 1 1-4 0z") }
    val pin by i { p("M12 21s6.5-6.1 6.5-11A6.5 6.5 0 0 0 5.5 10c0 4.9 6.5 11 6.5 11z"); circle(12f, 10f, 2.4f) }
    val note by i { p("M9 18.5V6l10-2v12.5"); circle(6.5f, 18.5f, 2.5f); circle(16.5f, 16.5f, 2.5f) }
    /** The Music card's second chip: three upright sliders. */
    val sliders by i {
        p("M6 4v7.5M6 15.7V20M12 4v2.3M12 10.5V20M18 4v9M18 17.2V20")
        circle(6f, 13.6f, 2.1f); circle(12f, 8.4f, 2.1f); circle(18f, 15.1f, 2.1f)
    }
    // audiosrc: the car's own audio sources, for the Music card's source chip
    /** FM and AM: a radio with its aerial. */
    val radio by i { rect(3.5f, 9.5f, 17f, 11f, 2.5f); p("M7.5 9.5 17 4.5"); circle(9f, 15f, 2.4f); p("M14 13.2h3.2M14 16.8h3.2") }
    /** DAB: a broadcast mast. */
    val dab by i { circle(12f, 10.5f, 1.7f, fill = true); p("M12 12.5v8.5"); p("M8.6 7.1a4.8 4.8 0 0 0 0 6.8M15.4 7.1a4.8 4.8 0 0 1 0 6.8"); p("M5.8 4.3a8.8 8.8 0 0 0 0 12.4M18.2 4.3a8.8 8.8 0 0 1 0 12.4") }
    /** A USB drive: the USB mark. */
    val usb by i { p("M12 20V4"); p("M10 6.5 12 3.5l2 3"); p("M12 14.5 7.5 12V9.5"); rect(6.2f, 7f, 2.6f, 2.6f, .6f); p("M12 17l4.5-2.5v-3.3"); circle(16.5f, 9.8f, 1.4f); circle(12f, 20f, 1.4f, fill = true) }
    /** Music stored on the head unit. */
    val local by i { rect(4.5f, 4.5f, 15f, 15f, 3.2f); p("M11 15.3V9.2l4.6-1v5.8"); circle(9.7f, 15.3f, 1.4f); circle(14.3f, 14f, 1.4f) }
    /** A phone's own screen on the car's (CarPlay, Android Auto). */
    val projection by i { rect(3f, 5f, 18f, 12f, 2.6f); p("M9 20.5h6M12 17v3.5"); rect(6.2f, 8.4f, 3f, 3f, .8f); rect(10.5f, 8.4f, 3f, 3f, .8f); rect(14.8f, 8.4f, 3f, 3f, .8f) }
    val phone by i { p("M6.5 3.5h2.8l1.4 4.3-2 1.4a12 12 0 0 0 6 6l1.4-2 4.3 1.4v2.8a2 2 0 0 1-2.2 2C10.8 18.8 5.2 13.2 4.5 5.7a2 2 0 0 1 2-2.2z") }
    val callIn by i { p("M17.5 6.5 7 17"); p("M7 9.5V17h7.5") }
    val callOut by i { p("M6.5 17.5 17 7"); p("M9.5 7H17v7.5") }
    val callMissed by i { p("M4 8.5l6.5 6.5 4-4L20 16.5"); p("M4 12.5v-4h4") }
    val cam by i { rect(3f, 7f, 13f, 10f, 2.5f); p("M16 11l5-3v8l-5-3") }
    val play by i { p("M8 5.5v13l10.5-6.5z", fill = true) }
    val pause by i { p("M8 5.5v13M16 5.5v13", width = 3f) }
    val next by i { p("M6 6l8 6-8 6z", fill = true); p("M18 6v12", width = 2.4f) }
    val prev by i { p("M18 6l-8 6 8 6z", fill = true); p("M6 6v12", width = 2.4f) }
    val shield by i { p("M12 3 5 6v5.5c0 4.3 3 7.7 7 9.5 4-1.8 7-5.2 7-9.5V6z"); circle(12f, 11.5f, 2.4f) }
    val route by i { p("M6 20V9.5a3.5 3.5 0 0 1 3.5-3.5H17"); p("M14 3l3 3-3 3") }
    val home by i { p("M4 11.5 12 5l8 6.5"); p("M6.5 10v9.5h11V10") }
    val work by i { rect(4f, 8f, 16f, 11f, 2.5f); p("M9 8V6.5A1.5 1.5 0 0 1 10.5 5h3A1.5 1.5 0 0 1 15 6.5V8"); p("M4 13h16") }
    val star by i { p("M12 4.5l2.3 4.7 5.2.8-3.8 3.7.9 5.2L12 16.4l-4.6 2.5.9-5.2-3.8-3.7 5.2-.8z") }
    val search by i { circle(10.5f, 10.5f, 6f); p("M15 15l5 5") }
    val flag by i { p("M6 21V4h11l-2 3.5 2 3.5H6") }
    val clock by i { circle(12f, 12f, 8.5f); p("M12 7.5V12l3 2") }
    val calendar by i { rect(4f, 5.5f, 16f, 14.5f, 2.5f); p("M4 10h16M8.5 3.5v4M15.5 3.5v4") }
    val plug by i { p("M9 3.5v5M15 3.5v5"); p("M7 8.5h10v3a5 5 0 0 1-10 0z"); p("M12 16.5V21") }
    val warn by i { p("M12 4l9 16H3z"); p("M12 10v4M12 17.2v.3") }
    val apps by i { for (y in floatArrayOf(6f, 12f, 18f)) for (x in floatArrayOf(6f, 12f, 18f)) circle(x, y, 1.4f) }
    val gauge by i { p("M4 16a8 8 0 1 1 16 0"); p("M12 16l4-5") }
    val road by i { p("M8 4l-3 16M16 4l3 16"); p("M12 5v2.5M12 10.5v3M12 16.5v3") }
    val car by i {
        p("M4 15.5 5.8 10a2 2 0 0 1 1.9-1.4h8.6a2 2 0 0 1 1.9 1.4L20 15.5V19h-2.5v-1.5h-11V19H4z")
        circle(7.5f, 15.2f, 1f); circle(16.5f, 15.2f, 1f)
    }
    val bookmark by i { p("M7 4h10v16l-5-3.5L7 20z") }
    val spark by i { p("M12 3v4M12 17v4M3 12h4M17 12h4M5.6 5.6l2.8 2.8M15.6 15.6l2.8 2.8M5.6 18.4l2.8-2.8M15.6 8.4l2.8-2.8") }
    val check by i { p("M5 12.5l4.5 4.5L19 7.5") }
    // car controls: the tiles' own glyphs
    val sunroof by i { p("M6 4.5h12a1.5 1.5 0 0 1 1.5 1.5v12a1.5 1.5 0 0 1-1.5 1.5H6A1.5 1.5 0 0 1 4.5 18V6A1.5 1.5 0 0 1 6 4.5z"); p("M8 8h8v4.5H8z") }
    val mirror by i { p("M4 9.5c0-2 1.6-3.5 3.6-3.5H17a3 3 0 0 1 3 3v3a3 3 0 0 1-3 3h-6.5L4 13z"); p("M10.5 15v3.5") }
    val beam by i { p("M10.6 6.3H9.2a5.7 5.7 0 0 0 0 11.4h1.4z"); p("M14 8h6M14 12h6M14 16h6") }
    val sync by i { p("M5 9a7 7 0 0 1 12.2-2.8L19 8"); p("M19 4v4h-4"); p("M19 15a7 7 0 0 1-12.2 2.8L5 16"); p("M5 20v-4h4") }
    val leaf by i { p("M5 19c0-8 5-13 14-14-1 9-6 14-14 14z"); p("M5 19l7-7") }
    val regen by i { p("M5.5 13.5A6.5 6.5 0 1 0 8 7.4"); p("M8 3.5v4H4"); p("M12.5 9l-2 3.5h3l-2 3.5") }
    val auto by i { p("M7 18 12 6l5 12M9 14h6") }
    val cross by i { p("M6 6l12 12M18 6 6 18") }
}
