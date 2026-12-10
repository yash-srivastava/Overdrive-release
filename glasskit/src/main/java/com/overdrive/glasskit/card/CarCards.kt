package com.overdrive.glasskit.card

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import com.overdrive.app.overlay.glass.GlassRoadSenseView
import com.overdrive.app.overlay.glass.GlassStrings
import com.overdrive.app.overlay.glass.GlassUnits
import com.overdrive.glasskit.GlassDataSource
import com.overdrive.glasskit.GlassShape
import com.overdrive.glasskit.R
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// ── Sentry ───────────────────────────────────────────────────────────────────────────────────

/**
 * Sentry (`sentryW`): armed or not, the latest event with its camera and time, and today's count. lv2-sentry: the
 * event's thumb is its real still when the host has one (the drawn stand-in while it loads or when there is none), a
 * tap opens that event's clip, and a day without events reads "No events today", with no picture.
 */
class SentryFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.SENTRY
    override val labelRes = R.string.glass_card_sentry

    private var s: CardSentry? = null
    private val chip = CardTxt(14)
    private var armed = false
    private var rawTitle = ""
    private var title: CharSequence = ""
    private var rawSub = ""
    private var sub: CharSequence = ""
    private var showThumb = true
    /** lv2-sentry: no event today: the card says just that. */
    private var noneToday = false
    private val cam = CardTxt(24)
    private val st = VStack()
    private var iRow = 0
    private val thumb = RectF()
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var thumbFor = -2
    private var thumbBitmap: Bitmap? = null
    // lv2-sentry: the still, cover-cropped into the thumb, and a scrim that keeps its caption legible
    private val stillPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val stillMatrix = Matrix()
    private var stillFor: Bitmap? = null
    private val stillRect = RectF()
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val titleP = textPaint()
    private val capP = textPaint()
    private val chipRect = RectF()
    private var want = -1

    override fun hasData(data: GlassDataSource) = data.card(CardKeys.SENTRY) != null

    override fun layout() {
        st.reset()
        clearRegions()
        type(titleP, SEMIBOLD, if (compact) 18f else 24f); titleP.color = t.ink
        type(faint, SEMIBOLD, if (compact) 14f else 16f); faint.color = t.ink3
        type(capP, BOLD, 11f, 0.1f); capP.color = CardColor.alpha(t.tint(0xFFE7F2ED.toInt()), .6f)
        if (compact) {
            thumb.setEmpty()
            chipRect.set(0f, 0f, w, h)
            region(ID_ARM, chipRect)
        } else {
            st.add(16f * u, 8f * u, 1f)
            iRow = st.add(84f * u, 56f * u, 2f)
            st.add(0f, 0f, 1f)
            st.solve(padY + headerH(true), h - padY * 2 - headerH(true))
            val th = min(st.height(iRow), 84f * u * if (shape == GlassShape.LARGE) 1.6f else 1.25f)
            val tw = th * 150f / 84f
            val top = st.top(iRow) + (st.height(iRow) - th) / 2f
            thumb.set(pad, top, pad + tw, top + th)
            thumbFor = -2
            stillFor = null
            // dark from below the middle down, under the camera and time
            scrimPaint.shader = LinearGradient(0f, thumb.top + th * .42f, 0f, thumb.bottom,
                0x00000000, 0x9E000000.toInt(), Shader.TileMode.CLAMP)
        }
        rebuild()
    }

    /** The stand-in for the latest event's frame: a dark camera frame with scan lines and the shape of what it saw. */
    private fun bakeThumb(kind: Int) {
        if (thumb.isEmpty || thumbFor == kind) return
        thumbFor = kind
        val tw = thumb.width().toInt().coerceAtLeast(1)
        val th = thumb.height().toInt().coerceAtLeast(1)
        val b = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val k = th / 84f
        c.clipPath(Path().apply { addRoundRect(RectF(0f, 0f, tw.toFloat(), th.toFloat()), 14f * k, 14f * k, Path.Direction.CW) })
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, 0f, th.toFloat(), t.tint(0xFF142320.toInt()), t.tint(0xFF050B09.toInt()), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, tw.toFloat(), th.toFloat(), p)
        p.shader = null
        p.color = CardColor.alpha(0xFFFFFFFF.toInt(), .03f)
        var x = 0f
        while (x < tw) { c.drawRect(x, 0f, x + 2f * k, th.toFloat(), p); x += 6f * k }
        if (kind != NONE && kind != 0) {
            val shape = Path()
            when (kind) {
                2 -> shape.addRoundRect(RectF(22f * k, 10f * k, 46f * k, 58f * k), floatArrayOf(12f * k, 12f * k, 12f * k, 12f * k, 4f * k, 4f * k, 4f * k, 4f * k), Path.Direction.CW)
                3 -> shape.addRoundRect(RectF(14f * k, 26f * k, 70f * k, 56f * k), 8f * k, 8f * k, Path.Direction.CW)
                4 -> { shape.addCircle(26f * k, 48f * k, 10f * k, Path.Direction.CW); shape.addCircle(54f * k, 48f * k, 10f * k, Path.Direction.CW) }
                5 -> shape.addOval(RectF(16f * k, 30f * k, 58f * k, 54f * k), Path.Direction.CW)
                else -> shape.addRoundRect(RectF(20f * k, 18f * k, 56f * k, 54f * k), 6f * k, 6f * k, Path.Direction.CW)
            }
            p.color = CardColor.alpha(0xFFFFB870.toInt(), .35f)
            c.drawPath(shape, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = 2f * k
            p.color = 0xFFFFA23A.toInt()
            c.drawPath(shape, p)
        }
        thumbBitmap = b
        thumbPaint.shader = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).also {
            it.setLocalMatrix(Matrix().apply { setTranslate(thumb.left, thumb.top) })
        }
    }

    /** lv2-sentry: the still's shader, cover-cropped into the thumb; made again only when the still or the thumb moves. */
    private fun layoutStill(b: Bitmap?) {
        if (b == null || b.isRecycled || b.width <= 0 || b.height <= 0 || thumb.isEmpty) {
            stillFor = null
            stillPaint.shader = null
            return
        }
        if (b === stillFor && stillRect == thumb) return
        stillFor = b
        stillRect.set(thumb)
        val scale = max(thumb.width() / b.width, thumb.height() / b.height)
        stillMatrix.setScale(scale, scale)
        stillMatrix.postTranslate(thumb.left + (thumb.width() - b.width * scale) / 2f, thumb.top + (thumb.height() - b.height * scale) / 2f)
        stillPaint.shader = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).also { it.setLocalMatrix(stillMatrix) }
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.SENTRY)
        if (n == s && n != null) return false
        s = n
        rebuild()
        return true
    }

    private fun rebuild() {
        val se = s ?: CardSentry()
        armed = if (want >= 0) want == 1 else se.armed == YES
        chip.clear()
        if (se.armed != NONE || want >= 0) chip.set(str(if (armed) R.string.glass_card_armed else R.string.glass_card_sentry_off).uppercase())
        noneToday = se.eventsToday == 0
        val noun = when (se.lastKind) {
            2 -> R.string.glass_card_ev_person; 3 -> R.string.glass_card_ev_vehicle; 4 -> R.string.glass_card_ev_bike
            5 -> R.string.glass_card_ev_animal; 1 -> R.string.glass_card_ev_motion; else -> 0
        }
        rawTitle = when {
            noun == 0 -> ""
            !se.lastCamera.isNullOrBlank() -> str(R.string.glass_card_event_near, str(noun), se.lastCamera)
            else -> str(R.string.glass_card_event_seen, str(noun))
        }
        val count = when {
            se.eventsToday == NONE -> ""
            se.eventsToday == 0 -> str(R.string.glass_card_no_events)
            se.eventsToday == 1 -> str(R.string.glass_card_one_event)
            else -> str(R.string.glass_card_events_today, se.eventsToday)
        }
        rawSub = if (se.clipSaved && count.isNotEmpty()) str(R.string.glass_card_clip_saved, count) else count
        // lv2-sentry: an older event is not news today: the card says "No events today" alone, in the title's place
        if (noneToday) {
            rawTitle = count
            rawSub = ""
        }
        if (compact) {
            rawTitle = str(if (armed) R.string.glass_card_armed_word else R.string.glass_card_sentry_off)
            rawSub = count
        }
        cam.clear()
        if (!se.lastCamera.isNullOrBlank()) cam.set(se.lastCamera.uppercase())
        if (se.lastMin != NONE) { if (!cam.isEmpty) cam.add(" · "); cam.hhmm(se.lastMin) }
        layoutStill(if (noneToday) null else se.still)
        // the drawn stand-in only while there is no still
        if (!noneToday && stillFor == null) bakeThumb(se.lastKind)
        fitText()
        if (!compact && w > 0f) {
            chipRect.set(w - pad - (24f * u + 26f * u + chip.width(chipText)), padY, w - pad, padY + 30f * u)
            clearRegions()
            region(ID_ARM, chipRect)
        }
    }

    private fun fitText() {
        if (w <= 0f) return
        if (compact) {
            val x = pad + 34f * u
            title = ellipsize(rawTitle, titleP, w - pad - x)
            sub = ellipsize(rawSub, faint, w - pad - x)
            return
        }
        showThumb = !noneToday && rawTitle.isNotEmpty() && w - pad - (thumb.right + 16f * u) >= 180f * u
        val room = w - pad - (if (showThumb) thumb.right + 16f * u else pad)
        title = fit(rawTitle, titleP, SEMIBOLD, room, 24f, 21f, 19f)
        titleP.color = if (noneToday) t.ink2 else t.ink
        sub = ellipsize(rawSub, faint, room)
    }

    override fun describe(): CharSequence = labelText + " " + chip + " " + rawTitle + " " + rawSub

    override fun onTap(id: Int) {
        if (id != ID_ARM || isBusy(id)) return
        val next = if (armed) 0 else 1
        want = next
        rebuild()
        act(id, CardAction(CardAction.SENTRY, next)) { want = -1; rebuild() }
    }

    // lv2-sentry: the latest event (today's, or of an unknown day) opens its own clip; else the Sentry recordings
    override fun onTapCard(): Boolean {
        val se = s
        val event = se?.eventId?.takeIf { se.eventsToday != 0 }
        return open(CardAction(CardAction.OPEN_CORE, text = if (event != null) "sentry:$event" else "sentry"))
    }

    override fun draw(c: Canvas) {
        val nowMs = SystemClock.uptimeMillis()
        if (compact) {
            drawFeedback(c, chipRect, t.radius * u, ID_ARM, nowMs)
            icon.color = if (armed) t.accent else t.ink3
            val x = pad + 34f * u
            if (shape == GlassShape.PILL) {
                CardIcons.shield.draw(c, pad, padY, 24f * u, icon)
                c.drawText(title, 0, title.length, pad, h - padY - faint.textSize * 1.3f, titleP)
                c.drawText(sub, 0, sub.length, pad, h - padY, faint)
                return
            }
            CardIcons.shield.draw(c, pad, h / 2f - 13f * u, 26f * u, icon)
            c.drawText(title, 0, title.length, x, h / 2f - 2f * u, titleP)
            c.drawText(sub, 0, sub.length, x, h / 2f + faint.textSize + 2f * u, faint)
            return
        }
        drawLabel(c, true)
        drawHeaderChip(c, chip, CardIcons.shield, if (armed) Tone.ACCENT else Tone.MUTED)
        if (!chip.isEmpty) drawFeedback(c, chipRect, 15f * u, ID_ARM, nowMs)
        val hasEvent = rawTitle.isNotEmpty() && !noneToday
        var x = pad
        if (hasEvent && showThumb && (stillFor != null || thumbBitmap != null)) {
            if (stillFor != null) {
                val r = thumb.height() * 14f / 84f
                c.drawRoundRect(thumb, r, r, stillPaint)
                if (!cam.isEmpty) c.drawRoundRect(thumb, r, r, scrimPaint)
            } else {
                c.drawRect(thumb, thumbPaint)
            }
            if (!cam.isEmpty) cam.draw(c, thumb.right - 8f * u - cam.width(capP), thumb.bottom - 8f * u, capP)
            x = thumb.right + 16f * u
        }
        val cy = if (thumb.isEmpty) st.top(iRow) + st.height(iRow) / 2f else thumb.centerY()
        if (hasEvent) {
            val blockH = titleP.textSize * 1.2f + 4f * u + faint.textSize * 1.2f
            val top = cy - blockH / 2f
            c.drawText(title, 0, title.length, x, top + titleP.textSize, titleP)
            c.drawText(sub, 0, sub.length, x, top + titleP.textSize * 1.2f + 4f * u + faint.textSize, faint)
        } else if (noneToday) {
            c.drawText(title, 0, title.length, x, titleP.baselineFor(cy), titleP)
        } else {
            c.drawText(sub, 0, sub.length, x, faint.baselineFor(cy), faint)
        }
    }

    private companion object { const val ID_ARM = 0 }
}

