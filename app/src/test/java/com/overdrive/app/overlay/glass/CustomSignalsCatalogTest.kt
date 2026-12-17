package com.overdrive.app.overlay.glass

import com.overdrive.glasskit.car.CarSignals
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * The Widget Builder's list is made from the car value catalog now: its JSON must be what the builder always had (keys,
 * groups, labels, units, ranges, previews, live flags and options, in the same order), or saved widgets would break.
 */
class CustomSignalsCatalogTest {
    private class Sig(val key: String, val group: String, val label: String, val unit: String, val type: String,
                      val min: Double, val max: Double, val step: Double, val def: Any?, val live: Boolean,
                      val options: List<Pair<Int, String>>?)

    private fun num(key: String, group: String, label: String, unit: String, min: Double, max: Double, step: Double, def: Double?, live: Boolean = false) =
        Sig(key, group, label, unit, "number", min, max, step, def, live, null)

    private fun bool(key: String, group: String, label: String, def: Boolean?) = Sig(key, group, label, "", "bool", 0.0, 1.0, 1.0, def, false, null)

    private fun choice(key: String, group: String, label: String, def: Int, vararg options: Pair<Int, String>) =
        Sig(key, group, label, "", "enum", options.minOf { it.first }.toDouble(), options.maxOf { it.first }.toDouble(), 1.0, def.toDouble(), false, options.toList())

    // the list as it stood before the catalog (2026-12-16), verbatim
    private val legacy = listOf(
        num("soc", "Battery", "Battery level", "%", 0.0, 100.0, 1.0, 72.0),
        num("ev_range_km", "Battery", "Range (car's figure)", "km", 0.0, 1000.0, 1.0, 318.0),
        num("calibrated_range_km", "Battery", "Calibrated range", "km", 0.0, 1500.0, 1.0, 305.0),
        num("fuel_pct", "Battery", "Fuel level (plug-in hybrid)", "%", 0.0, 100.0, 1.0, null),
        bool("is_phev", "Battery", "Plug-in hybrid", false),
        bool("is_charging", "Charging", "Charging", false),
        num("charge_power", "Charging", "Charging power", "kW", 0.0, 350.0, 0.1, null),
        num("charge_limit", "Charging", "Charge limit", "%", 0.0, 100.0, 1.0, 80.0),
        num("charging_eta_minutes", "Charging", "Charging time left", "min", 0.0, 1440.0, 1.0, null),
        bool("is_dcfc", "Charging", "DC fast charging", null),
        num("charge_added_kwh", "Charging", "Energy added this session", "kWh", 0.0, 200.0, 0.1, null),
        num("charge_cost", "Charging", "Cost of this charging session", "currency", 0.0, 1000.0, 0.01, null),
        bool("driving", "Driving", "Driving", false),
        bool("reversing", "Driving", "Reversing", false),
        num("speed", "Driving", "Speed", "km/h", 0.0, 250.0, 1.0, 0.0, live = true),
        num("power", "Driving", "Power (negative is regen)", "kW", -150.0, 300.0, 0.1, 0.0, live = true),
        num("accel_pct", "Driving", "Accelerator pedal", "%", 0.0, 100.0, 1.0, 0.0, live = true),
        num("brake_pct", "Driving", "Brake pedal", "%", 0.0, 100.0, 1.0, 0.0, live = true),
        num("motor_front_rpm", "Driving", "Front motor speed", "rpm", -16000.0, 16000.0, 10.0, 0.0, live = true),
        num("motor_rear_rpm", "Driving", "Rear motor speed", "rpm", -16000.0, 16000.0, 10.0, 0.0, live = true),
        num("trip_km", "Trip", "Trip distance", "km", 0.0, 1000.0, 0.1, 23.4),
        num("trip_minutes", "Trip", "Trip time", "min", 0.0, 1440.0, 1.0, 31.0),
        num("trip_wh_per_km", "Trip", "Trip consumption", "Wh/km", 0.0, 400.0, 1.0, 152.0),
        num("trip_kwh", "Trip", "Trip energy", "kWh", 0.0, 150.0, 0.1, 3.6),
        num("trip_top_kmh", "Trip", "Trip top speed", "km/h", 0.0, 250.0, 1.0, 96.0),
        num("trip_cost", "Trip", "Trip cost", "currency", 0.0, 1000.0, 0.01, 1.85),
        num("tyre_fl", "Tyres", "Front-left tyre", "bar", 0.0, 4.0, 0.05, 2.48),
        num("tyre_fr", "Tyres", "Front-right tyre", "bar", 0.0, 4.0, 0.05, 2.5),
        num("tyre_rl", "Tyres", "Rear-left tyre", "bar", 0.0, 4.0, 0.05, 2.46),
        num("tyre_rr", "Tyres", "Rear-right tyre", "bar", 0.0, 4.0, 0.05, 2.5),
        num("tyre_low_bar", "Tyres", "Low tyre warning", "bar", 0.0, 4.0, 0.05, 2.34),
        num("tyre_high_bar", "Tyres", "High tyre warning", "bar", 0.0, 4.0, 0.05, 3.1),
        bool("hazard_ahead", "RoadSense", "Hazard ahead", false),
        choice("hazard_type", "RoadSense", "Hazard type", 0, 0 to "Speed breaker", 1 to "Pothole", 2 to "Road hazard", 3 to "Rough road"),
        num("hazard_m", "RoadSense", "Distance to hazard", "m", 0.0, 1000.0, 5.0, 320.0),
        num("hazard_sev", "RoadSense", "Hazard severity", "", 1.0, 3.0, 1.0, 2.0),
        num("hazard_count", "RoadSense", "Hazards in a row", "", 1.0, 4.0, 1.0, 1.0),
        num("altitude_m", "RoadSense", "Altitude", "m", -500.0, 6000.0, 1.0, 214.0),
        num("grade_pct", "RoadSense", "Road grade", "%", -30.0, 30.0, 0.5, 0.0),
        bool("locked", "Body", "Locked", true),
    )

    private fun legacyJson(): JSONArray {
        val out = JSONArray()
        for (s in legacy) {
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

    @Test
    fun theBuildersListIsWhatItAlwaysWas() {
        assertEquals(legacyJson().toString(), CustomSignals.catalogJson().toString())
    }

    @Test
    fun theLiveKeysAreTheSame() {
        assertEquals(legacy.filter { it.live }.map { it.key }.toSet(), CustomSignals.LIVE_KEYS)
    }

    @Test
    fun everyBuilderKeyIsACatalogReadingOfTheSameKind() {
        for (s in legacy) {
            val c = CarSignals.of(s.key)
            assertNotNull(s.key, c)
            assertEquals(s.key, s.unit, c!!.unit.wire)
            assertEquals(s.key, s.type, c.type.name.lowercase())
        }
        assertEquals(legacy.map { it.key }, CarSignals.BUILDER_KEYS)
    }
}
