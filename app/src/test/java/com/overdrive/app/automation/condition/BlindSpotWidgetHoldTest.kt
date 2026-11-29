package com.overdrive.app.automation.condition

import com.overdrive.app.byd.BydDataCollector.BS_ANY_BIT
import com.overdrive.app.byd.BydDataCollector.BS_LEFT_BIT
import com.overdrive.app.byd.BydDataCollector.BS_RIGHT_BIT
import com.overdrive.app.byd.BydDataCollector.RCTA_LEFT_BIT
import com.overdrive.app.overlay.GlassWidgetsFeed
import com.overdrive.app.overlay.glass.GlassPowerView
import com.overdrive.app.overlay.glass.GlassPowerView.BsCue
import com.overdrive.app.overlay.glass.GlassPowerView.BsWord
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The daemon's widget holds behind `/api/widgets/live`, as the Glass power widget draws them over a pass. A
 * side the car names (CAN on DiLink 3) lights at once; while the BSD state warns, the other side shows as
 * unknown; the BSD state alone still lights both quarters as before.
 */
class BlindSpotWidgetHoldTest {
    private companion object {
        // elapsedRealtime-like and monotonic across tests: the holds are process-wide.
        var clock = 100_000_000L
        const val POLL_MS = 250L
    }

    private class Read(val from: Long, val until: Long, val packed: Int)

    /** The power widget's state at [now], from the block GlassWidgetsApiHandler.live builds. */
    private fun stateAt(now: Long): GlassPowerView.State {
        val bs = JSONObject().put("left", BlindSpotEvent.widgetLevel(true, now))
            .put("right", BlindSpotEvent.widgetLevel(false, now)).put("any", BlindSpotEvent.widgetLevelAny(now))
        val live = GlassWidgetsFeed.live(JSONObject().put("blindSpot", bs))
        return GlassWidgetsFeed.power(GlassWidgetsFeed.parse(JSONObject()), GlassPowerView.Drive.AWD, true, live)
    }

    /** Polls the reads every 250 ms, as BlindSpotEvent does, and keeps the widget state at every 50 ms. */
    private fun pass(spanMs: Long, vararg reads: Read): List<Pair<Long, GlassPowerView.State>> {
        val t0 = clock + 1_000_000L
        clock = t0 + spanMs
        val seen = ArrayList<Pair<Long, GlassPowerView.State>>()
        var t = 0L
        while (t <= spanMs) {
            if (t % POLL_MS == 0L) {
                val packed = reads.firstOrNull { t >= it.from && t < it.until }?.packed ?: 0
                BlindSpotEvent.stampWidget(packed, "poll", t0 + t)
            }
            seen += t to stateAt(t0 + t)
            t += 50L
        }
        return seen
    }

    private fun cues(seen: List<Pair<Long, GlassPowerView.State>>, from: Long, until: Long) =
        seen.filter { it.first in from until until }.map { it.second.bsCue(true) to it.second.bsCue(false) }.toSet()

    private fun words(seen: List<Pair<Long, GlassPowerView.State>>, from: Long, until: Long) =
        seen.filter { it.first in from until until }.map { it.second.bsWord }.toSet()

    @Test fun aLocatedPassLightsItsSideAndLeavesTheOtherUnknownWhileTheStateWarns() {
        // 3 s on the left beside the BSD state's warning; the state lingers half a second after CAN clears the side.
        val seen = pass(10_000L, Read(0L, 3_000L, BS_ANY_BIT or BS_LEFT_BIT), Read(3_000L, 3_500L, BS_ANY_BIT))
        // The last unsided read (3.25 s) holds 2 s, the last left read (2.75 s) holds 4 s.
        assertEquals(setOf(BsCue.LIT to BsCue.FAINT), cues(seen, 0L, 5_250L))
        assertEquals(setOf(BsCue.LIT to BsCue.OFF), cues(seen, 5_250L, 6_750L))
        assertEquals(setOf(BsCue.OFF to BsCue.OFF), cues(seen, 6_750L, 10_001L))
        assertEquals(setOf(BsWord.LEFT), words(seen, 0L, 6_750L))
        assertEquals(setOf(BsWord.NONE), words(seen, 6_750L, 10_001L))
    }

    @Test fun bothLocatedSidesLeaveNothingUnknownAndOtherFamiliesLightNothing() {
        val seen = pass(8_000L, Read(0L, 1_000L, BS_ANY_BIT or BS_LEFT_BIT or BS_RIGHT_BIT), Read(1_000L, 2_000L, RCTA_LEFT_BIT))
        assertEquals(setOf(BsCue.LIT to BsCue.LIT), cues(seen, 0L, 4_750L))
        assertEquals(setOf(BsCue.OFF to BsCue.OFF), cues(seen, 4_750L, 8_001L))
    }

    @Test fun withoutCanTheStateAloneLightsBothQuartersFaintlyAsBefore() {
        val seen = pass(6_000L, Read(0L, 3_000L, BS_ANY_BIT))
        assertEquals(setOf(BsCue.FAINT to BsCue.FAINT), cues(seen, 0L, 4_750L))
        assertEquals(setOf(BsWord.UNKNOWN), words(seen, 0L, 4_750L))
        assertEquals(setOf(BsCue.OFF to BsCue.OFF), cues(seen, 4_750L, 6_001L))
    }

    @Test fun aSideNoLongerLocatedTurnsUnknownWhileTheStateKeepsWarning() {
        // CAN stops naming the right side (stale or distrusted) while the BSD state keeps warning.
        val seen = pass(12_000L, Read(0L, 2_000L, BS_ANY_BIT or BS_RIGHT_BIT), Read(2_000L, 8_000L, BS_ANY_BIT))
        assertEquals(setOf(BsCue.FAINT to BsCue.LIT), cues(seen, 0L, 5_750L))
        assertEquals(setOf(BsCue.FAINT to BsCue.FAINT), cues(seen, 5_750L, 9_750L))
        assertEquals(setOf(BsCue.OFF to BsCue.OFF), cues(seen, 9_750L, 12_001L))
    }
}