// The Vehicle controls card and the single car-control tiles are in VehicleControls.kt.

// ── RoadSense ────────────────────────────────────────────────────────────────────────────────

/** RoadSense: the hazard ahead and how far, a clear road, or that it is off. */
class RoadFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.ROAD
    override val labelRes = R.string.glass_card_roadsense
    // lv2-fixmisc: the card opens RoadSense in the main app
    override fun onTapCard(): Boolean = open(CardAction(CardAction.OPEN_CORE, text = "roadsense"))

    private var s: GlassRoadSenseView.State? = null
    private var headline = ""
    private var sub = ""
    private val headFit = Fit()
    private val subFit = Fit()
    private val dist = CardTxt(8)
    private var distUnit = "m"
    private var warn = false
    private val headP = textPaint()

    override fun hasData(data: GlassDataSource) = data.road() != null

    override fun layout() {
        type(headP, SEMIBOLD, if (compact) 18f else 26f); headP.color = t.ink
        type(faint, SEMIBOLD, if (compact) 14f else 16f); faint.color = t.ink3
        bigType(if (compact) 34f else 56f)
        rebuild()
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.road()
        if (n == s && n != null) return false
        s = n
        rebuild()
        return true
    }

    private fun rebuild() {
        val r = s
        dist.clear()
        warn = false
        when {
            r == null || !r.feed -> { headline = str(R.string.glass_card_road_watch); sub = str(R.string.glass_card_road_in_app) }
            !r.active -> { headline = str(R.string.glass_card_off_word); sub = "" }
            r.clear -> { headline = str(R.string.glass_card_road_clear); sub = "" }
            else -> {
                warn = r.severity >= 2
                headline = GlassStrings.get(r.kind.labelRes)
                val m = GlassUnits.near(r.distanceM, env.miles)
                dist.int(m.roundToInt())
                distUnit = GlassUnits.nearUnit(env.miles)
                sub = if (r.cluster > 1) str(R.string.glass_card_road_more, r.cluster - 1) else ""
            }
        }
    }

    override fun describe(): CharSequence = labelText + " " + headline

    override fun draw(c: Canvas) {
        if (!compact) drawLabel(c, false)
        icon.color = if (warn) t.warn else t.accent
        val iconS = (if (compact) 26f else 34f) * u
        val top = if (compact) padY else padY + headerH(false) + 14f * u
        CardIcons.road.draw(c, pad, top, iconS, icon)
        val x = pad + iconS + 14f * u
        val hl = headFit.of(headline, headP, w - pad - x)
        c.drawText(hl, 0, hl.length, x, top + iconS * .7f, headP)
        if (!dist.isEmpty) {
            val base = h - padY
            drawBig(c, pad, base, dist, distUnit)
        } else if (sub.isNotEmpty()) {
            val sv = subFit.of(sub, faint, w - pad - x)
            c.drawText(sv, 0, sv.length, x, top + iconS * .7f + faint.textSize * 1.5f, faint)
        }
    }
}

