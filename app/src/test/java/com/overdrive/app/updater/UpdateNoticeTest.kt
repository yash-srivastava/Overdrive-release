package com.overdrive.app.updater

import com.overdrive.rails.widgets.WidgetsState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * updnotice: the newer Braveheart release core offers the launcher. Only an official Braveheart core with automatic
 * updates off offers one, outside public mode and a hidden Service Mode visit; only a strictly newer Braveheart release
 * is one; what core keeps of it survives a restart and junk doesn't; an install's progress reads as the progress file
 * names it, and goes stale.
 */
class UpdateNoticeTest {
    private val min = 60_000L

    @Test
    fun offersOnlyOnAnOfficialBraveheartCoreWithAutoInstallOff() {
        assertTrue(UpdateNotice.offers(true, "braveheart-v73.0", "braveheart", false, false, false))
        // a contributor's core, or any build signed with another key
        assertFalse(UpdateNotice.offers(false, "braveheart-v73.0", "braveheart", false, false, false))
        // an Alpha build, a contributor's test build of a PR, a label that isn't one
        assertFalse(UpdateNotice.offers(true, "alpha-v72.1", "braveheart", false, false, false))
        assertFalse(UpdateNotice.offers(true, "braveheart-v73.0-pr2401", "braveheart", false, false, false))
        assertFalse(UpdateNotice.offers(true, "v73.0", "braveheart", false, false, false))
        assertFalse(UpdateNotice.offers(true, null, "braveheart", false, false, false))
        // the owner picked Alpha, has automatic updates on (they update anyway), public mode, a hidden Service Mode visit
        assertFalse(UpdateNotice.offers(true, "braveheart-v73.0", "alpha", false, false, false))
        assertFalse(UpdateNotice.offers(true, "braveheart-v73.0", "braveheart", true, false, false))
        assertFalse(UpdateNotice.offers(true, "braveheart-v73.0", "braveheart", false, true, false))
        assertFalse(UpdateNotice.offers(true, "braveheart-v73.0", "braveheart", false, false, true))
    }

    @Test
    fun onlyAStrictlyNewerBraveheartReleaseIsOffered() {
        assertEquals("73.1", UpdateNotice.newer("braveheart-v73.0", "braveheart-v73.1"))
        assertEquals("74", UpdateNotice.newer("braveheart-v73.0", "braveheart-v74"))
        assertEquals("73.0.1", UpdateNotice.newer("braveheart-v73.0", "braveheart-v73.0.1"))
        assertEquals("73.10", UpdateNotice.newer("braveheart-v73.9", "braveheart-v73.10"))
        assertNull(UpdateNotice.newer("braveheart-v73.0", "braveheart-v73.0"))
        assertNull(UpdateNotice.newer("braveheart-v73.1", "braveheart-v73.0"))
        assertNull(UpdateNotice.newer("braveheart-v73.0", "alpha-v74.0"))
        assertNull(UpdateNotice.newer("braveheart-v73.0", "unknown"))
        assertNull(UpdateNotice.newer("braveheart-v73.0", null))
        assertNull(UpdateNotice.newer("alpha-v72.0", "braveheart-v73.0"))
    }

    @Test
    fun aKeptOfferNoLongerNewerIsDropped() {
        val offer = UpdateNotice.Offer("73.1", arrayOf("Talk to OverDrive"))
        assertTrue(UpdateNotice.stillNewer(offer, "braveheart-v73.0"))
        // the update landed (or a newer build was put on by hand): nothing to offer
        assertFalse(UpdateNotice.stillNewer(offer, "braveheart-v73.1"))
        assertFalse(UpdateNotice.stillNewer(offer, "braveheart-v74.0"))
        assertFalse(UpdateNotice.stillNewer(null, "braveheart-v73.0"))
    }

