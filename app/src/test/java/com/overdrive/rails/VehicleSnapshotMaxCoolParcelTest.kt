package com.overdrive.rails

import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * climate-parity: BYD's MAX rides the CLIMATE section after the seat fitments, between cores and launchers of different
 * ages: new to new, an older core (a section that ends at the fitments: unknown, so the launcher keeps what the car
 * took), and a change of it alone is a change of the section.
 */
class VehicleSnapshotMaxCoolParcelTest {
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

    @Test
    fun aNewCoreAndANewLauncherAgree() {
        for (v in intArrayOf(VehicleSnapshot.YES, VehicleSnapshot.NO, u)) {
            val a = VehicleSnapshot().apply { maxCool = v; climateZones = 2 }
            val b = roundTrip { a.writeGroups(it, VehicleSnapshot.GROUP_CLIMATE) }
            assertEquals(v, b.maxCool)
            assertEquals(2, b.climateZones)
            assertEquals(0, b.differingGroups(a))
        }
    }

    @Test
    fun anOlderCoreLeavesItUnknown() {
        // a core before MAX wrote the section up to the seat fitments: written by today's writer, cut there
        val a = VehicleSnapshot().apply { maxCool = VehicleSnapshot.YES; climateZones = 1 }
        val p = Parcel.obtain()
        a.writeGroups(p, VehicleSnapshot.GROUP_CLIMATE)
        val full = p.marshall()
        val b = roundTrip { q ->
            // the header, then the section cut after the seat fitments: maxCool and what came after it (seat-levels'
            // four seat tops, climate-vents' 27, rear-ac's 5) dropped, its length that many words shorter
            val r = Parcel.obtain()
            r.unmarshall(full, 0, full.size)
            r.setDataPosition(0)
            q.writeLong(r.readLong()); q.writeLong(r.readLong()); q.writeInt(r.readInt())
            val len = r.readInt()
            val body = IntArray((len - 4 * AFTER_FITMENTS) / 4) { r.readInt() }
            val start = ParcelGroups.begin(q)
            for (x in body) q.writeInt(x)
            ParcelGroups.end(q, start)
        }
        assertEquals(1, b.climateZones)
        assertEquals(u, b.maxCool)
    }

    @Test
    fun aChangeOfItAloneChangesTheSection() {
        val a = VehicleSnapshot().apply { maxCool = VehicleSnapshot.NO }
        val b = a.copy().apply { maxCool = VehicleSnapshot.YES }
        assertEquals(VehicleSnapshot.GROUP_CLIMATE, b.differingGroups(a))
    }

    private companion object {
        /**
         * The ints the CLIMATE section writes after the seat fitments: maxCool, the four seat tops, then the air vents
         * (fitted, two modes, four and four angles, sixteen reach limits) and the rear A/C (fitted, on, level, top, lock).
         */
        const val AFTER_FITMENTS = 5 + 27 + 5
    }
}
