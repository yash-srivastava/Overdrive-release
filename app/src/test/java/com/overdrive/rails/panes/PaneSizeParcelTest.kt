package com.overdrive.rails.panes

import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * panesize: the owner's Size rides a launch ([PaneApp.size]) and comes back on the state ([PaneState.sizePercent])
 * between launchers and cores of different ages: new to new, an older launcher (no size: core keeps Auto), an older
 * core (no size on its state: the launcher offers none), and a newer side's further fields skipped.
 */
class PaneSizeParcelTest {
    private fun <T> roundTrip(write: (Parcel) -> Unit, read: (Parcel) -> T): T {
        val p = Parcel.obtain()
        write(p)
        val bytes = p.marshall()
        val q = Parcel.obtain()
        q.unmarshall(bytes, 0, bytes.size)
        q.setDataPosition(0)
        return read(q)
    }

    /** One size-prefixed section, as [PaneParcels] writes them, holding what [body] writes. */
    private fun section(p: Parcel, body: (Parcel) -> Unit) {
        val start = PaneParcels.begin(p)
        body(p)
        PaneParcels.end(p, start)
    }

    @Test
    fun aNewLauncherSendsTheSizeWithTheLaunch() {
        val a = PaneApp("com.example.maps", null).apply { fit = PaneFit.MODE_TABLET; size = 70 }
        val b = roundTrip({ a.writeToParcel(it, 0) }, { PaneApp.CREATOR.createFromParcel(it) })
        assertEquals("com.example.maps", b.packageName)
        assertEquals(PaneFit.MODE_TABLET, b.fit)
        assertEquals(70, b.size)
        // nothing chosen
        assertEquals(PaneFit.SIZE_UNSET, PaneApp().size)
    }

    @Test
    fun anOlderLaunchersLaunchCarriesNoSize() {
        // a contract 2 launcher: package, class, flags and fit
        val b = roundTrip({ p ->
            section(p) { it.writeString("com.example.maps"); it.writeString(null); it.writeInt(0); it.writeInt(PaneFit.MODE_PHONE) }
        }, { PaneApp.CREATOR.createFromParcel(it) })
        assertEquals("com.example.maps", b.packageName)
        assertEquals(PaneFit.MODE_PHONE, b.fit)
        assertEquals(PaneFit.SIZE_UNSET, b.size)
    }

    @Test
    fun aNewCoreReportsTheSizeItApplies() {
        val s = PaneState().apply { paneId = 3; packageName = "com.example.maps"; fitKind = PaneFit.KIND_TABLET; sizePercent = 70 }
        val b = roundTrip({ s.writeToParcel(it, 0) }, { PaneState.CREATOR.createFromParcel(it) })
        assertEquals(3, b.paneId)
        assertEquals(PaneFit.KIND_TABLET, b.fitKind)
        assertEquals(70, b.sizePercent)
        assertEquals(70, b.copy().sizePercent)
        assertTrue(b.toString(), b.toString().contains("size 70%"))
    }

    @Test
    fun anOlderCoresStateHasNoSize() {
        // a contract 2 core: every field up to the fit's shape
        val b = roundTrip({ p ->
            section(p) {
                for (v in intArrayOf(3, 1, PanesContract.PHASE_RUNNING, 0, 0, 7, 42)) it.writeInt(v)
                it.writeString("com.example.maps"); it.writeString(null)
                for (v in intArrayOf(1038, 846, 225, 0, 2, PaneFit.MODE_AUTO, PaneFit.KIND_TABLET, 0)) it.writeInt(v)
            }
        }, { PaneState.CREATOR.createFromParcel(it) })
        assertEquals(225, b.densityDpi)
        assertEquals(PaneFit.KIND_TABLET, b.fitKind)
        assertEquals(PaneFit.SIZE_UNSET, b.sizePercent)
    }

    @Test
    fun aNewerSidesFurtherFieldsAreSkipped() {
        val a = PaneApp("com.example.maps", "com.example.maps.Main").apply { size = 130 }
        val b = roundTrip({ p ->
            a.writeToParcel(p, 0)
            p.writeInt(0x5A5A) // what follows the section is read as before
        }, { q -> PaneApp.CREATOR.createFromParcel(q).also { assertEquals(0x5A5A, q.readInt()) } })
        assertEquals(130, b.size)
        // a section with a field after the size: skipped, and the next value is read where it is
        val c = roundTrip({ p ->
            section(p) { it.writeString("com.example.maps"); it.writeString(null); it.writeInt(0); it.writeInt(0); it.writeInt(90); it.writeInt(77) }
            p.writeInt(0x5A5A)
        }, { q -> PaneApp.CREATOR.createFromParcel(q).also { assertEquals(0x5A5A, q.readInt()) } })
        assertEquals(90, c.size)
    }

    @Test
    fun aSizeAloneIsAChangeOfTheState() {
        val a = PaneState().apply { sizePercent = PaneFit.SIZE_AUTO }
        val b = a.copy()
        assertFalse(a.differs(b))
        b.sizePercent = 70
        assertTrue(a.differs(b))
    }

    @Test
    fun contractThreeCarriesTheSize() {
        assertEquals(3, PanesContract.VERSION)
        assertEquals(3, PanesContract.VERSION_SIZE)
        assertTrue(PanesContract.VERSION_SIZE > PanesContract.VERSION_FIT)
    }
}
