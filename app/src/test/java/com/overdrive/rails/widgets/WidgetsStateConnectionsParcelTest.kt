package com.overdrive.rails.widgets

import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * lv2-conn: the connections section (contract 7) on the wire, between cores and launchers of different ages: new to
 * new, an older core that never sends it (a newer launcher then switches nothing through core and names no network),
 * an older launcher that skips it by its size, and a later core's longer section.
 */
class WidgetsStateConnectionsParcelTest {
    private val all = WidgetsContract.RADIO_BIT_WIFI or WidgetsContract.RADIO_BIT_BLUETOOTH or WidgetsContract.RADIO_BIT_DATA

    private fun sample(): WidgetsState = WidgetsState().apply {
        calibratedKm = 388
        recMode = WidgetsContract.REC_MODE_CONTINUOUS
        connRadios = all
        wifiSsid = "Home \"5G\" · Garage"
        wifiSignalPct = 64
    }

    private fun roundTrip(s: WidgetsState): WidgetsState {
        val p = Parcel.obtain()
        s.writeToParcel(p, 0)
        val bytes = p.marshall()
        val q = Parcel.obtain()
        q.unmarshall(bytes, 0, bytes.size)
        q.setDataPosition(0)
        return WidgetsState.CREATOR.createFromParcel(q)
    }

    @Test
    fun aNewCoreAndANewLauncherAgreeOnTheConnections() {
        val a = sample().apply { changed = WidgetsState.SECTIONS_ALL }
        val b = roundTrip(a)
        assertEquals(WidgetsState.SECTIONS_ALL, b.changed)
        assertTrue(b.changed and WidgetsState.SECTION_CONNECTIONS != 0)
        assertEquals(0, b.differingSections(a))
        assertEquals(all, b.connRadios)
        assertEquals("Home \"5G\" · Garage", b.wifiSsid)
        assertEquals(64, b.wifiSignalPct)
    }

    @Test
    fun aClosedDropdownCarriesTheRadiosAndNoNetwork() {
        val a = sample().apply { wifiSsid = null; wifiSignalPct = WidgetsState.UNKNOWN; changed = WidgetsState.SECTION_CONNECTIONS }
        val b = roundTrip(a)
        assertEquals(WidgetsState.SECTION_CONNECTIONS, b.changed)
        assertEquals(all, b.connRadios)
        assertNull(b.wifiSsid)
        assertEquals(WidgetsState.UNKNOWN, b.wifiSignalPct)
    }

    @Test
    fun anOlderCoreSendsNoConnectionsAndNothingIsSwitchedThroughIt() {
        // a core of contract 6 writes its ten sections and nothing more
        val old = sample().apply { changed = (1 shl 10) - 1 }
        val b = roundTrip(old)
        assertEquals((1 shl 10) - 1, b.changed)
        assertEquals(388, b.calibratedKm)
        assertEquals(WidgetsContract.REC_MODE_CONTINUOUS, b.recMode)
        assertEquals(0, b.connRadios)
        assertNull(b.wifiSsid)
        assertEquals(WidgetsState.UNKNOWN, b.wifiSignalPct)
    }

    @Test
    fun anOlderLauncherSkipsTheSectionBySize() {
        // what a contract-6 reader does with bit 10: open it by its size prefix and move past it, as with any unknown bit
        val s = sample().apply { changed = WidgetsState.SECTION_RANGE or WidgetsState.SECTION_CONNECTIONS }
        val p = Parcel.obtain()
        s.writeToParcel(p, 0)
        p.setDataPosition(0)
        assertEquals(s.seq, p.readLong())
        assertEquals(s.atMs, p.readLong())
        assertEquals(WidgetsState.SECTION_RANGE or WidgetsState.SECTION_CONNECTIONS, p.readInt())
        val rangeSize = p.readInt()
        p.setDataPosition(p.dataPosition() + rangeSize)
        val connSize = p.readInt()
        assertTrue(connSize > 0)
        p.setDataPosition(p.dataPosition() + connSize)
        assertEquals(p.dataSize(), p.dataPosition())
    }

    @Test
    fun aLongerConnectionsSectionIsReadAndItsNewFieldsSkipped() {
        val s = sample().apply { changed = WidgetsState.SECTION_CONNECTIONS }
        val p = Parcel.obtain()
        s.writeToParcel(p, 0)
        // a later core appended a field to the section
        val size = p.run { setDataPosition(20); readInt() }
        p.setDataPosition(p.dataSize())
        p.writeInt(99)
        p.setDataPosition(20); p.writeInt(size + 4)
        p.setDataPosition(0)
        val b = WidgetsState.CREATOR.createFromParcel(p)
        assertEquals(WidgetsState.SECTION_CONNECTIONS, b.changed)
        assertEquals(all, b.connRadios)
        assertEquals(64, b.wifiSignalPct)
        assertEquals(p.dataSize(), p.dataPosition())
    }

    @Test
    fun resetCopyAndDifferCoverTheSection() {
        val a = sample()
        val b = WidgetsState()
        assertEquals(0, b.connRadios)
        assertNull(b.wifiSsid)
        assertEquals(WidgetsState.UNKNOWN, b.wifiSignalPct)
        assertTrue(b.differingSections(a) and WidgetsState.SECTION_CONNECTIONS != 0)
        b.copyFrom(a, WidgetsState.SECTION_CONNECTIONS)
        assertEquals(0, b.differingSections(a) and WidgetsState.SECTION_CONNECTIONS)
        b.wifiSsid = "Other"
        assertEquals(WidgetsState.SECTION_CONNECTIONS, b.differingSections(a) and WidgetsState.SECTION_CONNECTIONS)
        b.copyFrom(a, WidgetsState.SECTION_CONNECTIONS)
        b.wifiSignalPct = 10
        assertEquals(WidgetsState.SECTION_CONNECTIONS, b.differingSections(a) and WidgetsState.SECTION_CONNECTIONS)
        b.reset(WidgetsState.SECTION_CONNECTIONS)
        assertEquals(0, b.connRadios)
        assertNull(b.wifiSsid)
        // the network's name stays out of the logs
        assertTrue(!a.toString().contains("Garage"))
    }
}
