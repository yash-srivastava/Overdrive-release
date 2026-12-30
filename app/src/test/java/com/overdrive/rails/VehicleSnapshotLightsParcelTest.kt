package com.overdrive.rails

import android.os.Parcel
import com.overdrive.rails.bar.BarContract
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * lights: the head unit's own light switches (where the headlight switch stands, the rear fog lamp, the daytime lights,
 * and whether the screen switches this car's lights at all) ride the LAMPS section after the lit lamps, between cores and
 * launchers of different ages.
 */
class VehicleSnapshotLightsParcelTest {
    private val u = VehicleSnapshot.UNKNOWN

    private fun night() = VehicleSnapshot().apply {
        lamps = VehicleSnapshot.LAMP_LOW_BEAM
        lampsKnown = VehicleSnapshot.LAMP_LOW_BEAM or VehicleSnapshot.LAMP_DRL
        headlights = VehicleSnapshot.HEADLIGHTS_AUTO
        rearFog = VehicleSnapshot.YES
        daytimeLights = VehicleSnapshot.NO
        lightsOnScreen = VehicleSnapshot.YES
    }

    /** [s]'s LAMPS section on the wire, [cut] ints shorter or with [extra] after it. */
    private fun wire(s: VehicleSnapshot, cut: Int = 0, vararg extra: Int): Parcel {
        val p = Parcel.obtain()
        s.writeGroups(p, VehicleSnapshot.GROUP_LAMPS)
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
        val a = night()
        val b = read(wire(a))
        assertEquals(VehicleSnapshot.HEADLIGHTS_AUTO, b.headlights)
        assertEquals(VehicleSnapshot.YES, b.rearFog)
        assertEquals(VehicleSnapshot.NO, b.daytimeLights)
        assertEquals(VehicleSnapshot.YES, b.lightsOnScreen)
        assertEquals(0, b.differingGroups(a))
    }

    @Test
    fun anOlderCoreLeavesThemUnknown() {
        val b = read(wire(night(), cut = 4))
        assertEquals("the lit lamps still read", VehicleSnapshot.LAMP_LOW_BEAM, b.lamps)
        assertArrayEquals(intArrayOf(u, u, u, u), intArrayOf(b.headlights, b.rearFog, b.daytimeLights, b.lightsOnScreen))
    }

    @Test
    fun aNewerCoresFurtherFieldsAreSkipped() {
        val b = read(wire(night(), 0, 42, 43))
        assertEquals(VehicleSnapshot.HEADLIGHTS_AUTO, b.headlights)
        assertEquals(VehicleSnapshot.YES, b.lightsOnScreen)
    }

    @Test
    fun oneAloneChangesTheSection() {
        val a = night()
        val changes = listOf<VehicleSnapshot.() -> Unit>({ headlights = VehicleSnapshot.HEADLIGHTS_DIPPED },
            { rearFog = VehicleSnapshot.NO }, { daytimeLights = VehicleSnapshot.YES }, { lightsOnScreen = u })
        for (c in changes) assertEquals(VehicleSnapshot.GROUP_LAMPS, a.copy().apply(c).differingGroups(a))
        val d = VehicleSnapshot()
        d.copyFrom(a, VehicleSnapshot.GROUP_LAMPS)
        assertEquals(0, d.differingGroups(a) and VehicleSnapshot.GROUP_LAMPS)
        d.resetGroups(VehicleSnapshot.GROUP_LAMPS)
        assertArrayEquals(intArrayOf(u, u, u, u), intArrayOf(d.headlights, d.rearFog, d.daytimeLights, d.lightsOnScreen))
    }

    @Test
    fun theBarContractSaysWhichCoresSwitchTheLights() {
        assertEquals(12, BarContract.VERSION_LIGHTS)
        assertTrue(BarContract.VERSION >= BarContract.VERSION_LIGHTS)
    }
}
