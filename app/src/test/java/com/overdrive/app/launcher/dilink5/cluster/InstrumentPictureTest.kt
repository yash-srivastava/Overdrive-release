package com.overdrive.app.launcher.dilink5.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The setting at Full does not say what the driver sees (log 79AY6SGA: BYD's own picture the whole time). The instrument does,
 * through BYD's cluster service: whether it lets the head unit's picture through.
 */
class InstrumentPictureTest {
    private val picture = InstrumentPicture()
    private val at = 100_000L

    @Test
    fun nothingReportedIsNoEvidence() {
        // A build whose service passes nothing on, or an app that could not subscribe: the size alone counts, as before.
        for (mode in listOf(-1, 1, 2, 3, 4)) assertEquals(mode, picture.shown(mode, at))
        picture.asked(at)
        assertEquals(4, picture.shown(4, at + 60_000L))
    }

    @Test
    fun aFullThatKeepsTheInstrumentsOwnPictureIsNotFull() {
        for (own in 2..7) {
            picture.reported(own)
            assertEquals("$own", InstrumentPicture.HIDDEN, picture.shown(4, at))
            // Another size is another size, whatever is on it.
            for (mode in listOf(-1, 1, 2, 3)) assertEquals("$own", mode, picture.shown(mode, at))
        }
        picture.reported(1)
        assertEquals(4, picture.shown(4, at + 20L))
    }

    @Test
    fun theInstrumentHasAMomentToAnswer() {
        // Told that a map is open: until it answers, its last word says neither that our picture is there nor that it is not.
        picture.reported(7)
        picture.asked(at + 1_000L)
        assertNull(picture.shown(4, at + 1_600L))
        assertEquals("another size still says so", 1, picture.shown(1, at + 1_600L))
        assertEquals("no answer", InstrumentPicture.HIDDEN, picture.shown(4, at + 1_700L))
        picture.asked(at + 2_000L)
        picture.reported(2)
        assertNull("the size comes before the map", picture.shown(4, at + 2_100L))
        picture.reported(1)
        assertEquals(4, picture.shown(4, at + 2_160L))
        assertEquals(4, picture.shown(4, at + 60_000L))
    }

    @Test
    fun aWordNobodyHeardTheEndOfIsForgotten() {
        // A new start, or a link that was cut and is back: what the instrument said before says nothing about now.
        picture.reported(7)
        picture.forget()
        assertEquals(4, picture.shown(4, at))
        assertEquals("news again", "The instrument shows: map closed (7)", picture.reported(7))
    }

    @Test
    fun onlyNewsIsLogged() {
        assertEquals("The instrument shows: picture not let through (2)", picture.reported(2))
        assertNull(picture.reported(2))
        assertEquals("The instrument shows: picture let through (1)", picture.reported(1))
        assertEquals("The instrument shows: map closed (7)", picture.reported(7))
        // Nothing it could mean is known: no evidence, and no line of what else came.
        assertNull(picture.reported(0))
        assertNull(picture.reported(42))
        assertEquals(InstrumentPicture.HIDDEN, picture.shown(4, at + 6L))
    }
}
