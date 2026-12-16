package com.overdrive.glasskit.card

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import com.overdrive.app.overlay.glass.GlassEnv
import com.overdrive.glasskit.GlassDataSource
import com.overdrive.glasskit.GlassShape
import com.overdrive.glasskit.R
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Weather (lv2-weather): where the car is, now and the hours ahead, over a live sky ([WeatherScene]): the time of
 * day's gradient, the sun or the moon on its sunrise–sunset arc, drifting clouds, rain, snow, fog and lightning.
 *
 * Sizes: small (a pill: the condition and the temperature; a strip: with the condition, the high and low and, when
 * wide, the next hours; a 2×2 square: with the condition and the high and low), medium (a card: the next hours below)
 * and large (feels like, wind, humidity, UV, rain chance, air quality, sunrise and sunset too, the place's name, the
 * sun's arc drawn). A tap on a square or a card turns it to its details and back; a large card already shows them all.
 *
 * Cost: the sky moves at its own low rate ([frameIntervalMs]: 6 to 15 frames a second, 3 to 8 when the host is short
 * of GPU) while parked, in sight, live and in use (a few minutes after a touch). Driving, it keeps moving at its
 * slowest (3 to 6 frames a second, [WeatherPace]) unless the host turned that off; reduce motion and a hidden home hold
 * a still sky, and the host's rest ([GlassEnv.ambientHeld]) holds it on its frame, to go on from there. The text layer
 * is baked into one bitmap when it changes (a new forecast, the hour, the ink), so a frame
 * draws the sky and one bitmap. Times follow the wall clock: the hours strip moves on as the hours pass, without new
 * data.
 */
class WeatherFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.WEATHER
    override val labelRes = R.string.glass_card_weather
    // the forecast says when it is from itself, once old ([STALE_NOTE_MIN]), whether core is there or not
    override val carReadings: Boolean get() = false
    override val coversGlass: Boolean get() = true

    private var s: CardWeather? = null
    private val scene = WeatherScene()
    private var page = 0
    private var fadeAt = 0L

    // what shows now, from the state and the clock
    private var ready = false
    private var nowCode = NONE
    private var nowDay = true
    private var nowTempDeci = NONE
    private var day = -1
    private var hour0 = 0
    private var minuteKey = Long.MIN_VALUE
    private var infoKey = 0L

    private val temp = CardTxt(8)
    private var header = ""
    private var condition = ""
    private var hiLo = ""
    private var note = ""
    private var message = ""
    private var glyph = WeatherGlyph.CLOUD

    // hours strip
    private var hourN = 0
    private val hourLabel = Array(MAX_HOURS) { "" }
    private val hourTemp = Array(MAX_HOURS) { CardTxt(6) }
    private val hourGlyph = IntArray(MAX_HOURS)
    private val hourRain = Array(MAX_HOURS) { CardTxt(5) }
    private var hourFmt: java.text.DateFormat? = null
    private var hourFmt24 = true
    private var hourFmtZone = ""

    // details
    private class Tile {
        var kind = 0
        var label = ""
        val value = CardTxt(12)
        var sub = ""
        var level = -1
        var angle = 0f
    }
    private val tiles = Array(8) { Tile() }
    private var tileN = 0

    // geometry
    private val clip = Path()
    private val arcBox = RectF()
    private val headRect = RectF()
    private val tempRect = RectF()
    private val stripRect = RectF()
    private val detailRect = RectF()
    private val tileRect = RectF()
    private var bigSize = 64f
    private var tempBase = 0f
    private var condBase = 0f
    private var hiLoBase = 0f
    private var colX = 0f
    private var detailRows = 0
    private var detailCols = 0
    private val st = VStack()

    // ink
    private var ink = Color.WHITE
    private var ink2 = Color.WHITE
    private var ink3 = Color.WHITE
    private var darkInk = false

    // the baked text layer
    private var info: Bitmap? = null
    private var infoCanvas: Canvas? = null
    private var infoDirty = true
    private val infoPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val small = textPaint()
    private val tileLabel = textPaint()
    private val tileValue = textPaint()
    private val tileSub = textPaint()
    private val rainP = textPaint()
    private val plate = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheen = Paint()
    private val scrim = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG)
    private val headFit = Fit()
    private val condFit = Fit()
    /** An arrow pointing up (it is turned to where the wind blows): a shaft and an open head, unit length. */
    private val arrow = Path().apply {
        moveTo(0f, 0.95f); lineTo(0f, -0.9f)
        moveTo(-0.52f, -0.36f); lineTo(0f, -0.95f); lineTo(0.52f, -0.36f)
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }

    override fun hasData(data: GlassDataSource) = data.card(CardKeys.WEATHER)?.status == CardWeather.READY

    // ── layout ───────────────────────────────────────────────────────────────────────────────

    override fun layout() {
        clearRegions()
        hourFmt = null // the language may have changed
        val r = min(cardRadius, min(w, h) / 2f)
        clip.reset()
        clip.addRoundRect(0f, 0f, w, h, r, r, Path.Direction.CW)
        // Clear's pale sky by day only: at night its dark home takes the sky made to carry light text, as Glass's
        scene.layout(w, h, u, t.flat && t.light, cols * 31 + rows)
        scene.showArc = shape == GlassShape.LARGE
        if (shape != GlassShape.SQUARE && shape != GlassShape.CARD) page = 0
        type(label, BOLD, 13f, 0.14f)
        type(small, SEMIBOLD, 13f)
        type(rainP, BOLD, 11.5f)
        type(tileLabel, BOLD, 11f, 0.1f)
        type(tileValue, SEMIBOLD, 19f)
        type(tileSub, SEMIBOLD, 12f)
        when (shape) {
            GlassShape.PILL -> {
                bigSize = min(44f, h / u * 0.34f)
                bigType(bigSize, bigSize * 0.5f)
                tempBase = h - padY - 2f * u
                stripRect.setEmpty(); detailRect.setEmpty()
            }
            GlassShape.STRIP -> {
                bigSize = min(48f, h / u * 0.42f)
                bigType(bigSize, bigSize * 0.5f)
                type(text, SEMIBOLD, 16f)
                type(faint, SEMIBOLD, 14f)
                tempBase = h / 2f + bigSize * u * 0.34f
                condBase = h / 2f - 3f * u
                hiLoBase = h / 2f + 17f * u
                detailRect.setEmpty()
                stripRect.setEmpty() // placed once the texts are known
            }
            GlassShape.SQUARE -> {
                st.reset()
                st.add(18f * u)
                st.add(6f * u, 2f * u)
                val iBig = st.add(70f * u, 46f * u)
                val iCond = st.add(24f * u, 20f * u)
                st.add(8f * u, 0f, 1f)
                val iLow = st.add(22f * u, 18f * u)
                st.solve(padY, h - padY * 2)
                bigSize = 72f * min(1f, st.scale(iBig))
                bigType(bigSize, bigSize * 0.42f)
                type(text, SEMIBOLD, 18f)
                type(faint, SEMIBOLD, 16f)
                tempBase = bigBaseline(st.top(iBig), bigSize * u)
                condBase = st.bottom(iCond) - 4f * u
                hiLoBase = st.bottom(iLow) - 3f * u
                stripRect.setEmpty()
                detailRect.set(pad, padY + 26f * u, w - pad, h - padY)
            }
            GlassShape.CARD -> {
                st.reset()
                st.add(18f * u)
                st.add(4f * u, 0f)
                val iBig = st.add(66f * u, 44f * u)
                st.add(10f * u, 4f * u, 1f)
                val iStrip = st.add(86f * u, 72f * u)
                st.solve(padY, h - padY * 2)
                bigSize = 64f * min(1f, st.scale(iBig))
                bigType(bigSize, bigSize * 0.42f)
                type(text, SEMIBOLD, 17f)
                type(faint, SEMIBOLD, 15f)
                tempBase = bigBaseline(st.top(iBig), bigSize * u)
                condBase = st.top(iBig) + st.height(iBig) * 0.42f
                hiLoBase = tempBase - 2f * u
                stripRect.set(pad, st.top(iStrip), w - pad, st.bottom(iStrip))
                detailRect.set(stripRect)
            }
            else -> { // LARGE
                st.reset()
                st.add(18f * u)
                st.add(6f * u, 0f)
                val iBig = st.add(80f * u, 54f * u)
                st.add(14f * u, 6f * u, 1f)
                val iStrip = st.add(88f * u, 74f * u)
                st.add(14f * u, 8f * u)
                val innerW = w - pad * 2
                detailCols = (innerW / (126f * u)).toInt().coerceIn(2, 4)
                val rowsWanted = (8 + detailCols - 1) / detailCols
                val iDetail = st.add(rowsWanted * 62f * u, 50f * u, 0.5f)
                st.solve(padY, h - padY * 2)
                bigSize = 78f * min(1f, st.scale(iBig))
                bigType(bigSize, bigSize * 0.42f)
                type(text, SEMIBOLD, 19f)
                type(faint, SEMIBOLD, 16f)
                tempBase = bigBaseline(st.top(iBig), bigSize * u)
                condBase = st.top(iBig) + st.height(iBig) * 0.42f
                hiLoBase = tempBase - 2f * u
                stripRect.set(pad, st.top(iStrip), w - pad, st.bottom(iStrip))
                detailRect.set(pad, st.top(iDetail), w - pad, st.bottom(iDetail))
                detailRows = ((detailRect.height() + 8f * u) / (58f * u)).toInt().coerceIn(1, rowsWanted)
            }
        }
        minuteKey = Long.MIN_VALUE
        refresh(clockNow(), force = true)
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.WEATHER)
        if (n == s && n != null) return false
        s = n
        if (w > 0f) refresh(clockNow(), force = true)
        return true
    }

    override fun unitsChanged() { s = null } // the figures format in refresh, from the next bind

    // ── what shows now ───────────────────────────────────────────────────────────────────────

    /** Works out now's figures, the hours from now and the texts; marks the text layer when any of it changed. */
    private fun refresh(now: Long, force: Boolean) {
        val st0 = s
        // a forecast over a day old (the launcher's own cache, with core away) is no forecast for now
        val tooOld = st0 != null && (now - st0.fetchedAtMs > MAX_AGE_MS || st0.fetchedAtMs - now > HOUR_MS)
        ready = st0 != null && st0.status == CardWeather.READY && (st0.tempDeci != NONE || st0.hours > 0) && !tooOld
        val f = env.fahrenheit
        if (!ready) {
            val status = if (tooOld) CardWeather.UNAVAILABLE else st0?.status ?: NONE
            message = str(when (status) {
                CardWeather.NO_LOCATION -> R.string.glass_card_weather_waiting
                CardWeather.LOADING -> R.string.glass_card_weather_loading
                CardWeather.UNAVAILABLE -> R.string.glass_card_weather_offline
                else -> R.string.glass_card_weather_none
            })
            header = (st0?.place ?: labelText).let { if (it === labelText) it else it.uppercase() }
            temp.clear().add('–').add('°')
            condition = ""; hiLo = ""; note = ""; hourN = 0; tileN = 0
            scene.setWeather(NONE, Float.NaN, NONE, NONE)
            scene.setTime(now, 0L, 0L, 0L, 0L, NONE)
            nowCode = NONE
            glyph = WeatherGlyph.CLOUD
            finishRefresh(now, force, status.toLong() * 31 + message.hashCode() + header.hashCode() * 7L)
            return
        }
        val w0 = st0!!
        // the day and the hour holding now
        day = -1
        for (i in 0 until w0.days) {
            val end = if (i + 1 < w0.days) w0.dayAtMs[i + 1] else w0.dayAtMs[i] + DAY_MS
            if (now >= w0.dayAtMs[i] && now < end) { day = i; break }
        }
        hour0 = w0.hours
        for (i in 0 until w0.hours) if (now < w0.hourAtMs[i] + HOUR_MS) { hour0 = i; break }
        val slotNow = hour0 < w0.hours && now >= w0.hourAtMs[hour0]
        // a forecast older than 90 min shows the hour's forecast as now, rather than an old observation
        val old = now - w0.fetchedAtMs > OLD_MS
        val useHour = slotNow && (old || w0.tempDeci == NONE)
        nowTempDeci = if (useHour) w0.hourTempDeci[hour0] else w0.tempDeci
        nowCode = if (useHour && w0.hourCode[hour0] != NONE) w0.hourCode[hour0] else if (w0.code != NONE) w0.code else if (slotNow) w0.hourCode[hour0] else NONE
        nowDay = when {
            useHour && w0.hourDay[hour0] != NONE -> w0.hourDay[hour0] == YES
            w0.isDay != NONE && !old -> w0.isDay == YES
            day >= 0 && w0.sunriseMs[day] > 0L -> now >= w0.sunriseMs[day] && now < w0.sunsetMs[day]
            slotNow && w0.hourDay[hour0] != NONE -> w0.hourDay[hour0] == YES
            else -> true
        }
        glyph = WeatherKinds.glyph(nowCode, nowDay)
        temp.clear()
        if (nowTempDeci == NONE) temp.add('–') else temp.int(WeatherMath.degrees(nowTempDeci / 10f, f))
        temp.add('°')
        val lr = WeatherKinds.label(nowCode, nowDay)
        condition = if (lr == 0) "" else str(lr)
        header = w0.place?.takeIf { it.isNotBlank() }?.uppercase() ?: labelText
        // today's figures only for the day that holds now: none rather than another day's
        val d = day
        hiLo = if (d >= 0 && d < w0.days && w0.highDeci[d] != NONE && w0.lowDeci[d] != NONE) {
            str(R.string.glass_card_weather_high, deg(w0.highDeci[d], f)) + "  " + str(R.string.glass_card_weather_low, deg(w0.lowDeci[d], f))
        } else ""
        val ageMin = ((now - w0.fetchedAtMs) / 60_000L).toInt()
        // an old forecast says when it is from, as the cards' readings do while core is away: "As of 14:05", in the
        // owner's hours ([STALE_NOTE_MIN])
        note = if (ageMin < STALE_NOTE_MIN || now < w0.fetchedAtMs) "" else str(R.string.glass_card_as_of,
            CardAge.time(w0.fetchedAtMs, now, w0.clock24, java.util.TimeZone.getDefault(), com.overdrive.app.overlay.glass.GlassStrings.locale))
        hours(w0, now, f)
        details(w0, d, now)
        // the sky
        scene.setWeather(nowCode, if (w0.windKmhDeci == NONE) Float.NaN else w0.windKmhDeci / 10f, w0.windDeg, w0.visibilityM)
        val rise = if (day >= 0) w0.sunriseMs[day] else 0L
        val set = if (day >= 0) w0.sunsetMs[day] else 0L
        val prevSet = if (day > 0 && w0.sunsetMs[day - 1] > 0L) w0.sunsetMs[day - 1] else if (set > 0L) set - DAY_MS else 0L
        val nextRise = if (day >= 0 && day + 1 < w0.days && w0.sunriseMs[day + 1] > 0L) w0.sunriseMs[day + 1] else if (rise > 0L) rise + DAY_MS else 0L
        scene.setTime(now, rise, set, prevSet, nextRise, if (nowDay) YES else NO)
        var key = w0.version.toLong()
        for (part in intArrayOf(hour0, day, nowCode, nowTempDeci, note.hashCode(), condition.hashCode(), hiLo.hashCode(), header.hashCode())) {
            key = key * 1_000_003L + part
        }
        finishRefresh(now, force, key)
    }

    private fun finishRefresh(now: Long, force: Boolean, key: Long) {
        val ink0 = darkInk
        inks()
        placeBlocks()
        val k = key * 1_000_003L + (if (darkInk) 1 else 0) + page * 2L + (if (env.fahrenheit) 4 else 0) + (if (env.miles) 8 else 0)
        if (force || k != infoKey || ink0 != darkInk) { infoKey = k; infoDirty = true }
        minuteKey = now / 60_000L
    }

    private fun deg(deci: Int, f: Boolean): String = WeatherMath.degrees(deci / 10f, f).toString() + "°"

    private fun hours(w0: CardWeather, now: Long, f: Boolean) {
        val room = if (shape == GlassShape.STRIP) stripRoom() else stripRect.width()
        val colW = if (shape == GlassShape.STRIP) 54f * u else 58f * u
        hourN = if (room <= 0f) 0 else min(min(MAX_HOURS, w0.hours - hour0), (room / colW).toInt()).coerceAtLeast(0)
        if (hourN < 2) { hourN = 0; return }
        val fmt = hourFormat(w0.clock24)
        for (i in 0 until hourN) {
            val k = hour0 + i
            hourLabel[i] = if (i == 0 && now >= w0.hourAtMs[k]) str(R.string.glass_card_weather_now) else fmt.format(java.util.Date(w0.hourAtMs[k]))
            hourTemp[i].clear()
            if (w0.hourTempDeci[k] == NONE) hourTemp[i].add('–') else hourTemp[i].int(WeatherMath.degrees(w0.hourTempDeci[k] / 10f, f))
            hourTemp[i].add('°')
            val dayK = if (w0.hourDay[k] != NONE) w0.hourDay[k] == YES else nowDay
            hourGlyph[i] = WeatherKinds.glyph(w0.hourCode[k], dayK)
            hourRain[i].clear()
            val p = w0.hourPrecipPct[k]
            if (p != NONE && p >= 20) hourRain[i].int((p + 5) / 10 * 10).add('%')
        }
    }

    private fun stripRoom(): Float {
        // a strip shows hours only when wide: to the right of the now block
        if (shape != GlassShape.STRIP || w < 600f * u) return 0f
        val left = pad + 40f * u + 12f * u + temp.width(big) + 18f * u + max(text.measureText(condition), faint.measureText(hiLo)) + 24f * u
        val l = max(left, w * 0.5f)
        stripRect.set(l, padY, w - pad, h - padY)
        return stripRect.width()
    }

    private fun hourFormat(clock24: Boolean): java.text.DateFormat {
        val cached = hourFmt
        // a formatter keeps the time zone it was made in: a new one after the car crosses into another
        val zone = java.util.TimeZone.getDefault().id
        if (cached != null && hourFmt24 == clock24 && zone == hourFmtZone) return cached
        hourFmtZone = zone
        val locale = ctx.resources.configuration.locales[0] ?: java.util.Locale.getDefault()
        val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, if (clock24) "H" else "ha")
        // the cards' digits are Latin, like the big Barlow figures
        val fmtLocale = java.util.Locale.Builder().setLocale(locale).setUnicodeLocaleKeyword("nu", "latn").build()
        return java.text.SimpleDateFormat(pattern, fmtLocale).also { hourFmt = it; hourFmt24 = clock24 }
    }

    private fun clockText(ms: Long, clock24: Boolean): String {
        val locale = ctx.resources.configuration.locales[0] ?: java.util.Locale.getDefault()
        val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, if (clock24) "Hm" else "hm")
        val fmtLocale = java.util.Locale.Builder().setLocale(locale).setUnicodeLocaleKeyword("nu", "latn").build()
        return java.text.SimpleDateFormat(pattern, fmtLocale).format(java.util.Date(ms))
    }

    /** The detail tiles, in order, the ones without a value left out. */
    private fun details(w0: CardWeather, d: Int, now: Long) {
        tileN = 0
        if (shape != GlassShape.LARGE && shape != GlassShape.CARD && shape != GlassShape.SQUARE) return
        val f = env.fahrenheit
        fun add(kind: Int, labelRes: Int): Tile = tiles[tileN++].also { it.kind = kind; it.label = str(labelRes).uppercase(); it.value.clear(); it.sub = ""; it.level = -1 }
        if (w0.feelsDeci != NONE) add(T_FEELS, R.string.glass_card_weather_feels).value.int(WeatherMath.degrees(w0.feelsDeci / 10f, f)).add('°')
        if (w0.windKmhDeci != NONE) {
            val t = add(T_WIND, R.string.glass_card_weather_wind)
            t.value.int(WeatherMath.wind(w0.windKmhDeci / 10f, env.miles)).add(' ').add(WeatherMath.windUnit(env.miles))
            val p = WeatherMath.compass(w0.windDeg)
            if (p >= 0) { t.sub = str(COMPASS[p]); t.angle = (w0.windDeg + 180f) % 360f; t.level = 1 }
        }
        if (w0.humidityPct != NONE) add(T_HUMIDITY, R.string.glass_card_weather_humidity).value.int(w0.humidityPct).add('%')
        val uv = if (w0.uvDeci != NONE) w0.uvDeci else if (d >= 0 && d < w0.days) w0.uvMaxDeci[d] else NONE
        if (uv != NONE) {
            val t = add(T_UV, R.string.glass_card_weather_uv)
            t.value.int((uv / 10f).roundToInt())
            val band = WeatherMath.uvBand(uv / 10f)
            t.level = band
            if (band >= 0) t.sub = str(UV_BANDS[band])
        }
        val rain = rainChance(w0)
        if (rain != NONE) add(T_RAIN, R.string.glass_card_weather_rain).value.int(rain).add('%')
        if (w0.aqi != NONE) {
            val t = add(T_AIR, R.string.glass_card_weather_air)
            t.value.int(w0.aqi)
            val band = WeatherMath.aqiBand(w0.aqi)
            t.level = band
            if (band >= 0) t.sub = str(AQI_BANDS[band])
        }
        if (shape == GlassShape.LARGE && d >= 0 && d < w0.days) {
            val rise = w0.sunriseMs[d]
            val set = w0.sunsetMs[d]
            if (rise > 0L) add(T_SUNRISE, R.string.glass_card_weather_sunrise).value.set(clockText(rise, w0.clock24))
            if (set > 0L) add(T_SUNSET, R.string.glass_card_weather_sunset).value.set(clockText(set, w0.clock24))
        }
    }

    /** The highest rain chance over the hours ahead (today's, without hours), or NONE. */
    private fun rainChance(w0: CardWeather): Int {
        var best = NONE
        for (i in hour0 until min(w0.hours, hour0 + 12)) if (w0.hourPrecipPct[i] != NONE && w0.hourPrecipPct[i] > best) best = w0.hourPrecipPct[i]
        if (best == NONE && day >= 0 && day < w0.days && w0.dayPrecipPct[day] != NONE) best = w0.dayPrecipPct[day]
        return best
    }

    private fun inks() {
        darkInk = scene.darkInk
        ink = if (darkInk) 0xFF0E1C2A.toInt() else Color.WHITE
        ink2 = CardColor.alpha(ink, if (darkInk) 0.74f else 0.86f)
        ink3 = CardColor.alpha(ink, if (darkInk) 0.55f else 0.68f)
        val shadow = if (darkInk) 0 else 0x5C000000
        for (p in arrayOf(label, big, unit, text, faint, small, tileLabel, tileValue, tileSub)) {
            if (shadow == 0) p.clearShadowLayer() else p.setShadowLayer(5f * u, 0f, 1f * u, shadow)
        }
        label.color = ink2; big.color = ink; unit.color = ink2; text.color = ink; faint.color = ink2
        small.color = ink2; tileLabel.color = ink3; tileValue.color = ink; tileSub.color = ink2
        rainP.color = if (darkInk) 0xFF2470C2.toInt() else 0xFF9BDBFF.toInt()
        plate.color = if (darkInk) 0x5CFFFFFF else 0x1FFFFFFF
        line.color = CardColor.alpha(ink, 0.16f)
        line.strokeWidth = max(1f, u)
    }

    /** Text blocks the sun and moon dim behind; where the sun's arc goes for this card. */
    private fun placeBlocks() {
        val tw = temp.width(big)
        when (shape) {
            GlassShape.PILL, GlassShape.STRIP -> {
                scene.setArc(EMPTY)
                if (shape == GlassShape.STRIP) {
                    stripRoom()
                    val x = pad + 52f * u
                    tempRect.set(x, tempBase - bigSize * u * 0.8f, x + tw + 18f * u + max(text.measureText(condition), faint.measureText(hiLo)), tempBase)
                } else {
                    tempRect.set(pad, tempBase - bigSize * u * 0.8f, pad + tw, tempBase)
                }
            }
            GlassShape.SQUARE -> {
                arcBox.set(w * 0.46f, padY + 6f * u, w - pad * 0.6f, h * 0.5f)
                scene.setArc(arcBox)
                tempRect.set(pad, tempBase - bigSize * u * 0.8f, pad + tw, tempBase)
                headRect.set(pad, padY, pad + label.measureText(header), padY + 18f * u)
                scene.avoid(0, tempRect); scene.avoid(1, headRect)
            }
            else -> {
                colX = pad + tw + 16f * u
                val colW = max(text.measureText(condition), faint.measureText(hiLo))
                val left = max(w * 0.46f, colX + colW + 18f * u)
                val bottom = stripRect.top - 6f * u
                arcBox.set(min(left, w - pad - 60f * u), padY + 6f * u, w - pad * 0.7f, bottom)
                if (arcBox.width() < 80f * u) arcBox.left = w * 0.5f
                scene.setArc(arcBox)
                tempRect.set(pad, tempBase - bigSize * u * 0.8f, colX + colW, tempBase)
                // the header's name only (the note at its right end is small): the noon sun shines above the card's middle
                headRect.set(pad, padY, pad + label.measureText(header), padY + 18f * u)
                scene.avoid(0, tempRect); scene.avoid(1, headRect)
            }
        }
    }

    // ── taps ─────────────────────────────────────────────────────────────────────────────────

    /** A square or a card turns to its details and back; the other sizes have nothing more to show. */
    override fun onTapCard(): Boolean {
        if (!ready || (shape != GlassShape.SQUARE && shape != GlassShape.CARD) || tileN == 0) return false
        page = 1 - page
        fadeAt = SystemClock.uptimeMillis()
        refresh(clockNow(), force = true)
        view?.frames()
        invalidate()
        return true
    }

    // fadeAt first: a frame can come before the first layout, when env is not set yet
    override fun animate(nowMs: Long): Boolean = super.animate(nowMs) || (w > 0f && nowMs - fadeAt < FADE_MS && !env.reduceMotion)

    override fun describe(): CharSequence = if (!ready) "$labelText $message" else "$labelText $temp $condition $hiLo"

    override fun onHidden(hidden: Boolean) {
        val v = view ?: return
        v.removeCallbacks(minuteTick)
        if (!hidden) { minuteKey = Long.MIN_VALUE; v.invalidate() }
    }

    // a still sky still moves on with the clock: once a minute
    private val minuteTick = Runnable { invalidate() }

    // ── frames ───────────────────────────────────────────────────────────────────────────────

    override fun frameIntervalMs(): Long =
        if (!ready) 0L else WeatherPace.intervalMs(env, SystemClock.uptimeMillis(), scene.frameMs(false), scene.frameMs(true))

    override fun draw(c: Canvas) {
        if (w <= 0f || h <= 0f) return // not laid out yet
        val now = clockNow()
        if (now / 60_000L != minuteKey) refresh(now, force = false)
        val live = frameIntervalMs() > 0L
        val t = sceneTime(live)
        val save = c.save()
        c.clipPath(clip)
        scene.draw(c, t, live)
        c.restoreToCount(save)
        ensureInfo()
        val b = info
        if (b != null) {
            val k = if (env.reduceMotion || debugSceneMs != null) 1f else ((SystemClock.uptimeMillis() - fadeAt) / FADE_MS.toFloat()).coerceIn(0f, 1f)
            infoPaint.alpha = (255 * k).roundToInt()
            c.drawBitmap(b, 0f, 0f, infoPaint)
        }
        if (!live) {
            val v = view
            if (v != null && !env.hidden) {
                v.removeCallbacks(minuteTick)
                v.postDelayed(minuteTick, 60_000L - now % 60_000L + 50L)
            }
        }
    }

    private var frozenAt = 0L

    // the ambient scenes' clock (the uptime, less the host's rests: GlassEnv.ambientHeld), so a sky let go after a rest
    // moves on from the frame it held
    private fun sceneTime(live: Boolean): Long {
        debugSceneMs?.let { return it }
        if (live) frozenAt = env.ambientMs(SystemClock.uptimeMillis())
        else if (frozenAt == 0L) frozenAt = env.ambientMs(SystemClock.uptimeMillis())
        return frozenAt
    }

    private fun clockNow(): Long = debugClock?.invoke() ?: System.currentTimeMillis()

    // ── the text layer ───────────────────────────────────────────────────────────────────────

    private fun ensureInfo() {
        val wi = w.roundToInt()
        val hi = h.roundToInt()
        if (wi <= 0 || hi <= 0) return
        var b = info
        if (b == null || b.width != wi || b.height != hi) {
            b = Bitmap.createBitmap(wi, hi, Bitmap.Config.ARGB_8888)
            info = b
            infoCanvas = Canvas(b)
            infoDirty = true
        }
        if (!infoDirty) return
        infoDirty = false
        b.eraseColor(0)
        val c = infoCanvas ?: return
        val save = c.save()
        c.clipPath(clip)
        bakeInfo(c)
        c.restoreToCount(save)
    }

    /**
     * Soft scrims behind the text where the sky behind it is bright for light text (or dark for dark text): the text
     * keeps its contrast whatever drifts behind it.
     */
    private fun drawScrims(c: Canvas) {
        if (!ready || tempRect.isEmpty) return
        val top = scene.topLuma
        val a = if (darkInk) ((0.68f - top) * 1.2f).coerceIn(0f, 0.34f) else ((top - 0.2f) * 1.1f).coerceIn(0f, 0.3f)
        val color = if (darkInk) Color.WHITE else Color.BLACK
        if (a > 0.01f) {
            val rx = max(tempRect.width() * 0.75f, 120f * u)
            val ry = max(tempRect.height() * 1.1f, 60f * u)
            scrim.shader = android.graphics.RadialGradient(0f, 0f, 1f,
                intArrayOf(CardColor.alpha(color, a), CardColor.alpha(color, a * 0.45f), CardColor.clear(color)),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            val sv = c.save()
            c.translate(tempRect.left + tempRect.width() * 0.45f, tempRect.centerY())
            c.scale(rx, ry)
            c.drawCircle(0f, 0f, 1f, scrim)
            c.restoreToCount(sv)
        }
        val bottom = scene.bottomLuma
        val b = if (darkInk) ((0.66f - bottom) * 1.1f).coerceIn(0f, 0.3f) else ((bottom - 0.22f) * 1.0f).coerceIn(0f, 0.26f)
        if (b > 0.01f && (hourN > 0 || tileN > 0) && !stripRect.isEmpty && shape != GlassShape.STRIP) {
            val y0 = stripRect.top - 24f * u
            scrim.shader = LinearGradient(0f, y0, 0f, h, CardColor.clear(color), CardColor.alpha(color, b), Shader.TileMode.CLAMP)
            c.drawRect(0f, y0, w, h, scrim)
        }
        scrim.shader = null
    }

    private fun bakeInfo(c: Canvas) {
        if (!t.flat) {
            // the glass's sheen over the sky
            sheen.shader = LinearGradient(0f, 0f, 0f, h * 0.5f, 0x1FFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w, h * 0.5f, sheen)
        }
        drawScrims(c)
        when (shape) {
            GlassShape.PILL -> {
                WeatherGlyph.draw(c, if (ready) glyph else WeatherGlyph.CLOUD, pad - 2f * u, padY - 2f * u, 30f * u, darkInk, if (ready) 1f else 0.6f)
                if (ready) temp.draw(c, pad, tempBase, big)
            }
            GlassShape.STRIP -> {
                val gs = 40f * u
                WeatherGlyph.draw(c, if (ready) glyph else WeatherGlyph.CLOUD, pad, h / 2f - gs / 2f, gs, darkInk, if (ready) 1f else 0.6f)
                val x = pad + gs + 12f * u
                if (!ready) {
                    val m = fitTo(message, text, w - x - pad)
                    c.drawText(m, 0, m.length, x, h / 2f + text.textSize * 0.35f, text)
                } else {
                    temp.draw(c, x, tempBase, big)
                    val cx = x + temp.width(big) + 18f * u
                    val room = (if (hourN > 0) stripRect.left - 16f * u else w - pad) - cx
                    val cond = condFit.of(condition, text, room)
                    c.drawText(cond, 0, cond.length, cx, condBase, text)
                    if (hiLo.isNotEmpty()) c.drawText(hiLo, cx, hiLoBase, faint)
                    if (hourN > 0) drawHours(c, stripRect, compact = true)
                }
            }
            else -> {
                drawHeader(c)
                if (!ready) {
                    // calm: the sky, the card's name and why there is nothing yet
                    WeatherGlyph.draw(c, WeatherGlyph.CLOUD, pad - 2f * u, padY + 26f * u, 40f * u, darkInk, 0.75f)
                    val m = fitTo(message, text, w - pad * 2)
                    c.drawText(m, 0, m.length, pad, padY + 26f * u + 40f * u + text.textSize * 1.2f, text)
                    return
                }
                temp.draw(c, pad, tempBase, big)
                if (shape == GlassShape.SQUARE) {
                    if (page == 0) {
                        val cond = condFit.of(condition, text, w - pad * 2)
                        c.drawText(cond, 0, cond.length, pad, condBase, text)
                        if (hiLo.isNotEmpty()) c.drawText(hiLo, pad, hiLoBase, faint)
                    } else {
                        drawSquareDetails(c)
                    }
                } else {
                    val room = arcBox.left - colX - 8f * u
                    val cond = condFit.of(condition, text, max(room, w - pad - colX))
                    c.drawText(cond, 0, cond.length, colX, condBase, text)
                    if (hiLo.isNotEmpty()) c.drawText(hiLo, colX, hiLoBase, faint)
                    if (shape == GlassShape.CARD) {
                        if (page == 0 || tileN == 0) drawHours(c, stripRect, compact = false) else drawTiles(c, detailRect, 1, min(tileN, maxOf(1, (detailRect.width() / (104f * u)).toInt())))
                    } else {
                        drawHours(c, stripRect, compact = false)
                        drawTiles(c, detailRect, detailRows, detailCols)
                    }
                }
            }
        }
    }

    private fun drawHeader(c: Canvas) {
        val cy = padY + 9f * u
        val noteW = if (note.isNotEmpty()) small.measureText(note) + 12f * u else 0f
        val head = headFit.of(header, label, w - pad * 2 - noteW)
        c.drawText(head, 0, head.length, pad, label.baselineFor(cy), label)
        if (note.isNotEmpty()) c.drawText(note, w - pad - small.measureText(note), small.baselineFor(cy), small)
    }

    private fun drawHours(c: Canvas, r: RectF, compact: Boolean) {
        if (hourN <= 0 || r.isEmpty) return
        val colW = r.width() / hourN
        if (!compact) c.drawLine(r.left, r.top, r.right, r.top, line)
        val top = r.top + if (compact) 4f * u else 10f * u
        val gs = if (compact) 22f * u else 26f * u
        for (i in 0 until hourN) {
            val cx = r.left + colW * (i + 0.5f)
            val lbl = hourLabel[i]
            c.drawText(lbl, cx - small.measureText(lbl) / 2f, top + small.textSize * 0.9f, small)
            val gy = top + small.textSize * 1.25f
            WeatherGlyph.draw(c, hourGlyph[i], cx - gs / 2f, gy, gs, darkInk)
            val ty = gy + gs + text.textSize * 0.95f
            val tp = if (compact) faint else text
            hourTemp[i].draw(c, cx - hourTemp[i].width(tp) / 2f, ty, tp)
            if (!hourRain[i].isEmpty && !compact) hourRain[i].draw(c, cx - hourRain[i].width(rainP) / 2f, ty + rainP.textSize * 1.35f, rainP)
        }
    }

    private fun drawTiles(c: Canvas, r: RectF, rows: Int, cols: Int) {
        if (tileN == 0 || rows <= 0 || cols <= 0 || r.isEmpty) return
        val gap = 10f * u
        val n = min(tileN, rows * cols)
        val usedRows = (n + cols - 1) / cols
        val th = min(58f * u, (r.height() - gap * (usedRows - 1)) / usedRows)
        val tw = (r.width() - gap * (cols - 1)) / cols
        val rad = min(14f * u, th / 3f)
        for (i in 0 until n) {
            val col = i % cols
            val row = i / cols
            val l = r.left + col * (tw + gap)
            val tp = r.top + row * (th + gap)
            tileRect.set(l, tp, l + tw, tp + th)
            c.drawRoundRect(tileRect, rad, rad, plate)
            val tile = tiles[i]
            val px = 12f * u
            c.drawText(tile.label, l + px, tp + 8f * u + tileLabel.textSize * 0.9f, tileLabel)
            val vb = tileRect.bottom - 10f * u
            tile.value.draw(c, l + px, vb, tileValue)
            var x = l + px + tile.value.width(tileValue) + 7f * u
            // what fits after the value: the words first (where the wind comes from, the band), then the arrow
            val room = tileRect.right - px - x
            val subW = if (tile.sub.isEmpty()) 0f else tileSub.measureText(tile.sub)
            val arrowW = 7f * u * 2f + 6f * u
            if (tile.kind == T_WIND && tile.level == 1 && subW + arrowW <= room) {
                // an arrow downwind, then where it comes from
                val s = c.save()
                val ar = 7f * u
                c.translate(x + ar, vb - tileValue.textSize * 0.35f)
                c.rotate(tile.angle)
                c.scale(ar, ar)
                arrowPaint.color = ink2
                arrowPaint.strokeWidth = 1.7f * u / ar
                c.drawPath(arrow, arrowPaint)
                c.restoreToCount(s)
                x += ar * 2f + 6f * u
            }
            if ((tile.kind == T_AIR || tile.kind == T_UV) && tile.level >= 0) {
                fill.color = bandColor(tile.kind, tile.level)
                c.drawCircle(x + 4f * u, vb - tileValue.textSize * 0.32f, 4f * u, fill)
                x += 14f * u
            }
            if (tile.sub.isNotEmpty() && x + tileSub.measureText(tile.sub) <= tileRect.right - px) c.drawText(tile.sub, x, vb, tileSub)
        }
    }

    /** A square's details: today's high and low, the rain chance and how it feels, as lines. */
    private fun drawSquareDetails(c: Canvas) {
        var y = condBase
        if (hiLo.isNotEmpty()) { c.drawText(hiLo, pad, y, text); y += text.textSize * 1.3f }
        for (i in 0 until tileN) {
            val tile = tiles[i]
            if (tile.kind != T_RAIN && tile.kind != T_FEELS && tile.kind != T_WIND) continue
            if (y > h - padY) break
            val lbl = tile.label.lowercase().replaceFirstChar { it.titlecase() }
            c.drawText(lbl, pad, y, faint)
            tile.value.draw(c, w - pad - tile.value.width(faint), y, faint)
            y += faint.textSize * 1.35f
        }
    }

    private fun bandColor(kind: Int, level: Int): Int = if (kind == T_UV) UV_COLORS[level.coerceIn(0, 4)] else AQI_COLORS[level.coerceIn(0, 5)]

    private fun fitTo(s: String, p: Paint, maxW: Float): CharSequence = ellipsize(s, p, maxW)

    companion object {
        private const val MAX_HOURS = 12
        private const val HOUR_MS = 3_600_000L
        private const val DAY_MS = 24 * HOUR_MS
        private const val OLD_MS = 90 * 60_000L
        /** A forecast older than this shows as none (core itself sends none older). */
        private const val MAX_AGE_MS = 24 * HOUR_MS
        /**
         * A forecast this old says when it is from. Core asks again every 20 min while a Weather card shows, so by 45 two
         * refreshes have gone by without one (core away, or no network); younger, it is as good as new (the forecast is
         * hourly) and its time would only be noise.
         */
        private const val STALE_NOTE_MIN = 45
        private const val FADE_MS = 220L
        private val EMPTY = RectF()

        private const val T_FEELS = 1
        private const val T_WIND = 2
        private const val T_HUMIDITY = 3
        private const val T_UV = 4
        private const val T_RAIN = 5
        private const val T_AIR = 6
        private const val T_SUNRISE = 7
        private const val T_SUNSET = 8

        private val COMPASS = intArrayOf(R.string.glass_card_wind_n, R.string.glass_card_wind_ne, R.string.glass_card_wind_e,
            R.string.glass_card_wind_se, R.string.glass_card_wind_s, R.string.glass_card_wind_sw, R.string.glass_card_wind_w,
            R.string.glass_card_wind_nw)
        private val UV_BANDS = intArrayOf(R.string.glass_card_uv_low, R.string.glass_card_uv_moderate, R.string.glass_card_uv_high,
            R.string.glass_card_uv_very_high, R.string.glass_card_uv_extreme)
        private val AQI_BANDS = intArrayOf(R.string.glass_card_aqi_good, R.string.glass_card_aqi_moderate, R.string.glass_card_aqi_sensitive,
            R.string.glass_card_aqi_unhealthy, R.string.glass_card_aqi_very_unhealthy, R.string.glass_card_aqi_hazardous)
        private val UV_COLORS = intArrayOf(0xFF4CC86A.toInt(), 0xFFF2C744.toInt(), 0xFFF59A3B.toInt(), 0xFFE5533D.toInt(), 0xFFA25BD6.toInt())
        private val AQI_COLORS = intArrayOf(0xFF4CC86A.toInt(), 0xFFF2C744.toInt(), 0xFFF59A3B.toInt(), 0xFFE5533D.toInt(), 0xFFA25BD6.toInt(), 0xFF8A2E3B.toInt())

        /** Debug builds and previews only: the wall clock the card reads (null: the real one). */
        @JvmStatic var debugClock: (() -> Long)? = null

        /** Debug builds and previews only: the sky's time, so a render is the same each time (null: live). */
        @JvmStatic var debugSceneMs: Long? = null

        /** Debug builds and previews only: the first scene time from [fromMs] at which a [cols]×[rows] card's storm flashes. */
        @JvmStatic fun debugFlashAt(fromMs: Long, cols: Int, rows: Int): Long = WeatherScene.nextFlash(fromMs, cols * 31 + rows)
    }
}

