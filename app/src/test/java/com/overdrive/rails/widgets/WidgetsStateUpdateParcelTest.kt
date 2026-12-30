package com.overdrive.rails.widgets

import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * updnotice: the update section (contract 10) on the wire, between cores and launchers of different ages (the unit
 * tests' byte-exact Parcel stand-in): new to new, an older core that never sends it (no notice, never a guessed one), an
 * older launcher that skips it by its size, a later core's longer section, and junk cleaned on the way in.
 */
class WidgetsStateUpdateParcelTest {
    private fun sample(): WidgetsState = WidgetsState().apply {
        calibratedKm = 412
        updateVersion = "73.1"
        updateNotes = 0x1a2b
        updateLineCount = 2
        updateLines[0] = "Talk to OverDrive"
        updateLines[1] = "Faster cameras"
        updatePhase = WidgetsState.UPDATE_DOWNLOADING
        updatePercent = 42
        updateMessage = "Downloading update… 42%"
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
    fun aNewCoreAndANewLauncherAgreeOnTheUpdate() {
        val a = sample().apply { changed = WidgetsState.SECTIONS_ALL }
        val b = roundTrip(a)
        assertEquals(WidgetsState.SECTIONS_ALL, b.changed)
        assertEquals(0, b.differingSections(a))
        assertEquals("73.1", b.updateVersion)
        assertEquals(0x1a2b, b.updateNotes)
        assertEquals(2, b.updateLineCount)
        assertEquals("Talk to OverDrive", b.updateLines[0])
        assertEquals("Faster cameras", b.updateLines[1])
        assertNull(b.updateLines[2])
        assertEquals(WidgetsState.UPDATE_DOWNLOADING, b.updatePhase)
        assertEquals(42, b.updatePercent)
        assertEquals("Downloading update… 42%", b.updateMessage)
    }

    @Test
    fun anOlderCoreSendsNoUpdateAndNothingShows() {
        // a core of contract 9 writes its thirteen sections and nothing more
        val old = sample().apply { changed = (1 shl 13) - 1 }
        val b = roundTrip(old)
        assertEquals((1 shl 13) - 1, b.changed)
        assertEquals(412, b.calibratedKm)
        assertNull(b.updateVersion)
        assertEquals(0, b.updateNotes)
        assertEquals(0, b.updateLineCount)
        assertEquals(WidgetsState.UPDATE_IDLE, b.updatePhase)
        assertEquals(WidgetsState.UNKNOWN, b.updatePercent)
        assertNull(b.updateMessage)
    }

    @Test
    fun anOlderLauncherSkipsTheSectionBySize() {
        // what a contract-9 reader does with bit 13: open it by its size prefix and move past it, as with any unknown bit
        val s = sample().apply { changed = WidgetsState.SECTION_RANGE or WidgetsState.SECTION_UPDATE }
        val p = Parcel.obtain()
        s.writeToParcel(p, 0)
        p.setDataPosition(0)
        assertEquals(s.seq, p.readLong())
        assertEquals(s.atMs, p.readLong())
        assertEquals(WidgetsState.SECTION_RANGE or WidgetsState.SECTION_UPDATE, p.readInt())
        val rangeSize = p.readInt()
        p.setDataPosition(p.dataPosition() + rangeSize)
        val updateSize = p.readInt()
        assertTrue(updateSize > 0)
        p.setDataPosition(p.dataPosition() + updateSize)
        assertEquals(p.dataSize(), p.dataPosition())
    }

    @Test
    fun aLongerUpdateSectionIsReadAndItsNewFieldsSkipped() {
        val s = sample().apply { changed = WidgetsState.SECTION_UPDATE }
        val p = Parcel.obtain()
        s.writeToParcel(p, 0)
        // a later core appended a field to the section
        val size = p.run { setDataPosition(20); readInt() }
        p.setDataPosition(p.dataSize())
        p.writeInt(77)
        p.setDataPosition(20); p.writeInt(size + 4)
        p.setDataPosition(0)
        val b = WidgetsState.CREATOR.createFromParcel(p)
        assertEquals(WidgetsState.SECTION_UPDATE, b.changed)
        assertEquals("73.1", b.updateVersion)
        assertEquals("Downloading update… 42%", b.updateMessage)
        assertEquals(p.dataSize(), p.dataPosition())
    }

    @Test
    fun junkIsCleanedOnTheWayIn() {
        // what no core sends: a malformed version, five lines (one blank, one huge, one on two lines), a phase and a
        // percent out of range, an endless message
        val p = Parcel.obtain()
        p.writeLong(5L); p.writeLong(6L); p.writeInt(WidgetsState.SECTION_UPDATE)
        val start = p.dataPosition()
        p.writeInt(0)
        p.writeString("x.1"); p.writeInt(7)
        p.writeInt(5)
        p.writeString("a\nb"); p.writeString("y".repeat(200)); p.writeString("  "); p.writeString("four"); p.writeString("five")
        p.writeInt(99); p.writeInt(150); p.writeString("m".repeat(300))
        val end = p.dataPosition()
        p.setDataPosition(start); p.writeInt(end - start - 4)
        p.setDataPosition(0)
        val b = WidgetsState.CREATOR.createFromParcel(p)
        assertNull(b.updateVersion)
        assertEquals(3, b.updateLineCount)
        assertEquals("a b", b.updateLines[0])
        assertEquals(WidgetsContract.UPDATE_LINE_MAX, b.updateLines[1].length)
        assertTrue(b.updateLines[1].endsWith("…"))
        assertEquals("four", b.updateLines[2])
        assertEquals(WidgetsState.UPDATE_IDLE, b.updatePhase)
        assertEquals(WidgetsState.UNKNOWN, b.updatePercent)
        assertEquals(WidgetsContract.UPDATE_MESSAGE_MAX, b.updateMessage!!.length)
        assertEquals(p.dataSize(), p.dataPosition())
    }

    @Test
    fun aCountTheSectionCannotHoldStopsAtItsEnd() {
        val p = Parcel.obtain()
        p.writeLong(5L); p.writeLong(6L); p.writeInt(WidgetsState.SECTION_UPDATE)
        val start = p.dataPosition()
        p.writeInt(0)
        p.writeString("73.1"); p.writeInt(1)
        p.writeInt(Int.MAX_VALUE)
        p.writeString("only one")
        val end = p.dataPosition()
        p.setDataPosition(start); p.writeInt(end - start - 4)
        p.setDataPosition(0)
        val b = WidgetsState.CREATOR.createFromParcel(p)
        assertEquals("73.1", b.updateVersion)
        assertEquals(1, b.updateLineCount)
        assertEquals("only one", b.updateLines[0])
        assertEquals(WidgetsState.UPDATE_IDLE, b.updatePhase)
        assertEquals(p.dataSize(), p.dataPosition())
    }

    @Test
    fun resetCopyAndDifferCoverTheSection() {
        val a = sample()
        val b = WidgetsState()
        assertNull(b.updateVersion)
        assertEquals(WidgetsState.UPDATE_IDLE, b.updatePhase)
        assertTrue(b.differingSections(a) and WidgetsState.SECTION_UPDATE != 0)
        b.copyFrom(a, WidgetsState.SECTION_UPDATE)
        assertEquals(0, b.differingSections(a) and WidgetsState.SECTION_UPDATE)
        b.updatePercent = 43
        assertEquals(WidgetsState.SECTION_UPDATE, b.differingSections(a) and WidgetsState.SECTION_UPDATE)
        b.copyFrom(a, WidgetsState.SECTION_UPDATE)
        b.updateLines[1] = "Other"
        assertEquals(WidgetsState.SECTION_UPDATE, b.differingSections(a) and WidgetsState.SECTION_UPDATE)
        b.reset(WidgetsState.SECTION_UPDATE)
        assertNull(b.updateVersion)
        assertEquals(0, b.updateLineCount)
        assertNull(b.updateLines[0])
        assertEquals(WidgetsState.UNKNOWN, b.updatePercent)
        assertNull(b.updateMessage)
    }

    @Test
    fun theContractNamesTheUpdate() {
        assertEquals("update", WidgetsContract.actionName(WidgetsContract.ACTION_UPDATE))
        for (v in listOf("73.1", "74", "73.0.1", "1.2.3.4")) assertTrue(v, WidgetsContract.validUpdateVersion(v))
        for (v in listOf(null, "", "v73.1", "73.1-pr2", "1.2.3.4.5", "73.1 ", "12345.1", ".1", "1.")) {
            assertFalse("$v", WidgetsContract.validUpdateVersion(v))
        }
        assertNull(WidgetsContract.updateText(null, 10))
        assertNull(WidgetsContract.updateText(" \n\t ", 10))
        assertEquals("a b c", WidgetsContract.updateText(" a\r\nb\tc ", 10))
        assertEquals("abcdefghi…", WidgetsContract.updateText("abcdefghijklmnop", 10))
        assertEquals("abcdefghij", WidgetsContract.updateText("abcdefghij", 10))
    }
}
