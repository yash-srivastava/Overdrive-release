package com.overdrive.rails

import android.os.Parcel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * seat-levels: each front seat's top level rides the CLIMATE section after BYD's MAX, between cores and launchers of
 * different ages: new to new, an older core (all unknown, so the launcher keeps two levels), a newer core (more after
 * them), and a change of one alone is a change of the section.
 */
class VehicleSnapshotSeatTopParcelTest {
    private val u = VehicleSnapshot.UNKNOWN

    private fun roundTrip(write: (Parcel) -> Unit): VehicleSnapshot {
        val p = Parcel.obtain()
        write(p)
        val bytes = p.marshall()
        val q = Parcel.obtain()
        q.unmarshall(bytes, 0, bytes.size)
        q.setDataPosition(0)
        return VehicleSnapshot().also { it.readGroups(q) }
    }

    /** A header and one CLIMATE section as a core before seat-levels wrote it (it ends at BYD's MAX), then [extra]. */
    private fun olderClimate(p: Parcel, vararg extra: Int) {
        p.writeLong(7L)
        p.writeLong(1_000L)
        p.writeInt(VehicleSnapshot.GROUP_CLIMATE)
        val start = ParcelGroups.begin(p)
        p.writeInt(VehicleSnapshot.YES); p.writeInt(VehicleSnapshot.NO); p.writeFloat(21.5f); p.writeFloat(22f)
        p.writeInt(VehicleSnapshot.NO); p.writeInt(3); p.writeInt(u); p.writeInt(VehicleSnapshot.NO); p.writeInt(u); p.writeInt(2)
        p.writeInt(3); p.writeInt(0) // seat heat: the driver's at its third level
        p.writeInt(u); p.writeInt(u) // seat ventilation
        p.writeInt(VehicleSnapshot.YES); p.writeInt(VehicleSnapshot.NO); p.writeInt(VehicleSnapshot.NO)
        p.writeFloat(22.8f); p.writeFloat(8f); p.writeInt(6); p.writeInt(14)
        p.writeInt(2) // zones
        p.writeInt(VehicleSnapshot.YES); p.writeInt(VehicleSnapshot.YES) // seat heat fitted
        p.writeInt(u); p.writeInt(u) // seat ventilation fitted
        p.writeInt(VehicleSnapshot.NO) // BYD's MAX
        for (x in extra) p.writeInt(x)
        ParcelGroups.end(p, start)
    }

    @Test
    fun aNewCoreAndANewLauncherAgree() {
        val a = VehicleSnapshot().apply {
            seatHeatTop[VehicleSnapshot.SEAT_DRIVER] = 3; seatHeatTop[VehicleSnapshot.SEAT_PASSENGER] = 2
            seatVentTop[VehicleSnapshot.SEAT_DRIVER] = 2; seatVentTop[VehicleSnapshot.SEAT_PASSENGER] = 3
        }
        val b = roundTrip { a.writeGroups(it, VehicleSnapshot.GROUP_CLIMATE) }
        assertArrayEquals(intArrayOf(3, 2), b.seatHeatTop)
        assertArrayEquals(intArrayOf(2, 3), b.seatVentTop)
        assertEquals(0, b.differingGroups(a))
    }

    @Test
    fun anOlderCoreLeavesThemUnknown() {
        val b = roundTrip { olderClimate(it) }
        assertArrayEquals(intArrayOf(3, 0), b.seatHeat)
        assertEquals(VehicleSnapshot.NO, b.maxCool)
        assertArrayEquals(intArrayOf(u, u), b.seatHeatTop)
        assertArrayEquals(intArrayOf(u, u), b.seatVentTop)
    }

    @Test
    fun aNewerCoresExtraFieldsAreSkipped() {
        val b = roundTrip { olderClimate(it, 3, 2, 2, 3, 42, 43) }
        assertArrayEquals(intArrayOf(3, 2), b.seatHeatTop)
        assertArrayEquals(intArrayOf(2, 3), b.seatVentTop)
    }

    @Test
    fun oneAloneChangesTheSection() {
        val a = VehicleSnapshot().apply { seatVentTop[1] = 2 }
        val b = a.copy().apply { seatVentTop[1] = 3 }
        assertEquals(VehicleSnapshot.GROUP_CLIMATE, b.differingGroups(a))
        val c = VehicleSnapshot()
        c.copyFrom(b, VehicleSnapshot.GROUP_CLIMATE)
        assertEquals(3, c.seatVentTop[1])
        c.resetGroups(VehicleSnapshot.GROUP_CLIMATE)
        assertArrayEquals(intArrayOf(u, u), c.seatVentTop)
    }
}
