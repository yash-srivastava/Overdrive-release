package com.overdrive.glasskit.car

import com.overdrive.glasskit.car.CarControls.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The car control catalog: stable ids, states the catalog has, and holds on every risky direction. */
class CarControlsTest {
    private val shipped = listOf(
        "locks", "lock", "unlock", "windows_close", "windows_vent", "windows_open", "sunroof", "sunshade", "boot",
        "mirrors", "child_lock", "flash", "find_car", "hazard", "drl", "headlights", "ambient_light", "climate",
        "temperature", "fan", "climate_auto", "sync", "recirculation", "defrost_front", "defrost_rear",
        "steering_heat", "air_purifier", "max_cooling", "fan_only", "seat_heat_driver", "seat_heat_passenger",
        "seat_vent_driver", "seat_vent_passenger", "drive_mode", "powertrain_mode", "regen_level", "steering_feel",
        "start_charging", "charge_limit", "smart_charging", "phone_charger", "sentry"
    )

    @Test
    fun shippedIdsStay() {
        for (id in shipped) assertNotNull("control $id was dropped or renamed", CarControls.of(id))
        val ids = CarControls.ALL.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        for (id in ids) assertTrue(id, CarControls.validId(id))
    }

    @Test
    fun statesAreCatalogReadingsOfTheRightType() {
        for (c in CarControls.ALL) {
            val key = c.state ?: continue
            val s = CarSignals.of(key)
            assertNotNull("${c.id} state $key", s)
            when (c.kind) {
                Kind.TOGGLE, Kind.TAP -> assertEquals(c.id, CarSignals.Type.BOOL, s!!.type)
                Kind.CYCLE -> {
                    assertEquals(c.id, CarSignals.Type.ENUM, s!!.type)
                    // every choice is a word the reading can say
                    for (o in c.options) assertNotNull("${c.id} ${o.value}", s.option(o.value))
                }
                Kind.STEP -> assertEquals(c.id, CarSignals.Type.NUMBER, s!!.type)
            }
        }
    }

    @Test
    fun cyclesAndStepsAreWellFormed() {
        for (c in CarControls.ALL) when (c.kind) {
            Kind.CYCLE -> assertTrue(c.id, c.options.size >= 2)
            Kind.STEP -> {
                assertTrue(c.id, c.max > c.min)
                assertTrue(c.id, c.step > 0)
                if (!c.relative) assertEquals(c.id, 0, (c.max - c.min) % c.step)
            }
            else -> assertTrue(c.id, c.options.isEmpty())
        }
    }

    @Test
    fun riskyDirectionsNeedAHold() {
        // unlocking, opening or venting the windows, the boot, the sunroof and sunshade, the mirrors, the horn
        assertTrue(CarControls.of("unlock")!!.needsHold(1))
        assertTrue(CarControls.of("locks")!!.needsHold(0))
        assertFalse(CarControls.of("locks")!!.needsHold(1))
        assertFalse(CarControls.of("lock")!!.needsHold(1))
        assertTrue(CarControls.of("windows_open")!!.needsHold(1))
        assertTrue(CarControls.of("windows_vent")!!.needsHold(1))
        assertFalse(CarControls.of("windows_close")!!.needsHold(1))
        for (id in listOf("boot", "sunroof", "sunshade", "mirrors")) {
            assertTrue(id, CarControls.of(id)!!.needsHold(1))
            assertTrue(id, CarControls.of(id)!!.needsHold(0))
        }
        assertTrue(CarControls.of("find_car")!!.needsHold(1))
        // safety controls are never locked by a mode, and never need a hold
        for (id in listOf("hazard", "defrost_front", "defrost_rear")) {
            assertEquals(id, CarControls.Lock.NEVER, CarControls.of(id)!!.lock)
            assertFalse(id, CarControls.of(id)!!.needsHold(1))
        }
    }

    @Test
    fun theCarsOwnMovingPartsWaitForPark() {
        for (id in listOf("locks", "lock", "unlock", "boot", "mirrors", "flash", "find_car")) {
            assertTrue(id, CarControls.of(id)!!.parkedOnly)
        }
        assertFalse(CarControls.of("climate")!!.parkedOnly)
        assertFalse(CarControls.of("hazard")!!.parkedOnly)
    }
}
