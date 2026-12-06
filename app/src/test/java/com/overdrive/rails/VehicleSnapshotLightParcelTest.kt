package com.overdrive.rails

import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * lv2-daynight: the car's light sensor rides the ENV section after the sunset flag, between cores and launchers of
 * different ages (the unit tests' byte-exact Parcel stand-in): new to new, an older core (a section with the flag only),
 * a newer core (more after it), and a change of the level alone is a change of the section.
 */
class VehicleSnapshotLightParcelTest {
    private fun roundTrip(write: (Parcel) -> Unit): VehicleSnapshot {
        val p = Parcel.obtain()
        write(p)
        val bytes = p.marshall()
        val q = Parcel.obtain()
        q.unmarshall(bytes, 0, bytes.size)
        q.setDataPosition(0)
        return VehicleSnapshot().also { it.readGroups(q) }
    }

    /** A header and one ENV section holding [fields]. */
    private fun envSection(p: Parcel, vararg fields: Int) {
        p.writeLong(7L)
        p.writeLong(1_000L)
        p.writeInt(VehicleSnapshot.GROUP_ENV)
        val start = ParcelGroups.begin(p)
        for (f in fields) p.writeInt(f)
        ParcelGroups.end(p, start)
    }

    @Test
    fun aNewCoreAndANewLauncherAgreeOnTheLightLevel() {
        val a = VehicleSnapshot().apply { night = VehicleSnapshot.NO; lightLevel = 5 }
        val b = roundTrip { a.writeGroups(it, VehicleSnapshot.GROUP_ENV) }
        assertEquals(VehicleSnapshot.GROUP_ENV, b.changed)
        assertEquals(VehicleSnapshot.NO, b.night)
        assertEquals(5, b.lightLevel)
        assertEquals(0, b.differingGroups(a))
    }

    @Test
    fun anOlderCoreLeavesTheLevelUnknown() {
        val b = roundTrip { envSection(it, VehicleSnapshot.YES) }
        assertEquals(VehicleSnapshot.YES, b.night)
        assertEquals(VehicleSnapshot.UNKNOWN, b.lightLevel)
    }

    @Test
    fun aNewerCoresExtraFieldsAreSkipped() {
        val b = roundTrip { envSection(it, VehicleSnapshot.NO, 1, 42, 43) }
        assertEquals(VehicleSnapshot.NO, b.night)
        assertEquals(1, b.lightLevel)
    }

    @Test
    fun theLevelAloneChangesTheSection() {
        val a = VehicleSnapshot().apply { night = VehicleSnapshot.YES; lightLevel = 1 }
        val b = a.copy().apply { lightLevel = 5 }
        assertEquals(VehicleSnapshot.GROUP_ENV, b.differingGroups(a))
        val c = VehicleSnapshot()
        c.copyFrom(b, VehicleSnapshot.GROUP_ENV)
        assertEquals(5, c.lightLevel)
        c.resetGroups(VehicleSnapshot.GROUP_ENV)
        assertEquals(VehicleSnapshot.UNKNOWN, c.lightLevel)
    }
}
