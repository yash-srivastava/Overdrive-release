package com.overdrive.glasskit.card

import com.overdrive.glasskit.R
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * What a WMO weather code (as Open-Meteo reports it) looks like on the weather card's sky: how cloudy, how dark,
 * what falls and how hard, fog, lightning. Pure values, so the mapping is tested on a plain JVM.
 */
class WeatherLook(
    val kind: Int,
    /** Cloud cover 0..1. */
    val clouds: Float,
    /** How dark the clouds are 0..1 (fair weather 0, a storm 1). */
    val dark: Float,
    /** Rain 0..1 ([drizzle]: fine and slow). */
    val rain: Float,
    val snow: Float,
    val hail: Boolean = false,
    val drizzle: Boolean = false,
    val lightning: Boolean = false,
    val fog: Float = 0f,
    /** Broken cloud (showers): the sun or moon still shows between them. */
    val broken: Boolean = false,
) {
    /** Whether the sun or the moon shows. */
    val celestial: Boolean get() = broken || clouds < 0.7f && fog < 0.6f

    companion object {
        const val CLEAR = 0
        const val PARTLY = 1
        const val OVERCAST = 2
        const val FOG = 3
        const val RAIN = 4
        const val SNOW = 5
        const val STORM = 6
    }
}

object WeatherKinds {
    private val UNKNOWN = WeatherLook(WeatherLook.PARTLY, 0.3f, 0f, 0f, 0f)

    /** The look of WMO [code]; a code it doesn't know reads as a few clouds. */
    fun look(code: Int): WeatherLook = when (code) {
        0 -> WeatherLook(WeatherLook.CLEAR, 0f, 0f, 0f, 0f)
        1 -> WeatherLook(WeatherLook.CLEAR, 0.18f, 0f, 0f, 0f)
        2 -> WeatherLook(WeatherLook.PARTLY, 0.45f, 0.05f, 0f, 0f)
        3 -> WeatherLook(WeatherLook.OVERCAST, 0.92f, 0.3f, 0f, 0f)
        45, 48 -> WeatherLook(WeatherLook.FOG, 0.5f, 0.1f, 0f, 0f, fog = 0.9f)
        51 -> WeatherLook(WeatherLook.RAIN, 0.78f, 0.3f, 0.22f, 0f, drizzle = true)
        53 -> WeatherLook(WeatherLook.RAIN, 0.82f, 0.35f, 0.34f, 0f, drizzle = true)
        55 -> WeatherLook(WeatherLook.RAIN, 0.86f, 0.4f, 0.46f, 0f, drizzle = true)
        56, 57 -> WeatherLook(WeatherLook.RAIN, 0.85f, 0.35f, 0.3f, 0.14f, drizzle = true)
        61 -> WeatherLook(WeatherLook.RAIN, 0.85f, 0.42f, 0.42f, 0f)
        63 -> WeatherLook(WeatherLook.RAIN, 0.9f, 0.5f, 0.64f, 0f)
        65 -> WeatherLook(WeatherLook.RAIN, 0.95f, 0.62f, 0.92f, 0f)
        66, 67 -> WeatherLook(WeatherLook.RAIN, 0.9f, 0.48f, if (code == 66) 0.45f else 0.8f, 0.16f)
        71 -> WeatherLook(WeatherLook.SNOW, 0.82f, 0.18f, 0f, 0.36f)
        73 -> WeatherLook(WeatherLook.SNOW, 0.88f, 0.22f, 0f, 0.62f)
        75 -> WeatherLook(WeatherLook.SNOW, 0.95f, 0.28f, 0f, 0.92f)
        77 -> WeatherLook(WeatherLook.SNOW, 0.85f, 0.2f, 0f, 0.42f)
        80 -> WeatherLook(WeatherLook.RAIN, 0.62f, 0.38f, 0.42f, 0f, broken = true)
        81 -> WeatherLook(WeatherLook.RAIN, 0.72f, 0.48f, 0.66f, 0f, broken = true)
        82 -> WeatherLook(WeatherLook.STORM, 0.9f, 0.68f, 0.96f, 0f)
        85 -> WeatherLook(WeatherLook.SNOW, 0.66f, 0.2f, 0f, 0.46f, broken = true)
        86 -> WeatherLook(WeatherLook.SNOW, 0.9f, 0.3f, 0f, 0.84f)
        95 -> WeatherLook(WeatherLook.STORM, 0.96f, 0.82f, 0.72f, 0f, lightning = true)
        96, 99 -> WeatherLook(WeatherLook.STORM, 0.96f, 0.86f, 0.62f, 0f, hail = true, lightning = true)
        else -> UNKNOWN
    }

