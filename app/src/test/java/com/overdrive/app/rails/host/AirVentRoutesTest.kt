package com.overdrive.app.rails.host

import com.overdrive.app.byd.AcVentControl
import com.overdrive.rails.VehicleCommand
import com.overdrive.rails.VehicleSnapshot
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * climate-vents: the launcher's Vents through core. A side's mode and a vent's direction go to the climate page's own
 * vent_mode and vent_direction actions and read back from the car; the reader reads the vents only while a climate
 * panel shows them and the car is on (never on DiLink 5, which has no route for them); the snapshot carries the modes,
 * the directions and each vent's reach for the car's own drive side, which the API's clamp takes too.
 */
class AirVentRoutesTest {
    private val u = VehicleSnapshot.UNKNOWN
    private val yes = VehicleSnapshot.YES
    private val no = VehicleSnapshot.NO
    private val none = Int.MIN_VALUE

    private fun mode(seat: Int, mode: Int = VehicleSnapshot.AIR_VENT_FREE) = VehicleCommand.airVentMode(seat, mode)
    private fun aim(vent: Int, h: Int = 0, v: Int = 0) = VehicleCommand.airVentDirection(vent, h, v)

    @Test
    fun aModeGoesToTheClimatePagesVentMode() {
        val r = RailsCommandRunner.route(mode(VehicleSnapshot.SEAT_DRIVER))!!
        assertEquals("/api/vehicle/climate", r.path)
        assertEquals("{\"action\":\"vent_mode\",\"side\":\"driver\",\"mode\":\"free\"}", r.body)
        assertTrue(r.readbackMs > 0L)
        assertEquals("{\"action\":\"vent_mode\",\"side\":\"passenger\",\"mode\":\"off\"}",
            RailsCommandRunner.route(mode(VehicleSnapshot.SEAT_PASSENGER, VehicleSnapshot.AIR_VENT_OFF))!!.body)
        val names = mapOf(VehicleSnapshot.AIR_VENT_SWING to "swing", VehicleSnapshot.AIR_VENT_FOCUS to "focus",
            VehicleSnapshot.AIR_VENT_AVOID to "avoid")
        for ((code, name) in names) {
            assertEquals("{\"action\":\"vent_mode\",\"side\":\"driver\",\"mode\":\"$name\"}",
                RailsCommandRunner.route(mode(0, code))!!.body)
        }
    }

    @Test
    fun aDirectionGoesToTheClimatePagesVentDirection() {
        val r = RailsCommandRunner.route(aim(VehicleSnapshot.AIR_VENT_PASSENGER_LEFT, -8, 5))!!
        assertEquals("/api/vehicle/climate", r.path)
        assertEquals("{\"action\":\"vent_direction\",\"vent\":\"passenger_left\",\"h\":-8,\"v\":5}", r.body)
        assertTrue(r.readbackMs > 0L)
        assertEquals("{\"action\":\"vent_direction\",\"vent\":\"driver_right\",\"h\":40,\"v\":-40}",
            RailsCommandRunner.route(aim(VehicleSnapshot.AIR_VENT_DRIVER_RIGHT, 40, -40))!!.body)
    }

    @Test
    fun badArgumentsAreRefused() {
        val bad = listOf(mode(2), mode(-1), mode(0, 5), mode(0, -1), aim(4), aim(-1), aim(0, 41, 0), aim(0, 0, -41))
        for (c in bad) {
            try {
                RailsCommandRunner.route(c)
                fail("routed $c")
            } catch (expected: IllegalArgumentException) {
                // STATUS_INVALID to the launcher
            }
        }
    }

    @Test
    fun eachSideAndEachVentIsAControlOfItsOwn() {
        val controls = listOf(mode(0), mode(1), aim(0), aim(1), aim(2), aim(3)).map { RailsCommandRunner.controlOf(it) }
        assertEquals(6, controls.toSet().size)
        // a newer request for the same side or vent replaces one still waiting
        assertEquals(RailsCommandRunner.controlOf(mode(0, VehicleSnapshot.AIR_VENT_FREE)),
            RailsCommandRunner.controlOf(mode(0, VehicleSnapshot.AIR_VENT_OFF)))
        assertEquals(RailsCommandRunner.controlOf(aim(2, 1, 1)), RailsCommandRunner.controlOf(aim(2, -5, 9)))
        // and none is the seats' or the airflow's
        val others = listOf(VehicleCommand.seat(VehicleCommand.SEAT_SET_HEAT, 0, 1),
            VehicleCommand.seat(VehicleCommand.SEAT_SET_HEAT, 1, 1), VehicleCommand.seat(VehicleCommand.SEAT_SET_VENT, 0, 1),
            VehicleCommand.seat(VehicleCommand.SEAT_SET_VENT, 1, 1), VehicleCommand.of(VehicleCommand.CLIMATE_SET_AIRFLOW),
            VehicleCommand.seatMemory(false, 1)).map { RailsCommandRunner.controlOf(it) }
        for (c in controls) assertFalse(c in others)
    }

