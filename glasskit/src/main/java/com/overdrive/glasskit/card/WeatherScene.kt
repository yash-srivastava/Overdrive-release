package com.overdrive.glasskit.card

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import com.overdrive.app.overlay.glass.unitOval
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The weather card's sky: a time-of-day gradient, the sun or the moon on its sunrise–sunset arc, drifting cloud layers,
 * rain, snow and hail, fog banks and lightning, drawn on a Canvas.
 *
 * Cheap by construction: clouds and fog are sprites baked once per size and look (half resolution, drawn scaled),
 * the gradient and the glows are shaders rebuilt only when the sky's colours move (a minute at most), and every
 * particle's place is a function of the scene's time (no state stepped per frame, so a frame at any time draws the
 * same). [draw] allocates nothing. [frameMs] says how often it is worth redrawing for what moves, slower when the
 * host is short of GPU; 0 when nothing moves.
 *
 * [pale] is Clear's light sky: softer colours, dark text by day.
 */
internal class WeatherScene {
    // ── geometry ─────────────────────────────────────────────────────────────────────────────
    private var w = 0f
    private var h = 0f
    private var u = 1f
    private var pale = false
    private var seed = 1
    private val arc = RectF()
    private var arcSet = false
    private var area = 1f
    private val avoid = Array(4) { RectF() }
    private var avoidCount = 0

    // ── look ─────────────────────────────────────────────────────────────────────────────────
    private var code = Int.MIN_VALUE
    private var look = WeatherKinds.look(2)
    private var empty = false
    private var windDir = 1f
    private var windKmh = 8f
    private var fogBoost = 0f

    // ── time of day ──────────────────────────────────────────────────────────────────────────
    private var daylight = 1f
    private var twilight = 0f
    private var sunP = Float.NaN
    private var moonP = Float.NaN
    private var phase = 0.5f

    /** The text over this sky reads best dark (Clear's pale day), else light (always on Glass). */
    var darkInk = false
        private set

    /** How bright the sky is behind the text at the top and at the bottom, clouds and fog included (0..1). */
    var topLuma = 0f
        private set
    var bottomLuma = 0f
        private set

    /** The sky's colour behind the text, for the host's scrims and chips. */
    var skyMid = 0
        private set

    // ── paints and shaders ───────────────────────────────────────────────────────────────────
    private val skyPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private var skyKey = 0L
    private var skyTopLuma = 0f
    private var skyBottomLuma = 0f
    private var cloudLit = Color.WHITE
    private var cloudShade = Color.GRAY
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var sunGlow: Shader? = null
    private var sunFace: Shader? = null
    private var moonGlow: Shader? = null
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rayPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rays = Path()
    private val moonLit = Path()
    private var moonPathPhase = -1f
    private val sprite = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val wash = Paint()
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val arcPath = Path()
    var showArc = false

    // ── clouds ───────────────────────────────────────────────────────────────────────────────
    private val clouds = arrayOfNulls<Bitmap>(SPRITES)
    private var cloudKey = 0L
    private var deck: Bitmap? = null
    private val cX = FloatArray(MAX_CLOUDS)
    private val cY = FloatArray(MAX_CLOUDS)
    private val cV = FloatArray(MAX_CLOUDS)
    private val cS = FloatArray(MAX_CLOUDS)
    private val cA = FloatArray(MAX_CLOUDS)
    private val cK = IntArray(MAX_CLOUDS)
    private var cloudCount = 0
    private val dst = RectF()

    // ── fog ──────────────────────────────────────────────────────────────────────────────────
    private var fogSprite: Bitmap? = null

    // ── rain and hail ────────────────────────────────────────────────────────────────────────
    private val dX = FloatArray(MAX_DROPS)
    private val dY = FloatArray(MAX_DROPS)
    private val dV = FloatArray(MAX_DROPS)
    private val dL = FloatArray(MAX_DROPS)
    private val dNear = BooleanArray(MAX_DROPS)
    private var dropCount = 0
    private val nearLines = FloatArray(MAX_DROPS * 4)
    private val farLines = FloatArray(MAX_DROPS * 4)
    private val rainNear = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val rainFar = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private var slant = 0.12f

