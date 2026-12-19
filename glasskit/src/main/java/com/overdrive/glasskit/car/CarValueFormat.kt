package com.overdrive.glasskit.car

import com.overdrive.app.overlay.glass.GlassUnits
import com.overdrive.glasskit.car.CarSignals.Signal
import com.overdrive.glasskit.car.CarSignals.Type
import com.overdrive.glasskit.car.CarSignals.Unit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * A Car value tile's reading as shown: in the units the car shows (km or miles, °C or °F, the home's tyre unit), with
 * the owner's decimals or the reading's own, its unit's short name, where it sits in its range (a gauge's or a bar's
 * fill) and, for yes/no, enum and text readings, the word. Pure: no Android type, so it is tested on the JVM; words come
 * through [Words].
 */
object CarValueFormat {
    /** The words a reading shows: string resources by id, the host's language. */
    fun interface Words {
        fun get(res: Int): String
    }

    /** The display units: OverDrive's km or miles, the car's °C or °F, the home's tyre unit ("bar", "kpa", "psi"). */
    data class Units(val miles: Boolean = false, val fahrenheit: Boolean = false, val tyre: String = "bar",
                     /** A cost's currency, as the readings carry it ("€"), or empty. */
                     val currency: String = "")

    /**
     * One reading as shown. [known] false: the dash, its unit kept so the tile keeps its shape. [fraction] is where it
     * sits between [min] and [max] (0..1, NaN when it has no range or isn't known); [on] a yes/no reading's yes.
     */
    data class Shown(
        val text: String,
        val unit: String,
        val known: Boolean,
        val fraction: Float,
        val min: Double,
        val max: Double,
        val on: Boolean?,
        /** The unit goes before the figure (a currency symbol). */
        val unitFirst: Boolean = false,
        /** Past the tile's own warning bounds (shown in the warning colour). */
        val warn: Boolean = false,
    )

    const val DASH = "—"

    /**
     * [value] of [s] as shown: a Double in the catalog's unit, a Boolean, an option's word (or its number) or text; null
     * is unknown. [decimals] is the owner's (0..3), or -1 for the reading's own.
     */
    fun format(s: Signal, value: Any?, units: Units, words: Words, decimals: Int = -1, separator: Char = '.',
               range: Bounds = Bounds.NONE): Shown {
        return when (s.type) {
            Type.NUMBER -> number(s, value, units, decimals, separator, range)
            Type.BOOL -> {
                val b = value as? Boolean
                Shown(if (b == null) DASH else words.get(if (b) s.yesRes else s.noRes), "", b != null, Float.NaN, 0.0, 1.0, b)
            }
            Type.ENUM -> {
                val o = s.option(value)
                Shown(if (o == null) DASH else words.get(o.labelRes), "", o != null, Float.NaN, s.min, s.max, null)
            }
            Type.TEXT -> {
                val t = (value as? CharSequence)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                Shown(t ?: DASH, "", t != null, Float.NaN, 0.0, 0.0, null)
            }
        }
    }

    /**
     * A tile's own bounds, in the reading's catalog unit (NaN: none): a gauge or bar's range ([min], [max]; the
     * catalog's otherwise) and where it turns to the warning colour (below [warnBelow], above [warnAbove]).
     */
    class Bounds(val min: Double = Double.NaN, val max: Double = Double.NaN,
                 val warnBelow: Double = Double.NaN, val warnAbove: Double = Double.NaN) {
        /** Whether [v] (catalog unit) is past a warning bound. */
        fun warns(v: Double): Boolean = (!warnBelow.isNaN() && v < warnBelow) || (!warnAbove.isNaN() && v > warnAbove)

        companion object {
            @JvmField val NONE = Bounds()
        }
    }

