package com.overdrive.rails

import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * applang: OverDrive's app language rides the VEHICLE section after the ambient palette, between cores and launchers of
 * different ages: new to new, an older core (a section that ends at the palette: null, so the launcher keeps today's
 * language), a newer core (more after it), and a change of the language alone is a change of the section.
 */
class VehicleSnapshotAppLanguageParcelTest {

    private fun roundTrip(write: (Parcel) -> Unit): VehicleSnapshot {
        val p = Parcel.obtain()
        write(p)
        val bytes = p.marshall()
        val q = Parcel.obtain()
        q.unmarshall(bytes, 0, bytes.size)
        q.setDataPosition(0)
        return VehicleSnapshot().also { it.readGroups(q) }
    }

    /** A header and one VEHICLE section as a core before applang wrote it, then [extra] strings. */
    private fun olderVehicle(p: Parcel, vararg extra: String?) {
        p.writeLong(7L)
        p.writeLong(1_000L)
        p.writeInt(VehicleSnapshot.GROUP_VEHICLE)
        val start = ParcelGroups.begin(p)
        p.writeString("seal"); p.writeString("Seal"); p.writeInt(0xFF2040A0.toInt()); p.writeInt(VehicleSnapshot.NO)
        p.writeInt(VehicleSnapshot.YES); p.writeInt(0) // drive side, interior
        p.writeInt(0xFF00C0FF.toInt()); p.writeInt(2); p.writeInt(0xFF00C0FF.toInt()); p.writeInt(0xFFFF8000.toInt()) // ambient
        for (x in extra) p.writeString(x)
        ParcelGroups.end(p, start)
    }

    @Test
    fun aNewCoreAndANewLauncherAgree() {
        for (lang in listOf("de", "zh-TW", "he", VehicleSnapshot.LANGUAGE_AUTO)) {
            val a = VehicleSnapshot().apply {
                modelId = "seal"; paintArgb = 0xFF2040A0.toInt(); ambientPalette = intArrayOf(0xFF00C0FF.toInt())
                appLanguage = lang
            }
            val b = roundTrip { a.writeGroups(it, VehicleSnapshot.GROUP_VEHICLE) }
            assertEquals(VehicleSnapshot.GROUP_VEHICLE, b.changed)
            assertEquals(lang, b.appLanguage)
            assertEquals("seal", b.modelId)
            assertEquals(0, b.differingGroups(a))
        }
    }

    @Test
    fun anOlderCoreSaysNoLanguage() {
        val b = roundTrip { olderVehicle(it) }
        assertEquals("seal", b.modelId)
        assertEquals(2, b.ambientPalette?.size)
        assertNull(b.appLanguage)
    }

    @Test
    fun aNewerCoresExtraFieldsAreSkipped() {
        val b = roundTrip { olderVehicle(it, "ar", "something newer") }
        assertEquals("ar", b.appLanguage)
        assertEquals("Seal", b.modelName)
    }

    @Test
    fun theLanguageAloneChangesTheSection() {
        val a = VehicleSnapshot().apply { modelId = "seal"; appLanguage = "en" }
        val b = a.copy().apply { appLanguage = "ar" }
        assertEquals(VehicleSnapshot.GROUP_VEHICLE, b.differingGroups(a))
        val c = VehicleSnapshot()
        c.copyFrom(b, VehicleSnapshot.GROUP_VEHICLE)
        assertEquals("ar", c.appLanguage)
        c.resetGroups(VehicleSnapshot.GROUP_VEHICLE)
        assertNull(c.appLanguage)
        assertNull(VehicleSnapshot().appLanguage)
    }
}
