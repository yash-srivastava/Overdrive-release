package com.overdrive.app.roadsense.store

import com.overdrive.app.roadsense.detect.HazardType
import com.overdrive.app.roadsense.detect.RoadSenseHazard
import com.overdrive.app.roadsense.detect.Severity
import com.overdrive.app.roadsense.detect.StoredHazard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which local hazards a sync sends ([UploadSelection]): only what changed, a weekly reconfirmation, cap and cursor. */
class RoadSenseUploadSelectionTest {

    private val day = 24 * 60 * 60 * 1000L
    private val t0 = 1_765_000_000_000L

    private fun row(
        id: String,
        updatedMs: Long,
        severity: Severity = Severity.MODERATE,
        confidence: Float = 0.82f,
        lat: Double = 12.97123,
        lng: Double = 77.59456,
        type: HazardType = HazardType.POTHOLE,
        humanVerified: Boolean = false,
        heading: Float = 90f,
    ) = StoredHazard(
        id = id,
        hazard = RoadSenseHazard(lat, lng, type, severity, heading, confidence, 40f, 6f, t0),
        status = 1, observations = 2, humanVerified = humanVerified, createdMs = t0, updatedMs = updatedMs,
    )

    /** [h] as it was sent at [atMs]. */
    private fun sent(h: StoredHazard, atMs: Long) = UploadSelection.markOf(h, atMs)

    private fun plan(vararg c: UploadCandidate, cursor: Long = 0L, now: Long, cap: Int = 256) =
        UploadSelection.plan(c.toList(), cursor, now, cap)

    @Test
    fun aHazardNeverSentGoes() {
        val h = row("a", t0)
        val p = plan(UploadCandidate(h, null), now = t0 + 1_000)
        assertEquals(listOf(h), p.batch)
        assertEquals(t0, p.cursor)
    }

    @Test
    fun aPassWithNothingNewSendsNothingAndTheCursorMovesOn() {
        val first = row("a", t0)
        val again = row("a", t0 + day)                        // merged on a later pass: re-stamped, same state
        val p = plan(UploadCandidate(again, sent(first, t0)), cursor = t0, now = t0 + day + 5_000)
        assertTrue(p.batch.isEmpty())
        assertEquals(1, p.skipped)
        assertEquals(t0 + day, p.cursor)                      // not read again next sync
    }

    @Test
    fun aSmallConfidenceDriftIsNotNews() {
        val first = row("a", t0, confidence = 0.71f)
        val again = row("a", t0 + day, confidence = 0.79f)    // same tenths bucket
        assertFalse(UploadSelection.due(UploadCandidate(again, sent(first, t0)), t0 + day))
        assertEquals(7, UploadSelection.confidenceBucket(0.7f)) // 0.7f is 0.69999999: still bucket 7
    }

    @Test
    fun aMaterialChangeGoes() {
        val first = row("a", t0)
        val mark = sent(first, t0)
        val now = t0 + day
        fun due(h: StoredHazard) = UploadSelection.due(UploadCandidate(h, mark), now)
        assertTrue("severity up", due(row("a", now, severity = Severity.SEVERE)))
        assertTrue("confidence up a bucket", due(row("a", now, confidence = 0.91f)))
        assertTrue("moved to another cell", due(row("a", now, lat = 12.97163)))
        assertTrue("type corrected", due(row("a", now, type = HazardType.BREAKER)))
        assertTrue("human verified", due(row("a", now, humanVerified = true)))
        assertFalse("severity down isn't news (the backend keeps the highest)", due(row("a", now, severity = Severity.MINOR)))
        assertFalse("confidence down isn't news", due(row("a", now, confidence = 0.75f)))
        assertFalse("a move inside the cell isn't news", due(row("a", now, lat = 12.971232)))
        assertFalse("another heading isn't news (the backend keeps the first known one)", due(row("a", now, heading = 200f)))
    }

    @Test
    fun aHeadingLearnedOnALaterPassGoes() {
        // First sent with an unknown heading (-1: too slow for a GPS bearing); a later merge adopts a real one.
        val first = row("a", t0, heading = -1f)
        val mark = sent(first, t0)
        assertFalse(mark.headingKnown)
        assertTrue(UploadSelection.due(UploadCandidate(row("a", t0 + day, heading = 135f), mark), t0 + day))
        assertFalse(UploadSelection.due(UploadCandidate(row("a", t0 + day, heading = -1f), mark), t0 + day))
    }