    @Test
    fun theKeptOfferSurvivesAndJunkIsIgnored() {
        val offer = UpdateNotice.Offer("73.1", arrayOf("Talk to OverDrive", "Faster cameras"))
        val back = UpdateNotice.decode(UpdateNotice.encode(offer))!!
        assertEquals("73.1", back.version)
        assertArrayEquals(arrayOf("Talk to OverDrive", "Faster cameras"), back.lines)
        assertEquals(offer.notesHash, back.notesHash)
        for (s in listOf(null, "", "{", "[]", "{\"v\":\"x\"}", "{\"l\":[\"a\"]}",
                "{\"v\":\"73.1\",\"l\":[\"" + "x".repeat(4000) + "\"]}")) {
            assertNull("$s", UpdateNotice.decode(s))
        }
        // lines that aren't a list are no lines; more than three are three, each cleaned again
        assertEquals(0, UpdateNotice.decode("{\"v\":\"73.1\",\"l\":\"no\"}")!!.lines.size)
        val many = UpdateNotice.decode("{\"v\":\"73.1\",\"l\":[\"a\\nb\",\" \",\"c\",\"d\",\"e\"]}")!!
        assertArrayEquals(arrayOf("a b", "c", "d"), many.lines)
    }

    @Test
    fun progressPhasesMapAsTheProgressFileNamesThem() {
        assertEquals(WidgetsState.UPDATE_QUEUED, UpdateNotice.phaseOf("queued"))
        assertEquals(WidgetsState.UPDATE_DOWNLOADING, UpdateNotice.phaseOf("downloading"))
        assertEquals(WidgetsState.UPDATE_VERIFYING, UpdateNotice.phaseOf("verifying"))
        assertEquals(WidgetsState.UPDATE_INSTALLING, UpdateNotice.phaseOf("stopping_daemons"))
        assertEquals(WidgetsState.UPDATE_INSTALLING, UpdateNotice.phaseOf("installing"))
        assertEquals(WidgetsState.UPDATE_FAILED, UpdateNotice.phaseOf("error"))
        assertEquals(WidgetsState.UPDATE_IDLE, UpdateNotice.phaseOf("idle"))
        assertEquals(WidgetsState.UPDATE_IDLE, UpdateNotice.phaseOf(null))
        assertEquals(WidgetsState.UPDATE_IDLE, UpdateNotice.phaseOf("a later phase"))
    }

    @Test
    fun aFailureShowsWhyAsTheAppDoes() {
        // GET_UPDATE_PROGRESS's rule: the error's own words, the storage one in the app's language
        assertEquals("Download failed: HTTP 404",
            UpdateNotice.shownMessage("Update failed", "Download failed: HTTP 404", "Storage is low"))
        assertEquals("Storage is low", UpdateNotice.shownMessage("Update failed",
            "Not enough storage to update Overdrive. Free space on the head unit and try again.", "Storage is low"))
        assertEquals("Downloading update… 42%", UpdateNotice.shownMessage("Downloading update… 42%", null, "Storage is low"))
        assertEquals("Verifying…", UpdateNotice.shownMessage("Verifying…", "", "Storage is low"))
    }

    @Test
    fun progressGoesStale() {
        val t0 = 1_000_000L
        val downloading = UpdateNotice.Progress(WidgetsState.UPDATE_DOWNLOADING, 40, "Downloading", t0)
        assertSame(downloading, UpdateNotice.fresh(downloading, t0 + 4 * min))
        assertNull(UpdateNotice.fresh(downloading, t0 + 6 * min))
        val failed = UpdateNotice.Progress(WidgetsState.UPDATE_FAILED, -1, "No network", t0)
        assertSame(failed, UpdateNotice.fresh(failed, t0 + 9 * min))
        assertNull(UpdateNotice.fresh(failed, t0 + 11 * min))
        assertNull(UpdateNotice.fresh(UpdateNotice.Progress(WidgetsState.UPDATE_IDLE, -1, "", t0), t0))
        assertNull(UpdateNotice.fresh(null, t0))
    }
}
