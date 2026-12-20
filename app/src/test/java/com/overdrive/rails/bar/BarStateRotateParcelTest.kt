package com.overdrive.rails.bar

import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The bar's Rotate screen key reads whether this head unit's screen turns from core's BarState (the unit tests'
 * byte-exact Parcel stand-in): new to new, and an older core, which never says, reads as "doesn't".
 */
class BarStateRotateParcelTest {
    private fun roundTrip(write: (Parcel) -> Unit): BarState {
        val p = Parcel.obtain()
        write(p)
        val bytes = p.marshall()
        val q = Parcel.obtain()
        q.unmarshall(bytes, 0, bytes.size)
        q.setDataPosition(0)
        return BarState.CREATOR.createFromParcel(q)
    }

    @Test
    fun aNewCoreSaysWhetherTheScreenTurns() {
        for (v in intArrayOf(BarContract.SCREEN_ROTATE_TOGGLE, BarContract.SCREEN_ROTATE_NONE)) {
            val s = BarState().apply {
                screenRotate = v; screenOff = BarContract.SCREEN_OFF_BACKLIGHT; sinceMs = 42L
                seatMemory = BarContract.SEAT_MEMORY_DRIVER
                topReason = "why"; heldTaps = 3; nativeMode = BarContract.NATIVE_SHOWN
                fitPx = 90
            }
            val back = roundTrip { s.writeToParcel(it, 0) }
            assertEquals(v, back.screenRotate)
            // lv2-reverseshown: the taps core held off over BYD's camera view in R, after the top band's fields
            assertEquals(3, back.heldTaps)
            assertEquals(3, back.copy().heldTaps)
            assertEquals(BarContract.NATIVE_SHOWN, back.nativeMode)
            assertEquals(BarContract.NATIVE_SHOWN, back.copy().nativeMode)
            // lv2-reverseseam: the bar drawn at BYD's bar's height along the band's bottom, last
            assertEquals(90, back.fitPx)
            assertEquals(90, back.copy().fitPx)
            assertEquals("why", back.topReason)
            // lv2-seatmem: whether the car has seat memory, after it
            assertEquals(BarContract.SEAT_MEMORY_DRIVER, back.seatMemory)
            assertEquals(BarContract.SEAT_MEMORY_DRIVER, back.copy().seatMemory)
            assertEquals(BarContract.SCREEN_OFF_BACKLIGHT, back.screenOff)
            assertEquals(42L, back.sinceMs)
            assertEquals(v, back.copy().screenRotate)
        }
    }

    @Test
    fun anOlderCoreReadsAsAScreenThatDoesntTurn() {
        // A version 4 core's state ends at screenOff.
        val back = roundTrip { p ->
            val start = BarParcels.begin(p)
            p.writeInt(4) // version
            for (i in 0 until 4) p.writeInt(0) // phase, platform, bydBar, bydState
            p.writeString(null) // bydOwner
            for (i in 0 until 6) p.writeInt(0) // bydHeightPx, bandPx, autoHidden, revealed, expanded, journalHeld
            for (i in 0 until 3) p.writeInt(0) // display size and density
            p.writeString(null) // reason
            p.writeLong(7L) // sinceMs
            p.writeInt(BarContract.SCREEN_OFF_BACKLIGHT) // screenOff
            BarParcels.end(p, start)
        }
        assertEquals(4, back.version)
        assertEquals(7L, back.sinceMs)
        assertEquals(BarContract.SCREEN_OFF_BACKLIGHT, back.screenOff)
        assertEquals(BarContract.SCREEN_ROTATE_NONE, back.screenRotate)
        // lv2-seatmem: and as a car whose seat memory the launcher can't reach (the key keeps its Saved seats page)
        assertEquals(BarContract.SEAT_MEMORY_NONE, back.seatMemory)
        // lv2-reverseshown: and as no tap held off, ever (the launcher never says why a tap did nothing)
        assertEquals(0, back.heldTaps)
        assertEquals(BarContract.NATIVE_NONE, back.nativeMode)
        // lv2-reverseseam: and as a bar that fills its band
        assertEquals(0, back.fitPx)
    }

    @Test
    fun aVersion8CoreReadsAsABarThatFillsItsBand() {
        // A version 8 core's state ends at nativeMode: what our bar does over BYD's camera view, no fitPx after it.
        val s = BarState().apply { version = 8; nativeMode = BarContract.NATIVE_SHOWN; heldTaps = 2 }
        val back = roundTrip { p ->
            val start = BarParcels.begin(p)
            p.writeInt(s.version)
            for (i in 0 until 4) p.writeInt(0) // phase, platform, bydBar, bydState
            p.writeString(null) // bydOwner
            for (i in 0 until 6) p.writeInt(0) // bydHeightPx, bandPx, autoHidden, revealed, expanded, journalHeld
            for (i in 0 until 3) p.writeInt(0) // display size and density
            p.writeString(null) // reason
            p.writeLong(0L) // sinceMs
            for (i in 0 until 3) p.writeInt(0) // screenOff, screenRotate, seatMemory
            for (i in 0 until 7) p.writeInt(0) // topSupport, topPhase, topAside, top frame
            p.writeString(null) // topReason
            p.writeInt(s.heldTaps)
            p.writeInt(s.nativeMode)
            BarParcels.end(p, start)
        }
        assertEquals(8, back.version)
        assertEquals(2, back.heldTaps)
        assertEquals(BarContract.NATIVE_SHOWN, back.nativeMode)
        assertEquals(0, back.fitPx)
    }
}