    @Test
    fun sevenDaysOnItGoesOnceAsAReconfirmation() {
        val first = row("a", t0)
        val mark = sent(first, t0)
        val sixDays = row("a", t0 + 6 * day)
        assertFalse(UploadSelection.due(UploadCandidate(sixDays, mark), t0 + 6 * day + 1))

        val sevenDays = row("a", t0 + 7 * day)
        val now = t0 + 7 * day + 1
        val p = plan(UploadCandidate(sevenDays, mark), cursor = t0 + 6 * day, now = now)
        assertEquals(listOf(sevenDays), p.batch)

        // Sent and marked: the next pass, a day later, has nothing new again.
        val next = row("a", t0 + 8 * day)
        val q = plan(UploadCandidate(next, sent(sevenDays, now)), cursor = p.cursor, now = t0 + 8 * day + 1)
        assertTrue(q.batch.isEmpty())
    }

    @Test
    fun nothingToLookAtKeepsTheCursor() {
        val p = plan(cursor = t0, now = t0 + day)
        assertTrue(p.batch.isEmpty())
        assertEquals(t0, p.cursor)
    }

    @Test
    fun theBatchIsCappedAndTheCursorStopsAtTheLastRowSent() {
        // 300 rows that never went, each at its own ms. The cap stops the scan at the 256th, whose ms is left for
        // the next sync (rows past the cap went unread and could share it), so 255 go and the cursor is the 255th.
        val rows = (0 until 300).map { UploadCandidate(row("h$it", t0 + it), null) }
        val p = UploadSelection.plan(rows, 0L, t0 + day, 256)
        assertEquals(255, p.batch.size)
        assertEquals(t0 + 254, p.batch.last().updatedMs)
        assertEquals(t0 + 254, p.cursor)
        // The next sync picks up exactly where this one stopped.
        val rest = rows.filter { it.hazard.updatedMs > p.cursor }
        val q = UploadSelection.plan(rest, p.cursor, t0 + day, 256)
        assertEquals(45, q.batch.size)
        assertEquals(t0 + 299, q.cursor)
        assertEquals(300, (p.batch + q.batch).map { it.id }.toSet().size)
    }

    @Test
    fun rowsTiedAtTheCapBoundaryAreLeftWholeForTheNextSync() {
        // 250 rows at their own ms, then 10 rows sharing one ms; the cap (256) cuts through the tied group.
        val tied = t0 + 1_000
        val rows = (0 until 250).map { UploadCandidate(row("h$it", t0 + it), null) } +
            (0 until 10).map { UploadCandidate(row("t$it", tied), null) }
        val p = UploadSelection.plan(rows, 0L, t0 + day, 256)
        assertEquals(250, p.batch.size)
        assertTrue(p.batch.none { it.updatedMs == tied })
        assertEquals(tied - 1, p.cursor)                       // `> cursor` reads the whole tied group again
        val q = UploadSelection.plan(rows.filter { it.hazard.updatedMs > p.cursor }, p.cursor, t0 + day, 256)
        assertEquals(10, q.batch.size)
    }

    @Test
    fun aFullBatchOfOneMsGoesAsItIs() {
        val rows = (0 until 300).map { UploadCandidate(row("h$it", t0), null) }
        val p = UploadSelection.plan(rows, 0L, t0 + day, 256)
        assertEquals(256, p.batch.size)
        assertEquals(t0, p.cursor)
    }

    @Test
    fun rowsWithNothingNewDontUseUpTheCap() {
        // 400 known rows with nothing new among 10 new ones: one sync sends all 10 and moves past everything.
        val known = (0 until 400).map { val h = row("k$it", t0 + day + it); UploadCandidate(h, sent(row("k$it", t0), t0)) }
        val fresh = (0 until 10).map { UploadCandidate(row("n$it", t0 + day + 400 + it), null) }
        val p = UploadSelection.plan(known + fresh, t0, t0 + 2 * day, 256)
        assertEquals(fresh.map { it.hazard }, p.batch)
        assertEquals(400, p.skipped)
        assertEquals(t0 + day + 409, p.cursor)
    }

    @Test
    fun aFullBatchAfterSkippedRowsStillGuardsItsBoundary() {
        // Skipped rows at the boundary ms don't move the cursor past unsent rows of the same ms.
        val boundary = t0 + day + 500
        val known = UploadCandidate(row("k", boundary), sent(row("k", t0), t0))
        val due = (0 until 255).map { UploadCandidate(row("d$it", t0 + day + it), null) } +
            listOf(UploadCandidate(row("b0", boundary), null))
        val unread = UploadCandidate(row("b1", boundary), null)
        val p = UploadSelection.plan(due + known + unread, t0, t0 + 2 * day, 256)
        assertEquals(255, p.batch.size)
        assertEquals(boundary - 1, p.cursor)
    }
}