    private fun number(s: Signal, value: Any?, units: Units, decimals: Int, separator: Char, range: Bounds): Shown {
        val raw = (value as? Number)?.toDouble()?.takeIf { !it.isNaN() && !it.isInfinite() }
        if (s.key == SETPOINT && raw != null) return setpoint(s, raw, units, range)
        val (unit, conv) = display(s.unit, units)
        // a tile's own range, when it makes one (its low under its high)
        val own = !range.min.isNaN() && !range.max.isNaN() && range.max > range.min
        val min = conv(if (own) range.min else s.min)
        val max = conv(if (own) range.max else s.max)
        val lo = minOf(min, max)
        val hi = maxOf(min, max)
        val digits = if (decimals in 0..3) decimals else autoDecimals(s, unit)
        val first = s.unit == Unit.CURRENCY
        if (raw == null) return Shown(DASH, unit, false, Float.NaN, lo, hi, null, first)
        val v = conv(raw)
        val text = fixed(v, digits, separator)
        val fraction = if (hi > lo) ((v - lo) / (hi - lo)).coerceIn(0.0, 1.0).toFloat() else Float.NaN
        return Shown(text, unit, true, fraction, lo, hi, null, first, range.warns(raw))
    }

    /**
     * climate-parity: the climate's set temperature ([SETPOINT]) as the car's own dial shows it ([ClimateDial]): its
     * whole figure in the car's unit, or LO or HI at its ends, with no unit after LO and HI; a gauge's fill runs LO..HI.
     * The owner's decimals don't apply: the dial has none.
     */
    private fun setpoint(s: Signal, c: Double, units: Units, range: Bounds): Shown {
        val f = units.fahrenheit
        val shown = c.toFloat()
        val n = ClimateDial.notch(shown, f)
        val unit = if (f) "°F" else "°C"
        val text = ClimateDial.label(shown, f)
        val lo = ClimateDial.lo(f).toDouble()
        val hi = ClimateDial.hi(f).toDouble()
        return Shown(text, if (ClimateDial.numeric(shown, f)) unit else "", true,
            ((n - lo) / (hi - lo)).coerceIn(0.0, 1.0).toFloat(), lo, hi, null, false, range.warns(c))
    }

    /** climate-parity: the climate's set temperature's key ([CarSignals]). */
    const val SETPOINT = "ac_setpoint"

    /**
     * The units a tile of [s] may show instead of the car's ([Units] it follows by default), as their config words; the
     * first is metric. Empty for a reading with one unit.
     */
    fun unitChoices(s: Signal): List<String> = when (s.unit) {
        Unit.KM -> listOf("km", "mi")
        Unit.KMH -> listOf("kmh", "mph")
        Unit.WH_KM -> listOf("wh_km", "wh_mi")
        Unit.M -> listOf("m", "ft")
        Unit.CELSIUS -> listOf("c", "f")
        Unit.BAR, Unit.KPA -> listOf("bar", "kpa", "psi")
        else -> emptyList()
    }

    /** A unit word as the tile writes it ("mph", "°F", "kPa"). */
    fun unitSymbol(word: String): String = when (word) {
        "kmh" -> "km/h"; "wh_km" -> "Wh/km"; "wh_mi" -> "Wh/mi"; "c" -> "°C"; "f" -> "°F"; "kpa" -> "kPa"
        else -> word
    }

    /** [base] with a tile's own [unit] (one of [unitChoices]) in place of the car's; [base] for null or another word. */
    fun unitsFor(s: Signal, base: Units, unit: String?): Units {
        if (unit == null || unit !in unitChoices(s)) return base
        return when (unit) {
            "km", "kmh", "wh_km", "m" -> base.copy(miles = false)
            "mi", "mph", "wh_mi", "ft" -> base.copy(miles = true)
            "c" -> base.copy(fahrenheit = false)
            "f" -> base.copy(fahrenheit = true)
            else -> base.copy(tyre = unit)
        }
    }

    /** [shown] (in [s]'s display unit under [units]) back in its catalog unit: a tile's typed bounds are kept in that. */
    fun toCatalog(s: Signal, units: Units, shown: Double): Double {
        val f = display(s.unit, units).second
        val a = f(0.0)
        val b = f(1.0) - a
        return if (b == 0.0) shown else (shown - a) / b
    }

