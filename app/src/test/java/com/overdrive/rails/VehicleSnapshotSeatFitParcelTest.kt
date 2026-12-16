package com.overdrive.rails

import android.os.Parcel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * seatcaps: what each front seat has rides the CLIMATE section after the climate zones, between cores and launchers of
 * different ages: new to new, an older core (a section that ends at the zones: all unknown, so the launcher keeps
 * today's seat keys), a newer core (more after them), and a change of one alone is a change of the section.
 */
class VehicleSnapshotSeatFitParcelTest {
    private val u = VehicleSnapshot.UNKNOWN
    private val yes = VehicleSnapshot.YES
    private val no = VehicleSnapshot.NO

    private fun roundTrip(write: (Parcel) -> Unit): VehicleSnapshot {
        val p = Parcel.obtain()
        write(p)
        val bytes = p.marshall()
        val q = Parcel.obtain()
        q.unmarshall(bytes, 0, bytes.size)
        q.setDataPosition(0)
        return VehicleSnapshot().also { it.readGroups(q) }
    }

    /** A header and one CLIMATE section as a core before seatcaps wrote it, then [extra] ints. */
    private fun olderClimate(p: Parcel, zones: Int, vararg extra: Int) {
        p.writeLong(7L)
        p.writeLong(1_000L)
        p.writeInt(VehicleSnapshot.GROUP_CLIMATE)
        val start = ParcelGroups.begin(p)
        p.writeInt(yes); p.writeInt(no); p.writeFloat(21.5f); p.writeFloat(22f) // on, auto, setpoints
        p.writeInt(no); p.writeInt(3); p.writeInt(u); p.writeInt(no); p.writeInt(u); p.writeInt(2) // sync … airflow
        p.writeInt(2); p.writeInt(0) // seat heat
        p.writeInt(u); p.writeInt(u) // seat ventilation
        p.writeInt(yes); p.writeInt(no); p.writeInt(no) // steering heat, defrosts
        p.writeFloat(22.8f); p.writeFloat(8f); p.writeInt(6); p.writeInt(14) // cabin, outside, PM2.5
        p.writeInt(zones)
        for (x in extra) p.writeInt(x)
        ParcelGroups.end(p, start)
    }

    @Test
    fun aNewCoreAndANewLauncherAgree() {
        val a = VehicleSnapshot().apply {
            climateZones = 2
            seatHeatFitted[VehicleSnapshot.SEAT_DRIVER] = yes; seatHeatFitted[VehicleSnapshot.SEAT_PASSENGER] = no
            seatVentFitted[VehicleSnapshot.SEAT_DRIVER] = no; seatVentFitted[VehicleSnapshot.SEAT_PASSENGER] = u
        }
        val b = roundTrip { a.writeGroups(it, VehicleSnapshot.GROUP_CLIMATE) }
        assertEquals(VehicleSnapshot.GROUP_CLIMATE, b.changed)
        assertEquals(2, b.climateZones)
        assertArrayEquals(intArrayOf(yes, no), b.seatHeatFitted)
        assertArrayEquals(intArrayOf(no, u), b.seatVentFitted)
        assertEquals(0, b.differingGroups(a))
    }

    @Test
    fun anOlderCoreLeavesThemUnknown() {
        val b = roundTrip { olderClimate(it, zones = 1) }
        assertEquals(1, b.climateZones)
        assertArrayEquals(intArrayOf(2, 0), b.seatHeat)
        assertArrayEquals(intArrayOf(u, u), b.seatHeatFitted)
        assertArrayEquals(intArrayOf(u, u), b.seatVentFitted)
    }

    @Test
    fun aNewerCoresExtraFieldsAreSkipped() {
        val b = roundTrip { olderClimate(it, 2, no, no, yes, yes, 42, 43) }
        assertEquals(2, b.climateZones)
        assertArrayEquals(intArrayOf(no, no), b.seatHeatFitted)
        assertArrayEquals(intArrayOf(yes, yes), b.seatVentFitted)
    }

    @Test
    fun oneAloneChangesTheSection() {
        val a = VehicleSnapshot().apply { seatVentFitted[1] = yes }
        val b = a.copy().apply { seatVentFitted[1] = no }
        assertEquals(VehicleSnapshot.GROUP_CLIMATE, b.differingGroups(a))
        val c = VehicleSnapshot()
        c.copyFrom(b, VehicleSnapshot.GROUP_CLIMATE)
        assertEquals(no, c.seatVentFitted[1])
        c.resetGroups(VehicleSnapshot.GROUP_CLIMATE)
        assertArrayEquals(intArrayOf(u, u), c.seatVentFitted)
        assertArrayEquals(intArrayOf(u, u), VehicleSnapshot().seatHeatFitted)
    }
}
