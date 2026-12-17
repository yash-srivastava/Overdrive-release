package com.overdrive.app.rails.widgets

import com.overdrive.app.automation.condition.EventData
import com.overdrive.glasskit.car.CarSignals
import com.overdrive.rails.widgets.WidgetsContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Car values in core: only the asked keys are read, once each however many tiles ask, only after a publish (or a
 * builder group's once a second), and only what changed is sent; nothing at all once nobody asks.
 */
class CarValuesTest {
    private class FakeSource : CarValues.Source {
        val state = HashMap<EventData, Any?>()
        val builder = HashMap<String, Any?>()
        var version = 0L
        var automationReads = 0
        var builderReads = 0
        var lastBuilderGroups = Triple(false, false, false)
        val shows = ArrayList<Set<EventData>>()

        override fun builder(pedals: Boolean, road: Boolean, terrain: Boolean): Map<String, *> {
            builderReads++
            lastBuilderGroups = Triple(pedals, road, terrain)
            return builder
        }

        override fun automation(address: EventData): Any? {
            automationReads++
            return state[address]
        }

        override fun version(): Long = version
        override fun show(addresses: Set<EventData>) { shows.add(addresses) }
        override fun address(auto: String): EventData? =
            com.overdrive.app.automation.AutomationCondition.resolveSignalAddress(auto)
    }

    private val doorDriver = EventData("doorState", mapOf("area" to "driver"))
    private val gear = EventData("driveMode")

    @Test
    fun nothingIsReadWhileNothingIsAsked() {
        val src = FakeSource()
        val v = CarValues(src)
        assertFalse(v.active())
        assertNull(v.poll(1_000L, null))
        assertEquals(0, src.automationReads + src.builderReads)
        assertTrue(src.shows.isEmpty())
    }

    @Test
    fun theLaunchersOwnReadingsAndUnknownKeysAreNotReadHere() {
        val src = FakeSource()
        val v = CarValues(src)
        // soc and speed come with the launcher's own car feed; "warp_drive" isn't a reading this core knows
        assertFalse(v.setKeys(arrayOf("soc", "speed", "warp_drive")))
        assertEquals(0, v.keys().size)
        assertTrue(src.shows.isEmpty())
    }

    @Test
    fun aKeyAskedByManyTilesIsReadOnce() {
        val src = FakeSource()
        val v = CarValues(src)
        // two launchers' Homes both show the driver's door and the drive mode: the union, each once
        assertTrue(v.setKeys(arrayOf("door_driver", "drive_mode", "door_driver")))
        assertEquals(listOf("door_driver", "drive_mode"), v.keys().toList())
        assertEquals(setOf(doorDriver, gear), src.shows.single())
        src.state[doorDriver] = "open"
        src.state[gear] = "sport"
        src.version = 1
        val first = v.poll(1_000L, null)!!
        assertTrue(v.takeFull())
        assertEquals(mapOf("door_driver" to true, "drive_mode" to "sport"), first)
        assertEquals(2, src.automationReads)
    }

    @Test
    fun theStateIsReadOnlyAfterAPublishAndOnlyChangesAreSent() {
        val src = FakeSource()
        val v = CarValues(src)
        v.setKeys(arrayOf("door_driver", "drive_mode"))
        src.state[doorDriver] = "closed"; src.state[gear] = "eco"; src.version = 1
        v.poll(1_000L, null); v.takeFull()
        val reads = src.automationReads
        // no publish since: nothing read, nothing sent
        assertNull(v.poll(2_000L, null))
        assertEquals(reads, src.automationReads)
        // the door opens: one change goes out, alone
        src.state[doorDriver] = "open"; src.version = 2
        assertEquals(mapOf("door_driver" to true), v.poll(3_000L, null))
        assertFalse(v.takeFull())
        // a publish that changes nothing sends nothing
        src.version = 3
        assertNull(v.poll(4_000L, null))
    }

    @Test
    fun expiringReadingsAreLookedAtAgainEveryHalfMinute() {
        val src = FakeSource()
        val v = CarValues(src)
        v.setKeys(arrayOf("hard_brake"))
        src.state[EventData("hardBrake")] = 57; src.version = 1
        assertEquals(mapOf("hard_brake" to 0.57), v.poll(1_000L, null))
        v.takeFull()
        src.state.remove(EventData("hardBrake"))
        assertNull(v.poll(1_000L + CarValues.RECHECK_MS - 1, null))
        val shown = v.poll(1_000L + CarValues.RECHECK_MS, null)!!
        assertTrue(shown.containsKey("hard_brake"))
        assertNull(shown["hard_brake"])
    }

    @Test
    fun builderReadingsAreReadByGroupOnceASecond() {
        val src = FakeSource()
        val v = CarValues(src)
        v.setKeys(arrayOf("accel_pct", "brake_pct", "altitude_m"))
        assertEquals(WidgetsContract.INTEREST_SIGNALS_PEDALS or WidgetsContract.INTEREST_SIGNALS_TERRAIN, v.builderGroups())
        // no automation reading among them: nothing joins the Home's automation set
        assertTrue(src.shows.isEmpty())
        src.builder["accel_pct"] = 30.0; src.builder["brake_pct"] = 0.0; src.builder["altitude_m"] = 214.0
        v.poll(1_000L, null); v.takeFull()
        assertEquals(1, src.builderReads)
        assertEquals(Triple(true, false, true), src.lastBuilderGroups)
        assertNull(v.poll(1_500L, null))
        assertEquals(1, src.builderReads)
        src.builder["accel_pct"] = 42.0
        assertEquals(mapOf("accel_pct" to 42.0), v.poll(2_000L, null))
        assertEquals(2, src.builderReads)
    }

    @Test
    fun whenNobodyAsksAnyMoreReadingStopsAfterOneEmptySet() {
        val src = FakeSource()
        val v = CarValues(src)
        v.setKeys(arrayOf("door_driver"))
        src.version = 1
        v.poll(1_000L, null); v.takeFull()
        assertTrue(v.setKeys(arrayOf()))
        assertEquals(emptySet<EventData>(), src.shows.last())
        assertEquals(emptyMap<String, Any?>(), v.poll(2_000L, null))
        assertTrue(v.takeFull())
        assertFalse(v.active())
        val reads = src.automationReads
        src.version = 2
        assertNull(v.poll(3_000L, null))
        assertEquals(reads, src.automationReads)
    }

    @Test
    fun aNewKeySetGoesOutWholeWithTheControlsCounter() {
        val src = FakeSource()
        val v = CarValues(src)
        v.setKeys(arrayOf("door_driver"))
        src.state[doorDriver] = "closed"; src.version = 1
        v.poll(1_000L, null); v.takeFull()
        v.setKeys(arrayOf("door_driver", "boot"))
        val all = v.poll(2_000L, null)!!
        assertTrue(v.takeFull())
        assertEquals(setOf("door_driver", "boot"), all.keys)
        v.setControls(5)
        assertEquals(5, v.controls())
        assertEquals(setOf("door_driver", "boot"), v.poll(3_000L, null)!!.keys)
        assertTrue(v.takeFull())
    }

    @Test
    fun theDebugCarStandsInForTheCar() {
        val src = FakeSource()
        val v = CarValues(src)
        v.setKeys(arrayOf("door_driver", "drive_mode"))
        val debug = object : DebugCarHooks {
            override fun active() = true
            override fun sample(out: com.overdrive.rails.VehicleSnapshot, nowUptimeMs: Long) {}
            override fun execute(path: String, body: String) = org.json.JSONObject()
            override fun readback(c: com.overdrive.rails.VehicleCommand, reply: org.json.JSONObject?) = 0
            override fun fill(out: com.overdrive.rails.widgets.WidgetsState, nowWallMs: Long) {}
            override fun act(action: Int, arg: Int, text: String?) {}
            override fun values(keys: Array<String>, out: MutableMap<String, Any>, nowUptimeMs: Long) { out["drive_mode"] = "eco" }
        }
        val got = v.poll(1_000L, debug)!!
        assertEquals("eco", got["drive_mode"])
        assertTrue(got.containsKey("door_driver"))
        assertNull(got["door_driver"])
        assertEquals(0, src.automationReads)
    }

    @Test
    fun readingsTakeTheCatalogsShape() {
        assertEquals(13.5, CarValues.convert(CarSignals.of("aux_12v_v")!!, 135)!! as Double, 1e-9)
        assertEquals(true, CarValues.convert(CarSignals.of("locked")!!, "locked"))
        assertEquals(false, CarValues.convert(CarSignals.of("locked")!!, "unlocked"))
        assertNull(CarValues.convert(CarSignals.of("locked")!!, "maybe"))
        assertEquals("sport", CarValues.convert(CarSignals.of("drive_mode")!!, "sport"))
        assertNull(CarValues.convert(CarSignals.of("drive_mode")!!, "warp"))
        assertEquals(2.0, CarValues.convert(CarSignals.of("hazard_type")!!, 2.0))
        assertEquals("Home", CarValues.convert(CarSignals.of("location_zone")!!, " Home "))
        assertNull(CarValues.convert(CarSignals.of("location_zone")!!, ""))
        assertNull(CarValues.convert(CarSignals.of("soc")!!, Double.NaN))
        assertEquals(21.0, CarValues.convert(CarSignals.of("cabin_temp")!!, "21")!! as Double, 0.0)
    }
}