    // ── snow, hail and stars: points in three sizes ──────────────────────────────────────────
    private val fX = FloatArray(MAX_FLAKES)
    private val fY = FloatArray(MAX_FLAKES)
    private val fV = FloatArray(MAX_FLAKES)
    private val fAmp = FloatArray(MAX_FLAKES)
    private val fFreq = FloatArray(MAX_FLAKES)
    private val fPh = FloatArray(MAX_FLAKES)
    private val fB = IntArray(MAX_FLAKES)
    private var flakeCount = 0
    private val flakePts = Array(4) { FloatArray(MAX_FLAKES * 2) }
    private val flakeN = IntArray(4)
    private val flakePaint = Array(4) { Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND } }

    private val starPts = Array(3) { FloatArray(MAX_STARS * 2) }
    private val starN = IntArray(3)
    private val starPaint = Array(3) { Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND } }

    // ── lightning ────────────────────────────────────────────────────────────────────────────
    private val bolts = Array(3) { Path() }
    private val flash = Paint()
    private val boltPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }

    // ── set up ───────────────────────────────────────────────────────────────────────────────

    /**
     * A [w]×[h] px sky, [u] px per design px; [seed] keeps a card's clouds and drops where they were across relayouts.
     */
    fun layout(w: Float, h: Float, u: Float, pale: Boolean, seed: Int) {
        val resized = w != this.w || h != this.h || u != this.u || seed != this.seed
        this.w = w; this.h = h; this.u = u; this.seed = seed
        if (pale != this.pale) { this.pale = pale; skyKey = 0L; cloudKey = 0L }
        area = max(0.2f, w * h / (100f * u * 100f * u))
        if (rays.isEmpty) buildRays()
        if (resized) {
            cloudKey = 0L
            skyKey = 0L
            fogSprite = null
            deck = null
            buildBolts()
            scatter()
        }
        bake()
    }

    /** Where the sun and moon travel: [box]'s bottom is the horizon, its top their noon height; empty for none. */
    fun setArc(box: RectF) {
        if (box == arc && arcSet == !box.isEmpty) return
        arc.set(box)
        arcSet = !box.isEmpty
        buildArc()
    }

    /** Where text sits: the sun or moon dims behind it. */
    fun avoid(i: Int, r: RectF?) {
        if (i !in avoid.indices) return
        if (r == null || r.isEmpty) avoid[i].setEmpty() else avoid[i].set(r)
        avoidCount = max(avoidCount, i + 1)
    }

    /** The weather: WMO [code] (or an empty, calm sky for none), the wind, the visibility. Rebakes what changed. */
    fun setWeather(code: Int, windKmh: Float, windDeg: Int, visibilityM: Int) {
        val wasEmpty = empty
        empty = code == NONE || code < 0
        val nextLook = if (empty) WeatherLook(WeatherLook.PARTLY, 0.35f, 0.08f, 0f, 0f) else WeatherKinds.look(code)
        val dir = if (windDeg == NONE) 1f else {
            // the wind comes from windDeg: the clouds go the other way, east to the right
            val toward = Math.toRadians(windDeg + 180.0)
            val x = sin(toward).toFloat()
            if (abs(x) < 0.15f) 1f else if (x > 0f) 1f else -1f
        }
        val wind = if (windKmh.isNaN()) 8f else windKmh.coerceIn(0f, 90f)
        val fog = if (visibilityM == NONE || visibilityM <= 0) 0f else ((4000f - visibilityM) / 3500f).coerceIn(0f, 0.6f)
        val changed = code != this.code || wasEmpty != empty || dir != windDir || abs(wind - this.windKmh) > 4f ||
            abs(fog - fogBoost) > 0.05f
        this.code = code
        look = nextLook
        windDir = dir
        this.windKmh = wind
        fogBoost = fog
        slant = (0.06f + wind / 160f).coerceIn(0.04f, 0.5f) * windDir
        if (changed) {
            cloudKey = 0L
            skyKey = 0L
            scatter()
            bake()
        }
    }

    /**
     * The sky at wall time [now]: [rise] and [set] of the day holding it (0 for none), the previous sunset and the next
     * sunrise for the moon's arc, and [isDay] where there are no times. True when the text's ink changed.
     */
    fun setTime(now: Long, rise: Long, set: Long, prevSet: Long, nextRise: Long, isDay: Int): Boolean {
        val wasDark = darkInk
        daylight = if (empty) dayFromClock(now) else WeatherMath.daylight(now, rise, set, isDay)
        twilight = if (empty) 0f else WeatherMath.twilight(now, rise, set)
        sunP = if (empty) Float.NaN else WeatherMath.sunProgress(now, rise, set)
        moonP = when {
            empty || rise <= 0L || set <= rise -> Float.NaN
            now >= set && nextRise > set -> ((now - set).toDouble() / (nextRise - set)).toFloat()
            now < rise && prevSet in 1 until rise -> ((now - prevSet).toDouble() / (rise - prevSet)).toFloat()
            else -> Float.NaN
        }
        phase = WeatherMath.moonPhase(now)
        bake()
        return wasDark != darkInk
    }

    private val cal = java.util.Calendar.getInstance()

    /** No times at all (an empty card): day from 07:00 to 19:00 by the device's clock. */
    private fun dayFromClock(now: Long): Float {
        cal.timeInMillis = now
        val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
        return if (hour in 7..18) 1f else 0f
    }

    fun release() {
        for (i in clouds.indices) { clouds[i]?.recycle(); clouds[i] = null }
        deck?.recycle(); deck = null
        fogSprite?.recycle(); fogSprite = null
        cloudKey = 0L
    }

    // ── frames ───────────────────────────────────────────────────────────────────────────────

    /** How often redrawing shows motion (ms), slower when [reduced]; 0 when nothing moves. */
    fun frameMs(reduced: Boolean): Long {
        if (empty || w <= 0f) return 0L
        val falling = dropCount > 0 || flakeCount > 0 || look.lightning
        return when {
            falling -> if (reduced) 125L else 66L
            cloudCount > 0 || look.fog > 0f -> if (reduced) 200L else 100L
            // a clear sky: the sun's rays turn, the stars twinkle
            else -> if (reduced) 333L else 166L
        }
    }

    /** Draws the sky at scene time [tMs]; [live]: moving (lightning only flashes while live). Inside the card's clip. */
    fun draw(c: Canvas, tMs: Long, live: Boolean) {
        if (w <= 0f || h <= 0f) return
        val t = tMs / 1000.0
        c.drawRect(0f, 0f, w, h, skyPaint)
        drawStars(c, t)
        drawCelestial(c, t)
        drawClouds(c, t)
        drawFog(c, t)
        drawRain(c, t)
        drawFlakes(c, t)
        if (live && look.lightning) drawLightning(c, tMs)
    }

    // ── sky colours ──────────────────────────────────────────────────────────────────────────

    private fun bake() {
        if (w <= 0f || h <= 0f) return
        bakeSky()
        bakeClouds()
        bakeFog()
        bakeMoon()
        bakeInk()
    }

    private fun bakeSky() {
        val k = look.kind
        val dayT = DAY_TOP[k]; val dayB = DAY_BOT[k]
        val nightT = NIGHT_TOP[k]; val nightB = NIGHT_BOT[k]
        val duskT = DUSK_TOP[k]; val duskB = DUSK_BOT[k]
        val dusk = twilight * if (k == WeatherLook.CLEAR || k == WeatherLook.PARTLY) 0.9f else 0.5f
        var top = mix(mix(nightT, dayT, daylight), duskT, dusk)
        var bot = mix(mix(nightB, dayB, daylight), duskB, dusk)
        if (fogBoost > 0f && look.fog <= 0f) { top = mix(top, FOG_TINT, fogBoost * 0.5f); bot = mix(bot, FOG_TINT, fogBoost * 0.6f) }
        if (pale) {
            // Clear: softer by day, a muted slate by night; a storm stays a storm
            val stormy = k == WeatherLook.STORM
            val toward = mix(PALE_NIGHT, Color.WHITE, daylight)
            val f = (if (stormy) 0.22f else 0.62f) * (0.55f + 0.45f * daylight)
            top = mix(top, toward, f)
            bot = mix(bot, toward, f + 0.06f)
        }
        val mid = mix(top, bot, 0.42f)
        val key = (top.toLong() shl 32) xor (bot.toLong() and 0xFFFFFFFFL) xor (h.toLong() shl 8)
        skyMid = mid
        skyTopLuma = luma(mix(top, mid, 0.5f))
        skyBottomLuma = luma(mix(mid, bot, 0.6f))
        if (key == skyKey) return
        skyKey = key
        skyPaint.shader = LinearGradient(0f, 0f, 0f, h, intArrayOf(top, mid, bot), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        // the sun's bloom: warm, larger near the horizon
        val warm = mix(0xFFFFF3D6.toInt(), 0xFFFFB27A.toInt(), twilight)
        val bloom = if (pale) 0.55f else 0.75f
        sunGlow = RadialGradient(0f, 0f, 1f,
            intArrayOf(CardColor.alpha(warm, bloom), CardColor.alpha(warm, bloom * 0.32f), CardColor.clear(warm)),
            floatArrayOf(0f, 0.32f, 1f), Shader.TileMode.CLAMP)
        // the disc itself: white-hot in the middle, warm at the rim (orange low in the sky)
        val rim = mix(0xFFFFE08A.toInt(), 0xFFFFA65C.toInt(), twilight)
        sunFace = RadialGradient(0f, 0f, 1f, intArrayOf(Color.WHITE, mix(0xFFFFFBEA.toInt(), 0xFFFFE2B8.toInt(), twilight), rim),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        val cool = if (pale) 0xFFFFFFFF.toInt() else 0xFFDCE6FF.toInt()
        moonGlow = RadialGradient(0f, 0f, 1f,
            intArrayOf(CardColor.alpha(cool, 0.42f), CardColor.alpha(cool, 0.12f), CardColor.clear(cool)),
            floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP)
    }

    /**
     * The ink over the whole scene: the sky's brightness under the clouds' cover and the fog. Glass keeps light text
     * (its skies are made to carry it); Clear's pale skies take dark text when they are bright enough.
     */
    private fun bakeInk() {
        val cloud = luma(mix(cloudLit, cloudShade, 0.35f))
        val cover = if (deck != null) ((look.clouds - 0.6f) * 2.2f).coerceIn(0f, 0.92f) else look.clouds * 0.35f
        var top = skyTopLuma * (1f - cover) + cloud * cover
        var bottom = skyBottomLuma * (1f - look.clouds * 0.3f) + cloud * look.clouds * 0.3f
        val fog = max(look.fog, fogBoost)
        if (fog > 0f) {
            val washL = luma(if (daylight > 0.5f) 0xFFE9EEF2.toInt() else 0xFF8D97A3.toInt())
            top += (washL - top) * fog * 0.45f
            bottom += (washL - bottom) * fog * 0.45f
        }
        topLuma = top
        bottomLuma = bottom
        darkInk = pale && (top + bottom) / 2f > 0.5f
        val drop = if (darkInk) 0xFF4E6E92.toInt() else Color.WHITE
        rainNear.color = CardColor.alpha(drop, if (darkInk) 0.55f else 0.5f)
        rainFar.color = CardColor.alpha(drop, if (darkInk) 0.32f else 0.26f)
        val flake = if (darkInk) 0xFF8FAFD0.toInt() else Color.WHITE
        flakePaint[0].color = CardColor.alpha(flake, 0.65f)
        flakePaint[1].color = CardColor.alpha(flake, 0.82f)
        flakePaint[2].color = CardColor.alpha(flake, 0.95f)
        flakePaint[3].color = CardColor.alpha(if (darkInk) 0xFFB7CBE0.toInt() else 0xFFF2F7FF.toInt(), 0.9f)
        arcPaint.color = CardColor.alpha(if (darkInk) 0xFF1D2A38.toInt() else Color.WHITE, 0.22f)
    }

    // ── the sun and the moon ─────────────────────────────────────────────────────────────────

    private fun buildArc() {
        arcPath.reset()
        if (!arcSet) return
        val steps = 24
        for (i in 0..steps) {
            val p = i / steps.toFloat()
            val x = arc.left + arc.width() * p
            val y = arc.bottom - arc.height() * sin(PI * p).toFloat()
            if (i == 0) arcPath.moveTo(x, y) else arcPath.lineTo(x, y)
        }
        arcPaint.strokeWidth = max(1f, 1.4f * u)
        arcPaint.pathEffect = android.graphics.DashPathEffect(floatArrayOf(2f * u, 5f * u), 0f)
    }

    /** The point at [p] along the arc (0 the left end on the horizon, 1 the right end), into [out]. */
    private fun onArc(p: Float, out: FloatArray) {
        val q = p.coerceIn(-0.04f, 1.04f)
        out[0] = arc.left + arc.width() * q
        out[1] = arc.bottom - arc.height() * sin(PI * q.coerceIn(0f, 1f)).toFloat()
    }

    private val pt = FloatArray(2)

    private fun dimBehindText(x: Float, y: Float): Float {
        for (i in 0 until avoidCount) {
            val r = avoid[i]
            if (!r.isEmpty && x > r.left - 6f * u && x < r.right + 6f * u && y > r.top - 6f * u && y < r.bottom + 6f * u) return 0.45f
        }
        return 1f
    }

    private fun drawCelestial(c: Canvas, t: Double) {
        if (!arcSet || empty) return
        val shows = look.celestial
        val veil = (1f - look.clouds * 0.7f) * (1f - look.fog * 0.8f) * if (shows) 1f else 0.25f
        if (veil <= 0.05f) return
        if (showArc) c.drawPath(arcPath, arcPaint)
        val r = min(34f * u, max(12f * u, min(w, h) * 0.075f))
        if (!sunP.isNaN() && sunP > -0.04f && sunP < 1.04f) {
            onArc(sunP, pt)
            val a = veil * dimBehindText(pt[0], pt[1]) * (0.35f + 0.65f * daylight.coerceAtLeast(twilight))
            val glow = r * (3.4f + 1.6f * twilight)
            sunGlow?.let { c.unitOval(glowPaint, it, pt[0], pt[1], glow, glow, (255 * a).roundToInt().coerceIn(0, 255)) }
            if (look.kind == WeatherLook.CLEAR || look.kind == WeatherLook.PARTLY) {
                // slow rays
                val s = c.save()
                c.translate(pt[0], pt[1])
                c.rotate(((t * 3.0) % 360.0).toFloat())
                c.scale(r, r)
                rayPaint.color = CardColor.alpha(mix(0xFFFFF4D8.toInt(), 0xFFFFC58A.toInt(), twilight), 0.22f * a)
                c.drawPath(rays, rayPaint)
                c.restoreToCount(s)
            }
            // the disc stays bright through thin cloud; the clouds drawn after it pass in front
            val da = (dimBehindText(pt[0], pt[1]) * (0.5f + 0.5f * veil) * if (shows) 1f else 0.35f).coerceIn(0f, 1f)
            sunFace?.let { c.unitOval(glowPaint, it, pt[0], pt[1], r, r, (255 * da).roundToInt()) }
        }
        if (!moonP.isNaN() && moonP > -0.04f && moonP < 1.04f && daylight < 0.6f) {
            onArc(moonP, pt)
            val a = veil * dimBehindText(pt[0], pt[1]) * (1f - daylight)
            val mr = r * 0.72f
            moonGlow?.let { c.unitOval(glowPaint, it, pt[0], pt[1], mr * 4f, mr * 4f, (255 * a).roundToInt().coerceIn(0, 255)) }
            val s = c.save()
            c.translate(pt[0], pt[1])
            c.scale(mr, mr)
            disc.color = CardColor.alpha(if (pale) 0xFF8A93A8.toInt() else 0xFF3B4660.toInt(), 0.55f * a)
            c.drawCircle(0f, 0f, 1f, disc)
            disc.color = CardColor.alpha(0xFFF6F0D8.toInt(), min(1f, a * 1.1f))
            c.drawPath(moonLit, disc)
            c.restoreToCount(s)
        }
    }

    /** The lit part of a unit moon at [phase] (0 new, 0.5 full), lit on the right while waxing. */
    private fun bakeMoon() {
        val ph = (phase * 100f).roundToInt() / 100f
        if (ph == moonPathPhase) return
        moonPathPhase = ph
        moonLit.reset()
        val k = cos(2.0 * PI * ph).toFloat() // 1 new, -1 full
        val waxing = ph < 0.5f
        val full = RectF(-1f, -1f, 1f, 1f)
        val term = RectF(-abs(k), -1f, abs(k), 1f)
        if (waxing) {
            moonLit.arcTo(full, -90f, 180f, true)
            moonLit.arcTo(term, 90f, if (k > 0f) -180f else 180f, false)
        } else {
            moonLit.arcTo(full, 90f, 180f, true)
            moonLit.arcTo(term, -90f, if (k > 0f) -180f else 180f, false)
        }
        moonLit.close()
        // a new moon still shows a thin edge, so the night has its moon
        if (abs(ph - 0f) < 0.03f || abs(ph - 1f) < 0.03f) {
            moonLit.reset()
            moonLit.addArc(full, -70f, 140f)
            moonLit.arcTo(RectF(-0.86f, -1f, 0.86f, 1f), 70f, -140f, false)
            moonLit.close()
        }
    }

    private fun buildRays() {
        rays.reset()
        for (i in 0 until 12) {
            val a = i * PI / 6.0
            val a0 = a - 0.055
            val a1 = a + 0.055
            rays.moveTo((cos(a0) * 1.45).toFloat(), (sin(a0) * 1.45).toFloat())
            rays.lineTo((cos(a) * 2.45).toFloat(), (sin(a) * 2.45).toFloat())
            rays.lineTo((cos(a1) * 1.45).toFloat(), (sin(a1) * 1.45).toFloat())
            rays.close()
        }
    }

    // ── clouds ───────────────────────────────────────────────────────────────────────────────

    private fun bakeClouds() {
        val night = 1f - daylight
        val d = look.dark
        // fair-weather cumulus stay white; a deck of cloud is grey, and darker as it thickens
        val litDay = if (d < 0.15f) mix(Color.WHITE, 0xFFE2E8EF.toInt(), d / 0.15f)
            else mix(0xFFA9B4C1.toInt(), 0xFF5F6A78.toInt(), ((d - 0.15f) / 0.75f).coerceIn(0f, 1f))
        val shadeDay = mix(0xFFB5C1CF.toInt(), 0xFF3E4754.toInt(), d)
        val litNight = mix(0xFF707D90.toInt(), 0xFF3C4554.toInt(), look.dark)
        val shadeNight = mix(0xFF3B4556.toInt(), 0xFF1E242E.toInt(), look.dark)
        var lit = mix(litDay, litNight, night)
        var shade = mix(shadeDay, shadeNight, night)
        if (twilight > 0f && look.kind <= WeatherLook.OVERCAST) {
            lit = mix(lit, 0xFFFFC9A6.toInt(), twilight * 0.45f)
            shade = mix(shade, 0xFF8A6A78.toInt(), twilight * 0.35f)
        }
        if (pale && look.kind != WeatherLook.STORM) {
            lit = mix(lit, Color.WHITE, 0.55f * daylight)
            shade = mix(shade, 0xFFC9D3DE.toInt(), 0.55f * daylight)
        }
        cloudLit = lit
        cloudShade = shade
        val key = (lit.toLong() shl 32) xor (shade.toLong() and 0xFFFFFFFFL) xor (w.toLong() shl 20) xor h.toLong()
        if (key == cloudKey && clouds[0] != null) return
        cloudKey = key
        val sw = (w * 0.5f).coerceIn(90f * u, 340f * u)
        val sh = sw * 0.44f
        val rnd = java.util.Random(seed * 31L + 7L)
        for (i in 0 until SPRITES) clouds[i] = cloudSprite(sw, sh, rnd, lit, shade, i)
        deck = if (look.clouds >= 0.8f) deckSprite(lit, shade) else null
    }

    /** One cumulus: soft puffs along a flat base, lit from above, at half size. */
    private fun cloudSprite(sw: Float, sh: Float, rnd: java.util.Random, lit: Int, shade: Int, kind: Int): Bitmap {
        val bw = max(8, (sw / 2f).roundToInt())
        val bh = max(4, (sh / 2f).roundToInt())
        val b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val puffs = 5 + kind % 3
        for (j in 0 until puffs) {
            val f = (j + 0.5f) / puffs
            val cx = bw * (0.14f + 0.72f * f) + (rnd.nextFloat() - 0.5f) * bw * 0.06f
            val hump = sin(PI * f).toFloat()
            val r = bh * (0.22f + 0.24f * hump + rnd.nextFloat() * 0.07f)
            val cy = bh * 0.74f - r * 0.55f - hump * bh * 0.08f
            p.shader = RadialGradient(cx, cy, r, intArrayOf(Color.WHITE, Color.WHITE, 0x00FFFFFF), floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
            c.drawCircle(cx, cy, r, p)
        }
        // the flat base
        p.shader = LinearGradient(0f, bh * 0.52f, 0f, bh * 0.86f, Color.WHITE, 0x00FFFFFF, Shader.TileMode.CLAMP)
        c.drawRoundRect(bw * 0.12f, bh * 0.52f, bw * 0.88f, bh * 0.86f, bh * 0.2f, bh * 0.2f, p)
        // colour: lit tops, shaded bottoms, keeping the puffs' alpha
        p.shader = LinearGradient(0f, bh * 0.1f, 0f, bh * 0.9f, lit, shade, Shader.TileMode.CLAMP)
        p.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        c.drawRect(0f, 0f, bw.toFloat(), bh.toFloat(), p)
        return b
    }

    /** An overcast deck: a wide soft band of cloud across the top. */
    private fun deckSprite(lit: Int, shade: Int): Bitmap {
        val bw = max(8, (w / 4f).roundToInt())
        val bh = max(4, (h * 0.5f / 4f).roundToInt())
        val b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val rnd = java.util.Random(seed * 13L + 3L)
        val n = 10
        for (j in 0 until n) {
            val cx = bw * (j + rnd.nextFloat()) / n
            val r = bh * (0.42f + rnd.nextFloat() * 0.16f)
            val cy = bh * (0.1f + rnd.nextFloat() * 0.3f)
            p.shader = RadialGradient(0f, 0f, r, intArrayOf(Color.WHITE, Color.WHITE, 0x00FFFFFF), floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP)
            // drawn at both edges too, so copies side by side join without a seam
            for (dx in floatArrayOf(-bw.toFloat(), 0f, bw.toFloat())) {
                val s = c.save()
                c.translate(cx + dx, cy)
                c.drawCircle(0f, 0f, r, p)
                c.restoreToCount(s)
            }
        }
        // a band across the top keeps the deck whole
        p.shader = LinearGradient(0f, 0f, 0f, bh * 0.75f, Color.WHITE, 0x00FFFFFF, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, bw.toFloat(), bh * 0.75f, p)
        p.shader = LinearGradient(0f, 0f, 0f, bh.toFloat(), shade, lit, Shader.TileMode.CLAMP)
        p.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        c.drawRect(0f, 0f, bw.toFloat(), bh.toFloat(), p)
        return b
    }

    private fun drawClouds(c: Canvas, t: Double) {
        val d = deck
        if (d != null) {
            // two copies side by side, drifting slowly
            sprite.alpha = ((look.clouds - 0.6f) * 2.2f * 255f).roundToInt().coerceIn(0, 235)
            val dw = w * 1.5f
            var x0 = ((t * 2.0 * u * windDir) % dw).toFloat()
            if (x0 > 0f) x0 -= dw
            dst.set(x0, -h * 0.06f, x0 + dw, h * 0.56f)
            c.drawBitmap(d, null, dst, sprite)
            dst.offset(dw, 0f)
            c.drawBitmap(d, null, dst, sprite)
        }
        for (i in 0 until cloudCount) {
            val b = clouds[cK[i]] ?: continue
            val cw = b.width * 2f * cS[i]
            val ch = b.height * 2f * cS[i]
            val span = w + cw
            var x = ((cX[i] + cV[i] * t * windDir) % span).toFloat()
            if (x < 0f) x += span
            x -= cw
            sprite.alpha = (cA[i] * 255f).roundToInt().coerceIn(0, 255)
            dst.set(x, cY[i] - ch / 2f, x + cw, cY[i] + ch / 2f)
            c.drawBitmap(b, null, dst, sprite)
        }
        sprite.alpha = 255
    }

    // ── fog ──────────────────────────────────────────────────────────────────────────────────

    private fun bakeFog() {
        val fog = max(look.fog, fogBoost)
        if (fog <= 0f) { fogSprite = null; return }
        if (fogSprite != null) return
        val bw = max(8, (w / 3f).roundToInt())
        val bh = max(4, (h / 6f).roundToInt())
        val b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val rnd = java.util.Random(seed * 17L + 5L)
        for (j in 0 until 7) {
            val cx = bw * (j + 0.5f) / 7f + (rnd.nextFloat() - 0.5f) * bw * 0.08f
            val rx = bw * (0.16f + rnd.nextFloat() * 0.08f)
            val s = c.save()
            c.translate(cx, bh / 2f)
            c.scale(rx, bh * 0.42f)
            p.shader = RadialGradient(0f, 0f, 1f, intArrayOf(0x88FFFFFF.toInt(), 0x00FFFFFF), null, Shader.TileMode.CLAMP)
            c.drawCircle(0f, 0f, 1f, p)
            c.restoreToCount(s)
        }
        fogSprite = b
    }

    private fun drawFog(c: Canvas, t: Double) {
        val fog = max(look.fog, fogBoost)
        if (fog <= 0f) return
        wash.color = CardColor.alpha(if (daylight > 0.5f) 0xFFE9EEF2.toInt() else 0xFF8D97A3.toInt(), fog * 0.22f)
        c.drawRect(0f, 0f, w, h, wash)
        val b = fogSprite ?: return
        for (k in 0 until 3) {
            val y = h * (0.38f + 0.2f * k)
            val bw = w * 1.4f
            val speed = (5.0 + 3.0 * k) * u
            var x = (((t * speed * windDir) + k * w * 0.37) % bw).toFloat()
            if (x < 0f) x += bw
            // softer by night, when a bright band would read as a stripe
            sprite.alpha = (fog * (0.55f + 0.15f * k) * if (daylight > 0.5f) 255f else 120f).roundToInt().coerceIn(0, 255)
            dst.set(x - bw, y - h * 0.16f, x, y + h * 0.16f)
            c.drawBitmap(b, null, dst, sprite)
            dst.offset(bw, 0f)
            c.drawBitmap(b, null, dst, sprite)
        }
        sprite.alpha = 255
    }

    // ── what falls ───────────────────────────────────────────────────────────────────────────

    /** Places clouds, drops, flakes and stars for this size and look (seeded: the same card scatters alike). */
    private fun scatter() {
        if (w <= 0f || h <= 0f) return
        val rnd = java.util.Random(seed * 7919L + code)
        // clouds: far, middle and near layers, more as the cover grows
        val cover = look.clouds
        cloudCount = if (empty) 3 else if (cover <= 0.05f) 0 else min(MAX_CLOUDS, 1 + (cover * 7f).roundToInt())
        val baseV = (6f + windKmh * 0.35f).coerceIn(5f, 30f) * u
        for (i in 0 until cloudCount) {
            val layer = i % 3
            val sc = when (layer) { 0 -> 0.55f; 1 -> 0.78f; else -> 1f } * (0.85f + rnd.nextFloat() * 0.3f)
            cS[i] = sc * if (area < 6f) 0.8f else 1f
            cK[i] = rnd.nextInt(SPRITES)
            cX[i] = rnd.nextFloat() * (w + w * 0.6f)
            cY[i] = h * (0.12f + 0.5f * rnd.nextFloat() * (0.5f + cover * 0.5f)) + layer * h * 0.04f
            cV[i] = baseV * when (layer) { 0 -> 0.45f; 1 -> 0.72f; else -> 1f }
            cA[i] = when (layer) { 0 -> 0.55f; 1 -> 0.78f; else -> 0.95f } * if (empty) 0.6f else 1f
        }
        // rain (and hail as fast points)
        val rain = if (empty) 0f else look.rain
        dropCount = if (rain <= 0f) 0 else min(MAX_DROPS, (rain * area * 20f).roundToInt().coerceAtLeast(6))
        val drizzle = look.drizzle
        for (i in 0 until dropCount) {
            val near = rnd.nextFloat() < 0.45f
            dNear[i] = near
            dX[i] = rnd.nextFloat() * (w + h * 0.5f) - h * 0.25f
            dY[i] = rnd.nextFloat() * (h + 40f * u)
            dV[i] = (if (drizzle) 230f + rnd.nextFloat() * 120f else if (near) 640f + rnd.nextFloat() * 260f else 430f + rnd.nextFloat() * 180f) * u
            dL[i] = (if (drizzle) 4f + rnd.nextFloat() * 3f else if (near) 14f + rnd.nextFloat() * 10f else 8f + rnd.nextFloat() * 6f) * u
        }
        rainNear.strokeWidth = (if (drizzle) 1.3f else 1.6f) * u
        rainFar.strokeWidth = (if (drizzle) 0.9f else 1.05f) * u
        // snow in three sizes; hail as the fourth
        val snow = if (empty) 0f else look.snow
        val hail = !empty && look.hail
        val flakes = if (snow <= 0f) 0 else (snow * area * 14f).roundToInt().coerceAtLeast(5)
        val stones = if (hail) (area * 2.2f).roundToInt().coerceIn(4, 40) else 0
        flakeCount = min(MAX_FLAKES, flakes + stones)
        for (i in 0 until flakeCount) {
            val stone = i >= flakes
            val b = if (stone) 3 else rnd.nextInt(3)
            fB[i] = b
            fX[i] = rnd.nextFloat() * w
            fY[i] = rnd.nextFloat() * (h + 10f * u)
            fV[i] = (if (stone) 380f + rnd.nextFloat() * 160f else 18f + b * 12f + rnd.nextFloat() * 16f) * u
            fAmp[i] = if (stone) 0f else (5f + rnd.nextFloat() * 10f) * u
            fFreq[i] = 0.35f + rnd.nextFloat() * 0.9f
            fPh[i] = rnd.nextFloat() * 6.283f
        }
        for (b in 0 until 4) flakePaint[b].strokeWidth = (if (b == 3) 3f else 1.5f + b * 1.25f) * u
        // stars in three twinkle groups
        val stars = if (empty) 0 else min(MAX_STARS, (sqrt(area) * 11f).roundToInt())
        for (g in 0 until 3) starN[g] = 0
        for (i in 0 until stars) {
            val g = i % 3
            val n = starN[g]
            starPts[g][n * 2] = rnd.nextFloat() * w
            starPts[g][n * 2 + 1] = h * 0.72f * rnd.nextFloat() * rnd.nextFloat().coerceAtLeast(0.25f)
            starN[g] = n + 1
        }
        for (g in 0 until 3) starPaint[g].strokeWidth = (1.1f + g * 0.55f) * u
    }

    private fun drawRain(c: Canvas, t: Double) {
        if (dropCount == 0) return
        var nn = 0
        var nf = 0
        val span = h + 40f * u
        val sl = slant
        for (i in 0 until dropCount) {
            var y = ((dY[i] + dV[i] * t) % span).toFloat()
            y -= 20f * u
            val x0 = dX[i] + sl * y
            val wrapW = w + h * 0.5f
            var x = (x0 + h * 0.25f) % wrapW
            if (x < 0f) x += wrapW
            x -= h * 0.25f
            val len = dL[i]
            val arr = if (dNear[i]) nearLines else farLines
            val k = if (dNear[i]) nn else nf
            arr[k * 4] = x; arr[k * 4 + 1] = y
            arr[k * 4 + 2] = x - sl * len; arr[k * 4 + 3] = y - len
            if (dNear[i]) nn++ else nf++
        }
        if (nf > 0) c.drawLines(farLines, 0, nf * 4, rainFar)
        if (nn > 0) c.drawLines(nearLines, 0, nn * 4, rainNear)
    }

    private fun drawFlakes(c: Canvas, t: Double) {
        if (flakeCount == 0) return
        for (b in 0 until 4) flakeN[b] = 0
        val span = h + 10f * u
        val drift = windDir * (4f + windKmh * 0.25f) * u
        for (i in 0 until flakeCount) {
            val b = fB[i]
            var y = ((fY[i] + fV[i] * t) % span).toFloat() - 5f * u
            val sway = if (fAmp[i] > 0f) fAmp[i] * sin(fFreq[i] * t + fPh[i]).toFloat() else 0f
            var x = ((fX[i] + drift * t + sway) % w).toFloat()
            if (x < 0f) x += w
            val n = flakeN[b]
            flakePts[b][n * 2] = x
            flakePts[b][n * 2 + 1] = y
            flakeN[b] = n + 1
        }
        for (b in 0 until 4) if (flakeN[b] > 0) c.drawPoints(flakePts[b], 0, flakeN[b] * 2, flakePaint[b])
    }

    private fun drawStars(c: Canvas, t: Double) {
        if (empty) return
        val vis = (1f - daylight * 3f).coerceIn(0f, 1f) * (1f - look.clouds).coerceIn(0f, 1f) * (1f - look.fog)
        if (vis <= 0.04f || pale && daylight > 0.1f) return
        val ink = if (pale) 0xFFF4F6FF.toInt() else Color.WHITE
        for (g in 0 until 3) {
            if (starN[g] == 0) continue
            val tw = 0.55f + 0.45f * sin(t * (0.9 + g * 0.37) + g * 2.1).toFloat()
            starPaint[g].color = CardColor.alpha(ink, vis * (0.35f + 0.2f * g) * tw)
            c.drawPoints(starPts[g], 0, starN[g] * 2, starPaint[g])
        }
    }

    // ── lightning ────────────────────────────────────────────────────────────────────────────

    private fun buildBolts() {
        val rnd = java.util.Random(seed * 101L + 1L)
        for (b in bolts) {
            b.reset()
            var x = w * (0.3f + rnd.nextFloat() * 0.4f)
            var y = 0f
            b.moveTo(x, y)
            val end = h * (0.55f + rnd.nextFloat() * 0.2f)
            var branchAt = 2 + rnd.nextInt(3)
            var step = 0
            while (y < end) {
                y += h * (0.06f + rnd.nextFloat() * 0.06f)
                x += (rnd.nextFloat() - 0.5f) * w * 0.09f
                b.lineTo(x, y)
                if (++step == branchAt) {
                    // a short fork
                    var bx = x
                    var by = y
                    for (k in 0 until 3) {
                        by += h * 0.05f
                        bx += w * 0.035f * (if (rnd.nextBoolean()) 1f else -1f) + w * 0.02f
                        b.lineTo(bx, by)
                    }
                    b.moveTo(x, y)
                    branchAt = 99
                }
            }
        }
    }

    private fun drawLightning(c: Canvas, tMs: Long) {
        val n = tMs / FLASH_PERIOD
        val hsh = hash(n + seed * 977L)
        if (hsh % 100 >= 68) return
        val at = n * FLASH_PERIOD + (hsh / 100 % 4_200L)
        val local = (tMs - at).toFloat()
        if (local < 0f || local > 700f) return
        val f = pulse(local, 0f, 70f) + 0.75f * pulse(local, 170f, 110f) + 0.35f * pulse(local, 330f, 90f)
        if (f <= 0.02f) return
        flash.color = CardColor.alpha(if (pale) 0xFFFFFFFF.toInt() else 0xFFE8EEFF.toInt(), min(0.4f, 0.36f * f))
        c.drawRect(0f, 0f, w, h, flash)
        val bolt = bolts[(hsh / 7 % bolts.size).toInt()]
        boltPaint.color = CardColor.alpha(0xFFE9F0FF.toInt(), min(1f, f) * 0.35f)
        boltPaint.strokeWidth = 6f * u
        c.drawPath(bolt, boltPaint)
        boltPaint.color = CardColor.alpha(Color.WHITE, min(1f, f))
        boltPaint.strokeWidth = 1.8f * u
        c.drawPath(bolt, boltPaint)
    }

    private fun pulse(t: Float, start: Float, len: Float): Float {
        val x = t - start
        if (x < 0f || x > len * 3f) return 0f
        return if (x < 12f) x / 12f else exp(-(x - 12f) / len)
    }

    companion object {
        private const val FLASH_PERIOD = 6_500L

        private fun hash(v: Long): Long {
            var x = v * -0x61c8864680b583ebL
            x = x xor (x ushr 29)
            x *= -0x4b47d5b1f0e7a1d3L
            x = x xor (x ushr 32)
            return abs(x % 1_000_000_007L)
        }

        /** The first flash's brightest moment at or after [fromMs] for a scene of [seed] (previews). */
        fun nextFlash(fromMs: Long, seed: Int): Long {
            var n = fromMs / FLASH_PERIOD
            while (true) {
                val hsh = hash(n + seed * 977L)
                val at = n * FLASH_PERIOD + (hsh / 100 % 4_200L)
                if (hsh % 100 < 68 && at + 12L >= fromMs) return at + 12L
                n++
            }
        }

        private const val SPRITES = 4
        private const val MAX_CLOUDS = 9
        private const val MAX_DROPS = 240
        private const val MAX_FLAKES = 200
        private const val MAX_STARS = 90

        // sky colours by WeatherLook kind: CLEAR, PARTLY, OVERCAST, FOG, RAIN, SNOW, STORM
        private val DAY_TOP = intArrayOf(0xFF2C7BE0.toInt(), 0xFF3F80C9.toInt(), 0xFF5E6E7F.toInt(), 0xFF7A8794.toInt(),
            0xFF46566A.toInt(), 0xFF7487A0.toInt(), 0xFF2D3441.toInt())
        private val DAY_BOT = intArrayOf(0xFF5DA9EE.toInt(), 0xFF6F9DCB.toInt(), 0xFF8794A2.toInt(), 0xFF98A2AC.toInt(),
            0xFF6C7A89.toInt(), 0xFF91A3B8.toInt(), 0xFF555E6C.toInt())
        private val NIGHT_TOP = intArrayOf(0xFF0A1330.toInt(), 0xFF111A33.toInt(), 0xFF161C26.toInt(), 0xFF1E242C.toInt(),
            0xFF10161F.toInt(), 0xFF242E40.toInt(), 0xFF0A0D14.toInt())
        private val NIGHT_BOT = intArrayOf(0xFF22376A.toInt(), 0xFF2C3B5C.toInt(), 0xFF323B49.toInt(), 0xFF3E4650.toInt(),
            0xFF28313F.toInt(), 0xFF475368.toInt(), 0xFF1F2530.toInt())
        private val DUSK_TOP = intArrayOf(0xFF34417F.toInt(), 0xFF424B7C.toInt(), 0xFF4F5468.toInt(), 0xFF5E6270.toInt(),
            0xFF40465A.toInt(), 0xFF5E6486.toInt(), 0xFF2E3344.toInt())
        private val DUSK_BOT = intArrayOf(0xFFE0855A.toInt(), 0xFFD08A6A.toInt(), 0xFFA0857E.toInt(), 0xFFA8958C.toInt(),
            0xFF7E7076.toInt(), 0xFFB89A98.toInt(), 0xFF5E5560.toInt())
        private val FOG_TINT = 0xFFB9C1C9.toInt()
        private val PALE_NIGHT = 0xFF59647F.toInt()

        fun mix(a: Int, b: Int, t: Float): Int {
            val k = t.coerceIn(0f, 1f)
            fun ch(s: Int) = (((a shr s) and 0xFF) + ((((b shr s) and 0xFF) - ((a shr s) and 0xFF)) * k)).roundToInt()
            return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }

        /** Relative luminance 0..1 (sRGB, WCAG). */
        fun luma(c: Int): Float {
            fun lin(v: Int): Float { val s = v / 255f; return if (s <= 0.04045f) s / 12.92f else Math.pow(((s + 0.055f) / 1.055f).toDouble(), 2.4).toFloat() }
            return 0.2126f * lin((c shr 16) and 0xFF) + 0.7152f * lin((c shr 8) and 0xFF) + 0.0722f * lin(c and 0xFF)
        }
    }
}