    /** The condition's name for WMO [code], by day or night; 0 for an unknown code. */
    fun label(code: Int, day: Boolean): Int = when (code) {
        0 -> if (day) R.string.glass_card_wx_sunny else R.string.glass_card_wx_clear
        1 -> if (day) R.string.glass_card_wx_mostly_sunny else R.string.glass_card_wx_mostly_clear
        2 -> R.string.glass_card_wx_partly_cloudy
        3 -> R.string.glass_card_wx_cloudy
        45 -> R.string.glass_card_wx_fog
        48 -> R.string.glass_card_wx_freezing_fog
        51 -> R.string.glass_card_wx_light_drizzle
        53, 55 -> R.string.glass_card_wx_drizzle
        56, 57 -> R.string.glass_card_wx_freezing_drizzle
        61 -> R.string.glass_card_wx_light_rain
        63 -> R.string.glass_card_wx_rain
        65 -> R.string.glass_card_wx_heavy_rain
        66, 67 -> R.string.glass_card_wx_freezing_rain
        71 -> R.string.glass_card_wx_light_snow
        73 -> R.string.glass_card_wx_snow
        75 -> R.string.glass_card_wx_heavy_snow
        77 -> R.string.glass_card_wx_snow_grains
        80 -> R.string.glass_card_wx_light_showers
        81 -> R.string.glass_card_wx_showers
        82 -> R.string.glass_card_wx_heavy_showers
        85, 86 -> R.string.glass_card_wx_snow_showers
        95 -> R.string.glass_card_wx_thunder
        96, 99 -> R.string.glass_card_wx_thunder_hail
        else -> 0
    }

    /** The small icon for WMO [code] ([WeatherGlyph] kinds). */
    fun glyph(code: Int, day: Boolean): Int = when (code) {
        0 -> if (day) WeatherGlyph.SUN else WeatherGlyph.MOON
        1, 2 -> if (day) WeatherGlyph.SUN_CLOUD else WeatherGlyph.MOON_CLOUD
        3 -> WeatherGlyph.CLOUD
        45, 48 -> WeatherGlyph.FOG
        51, 53, 55 -> WeatherGlyph.DRIZZLE
        56, 57, 66, 67 -> WeatherGlyph.SLEET
        61, 63, 65 -> WeatherGlyph.RAIN
        80, 81, 82 -> if (code == 82) WeatherGlyph.RAIN else if (day) WeatherGlyph.SUN_RAIN else WeatherGlyph.MOON_RAIN
        71, 73, 75, 77, 85, 86 -> WeatherGlyph.SNOW
        95 -> WeatherGlyph.STORM
        96, 99 -> WeatherGlyph.HAIL
        else -> WeatherGlyph.CLOUD
    }
}

/**
 * The weather card's figures in OverDrive's units (the data stays metric) and the scales it names: temperatures in
 * the car's °C or °F, wind in km/h or mph as OverDrive's distances, compass points, UV and AQI bands, the sun's and
 * the moon's places in the sky. Pure.
 */
object WeatherMath {
    private const val KM_PER_MI = 1.609344f

    /** Whole degrees as shown from °C ([fahrenheit]: the car's own unit); [NONE] for NaN. */
    fun degrees(c: Float, fahrenheit: Boolean): Int =
        if (c.isNaN()) NONE else (if (fahrenheit) c * 9f / 5f + 32f else c).roundToInt()