    @Test
    fun aModeReadsBackFromTheCarsFlags() {
        assertEquals(yes, AirVents.modeReadback(AcVentControl.MODE_FREE, VehicleSnapshot.AIR_VENT_FREE))
        assertEquals(no, AirVents.modeReadback(AcVentControl.MODE_SWING, VehicleSnapshot.AIR_VENT_FREE))
        assertEquals(yes, AirVents.modeReadback(AcVentControl.MODE_OFF, VehicleSnapshot.AIR_VENT_OFF))
        // the car didn't answer: nothing to read (the acceptance confirms once the window ends)
        assertEquals(u, AirVents.modeReadback(null, VehicleSnapshot.AIR_VENT_FREE))
    }

    @Test
    fun aDirectionReadsBackWithinTwoDegreesOfWhatWasSent() {
        assertEquals(yes, AirVents.directionReadback(-8, 5, -8, 5))
        assertEquals(yes, AirVents.directionReadback(-6, 4, -8, 5)) // a vent's motor stops a degree or two short
        assertEquals(no, AirVents.directionReadback(-5, 5, -8, 5))
        assertEquals(no, AirVents.directionReadback(-8, 8, -8, 5))
        assertEquals(u, AirVents.directionReadback(none, 5, -8, 5))
        assertEquals(u, AirVents.directionReadback(-8, none, -8, 5))
    }

    @Test
    fun theSidesAndModesAreTheApisNames() {
        assertEquals(AcVentControl.SIDE_DRIVER, AirVents.side(VehicleSnapshot.SEAT_DRIVER))
        assertEquals(AcVentControl.SIDE_PASSENGER, AirVents.side(VehicleSnapshot.SEAT_PASSENGER))
        assertEquals(-1, AirVents.side(2))
        assertEquals(VehicleSnapshot.AIR_VENT_AVOID, AirVents.modeCode(AcVentControl.MODE_AVOID))
        assertEquals(VehicleSnapshot.AIR_VENT_SWING, AirVents.modeCode(AcVentControl.MODE_SWING))
        assertEquals(u, AirVents.modeCode(null))
        assertEquals(u, AirVents.modeCode("auto"))
        assertEquals(null, AirVents.modeName(9))
    }

    @Test
    fun theSnapshotSaysWhatTheCarSaysExceptOnDiLink5() {
        assertEquals(yes, AirVents.fitted(true, false))
        assertEquals(no, AirVents.fitted(false, false))
        assertEquals(u, AirVents.fitted(null, false)) // no answer: the last word stands
        for (s in listOf(true, false, null)) assertEquals(no, AirVents.fitted(s, true))
        // between reads: DiLink 5 none, a car that is off unknown
        assertEquals(no, AirVents.idleFitted(true))
        assertEquals(u, AirVents.idleFitted(false))
    }

    @Test
    fun aReadingFillsTheSnapshotInVentOrderWithTheReachForTheDriveSide() {
        val r = AcVentControl.Reading()
        r.supported = true
        r.mode[0] = AcVentControl.MODE_FREE
        r.mode[1] = null
        intArrayOf(-8, -14, none, 10).copyInto(r.h)
        intArrayOf(-4, 0, none, 7).copyInto(r.v)
        val mode = IntArray(2)
        val h = IntArray(4)
        val v = IntArray(4)
        val range = IntArray(16)
        AirVents.fill(r, yes, false, mode, h, v, range)
        assertArrayEquals(intArrayOf(VehicleSnapshot.AIR_VENT_FREE, u), mode)
        assertArrayEquals(intArrayOf(-8, -14, u, 10), h)
        assertArrayEquals(intArrayOf(-4, 0, u, 7), v)
        // a left-hand-drive car: the car's own table by place, left of the dash first
        assertArrayEquals(intArrayOf(-18, 20, -30, 5, -23, 3, -40, 15, -10, 18, -40, 10, -20, 18, -30, 10), range)
        // right-hand drive: the driver's two vents are the dash's right two, the passenger's its left two
        AirVents.fill(r, yes, true, mode, h, v, range)
        assertArrayEquals(intArrayOf(-10, 18, -40, 10, -20, 18, -30, 10, -18, 20, -30, 5, -23, 3, -40, 15), range)
        // a car that says it has none (or hasn't said): nothing read, no reach
        r.supported = false
        AirVents.fill(r, no, false, mode, h, v, range)
        assertArrayEquals(intArrayOf(u, u), mode)
        assertArrayEquals(intArrayOf(u, u, u, u), h)
        assertArrayEquals(IntArray(16) { u }, range)
        AirVents.fill(r, u, false, mode, h, v, range)
        assertArrayEquals(IntArray(16) { u }, range)
    }

