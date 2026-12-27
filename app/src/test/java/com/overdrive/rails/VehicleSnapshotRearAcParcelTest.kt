package com.overdrive.rails

import android.os.Parcel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * rear-ac: the rear A/C (whether the car has one, on, its level and top level, the lock of its panel) rides the CLIMATE
 * section after the front vents, between cores and launchers of different ages: an older core leaves it unknown, so the
 * launcher shows none, and a newer core's further fields are skipped.
 */
class VehicleSnapshotRearAcParcelTest {
    private val u = VehicleSnapshot.UNKNOWN

    private fun m6() = VehicleSnapshot().apply {
        fanLevel = 3
        airVents = VehicleSnapshot.NO
        rearAc = VehicleSnapshot.YES
        rearAcOn = VehicleSnapshot.YES
        rearFanLevel = 2
        rearFanTop = 4
        rearAcLocked = VehicleSnapshot.NO
    }

    /** [s]'s CLIMATE section on the wire, [cut] ints shorter or with [extra] after it. */
    private fun wire(s: VehicleSnapshot, cut: Int = 0, vararg extra: Int): Parcel {
        val p = Parcel.obtain()
        s.writeGroups(p, VehicleSnapshot.GROUP_CLIMATE)
        val sizeAt = 8 + 8 + 4
        p.setDataPosition(sizeAt)
        val size = p.readInt()
        val bytes = p.marshall()
        assertEquals("one section and nothing after it", bytes.size, sizeAt + 4 + size)
        val q = Parcel.obtain()
        q.unmarshall(bytes, 0, bytes.size - cut * 4)
        q.setDataPosition(q.dataSize())
        for (x in extra) q.writeInt(x)
        q.setDataPosition(sizeAt)
        q.writeInt(size - cut * 4 + extra.size * 4)
        q.setDataPosition(0)
        return q
    }

    private fun read(p: Parcel) = VehicleSnapshot().also { it.readGroups(p) }

    @Test
    fun aNewCoreAndANewLauncherAgree() {
        val a = m6()
        val b = read(wire(a))
        assertEquals(VehicleSnapshot.YES, b.rearAc)
        assertEquals(VehicleSnapshot.YES, b.rearAcOn)
        assertEquals(2, b.rearFanLevel)
        assertEquals(4, b.rearFanTop)
        assertEquals(VehicleSnapshot.NO, b.rearAcLocked)
        assertEquals(0, b.differingGroups(a))
    }

    @Test
    fun anOlderCoreLeavesItUnknown() {
        val b = read(wire(m6(), cut = 5))
        assertEquals("what it did write still reads", VehicleSnapshot.NO, b.airVents)
        assertEquals(3, b.fanLevel)
        assertEquals(u, b.rearAc)
        assertEquals(u, b.rearAcOn)
        assertEquals(u, b.rearFanLevel)
        assertEquals(u, b.rearFanTop)
        assertEquals(u, b.rearAcLocked)
    }

    @Test
    fun aNewerCoresFurtherFieldsAreSkipped() {
        val b = read(wire(m6(), 0, 42, 43))
        assertEquals(4, b.rearFanTop)
        assertEquals(VehicleSnapshot.NO, b.rearAcLocked)
    }

    @Test
    fun oneAloneChangesTheSection() {
        val a = m6()
        val changes = listOf<VehicleSnapshot.() -> Unit>({ rearAc = u }, { rearAcOn = VehicleSnapshot.NO }, { rearFanLevel = 3 },
            { rearFanTop = 7 }, { rearAcLocked = VehicleSnapshot.YES })
        for (c in changes) assertEquals(VehicleSnapshot.GROUP_CLIMATE, a.copy().apply(c).differingGroups(a))
        val d = VehicleSnapshot()
        d.copyFrom(a, VehicleSnapshot.GROUP_CLIMATE)
        assertEquals(0, d.differingGroups(a) and VehicleSnapshot.GROUP_CLIMATE)
        d.resetGroups(VehicleSnapshot.GROUP_CLIMATE)
        assertArrayEquals(intArrayOf(u, u, u, u, u), intArrayOf(d.rearAc, d.rearAcOn, d.rearFanLevel, d.rearFanTop, d.rearAcLocked))
    }
}