// ── Tyres ────────────────────────────────────────────────────────────────────────────────────

/**
 * lv2-fixmisc: all four tyres around a top-down car (front up): each pressure at its corner with its temperature, in
 * the warn colour when out of band and the danger colour when critically low; the unit chip cycles bar, kPa and psi.
 * A strip shows the four in a row.
 */
class TyresFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.CONTROLS
    override val labelRes = R.string.glass_card_tyres

    private var s: CardTyres? = null
    private val values = Array(4) { CardTxt(8) }
    private val temps = Array(4) { CardTxt(6) }
    private val unitTxt = CardTxt(6)
    private val unitChip = RectF()
    private val carR = RectF()
    private val wheel = RectF()
    private val valueP = textPaint()
    private val tempP = textPaint()
    private val tagP = textPaint()
    private val tags = Array(4) { "" }
    private var unitW = 0f

    override fun hasData(data: GlassDataSource) = data.card(CardKeys.TYRES)?.kpa?.any { it != NONE } == true

    override fun layout() {
        clearRegions()
        for (i in 0 until 4) tags[i] = str(TAGS[i])
        type(valueP, SEMIBOLD, if (compact) 20f else 30f)
        type(tempP, SEMIBOLD, if (compact) 13f else 15f); tempP.color = t.ink3
        type(tagP, BOLD, 12f, 0.1f); tagP.color = t.ink3
        rebuild()
        // the unit chip at the header's right end (compact: at the far right of the row)
        val ch = 30f * u
        unitW = 12f * u * 2 + unitTxt.width(chipText)
        val top = if (compact) h / 2f - ch / 2f else padY
        unitChip.set(w - pad - unitW, top, w - pad, top + ch)
        region(0, RectF(unitChip.left - 8f * u, unitChip.top - 8f * u, unitChip.right + 8f * u, unitChip.bottom + 8f * u))
        if (!compact) {
            val top2 = padY + headerH(true) + 12f * u
            val bh = h - padY - top2
            val cw = min(w * .2f, bh * .42f)
            val chh = min(bh, cw * 2.1f)
            carR.set(w / 2f - cw / 2f, top2 + (bh - chh) / 2f, w / 2f + cw / 2f, top2 + (bh + chh) / 2f)
        }
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.TYRES)
        if (n == s && n != null) return false
        s = n
        rebuild()
        return true
    }

    private fun rebuild() {
        val st = s
        unitTxt.clear().add(when (st?.unit) { CardTyres.UNIT_KPA -> "kPa"; CardTyres.UNIT_PSI -> "psi"; else -> "bar" }.uppercase())
        for (i in 0 until 4) {
            val k = st?.kpa?.getOrNull(i) ?: NONE
            values[i].clear()
            when {
                k == NONE -> values[i].add('–')
                st?.unit == CardTyres.UNIT_KPA -> values[i].int(k)
                st?.unit == CardTyres.UNIT_PSI -> values[i].fixed(k * 0.145038f, 1)
                else -> values[i].fixed(k / 100f, 1)
            }
            val tc = st?.tempC?.getOrNull(i) ?: NONE
            temps[i].clear()
            if (tc != NONE) temps[i].int(degreesOf(tc, env.fahrenheit)).add('°') // lv2-units
        }
    }

    private fun stateColor(i: Int): Int = when (s?.state?.getOrNull(i)) {
        CardTyres.ALERT -> t.danger
        CardTyres.WARN -> t.warn
        else -> t.ink
    }

    override fun onTap(id: Int) {
        if (id == 0) open(CardAction(CardAction.TYRE_UNIT))
    }

    override fun describe(): CharSequence {
        val b = StringBuilder(labelText)
        for (i in 0 until 4) b.append(' ').append(str(TAGS[i])).append(' ').append(values[i])
        return b.append(' ').append(unitTxt).toString()
    }

    override fun draw(c: Canvas) {
        val nowMs = SystemClock.uptimeMillis()
        drawFeedback(c, unitChip, unitChip.height() / 2f, 0, nowMs)
        drawChip(c, unitChip.right, unitChip.top, unitTxt, null, Tone.MUTED)
        if (compact) {
            if (shape == GlassShape.STRIP) {
                // "FL 2.4  FR 2.4  RL 2.1  RR 3.3" across, the unit chip at the end
                val room = unitChip.left - pad - 12f * u
                val each = room / 4f
                val base = valueP.baselineFor(h / 2f)
                for (i in 0 until 4) {
                    val x = pad + i * each
                    c.drawText(tags[i], x, base, tagP)
                    valueP.color = stateColor(i)
                    values[i].draw(c, x + tagP.measureText(tags[i]) + 6f * u, base, valueP)
                }
            }
            return
        }
        drawLabel(c, true)
        // the car from above, front up: body, a windscreen line, and the wheels in their tyres' state
        val r = min(carR.width() * .32f, 24f * u)
        fill.color = t.fillCtl
        c.drawRoundRect(carR, r, r, fill)
        stroke.color = t.etch
        c.drawRoundRect(carR, r, r, stroke)
        val wsY = carR.top + carR.height() * .3f
        c.drawLine(carR.left + carR.width() * .16f, wsY, carR.right - carR.width() * .16f, wsY, stroke)
        val ww = carR.width() * .2f
        val wh = carR.height() * .2f
        for (i in 0 until 4) {
            val left = i % 2 == 0
            val front = i < 2
            val cx = if (left) carR.left else carR.right
            val cy = if (front) carR.top + carR.height() * .22f else carR.bottom - carR.height() * .22f
            wheel.set(cx - ww / 2f, cy - wh / 2f, cx + ww / 2f, cy + wh / 2f)
            fill.color = when (s?.state?.getOrNull(i)) { CardTyres.ALERT -> t.danger; CardTyres.WARN -> t.warn; else -> t.ink3 }
            c.drawRoundRect(wheel, ww / 3f, ww / 3f, fill)
            // the reading beside its wheel: the left column right-aligned toward the car, the right one left-aligned
            val gap = 18f * u + ww / 2f
            val vb = cy + valueP.textSize * .1f
            valueP.color = stateColor(i)
            val vw = values[i].width(valueP)
            val vx = if (left) cx - gap - vw else cx + gap
            values[i].draw(c, vx, vb, valueP)
            val tw = temps[i].width(tempP)
            val tx = if (left) cx - gap - tw else cx + gap
            temps[i].draw(c, tx, vb + tempP.textSize * 1.5f, tempP)
        }
    }

    private companion object {
        val TAGS = intArrayOf(R.string.glass_card_tyre_fl, R.string.glass_card_tyre_fr, R.string.glass_card_tyre_rl, R.string.glass_card_tyre_rr)
    }
}