    @Test
    fun theReaderReadsTheVentsOnlyWhileAPanelShowsThem() {
        // shown: at once, then every 2 s, and at once after a command or when the panel opens (refresh)
        assertTrue(AirVents.due(true, false, 10_000L, 0L))
        assertFalse(AirVents.due(true, false, 11_000L, 10_000L))
        assertTrue(AirVents.due(true, false, 12_000L, 10_000L))
        assertTrue(AirVents.due(true, true, 10_500L, 10_000L))
        assertTrue(AirVents.due(true, false, 5_000L, 10_000L)) // the clock went back
        // no panel shows them: never, whatever else asks
        assertFalse(AirVents.due(false, true, 99_000L, 0L))
        assertFalse(AirVents.due(false, false, 99_000L, 0L))
    }

    @Test
    fun aNoIsBelievedOnlyOnceItHasHeld() {
        // a car's AC may answer 0 before it reports: one NO is not the car's word yet
        assertEquals(u, AirVents.settle(u, no, 10_000L, 10_000L))
        assertEquals(u, AirVents.settle(u, no, 10_000L, 12_000L))
        assertEquals(no, AirVents.settle(u, no, 10_000L, 10_000L + AirVents.NO_CONFIRM_MS))
        // nor does it take away vents the car said it has, until it holds
        assertEquals(yes, AirVents.settle(yes, no, 10_000L, 11_000L))
        assertEquals(no, AirVents.settle(yes, no, 10_000L, 15_000L))
        // a YES is believed at once; no answer keeps what was said
        assertEquals(yes, AirVents.settle(u, yes, 0L, 10_000L))
        assertEquals(yes, AirVents.settle(no, yes, 0L, 10_000L))
        assertEquals(yes, AirVents.settle(yes, u, 0L, 10_000L))
        assertEquals(no, AirVents.settle(no, u, 0L, 10_000L))
    }

    @Test
    fun aReadingTheCarDidntAnswerKeepsTheLastOne() {
        // the car has them and answered: its modes and aims; it gave no answer, or a NO not believed yet: the last ones
        assertEquals(AirVents.FILL, AirVents.action(true, true, yes))
        assertEquals(AirVents.KEEP, AirVents.action(true, null, yes))
        assertEquals(AirVents.KEEP, AirVents.action(true, false, yes))
        assertEquals(AirVents.KEEP, AirVents.action(true, null, u))
        // a car that has none, or nothing to read from: nothing
        assertEquals(AirVents.CLEAR, AirVents.action(true, false, no))
        assertEquals(AirVents.CLEAR, AirVents.action(false, null, yes))
    }

    @Test
    fun theVentPathsTakeTheCarsOwnDriveSideAsTheSnapshotDoes() {
        // a vent's reach depends on the side the wheel is on: the API clamps with the same side the launcher's pads
        // are laid out for (DriveSide: the car's own say, else the app's setting), not the setting alone
        val src = repoFile("app/src/main/java/com/overdrive/app/server/VehicleControlApiHandler.java")
        assertTrue(src.contains("vent, h.intValue(), v.intValue(), ventsRightHandDrive());"))
        assertTrue(src.contains("collector.readAcVentStateNow(ventsRightHandDrive())"))
        assertTrue(src.contains("return com.overdrive.app.byd.DriveSide.rightHandDrive(isRightHandDrive());"))
        val rails = repoFile("app/src/main/java/com/overdrive/app/rails/host/DaemonVehicleSource.java")
        assertTrue(rails.contains("next.rightHandDrive = com.overdrive.app.byd.DriveSide.rightHandDrive(configRhd) ? YES : NO;"))
    }

    private fun repoFile(relative: String): String {
        var dir: Path? = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize()
        while (dir != null) {
            for (p in listOf(dir.resolve(relative), dir.resolve(relative.removePrefix("app/")))) {
                if (Files.isRegularFile(p)) return String(Files.readAllBytes(p), StandardCharsets.UTF_8)
            }
            dir = dir.parent
        }
        throw AssertionError("no $relative")
    }
}