    /** Whole km/h, or mph when OverDrive shows miles; [NONE] for NaN. */
    fun wind(kmh: Float, miles: Boolean): Int = if (kmh.isNaN()) NONE else (if (miles) kmh / KM_PER_MI else kmh).roundToInt()

    fun windUnit(miles: Boolean): String = if (miles) "mph" else "km/h"

    /** The compass point (0 N, 1 NE … 7 NW) the wind blows from, [deg] 0..359; -1 unknown. */
    fun compass(deg: Int): Int = if (deg == NONE || deg < 0) -1 else (((deg % 360) + 22.5f) / 45f).toInt() % 8

    /** UV band: 0 low (<3), 1 moderate, 2 high (6–8), 3 very high (8–11), 4 extreme; -1 unknown. */
    fun uvBand(uv: Float): Int = when {
        uv.isNaN() || uv < 0f -> -1
        uv < 2.5f -> 0
        uv < 5.5f -> 1
        uv < 7.5f -> 2
        uv < 10.5f -> 3
        else -> 4
    }

    /** The US AQI band: 0 good (≤50), 1 moderate, 2 unhealthy for sensitive groups, 3 unhealthy, 4 very unhealthy, 5 hazardous. */
    fun aqiBand(aqi: Int): Int = when {
        aqi == NONE || aqi < 0 -> -1
        aqi <= 50 -> 0
        aqi <= 100 -> 1
        aqi <= 150 -> 2
        aqi <= 200 -> 3
        aqi <= 300 -> 4
        else -> 5
    }

    /** The moon's age as a fraction of its cycle at [ms]: 0 new, 0.5 full. */
    fun moonPhase(ms: Long): Float {
        // a new moon on 2000-01-06 18:14 UTC; the synodic month
        val days = (ms - 947_182_440_000L) / 86_400_000.0
        val cycle = days / 29.530588853
        return (cycle - floor(cycle)).toFloat()
    }

    /** How far the sun is through its day at [now] (0 rise, 1 set; outside when it is down), or NaN without times. */
    fun sunProgress(now: Long, rise: Long, set: Long): Float =
        if (rise <= 0L || set <= rise) Float.NaN else ((now - rise).toDouble() / (set - rise)).toFloat()

    /**
     * Daylight at [now]: 1 in the day, 0 at night, blended across the twilight around sunrise and sunset ([rise],
     * [set] of the day holding now). [isDay] decides when there are no times (polar day or night, or none sent).
     */
    fun daylight(now: Long, rise: Long, set: Long, isDay: Int): Float {
        if (rise <= 0L || set <= rise) return if (isDay == YES) 1f else if (isDay == NO) 0f else 0.85f
        val dawn = smooth((now - (rise - TWILIGHT_MS)).toFloat() / (2 * TWILIGHT_MS))
        val dusk = 1f - smooth((now - (set - TWILIGHT_MS)).toFloat() / (2 * TWILIGHT_MS))
        return minOf(dawn, dusk).coerceIn(0f, 1f)
    }

    /** 1 at sunrise or sunset, fading out [TWILIGHT_MS] either side; 0 without times. */
    fun twilight(now: Long, rise: Long, set: Long): Float {
        if (rise <= 0L || set <= rise) return 0f
        val d = minOf(abs(now - rise), abs(now - set)).toFloat()
        return (1f - d / TWILIGHT_MS).coerceIn(0f, 1f)
    }

    /** The sun's height on its arc for a [progress] through the day: 0 on the horizon, 1 at noon. */
    fun arcHeight(progress: Float): Float = if (progress.isNaN()) 0f else sin(PI * progress.coerceIn(0f, 1f)).toFloat()

    /** Hermite 0..1. */
    fun smooth(x: Float): Float {
        val t = x.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Twilight's half-width: the sky warms this long before sunrise and cools this long after sunset. */
    const val TWILIGHT_MS = 45 * 60_000L
}
