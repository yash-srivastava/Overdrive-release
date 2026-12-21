package com.overdrive.rails

import android.os.Parcel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * climate-vents: the front electric vents (whether the car has them, each side's mode, each vent's direction and reach)
 * ride the CLIMATE section after the seats' top levels, between cores and launchers of different ages: new to new, an
 * older core (all unknown, so the launcher shows no Vents), a newer core (more after them), and a change of one alone
 * is a change of the section.
 */
class VehicleSnapshotAirVentsParcelTest {
    private val u = VehicleSnapshot.UNKNOWN

    /** A Seal's reach on a left-hand-drive car, {left, right, down, up} per vent, as core's table has it. */
    private val sealReach = intArrayOf(-18, 20, -30, 5, -23, 3, -40, 15, -10, 18, -40, 10, -20, 18, -30, 10)

    private fun roundTrip(write: (Parcel) -> Unit): VehicleSnapshot {
        val p = Parcel.obtain()
        write(p)
        val bytes = p.marshall()
        val q = Parcel.obtain()
        q.unmarshall(bytes, 0, bytes.size)
        q.setDataPosition(0)
        return VehicleSnapshot().also { it.readGroups(q) }
    }

    /** A header and one CLIMATE section as a core before climate-vents wrote it (it ends at the seats' tops), then [extra]. */
    private fun olderClimate(p: Parcel, vararg extra: Int) {
        p.writeLong(7L)
        p.writeLong(1_000L)
        p.writeInt(VehicleSnapshot.GROUP_CLIMATE)
        val start = ParcelGroups.begin(p)
        p.writeInt(VehicleSnapshot.YES); p.writeInt(VehicleSnapshot.NO); p.writeFloat(21.5f); p.writeFloat(22f)
        p.writeInt(VehicleSnapshot.NO); p.writeInt(3); p.writeInt(u); p.writeInt(VehicleSnapshot.NO); p.writeInt(u); p.writeInt(2)
        p.writeInt(2); p.writeInt(0) // seat heat
        p.writeInt(u); p.writeInt(u) // seat ventilation
        p.writeInt(VehicleSnapshot.YES); p.writeInt(VehicleSnapshot.NO); p.writeInt(VehicleSnapshot.NO)
        p.writeFloat(22.8f); p.writeFloat(8f); p.writeInt(6); p.writeInt(14)
        p.writeInt(2) // zones
        p.writeInt(VehicleSnapshot.YES); p.writeInt(VehicleSnapshot.YES) // seat heat fitted
        p.writeInt(u); p.writeInt(u) // seat ventilation fitted
        p.writeInt(VehicleSnapshot.NO) // BYD's MAX
        p.writeInt(3); p.writeInt(2); p.writeInt(2); p.writeInt(2) // the seats' top levels
        for (x in extra) p.writeInt(x)
        ParcelGroups.end(p, start)
    }

    private fun sealCar() = VehicleSnapshot().apply {
        airVents = VehicleSnapshot.YES
        airVentMode[VehicleSnapshot.SEAT_DRIVER] = VehicleSnapshot.AIR_VENT_FREE
        airVentMode[VehicleSnapshot.SEAT_PASSENGER] = VehicleSnapshot.AIR_VENT_SWING
        airVentH[VehicleSnapshot.AIR_VENT_DRIVER_LEFT] = -8; airVentV[VehicleSnapshot.AIR_VENT_DRIVER_LEFT] = -4
        airVentH[VehicleSnapshot.AIR_VENT_DRIVER_RIGHT] = -14; airVentV[VehicleSnapshot.AIR_VENT_DRIVER_RIGHT] = 0
        // the passenger's vents sweep: no position to report
        System.arraycopy(sealReach, 0, airVentRange, 0, 16)
    }

    @Test
    fun aNewCoreAndANewLauncherAgree() {
        val a = sealCar()
        val b = roundTrip { a.writeGroups(it, VehicleSnapshot.GROUP_CLIMATE) }
        assertEquals(VehicleSnapshot.YES, b.airVents)
        assertArrayEquals(intArrayOf(VehicleSnapshot.AIR_VENT_FREE, VehicleSnapshot.AIR_VENT_SWING), b.airVentMode)
        assertArrayEquals(intArrayOf(-8, -14, u, u), b.airVentH)
        assertArrayEquals(intArrayOf(-4, 0, u, u), b.airVentV)
        assertArrayEquals(sealReach, b.airVentRange)
        assertEquals(0, b.differingGroups(a))
    }

    @Test
    fun anOlderCoreLeavesThemUnknown() {
        val b = roundTrip { olderClimate(it) }
        assertArrayEquals(intArrayOf(3, 2), b.seatHeatTop) // what it did write still reads
        assertEquals(u, b.airVents)
        assertArrayEquals(intArrayOf(u, u), b.airVentMode)
        assertArrayEquals(intArrayOf(u, u, u, u), b.airVentH)
        assertArrayEquals(intArrayOf(u, u, u, u), b.airVentV)
        assertArrayEquals(IntArray(16) { u }, b.airVentRange)
    }

    @Test
    fun theWireOrderIsFittedModesAnglesThenReach() {
        // as a newer core writes them, followed by two fields this launcher doesn't know
        val vents = intArrayOf(VehicleSnapshot.YES, VehicleSnapshot.AIR_VENT_FOCUS, VehicleSnapshot.AIR_VENT_OFF,
            1, 2, 3, 4, -1, -2, -3, -4) + sealReach
        val b = roundTrip { olderClimate(it, *(vents + intArrayOf(42, 43))) }
        assertEquals(VehicleSnapshot.YES, b.airVents)
        assertArrayEquals(intArrayOf(VehicleSnapshot.AIR_VENT_FOCUS, VehicleSnapshot.AIR_VENT_OFF), b.airVentMode)
        assertArrayEquals(intArrayOf(1, 2, 3, 4), b.airVentH)
        assertArrayEquals(intArrayOf(-1, -2, -3, -4), b.airVentV)
        assertArrayEquals(sealReach, b.airVentRange)
    }

    @Test
    fun oneAloneChangesTheSection() {
        val a = sealCar()
        val b = a.copy().apply { airVentV[VehicleSnapshot.AIR_VENT_PASSENGER_RIGHT] = 6 }
        assertEquals(VehicleSnapshot.GROUP_CLIMATE, b.differingGroups(a))
        val c = a.copy().apply { airVentRange[15] = 11 }
        assertEquals(VehicleSnapshot.GROUP_CLIMATE, c.differingGroups(a))
        val d = VehicleSnapshot()
        d.copyFrom(b, VehicleSnapshot.GROUP_CLIMATE)
        assertEquals(6, d.airVentV[VehicleSnapshot.AIR_VENT_PASSENGER_RIGHT])
        assertEquals(VehicleSnapshot.AIR_VENT_FREE, d.airVentMode[VehicleSnapshot.SEAT_DRIVER])
        d.resetGroups(VehicleSnapshot.GROUP_CLIMATE)
        assertEquals(u, d.airVents)
        assertArrayEquals(intArrayOf(u, u), d.airVentMode)
        assertArrayEquals(intArrayOf(u, u, u, u), d.airVentV)
        assertArrayEquals(IntArray(16) { u }, d.airVentRange)
    }
}
