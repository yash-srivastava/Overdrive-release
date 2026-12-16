package com.overdrive.rails.widgets

import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The dashcam recording section (contract 4) on the wire, between cores and launchers of different ages (the unit
 * tests' byte-exact Parcel stand-in): new to new, an older core that never sends it (the home's recording controls
 * then have no state, never a guessed one), an older launcher that skips it by its size, and a later core's longer
 * section.
 */
class WidgetsStateRecordingParcelTest {
    private fun sample(): WidgetsState = WidgetsState().apply {
        calibratedKm = 412
        recMode = WidgetsContract.REC_MODE_PROXIMITY
        recStatus = WidgetsState.REC_ARMED
        overlayCamera = WidgetsState.NO
        overlayReplay = WidgetsState.YES
        overlayTrip = WidgetsState.YES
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
    fun aNewCoreAndANewLauncherAgreeOnTheRecording() {
        val a = sample().apply { changed = WidgetsState.SECTIONS_ALL }
        val b = roundTrip(a)
        assertEquals(WidgetsState.SECTIONS_ALL, b.changed)
        assertEquals(0, b.differingSections(a))
        assertEquals(WidgetsContract.REC_MODE_PROXIMITY, b.recMode)
        assertEquals(WidgetsState.REC_ARMED, b.recStatus)
        assertEquals(WidgetsState.NO, b.overlayCamera)
        assertEquals(WidgetsState.YES, b.overlayTrip)
    }

    @Test
    fun aCoreWithoutARecordingManagerSaysSo() {
        val a = sample().apply { recMode = null; recStatus = WidgetsState.UNKNOWN; changed = WidgetsState.SECTION_RECORDING }
        val b = roundTrip(a)
        assertEquals(WidgetsState.SECTION_RECORDING, b.changed)
        assertNull(b.recMode)
        assertEquals(WidgetsState.UNKNOWN, b.recStatus)
        assertEquals(WidgetsState.NO, b.overlayCamera)
    }

    @Test
    fun anOlderCoreSendsNoRecordingAndItStaysUnknown() {
        // a core of contract 3 writes its eight sections and nothing more
        val old = sample().apply { changed = (1 shl 8) - 1 }
        val b = roundTrip(old)
        assertEquals((1 shl 8) - 1, b.changed)
        assertEquals(412, b.calibratedKm)
        assertNull(b.recMode)
        assertEquals(WidgetsState.UNKNOWN, b.recStatus)
        assertEquals(WidgetsState.UNKNOWN, b.overlayCamera)
    }

    @Test
    fun anOlderLauncherSkipsTheSectionBySize() {
        // what a contract-3 reader does with bit 8: open it by its size prefix and move past it, as with any unknown bit
        val s = sample().apply { changed = WidgetsState.SECTION_RANGE or WidgetsState.SECTION_RECORDING }
        val p = Parcel.obtain()
        s.writeToParcel(p, 0)
        p.setDataPosition(0)
        assertEquals(s.seq, p.readLong())
        assertEquals(s.atMs, p.readLong())
        assertEquals(WidgetsState.SECTION_RANGE or WidgetsState.SECTION_RECORDING, p.readInt())
        val rangeSize = p.readInt()
        p.setDataPosition(p.dataPosition() + rangeSize)
        val recSize = p.readInt()
        assertTrue(recSize > 0)
        p.setDataPosition(p.dataPosition() + recSize)
        assertEquals(p.dataSize(), p.dataPosition())
    }

    @Test
    fun aLongerRecordingSectionIsReadAndItsNewFieldsSkipped() {
        val s = sample().apply { changed = WidgetsState.SECTION_RECORDING }
        val p = Parcel.obtain()
        s.writeToParcel(p, 0)
        // a later core appended a field to the section
        val size = p.run { setDataPosition(20); readInt() }
        p.setDataPosition(p.dataSize())
        p.writeInt(77)
        p.setDataPosition(20); p.writeInt(size + 4)
        p.setDataPosition(0)
        val b = WidgetsState.CREATOR.createFromParcel(p)
        assertEquals(WidgetsState.SECTION_RECORDING, b.changed)
        assertEquals(WidgetsContract.REC_MODE_PROXIMITY, b.recMode)
        assertEquals(WidgetsState.YES, b.overlayTrip)
        assertEquals(p.dataSize(), p.dataPosition())
    }

    @Test
    fun aShorterRecordingSectionLeavesTheRestUnknown() {
        val p = Parcel.obtain()
        p.writeLong(5L); p.writeLong(6L); p.writeInt(WidgetsState.SECTION_RECORDING)
        val start = p.dataPosition()
        p.writeInt(0)
        p.writeString(WidgetsContract.REC_MODE_CONTINUOUS)
        val end = p.dataPosition()
        p.setDataPosition(start); p.writeInt(end - start - 4)
        p.setDataPosition(0)
        val b = WidgetsState.CREATOR.createFromParcel(p)
        assertEquals(WidgetsContract.REC_MODE_CONTINUOUS, b.recMode)
        assertEquals(WidgetsState.UNKNOWN, b.recStatus)
        assertEquals(WidgetsState.UNKNOWN, b.overlayCamera)
    }

    @Test
    fun resetCopyAndDifferCoverTheSection() {
        val a = sample()
        val b = WidgetsState()
        assertNull(b.recMode)
        assertEquals(WidgetsState.UNKNOWN, b.recStatus)
        assertTrue(b.differingSections(a) and WidgetsState.SECTION_RECORDING != 0)
        b.copyFrom(a, WidgetsState.SECTION_RECORDING)
        assertEquals(0, b.differingSections(a) and WidgetsState.SECTION_RECORDING)
        b.overlayCamera = WidgetsState.YES
        assertEquals(WidgetsState.SECTION_RECORDING, b.differingSections(a) and WidgetsState.SECTION_RECORDING)
        b.copyFrom(a, WidgetsState.SECTION_RECORDING)
        b.recMode = WidgetsContract.REC_MODE_NONE
        assertEquals(WidgetsState.SECTION_RECORDING, b.differingSections(a) and WidgetsState.SECTION_RECORDING)
        b.reset(WidgetsState.SECTION_RECORDING)
        assertNull(b.recMode)
        assertEquals(WidgetsState.UNKNOWN, b.overlayTrip)
    }

    @Test
    fun theContractNamesCoresModesAndSwitches() {
        for (m in listOf("NONE", "CONTINUOUS", "DRIVE_MODE", "PROXIMITY_GUARD")) assertTrue(WidgetsContract.validRecordingMode(m))
        for (m in listOf(null, "", "none", "SENTRY", "CONTINUOUS ")) assertEquals(false, WidgetsContract.validRecordingMode(m))
        for (k in listOf("cameraVisible", "replayVisible", "tripVisible")) assertTrue(WidgetsContract.validOverlaySwitch(k))
        for (k in listOf(null, "", "iconOpacity", "chipOpacity", "camera")) assertEquals(false, WidgetsContract.validOverlaySwitch(k))
        assertEquals("recording-mode", WidgetsContract.actionName(WidgetsContract.ACTION_RECORDING_MODE))
        assertEquals("status-overlay", WidgetsContract.actionName(WidgetsContract.ACTION_STATUS_OVERLAY))
    }
}
