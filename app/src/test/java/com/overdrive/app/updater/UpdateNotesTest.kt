package com.overdrive.app.updater

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * updnotice: the launcher's update sheet shows up to three plain lines of what's new, taken from the release notes the
 * updater already reads (GitHub's release body, in the release notes' own markdown).
 */
class UpdateNotesTest {
    private val v73 = """
        ## 🇴🇩 Overdrive Update v73.0: Muse, Your AI Agent for the Car, Voice With Any AI Provider & Steering-Wheel Key Capture

        ### 🏠 OverDrive Launcher

        - **Talk to OverDrive** — A talk control in the dock, on home tiles, in the header, on the bar and on the Drive screen starts the voice assistant and shows when it's listening.
        - **Opens again on DiLink 5** — Fixed a black screen when the launcher starts on some DiLink 5 head units.
        - **Less work while parked** — The 3D car stops turning on its own when the car is off and the home is left alone.
        - **Music card** — Always shows the track that's playing.
    """.trimIndent()

    @Test
    fun boldTitlesOfTheFirstBulletsAreTheHighlights() {
        assertArrayEquals(arrayOf("Talk to OverDrive", "Opens again on DiLink 5", "Less work while parked"),
            UpdateNotes.highlights(v73))
    }

    @Test
    fun plainBulletsAreCutAtTheirDash() {
        val body = "- Faster start — the home opens before the cameras\n* Quieter logs: fewer lines while parked\n" +
            "• A bullet whose words run on with no dash at all"
        assertArrayEquals(arrayOf("Faster start", "Quieter logs", "A bullet whose words run on with no dash at all"),
            UpdateNotes.highlights(body))
    }

    @Test
    fun markdownIsStripped() {
        assertArrayEquals(arrayOf("See the Muse setup guide and code"),
            UpdateNotes.highlights("- See the [Muse setup guide](https://example.org/guide) and `code`"))
        assertEquals("Some bold and underlined words", UpdateNotes.highlights("- Some **bold** and __underlined__ words")[0])
    }

    @Test
    fun longLinesAreCutWithAnEllipsis() {
        val line = UpdateNotes.highlights("- " + "word ".repeat(60))[0]
        assertTrue(line.length <= 96)
        assertTrue(line.endsWith("…"))
    }

    @Test
    fun noBulletsFallsBackToTheTitle() {
        assertArrayEquals(arrayOf("Faster cameras"),
            UpdateNotes.highlights("## 🇴🇩 Overdrive Update v73.1: Faster cameras\n\nSome text about it."))
        assertArrayEquals(arrayOf("Just one paragraph of notes."), UpdateNotes.highlights("\n\nJust one paragraph of notes.\n"))
    }

    @Test
    fun nothingUsefulIsNoLines() {
        assertEquals(0, UpdateNotes.highlights(null).size)
        assertEquals(0, UpdateNotes.highlights("").size)
        assertEquals(0, UpdateNotes.highlights("  \n---\n  ").size)
        assertEquals(0, UpdateNotes.hash(arrayOf()))
    }

    @Test
    fun duplicatesAreDropped() {
        assertArrayEquals(arrayOf("Fix", "Other"),
            UpdateNotes.highlights("- **Fix** — one\n- **Fix** — two\n- **Other** — three"))
    }

    @Test
    fun hashFollowsTheLines() {
        val a = UpdateNotes.hash(arrayOf("Talk to OverDrive", "Faster cameras"))
        assertEquals(a, UpdateNotes.hash(arrayOf("Talk to OverDrive", "Faster cameras")))
        assertNotEquals(a, UpdateNotes.hash(arrayOf("Talk to OverDrive", "Faster camera")))
        assertNotEquals(0, a)
        // String.hashCode of "" is 0: a set that hashes to 0 still says it has lines
        assertNotEquals(0, UpdateNotes.hash(arrayOf("")))
    }
}
