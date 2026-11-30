package com.overdrive.app.overlay

import com.overdrive.app.overlay.glass.GlassPowerView
import com.overdrive.app.overlay.glass.GlassPowerView.BsCue
import com.overdrive.app.overlay.glass.GlassPowerView.BsWord
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The power widget's blind-spot quarters and status word from the daemon's `blindSpot` block. A side the car
 * names lights at its level; while the BSD state warns (`any`), a side it does not name is unknown and lights
 * faintly, never as clear.
 */
class GlassBlindSpotZoneTest {
    private val drive = GlassPowerView.Drive.AWD
    private val noSummary = GlassWidgetsFeed.parse(JSONObject())

    private fun block(left: Int, right: Int, any: Int) =
        JSONObject().put("blindSpot", JSONObject().put("left", left).put("right", right).put("any", any))

    private fun live(left: Int, right: Int, any: Int) =
        GlassWidgetsFeed.power(noSummary, drive, true, GlassWidgetsFeed.live(block(left, right, any)))

    private fun GlassPowerView.State.cues() = bsCue(true) to bsCue(false)

    @Test fun aLocatedSideBesideTheUnsidedWarningLightsWithTheOtherSideUnknown() {
        // DiLink 3 with CAN: the BSD state warns and the left side is located; the right stays unknown.
        assertEquals(BsCue.LIT to BsCue.FAINT, live(1, 0, 1).cues())
        assertEquals(BsWord.LEFT, live(1, 0, 1).bsWord)
        assertEquals(BsCue.FAINT to BsCue.LIT, live(0, 1, 1).cues())
        assertEquals(BsWord.RIGHT, live(0, 1, 1).bsWord)
        // Both located: nothing is left unknown.
        assertEquals(BsCue.LIT to BsCue.LIT, live(1, 1, 1).cues())
        assertEquals(BsWord.BOTH, live(1, 1, 1).bsWord)
    }

    @Test fun aLocatedSideWithoutTheUnsidedWarningLightsAlone() {
        // CAN can warn before the BSD state turns; with no aggregate warning there is no unknown vehicle.
        assertEquals(BsCue.LIT to BsCue.OFF, live(1, 0, 0).cues())
        assertEquals(BsCue.OFF to BsCue.LIT, live(0, 1, 0).cues())
        assertEquals(BsWord.LEFT, live(1, 0, 0).bsWord)
    }

    @Test fun theUnsidedWarningAloneStillLightsBothQuartersFaintly() {
        assertEquals(BsCue.FAINT to BsCue.FAINT, live(0, 0, 1).cues())
        assertEquals(BsWord.UNKNOWN, live(0, 0, 1).bsWord)
        assertEquals(BsCue.OFF to BsCue.OFF, live(0, 0, 0).cues())
        assertEquals(BsWord.NONE, live(0, 0, 0).bsWord)
    }

    @Test fun withoutTheMixedReadingEveryQuarterAndWordIsAsBefore() {
        for (left in -1..2) for (right in -1..2) for (any in -1..1) {
            val s = GlassPowerView.State(showBs = true, bsLeft = left, bsRight = right, bsAny = any)
            val where = "$left/$right/$any"
            // The former view: both quarters faint only with no side lit, otherwise each side at its level.
            val unknownBefore = any > 0 && left <= 0 && right <= 0
            fun before(level: Int) = if (unknownBefore) BsCue.FAINT else if (level > 0) BsCue.LIT else BsCue.OFF
            val mixed = any > 0 && (left > 0) != (right > 0)
            if (!mixed) assertEquals(where, before(left) to before(right), s.cues())
            val wordBefore = when {
                !(left > 0 || right > 0 || any > 0) -> BsWord.NONE
                left > 0 && right > 0 -> BsWord.BOTH
                left > 0 -> BsWord.LEFT
                right > 0 -> BsWord.RIGHT
                else -> BsWord.UNKNOWN
            }
            assertEquals(where, wordBefore, s.bsWord)
        }
    }

    @Test fun theSummaryCarriesTheSidesUntilAFresherLiveReadingReplacesThem() {
        val summary = GlassWidgetsFeed.parse(block(0, 1, 1))
        assertEquals(BsCue.FAINT to BsCue.LIT, GlassWidgetsFeed.power(summary, drive, true).cues())
        val fresher = GlassWidgetsFeed.power(summary, drive, true, GlassWidgetsFeed.live(block(1, 0, 0)))
        assertEquals(BsCue.LIT to BsCue.OFF, fresher.cues())
        // A reply without the block lights nothing.
        assertEquals(BsCue.OFF to BsCue.OFF, GlassWidgetsFeed.power(noSummary, drive, true).cues())
        assertFalse(GlassWidgetsFeed.live(JSONObject()).hasBs)
    }
}
