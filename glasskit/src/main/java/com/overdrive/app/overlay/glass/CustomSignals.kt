package com.overdrive.app.overlay.glass

import org.json.JSONArray
import org.json.JSONObject

/**
 * The car data a user widget can read: only what the overlay already receives (the launcher summary,
 * RoadSense's state and the live poll). The catalog is the builder's list; a host maps each reading to
 * these keys (numbers as Doubles, unknowns null) and hands them over through [com.overdrive.glasskit.GlassDataSource].
 * Pure data: it also runs in the daemon.
 */
object CustomSignals {
    private class Sig(
        val key: String, val group: String, val label: String, val unit: String, val type: String,
        val min: Double, val max: Double, val step: Double, val def: Any?, val live: Boolean, val options: List<Pair<Int, String>>?,
    )

    /** The builder's own words for a catalog reading: its group, its English label, its preview value, whether it is live. */
    private class Builder(val group: String, val label: String, val def: Any?, val live: Boolean = false,
                          val options: List<Pair<Int, String>>? = null)

    private const val BATTERY = "Battery"
    private const val CHARGING = "Charging"
    private const val DRIVING = "Driving"
    private const val TRIP = "Trip"
    private const val TYRES = "Tyres"
    private const val ROAD = "RoadSense"
    private const val BODY = "Body"

    // What only the builder needs to know of each of its readings; the key, unit, type and range are the catalog's
    // (com.overdrive.glasskit.car.CarSignals), so the two never drift apart.
    private val BUILDER: Map<String, Builder> = mapOf(
        "soc" to Builder(BATTERY, "Battery level", 72.0),
        "ev_range_km" to Builder(BATTERY, "Range (car's figure)", 318.0),
        "calibrated_range_km" to Builder(BATTERY, "Calibrated range", 305.0),
        "fuel_pct" to Builder(BATTERY, "Fuel level (plug-in hybrid)", null),
        "is_phev" to Builder(BATTERY, "Plug-in hybrid", false),
        "is_charging" to Builder(CHARGING, "Charging", false),
        "charge_power" to Builder(CHARGING, "Charging power", null),
        "charge_limit" to Builder(CHARGING, "Charge limit", 80.0),
        "charging_eta_minutes" to Builder(CHARGING, "Charging time left", null),
        "is_dcfc" to Builder(CHARGING, "DC fast charging", null),
        "charge_added_kwh" to Builder(CHARGING, "Energy added this session", null),
        "charge_cost" to Builder(CHARGING, "Cost of this charging session", null),
        "driving" to Builder(DRIVING, "Driving", false),
        "reversing" to Builder(DRIVING, "Reversing", false),
        "speed" to Builder(DRIVING, "Speed", 0.0, live = true),
        "power" to Builder(DRIVING, "Power (negative is regen)", 0.0, live = true),
        "accel_pct" to Builder(DRIVING, "Accelerator pedal", 0.0, live = true),
        "brake_pct" to Builder(DRIVING, "Brake pedal", 0.0, live = true),
        "motor_front_rpm" to Builder(DRIVING, "Front motor speed", 0.0, live = true),
        "motor_rear_rpm" to Builder(DRIVING, "Rear motor speed", 0.0, live = true),
        "trip_km" to Builder(TRIP, "Trip distance", 23.4),
        "trip_minutes" to Builder(TRIP, "Trip time", 31.0),
        "trip_wh_per_km" to Builder(TRIP, "Trip consumption", 152.0),
        "trip_kwh" to Builder(TRIP, "Trip energy", 3.6),
        "trip_top_kmh" to Builder(TRIP, "Trip top speed", 96.0),
        "trip_cost" to Builder(TRIP, "Trip cost", 1.85),
        "tyre_fl" to Builder(TYRES, "Front-left tyre", 2.48),
        "tyre_fr" to Builder(TYRES, "Front-right tyre", 2.5),
        "tyre_rl" to Builder(TYRES, "Rear-left tyre", 2.46),
        "tyre_rr" to Builder(TYRES, "Rear-right tyre", 2.5),
        "tyre_low_bar" to Builder(TYRES, "Low tyre warning", 2.34),
        "tyre_high_bar" to Builder(TYRES, "High tyre warning", 3.1),
        "hazard_ahead" to Builder(ROAD, "Hazard ahead", false),
        "hazard_type" to Builder(ROAD, "Hazard type", 0.0,
            options = listOf(0 to "Speed breaker", 1 to "Pothole", 2 to "Road hazard", 3 to "Rough road")),
        "hazard_m" to Builder(ROAD, "Distance to hazard", 320.0),
        "hazard_sev" to Builder(ROAD, "Hazard severity", 2.0),
        "hazard_count" to Builder(ROAD, "Hazards in a row", 1.0),
        "altitude_m" to Builder(ROAD, "Altitude", 214.0),
        "grade_pct" to Builder(ROAD, "Road grade", 0.0),
        "locked" to Builder(BODY, "Locked", true),
    )

    private val SIGNALS: List<Sig> = com.overdrive.glasskit.car.CarSignals.BUILDER_KEYS.map { key ->
        val s = com.overdrive.glasskit.car.CarSignals.of(key) ?: error("builder key $key is not in the catalog")
        val b = BUILDER[key] ?: error("builder key $key has no builder words")
        Sig(key, b.group, b.label, s.unit.wire, s.type.name.lowercase(java.util.Locale.ROOT), s.min, s.max, s.step,
            b.def, b.live, b.options)
    }

    /** Signals only the live poll carries: a widget reading one needs that poll running while it shows. */
    val LIVE_KEYS: Set<String> = SIGNALS.filter { it.live }.mapTo(LinkedHashSet()) { it.key }

    /** The builder's signal list; built on each call, so nothing is held until asked for. */
    fun catalogJson(): JSONArray {
        val out = JSONArray()
        for (s in SIGNALS) {
            val o = JSONObject()
                .put("key", s.key).put("group", s.group).put("unit", s.unit).put("type", s.type)
                .put("min", s.min).put("max", s.max).put("step", s.step).put("live", s.live)
                .put("labelKey", "widgetBuilder.sig.${s.key}").put("label", s.label)
                .put("def", s.def ?: JSONObject.NULL)
            s.options?.let { opts ->
                val a = JSONArray()
                for ((v, l) in opts) a.put(JSONArray().put(v).put(l))
                o.put("options", a)
            }
            out.put(o)
        }
        return out
    }
}
