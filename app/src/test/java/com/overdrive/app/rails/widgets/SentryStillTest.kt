package com.overdrive.app.rails.widgets

import com.overdrive.app.rails.host.SentryEvent
import com.overdrive.app.ui.NavigateTarget
import com.overdrive.rails.VehicleSnapshot
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * lv2-sentry: the OverDrive Launcher's Sentry card still and clip: choosing the latest event, the still's cache name,
 * its gates and delivery rule, and the core app's navigate_to parsing.
 */
class SentryStillTest {
    private val id = "0123456789abcdef0123456789abcdef"
    private val other = "f".repeat(32)

    private fun row(id: String?, ts: Long = 1_764_870_000_000L) = JSONObject().put("timestamp", ts).also { if (id != null) it.put("id", id) }

    // ── the latest event ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun latestEventTakesItsKindIdTimeAndHeroFromTheNewestRow() {
        val e = SentryEvent.of(row(id).put("personCount", 2).put("vehicleCount", 1).put("heroThumbnailName", "event_20261204_184200.jpg"))!!
        assertEquals(VehicleSnapshot.EVENT_PERSON, e.kind)
        assertEquals("person", e.label)
        assertEquals(id, e.id)
        assertEquals(1_764_870_000_000L, e.atMs)
        assertTrue(e.hasHero)
    }

    @Test
    fun kindsFollowTheCardsPrecedence() {
        assertEquals(VehicleSnapshot.EVENT_BIKE, SentryEvent.of(row(id).put("bikeCount", 1).put("vehicleCount", 3))!!.kind)
        assertEquals(VehicleSnapshot.EVENT_VEHICLE, SentryEvent.of(row(id).put("vehicleCount", 1).put("animalCount", 2))!!.kind)
        assertEquals(VehicleSnapshot.EVENT_ANIMAL, SentryEvent.of(row(id).put("animalCount", 1))!!.kind)
        assertEquals(VehicleSnapshot.EVENT_MOTION, SentryEvent.of(row(id))!!.kind)
    }

    @Test
    fun aMalformedIdNamesNoClipAndNoRowNoEvent() {
        for (bad in listOf(null, "", "../../thumbs/x", id.uppercase(), id + "0", "$id/")) {
            val e = SentryEvent.of(row(bad))!!
            assertNull(bad, e.id)
            assertFalse(e.hasHero)
        }
        assertNull(SentryEvent.of(null))
    }

    @Test
    fun onlyTodaysLatestEventHasAStill() {
        val e = SentryEvent.of(row(id))
        assertEquals(id, SentryEvent.stillFor(3, e))
        assertEquals(id, SentryEvent.stillFor(1, e))
        assertNull(SentryEvent.stillFor(0, e))
        assertNull(SentryEvent.stillFor(VehicleSnapshot.UNKNOWN, e))
        assertNull(SentryEvent.stillFor(2, null))
    }

    @Test
    fun aNewEventIsReadAgainUntilItsHeroLandsOrItHadItsTime() {
        val bare = SentryEvent.of(row(id, 9L))
        val rich = SentryEvent.of(row(id, 9L).put("heroThumbnailName", "h.jpg"))
        assertTrue(SentryEvent.reread(true, rich, 0L))
        assertTrue(SentryEvent.reread(false, bare, 5_000L))
        assertFalse(SentryEvent.reread(false, rich, 5_000L))
        assertFalse(SentryEvent.reread(false, bare, SentryEvent.SETTLE_MS))
        assertFalse(SentryEvent.reread(false, null, 0L))
        assertFalse(SentryEvent.settled(bare, 5_000L))
        assertTrue(SentryEvent.settled(rich, 0L))
        assertTrue(SentryEvent.settled(null, 0L))
        // the same event read again keeps when it was first seen; another one does not
        assertTrue(SentryEvent.sameEvent(bare, rich))
        assertFalse(SentryEvent.sameEvent(bare, SentryEvent.of(row(other, 9L))))
        assertFalse(SentryEvent.sameEvent(bare, SentryEvent.of(row(id, 10L))))
        assertFalse(SentryEvent.sameEvent(null, bare))
        assertTrue(SentryEvent.sameEvent(null, null))
    }

    // ── the still's cache name ───────────────────────────────────────────────────────────────────────────────────

    @Test
    fun cardCopiesAreNamedByTheValidatedIdOnly() {
        assertEquals("card_$id.jpg", SentryStills.cardName(id))
        assertEquals(File("/thumbs", "card_$id.jpg"), SentryStills.cardFile(File("/thumbs"), id))
        for (bad in listOf(null, "", "../$id", id.uppercase(), id + "0", id.substring(1), "$id/..", "card_$id.jpg", "..")) {
            assertNull(bad, SentryStills.cardName(bad))
            assertNull(bad, SentryStills.cardFile(File("/thumbs"), bad))
        }
        assertNull(SentryStills.cardFile(null, id))
    }

    @Test
    fun onlyCardCopiesAreReadBackAsCardCopies() {
        assertEquals(id, SentryStills.cardId("card_$id.jpg"))
        // the Recordings page's own frame and anything else in its cache are never swept as card copies
        for (name in listOf("$id.jpg", "card_$id.png", "card_$id.jpg.tmp", "card_${id.uppercase()}.jpg",
                "card_../${id.substring(3)}.jpg", "card_.jpg", null)) {
            assertNull(name, SentryStills.cardId(name))
        }
    }

    // ── gates and delivery ───────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun stillsAreMadeOnlyWithoutARecordingAndWithoutHeat() {
        assertTrue(SentryStills.gateOpen(VehicleSnapshot.NO, VehicleSnapshot.THERMAL_NORMAL))
        assertTrue(SentryStills.gateOpen(VehicleSnapshot.NO, VehicleSnapshot.THERMAL_WARM))
        assertTrue(SentryStills.gateOpen(VehicleSnapshot.NO, VehicleSnapshot.UNKNOWN))
        assertFalse(SentryStills.gateOpen(VehicleSnapshot.YES, VehicleSnapshot.THERMAL_NORMAL))
        assertFalse(SentryStills.gateOpen(VehicleSnapshot.UNKNOWN, VehicleSnapshot.THERMAL_NORMAL))
        assertFalse(SentryStills.gateOpen(VehicleSnapshot.NO, VehicleSnapshot.THERMAL_HOT))
        assertFalse(SentryStills.gateOpen(VehicleSnapshot.NO, VehicleSnapshot.THERMAL_CRITICAL))
    }

    @Test
    fun onlyTheEventCoreNamedIsHandedOut() {
        assertTrue(SentryStills.servable(id, id))
        assertFalse(SentryStills.servable(other, id))
        assertFalse(SentryStills.servable(id, null))
        assertFalse(SentryStills.servable(null, null))
        assertFalse(SentryStills.servable("../$id", "../$id"))
        assertFalse(SentryStills.servable(id.uppercase(), id.uppercase()))
    }

    @Test
    fun stillsAreScaledDownToTheCardWidthAndNeverUp() {
        assertArrayEquals(intArrayOf(480, 360), SentryStills.scaledSize(640, 480, 480))
        assertArrayEquals(intArrayOf(480, 480), SentryStills.scaledSize(640, 640, 480))
        assertArrayEquals(intArrayOf(320, 180), SentryStills.scaledSize(320, 180, 480))
        assertArrayEquals(intArrayOf(480, 1), SentryStills.scaledSize(4000, 2, 480))
        assertEquals(1, SentryStills.sampleFor(640, 480))
        assertEquals(2, SentryStills.sampleFor(1280, 480))
        assertEquals(4, SentryStills.sampleFor(1920, 480))
        assertTrue(SentryStills.backoffMs(1) < SentryStills.backoffMs(2))
        assertTrue(SentryStills.backoffMs(100) <= 10 * 60_000L)
    }

    // ── navigate_to ──────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun navigateToNamesAPageAndOptionallyASentryClip() {
        assertEquals(NavigateTarget("sentry", id), NavigateTarget.parse("sentry:$id"))
        assertEquals(NavigateTarget("sentry"), NavigateTarget.parse("sentry"))
        assertEquals(NavigateTarget("trips"), NavigateTarget.parse(" trips "))
        assertEquals(NavigateTarget("assistant_briefing"), NavigateTarget.parse("assistant_briefing"))
        assertNull(NavigateTarget.parse(null))
        assertNull(NavigateTarget.parse("  "))
    }

    @Test
    fun aMalformedClipFallsBackToTheSentryRecordings() {
        for (bad in listOf("sentry:", "sentry:../../etc/passwd", "sentry:${id.uppercase()}", "sentry:$id?x=1",
                "sentry:$id/x", "sentry:${id}0", "sentry:${id.substring(1)}", "sentry: $id")) {
            assertEquals(bad, NavigateTarget("sentry"), NavigateTarget.parse(bad))
        }
        // only Sentry takes a clip
        assertEquals(NavigateTarget("trips:$id"), NavigateTarget.parse("trips:$id"))
    }
}
