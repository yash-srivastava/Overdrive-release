package com.overdrive.glasskit.card

import com.overdrive.glasskit.R
import org.junit.Assert.assertEquals
import org.junit.Test

/** Car controls: a refused tap says the car's own words when it gave some, else the tile's own for that outcome. */
class ControlNoteTest {
    private val words: (Int) -> String = { id ->
        when (id) {
            R.string.glass_card_parked_only -> "Parked only"
            R.string.ct_locked -> "Locked by a mode"
            R.string.glass_card_not_on_car -> "Not on this car"
            R.string.glass_card_not_connected -> "Not connected"
            R.string.glass_card_not_confirmed -> "Not confirmed"
            else -> "?"
        }
    }

    @Test
    fun theCarsOwnWordsComeFirst() {
        assertEquals("Climate is off", ControlFace.noteOf(CardOutcome.REVERTED, "Climate is off", words))
        assertEquals("Already charging", ControlFace.noteOf(CardOutcome.REVERTED, " Already charging\n", words))
        assertEquals("Not while driving", ControlFace.noteOf(CardOutcome.BLOCKED, "Not while driving", words))
    }

    @Test
    fun withoutThemEachOutcomeHasItsOwn() {
        assertEquals("Not confirmed", ControlFace.noteOf(CardOutcome.REVERTED, null, words))
        assertEquals("Parked only", ControlFace.noteOf(CardOutcome.BLOCKED, "", words))
        assertEquals("Locked by a mode", ControlFace.noteOf(CardOutcome.LOCKED, null, words))
        assertEquals("Not on this car", ControlFace.noteOf(CardOutcome.UNSUPPORTED, null, words))
        assertEquals("Not connected", ControlFace.noteOf(CardOutcome.UNAVAILABLE, null, words))
        // never a link, never a paragraph
        assertEquals("Not confirmed", ControlFace.noteOf(CardOutcome.REVERTED, "see https://example.com", words))
        assertEquals("Not confirmed", ControlFace.noteOf(CardOutcome.REVERTED, "x".repeat(65), words))
    }
}