/**
 * lv2-weather: how often the Weather card's sky draws a frame, in ms (0: it holds still). Parked, it runs at the
 * scene's own rate ([parkedMs], or [slowMs] while the host is short of GPU) while the home is in use, and holds still
 * once the home is left alone ([GlassEnv.ambientUntilMs]). Driving, nobody touches the screen, so that rule doesn't
 * apply: the sky keeps moving at its slowest rate, never faster than [DRIVE_MIN_MS], unless the host turned it off
 * ([GlassEnv.ambientWhileDriving]). Reduce motion, a hidden home and the host's rest ([GlassEnv.ambientHeld]) always
 * hold it still.
 */
object WeatherPace {
    /** The fastest the sky moves while driving: about six frames a second. */
    const val DRIVE_MIN_MS = 166L

    /** [parkedMs] and [slowMs]: the scene's own intervals at full and at low fidelity (0 for a sky with nothing to move). */
    fun intervalMs(env: GlassEnv, nowMs: Long, parkedMs: Long, slowMs: Long): Long = when {
        env.hidden || env.reduceMotion || env.ambientHeld -> 0L
        env.driving -> if (env.ambientWhileDriving && slowMs > 0L) max(slowMs, DRIVE_MIN_MS) else 0L
        env.ambientUntilMs != 0L && nowMs >= env.ambientUntilMs -> 0L
        env.lowFidelity -> slowMs
        else -> parkedMs
    }
}