    /** [v] (catalog unit) in [s]'s display unit under [units]. */
    fun toShown(s: Signal, units: Units, v: Double): Double = display(s.unit, units).second(v)

    /** The unit as shown for [u] and the conversion into it. */
    fun display(u: Unit, units: Units): Pair<String, (Double) -> Double> = when (u) {
        Unit.KM -> GlassUnits.distUnit(units.miles) to { v: Double -> GlassUnits.dist(v.toFloat(), units.miles).toDouble() }
        Unit.KMH -> GlassUnits.speedUnit(units.miles) to { v: Double -> GlassUnits.speed(v.toFloat(), units.miles).toDouble() }
        Unit.CELSIUS -> (if (units.fahrenheit) "°F" else "°C") to { v: Double -> if (units.fahrenheit) v * 9.0 / 5.0 + 32.0 else v }
        Unit.WH_KM -> (if (units.miles) "Wh/mi" else "Wh/km") to { v: Double -> if (units.miles) v * KM_PER_MI else v }
        Unit.M -> GlassUnits.heightUnit(units.miles) to { v: Double -> GlassUnits.height(v.toFloat(), units.miles).toDouble() }
        Unit.BAR -> tyre(units.tyre) to { v: Double -> fromBar(v, units.tyre) }
        Unit.KPA -> tyre(units.tyre) to { v: Double -> fromBar(v / 100.0, units.tyre) }
        Unit.CURRENCY -> units.currency to { v: Double -> v }
        Unit.NONE -> "" to { v: Double -> v }
        else -> u.wire to { v: Double -> v }
    }

    private fun tyre(unit: String) = when (unit.lowercase(Locale.ROOT)) { "kpa" -> "kPa"; "psi" -> "psi"; else -> "bar" }

    private fun fromBar(bar: Double, unit: String) = when (unit.lowercase(Locale.ROOT)) {
        "kpa" -> bar * 100.0
        "psi" -> bar * 14.5037738
        else -> bar
    }

    /** The decimals a reading shows by itself: its step's, after the unit change (°F, mph and kPa read whole). */
    fun autoDecimals(s: Signal, unit: String): Int {
        when (unit) {
            "°F", "mph", "kPa", "ft", "yd", "Wh/mi" -> return 0
            "psi" -> return 1
            "bar" -> return 2
        }
        if (s.unit == Unit.CURRENCY) return 2
        val step = abs(s.step)
        return when {
            step <= 0.0 || step >= 1.0 -> 0
            step >= 0.1 -> 1
            else -> 2
        }
    }

    /** [v] with [digits] decimals, ASCII digits and [separator], no "-0". */
    fun fixed(v: Double, digits: Int, separator: Char = '.'): String {
        val scale = 10.0.pow(digits)
        val rounded = (v * scale).roundToLong() / scale
        val r = if (rounded == 0.0) 0.0 else rounded
        val s = String.format(Locale.US, "%.${digits}f", r)
        return if (separator == '.') s else s.replace('.', separator)
    }

    /** The styles [s] can be drawn in, its default first. */
    fun styles(s: Signal): List<String> = when (s.type) {
        Type.NUMBER -> listOf(STYLE_NUMBER, STYLE_GAUGE, STYLE_BAR, STYLE_TEXT)
        Type.BOOL -> listOf(STYLE_ONOFF, STYLE_NUMBER, STYLE_TEXT)
        Type.ENUM -> listOf(STYLE_NUMBER, STYLE_TEXT)
        Type.TEXT -> listOf(STYLE_TEXT, STYLE_NUMBER)
    }

    /** The style a tile of [s] draws in: the owner's [picked] when [s] allows it, else its default. */
    fun styleOf(s: Signal, picked: String?): String {
        val all = styles(s)
        return if (picked != null && picked in all) picked else all[0]
    }

    const val STYLE_NUMBER = "number"
    const val STYLE_GAUGE = "gauge"
    const val STYLE_BAR = "bar"
    const val STYLE_ONOFF = "onoff"
    const val STYLE_TEXT = "text"

    private const val KM_PER_MI = 1.609344
}
