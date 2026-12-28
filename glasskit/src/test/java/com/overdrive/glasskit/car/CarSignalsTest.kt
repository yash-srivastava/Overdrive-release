package com.overdrive.glasskit.car

import com.overdrive.glasskit.car.CarSignals.Source
import com.overdrive.glasskit.car.CarSignals.Type
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The car value catalog: its keys are a layout's wire (value:<key>), so they stay; every reading is well formed for
 * what a tile does with it; one key per reading.
 */
class CarSignalsTest {
    /** Every key shipped: a key is never renamed or dropped (a layout, a community design, a widget reads it). */
    private val shipped = listOf(
        "soc", "ev_range_km", "electric_range_km", "calibrated_range_km", "fuel_pct", "is_phev", "battery_soh",
        "battery_temp", "battery_preheat",
        "aux_12v_v", "aux_12v_state", "key_battery", "powertrain_mode", "is_charging", "charge_power",
        "charge_limit", "soc_target", "charging_eta_minutes", "is_dcfc", "charge_added_kwh", "charge_cost",
        "charge_cable", "driving", "reversing", "speed", "power", "accel_pct", "brake_pct", "motor_front_rpm",
        "motor_rear_rpm", "gear", "power_state", "drive_mode", "regen_level", "steering_angle", "hard_brake",
        "hard_accel", "climate_on", "climate_auto", "ac_setpoint", "fan_level", "cabin_temp", "sync",
        "recirculation", "defrost_front", "defrost_rear", "steering_heat", "pm25_inside", "seat_heat_driver",
        "seat_heat_passenger", "seat_vent_driver", "seat_vent_passenger", "seatbelt_driver", "seatbelt_passenger",
        "occupant_driver", "occupant_passenger", "locked", "door_any", "door_driver", "door_passenger",
        "door_rear_left", "door_rear_right", "bonnet", "boot", "fuel_cap", "windows_open", "window_fl_pct",
        "window_fr_pct", "window_rl_pct", "window_rr_pct", "sunroof_pct", "sunshade_pct", "window_fl_open",
        "window_fr_open", "window_rl_open", "window_rr_open", "sunroof_open", "sunshade_open", "mirrors_folded",
        "low_beam", "high_beam", "drl", "hazard_lights", "turn_left", "turn_right", "auto_lights", "ambient_light",
        "auto_wipers", "wipers", "tyre_fl", "tyre_fr", "tyre_rl", "tyre_rr", "tyre_low_bar", "tyre_high_bar",
        "tyre_lowest", "tyre_pressure_warning", "tyre_leak_warning", "blind_spot", "blind_spot_left",
        "blind_spot_right", "rear_cross_left", "rear_cross_right", "door_warning_left", "door_warning_right",
        "radar_nearest", "speed_limit_warning", "child_presence", "hazard_ahead", "hazard_type", "hazard_m",
        "hazard_sev", "hazard_count", "altitude_m", "grade_pct", "slope", "trip_km", "trip_minutes",
        "trip_wh_per_km", "trip_kwh", "trip_top_kmh", "trip_cost", "sentry_armed", "sentry_threat", "sentry_object",
        "unlock_source", "easy_entry", "phone_nearby", "key_nearby", "wifi_connected", "wifi_network",
        "bt_connected", "bt_device", "call_state", "outside_temp", "pm25_outside", "rain_chance", "sun_phase",
        "location_zone"
    )

    @Test
    fun shippedKeysStay() {
        for (k in shipped) assertNotNull("key $k was dropped or renamed", CarSignals.of(k))
    }

    @Test
    fun keysAreUniqueAndWireSafe() {
        val keys = CarSignals.ALL.map { it.key }
        assertEquals(keys.size, keys.toSet().size)
        for (k in keys) assertTrue(k, CarSignals.KEY.matches(k))
        assertFalse(CarSignals.KEY.matches("Value"))
        assertFalse(CarSignals.KEY.matches("a"))
        assertFalse(CarSignals.KEY.matches("door:driver"))
        assertFalse(CarSignals.KEY.matches("x" + "y".repeat(49)))
        assertTrue(CarSignals.KEY.matches("x" + "y".repeat(48)))
    }

    @Test
    fun everyReadingIsWellFormed() {
        for (s in CarSignals.ALL) {
            assertNotEquals(s.key, 0, s.labelRes)
            when (s.type) {
                Type.NUMBER -> {
                    assertTrue(s.key, s.max > s.min)
                    assertTrue(s.key, s.step > 0.0)
                    assertTrue(s.key, s.options.isEmpty())
                }
                Type.BOOL -> {
                    assertNotEquals(s.key, 0, s.yesRes)
                    assertNotEquals(s.key, 0, s.noRes)
                    assertEquals(s.key, CarSignals.Unit.NONE, s.unit)
                    // an automation's yes/no reading names both of its words
                    if (s.auto != null) { assertNotNull(s.key, s.onWord); assertNotNull(s.key, s.offWord) }
                }
                Type.ENUM -> {
                    assertTrue(s.key, s.options.size >= 2)
                    assertEquals(s.key, s.options.size, s.options.map { it.value }.toSet().size)
                    for (o in s.options) assertNotEquals(s.key, 0, o.labelRes)
                    assertEquals(s.key, CarSignals.Unit.NONE, s.unit)
                }
                Type.TEXT -> {
                    assertEquals(s.key, Source.CORE, s.source)
                    assertNotNull(s.key, s.auto)
                }
            }
            // core reads a CORE reading by its automation address, or as a Widget Builder core reading
            if (s.source == Source.CORE && s.auto == null) assertTrue(s.key, s.key in CarSignals.BUILDER_KEYS)
        }
    }

    @Test
    fun oneKeyPerReading() {
        val addresses = CarSignals.ALL.mapNotNull { it.auto }
        assertEquals(addresses.size, addresses.toSet().size)
        for (alias in CarSignals.AUTO_ALIASES.keys) assertFalse(alias, alias in addresses)
        for (target in CarSignals.AUTO_ALIASES.values) assertNotNull(target, CarSignals.of(target))
    }

    @Test
    fun theBuildersKeysAreAllHere() {
        assertEquals(40, CarSignals.BUILDER_KEYS.size)
        for (k in CarSignals.BUILDER_KEYS) assertNotNull(k, CarSignals.of(k))
    }

    @Test
    fun personalReadingsAreTheNamesOnly() {
        assertEquals(setOf("wifi_network", "bt_device", "location_zone"), CarSignals.ALL.filter { it.personal }.map { it.key }.toSet())
    }

    @Test
    fun scalesTurnAutomationNumbersIntoTheCatalogsUnit() {
        assertEquals(0.1, CarSignals.of("aux_12v_v")!!.autoScale, 0.0)
        assertEquals(0.01, CarSignals.of("hard_brake")!!.autoScale, 0.0)
        assertEquals(1.0, CarSignals.of("soc")!!.autoScale, 0.0)
    }

    @Test
    fun optionsMatchWordsAndNumbers() {
        val gear = CarSignals.of("gear")!!
        assertEquals("d", gear.option("d")!!.value)
        assertNull(gear.option("x"))
        assertNull(gear.option(null))
        val hazard = CarSignals.of("hazard_type")!!
        assertEquals("2", hazard.option(2.0)!!.value)
        assertEquals("0", hazard.option(0)!!.value)
        assertNull(hazard.option(2.5))
    }
}
