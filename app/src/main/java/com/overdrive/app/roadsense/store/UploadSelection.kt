package com.overdrive.app.roadsense.store

import com.overdrive.app.roadsense.detect.StoredHazard
import kotlin.math.floor
import kotlin.math.roundToLong

/**
 * What a hazard looked like when this device last sent it (the store's `up_*` columns).
 *
 * Every pass over a known pothole re-stamps its row's `updated_ms` (a merge), and the upload cursor used to send every
 * re-stamped row again: the backend rewrote the same hazards all day. Now a row goes up when something the backend
 * keeps changed since its last upload, or once [UploadSelection.RECONFIRM_MS] has passed since it (a reconfirmation
 * that keeps this car's sighting alive in the consensus window).
 */
data class UploadMark(
    val severity: Int,
    /** [UploadSelection.confidenceBucket]: tenths, so a small drift doesn't count. */
    val confidenceBucket: Int,
    /** [UploadSelection.cell]: about 11 m. */
    val cell: Long,
    val type: Int,
    val humanVerified: Boolean,
    /** A travel heading was known (the backend serves the first known one; -1 means unknown). */
    val headingKnown: Boolean,
    /** Wall-clock time of that upload. */
    val atMs: Long,
)

/** A local row the upload scan found ([RoadSenseStore.queryForUpload]) with its last upload; null: it never went. */
data class UploadCandidate(val hazard: StoredHazard, val mark: UploadMark?)

object UploadSelection {
    /** A hazard seen again with nothing new goes up at most this often. */
    const val RECONFIRM_MS = 7L * 24 * 60 * 60 * 1000

    /** Position cell size in degrees (~11 m of latitude; the backend clusters within 10 m). */
    private const val CELL_DEG = 1e-4

    /** Confidence in tenths: 0.70..0.79 is bucket 7. The epsilon keeps 0.7f (0.69999999) in bucket 7. */
    fun confidenceBucket(confidence: Float): Int =
        floor(confidence.toDouble() * 10.0 + 1e-6).toInt().coerceIn(0, 10)

    /** lat/lng quantised to [CELL_DEG] and packed (both halves fit 32 bits). */
    fun cell(lat: Double, lng: Double): Long {
        val la = (lat / CELL_DEG).roundToLong()
        val lo = (lng / CELL_DEG).roundToLong()
        return (la shl 32) or (lo and 0xffffffffL)
    }

    /** The mark [h] leaves when it's sent at [atMs]. */
    fun markOf(h: StoredHazard, atMs: Long): UploadMark = UploadMark(
        severity = h.hazard.severity.level,
        confidenceBucket = confidenceBucket(h.hazard.confidence),
        cell = cell(h.hazard.lat, h.hazard.lng),
        type = h.hazard.type.ordinal,
        humanVerified = h.humanVerified,
        headingKnown = h.hazard.headingDeg >= 0f,
        atMs = atMs,
    )

    /**
     * True when [c] should go up now: never sent; severity up; confidence up a bucket; another position cell or type;
     * newly human-verified; a heading learned on a later pass; or the last upload is [RECONFIRM_MS] old. A lower
     * severity or confidence isn't news: the backend keeps the highest it was told.
     */
    fun due(c: UploadCandidate, nowMs: Long): Boolean {
        val last = c.mark ?: return true
        val now = markOf(c.hazard, nowMs)
        return now.severity > last.severity ||
            now.confidenceBucket > last.confidenceBucket ||
            now.cell != last.cell ||
            now.type != last.type ||
            (now.humanVerified && !last.humanVerified) ||
            (now.headingKnown && !last.headingKnown) ||
            nowMs - last.atMs >= RECONFIRM_MS
    }

    /**
     * One sync's upload: [batch] to send (at most [cap], oldest first) and [cursor], the upload cursor once it went
     * (or right away when [batch] is empty). [skipped]: rows looked at that had nothing new.
     */
    data class Plan(val batch: List<StoredHazard>, val cursor: Long, val skipped: Int)

    /**
     * Picks what goes from [candidates] (queryForUpload: `updated_ms > cursor`, ascending). Rows with nothing new are
     * passed over, and the cursor moves past every row looked at. A full batch stops the scan at its last row, and the
     * rows sharing that row's `updated_ms` are left whole for the next sync (the batch-boundary tie guard: the scan is
     * strictly `> cursor`, so a cursor at that ms would skip the tied rows past the cap forever). When the whole full
     * batch shares one ms, it goes as it is (nothing could page past it).
     */
    fun plan(candidates: List<UploadCandidate>, cursor: Long, nowMs: Long, cap: Int): Plan {
        val batch = ArrayList<StoredHazard>()
        var looked = cursor
        var skipped = 0
        for (c in candidates) {
            if (batch.size == cap) break
            if (due(c, nowMs)) batch.add(c.hazard) else skipped++
            looked = maxOf(looked, c.hazard.updatedMs)
        }
        if (batch.size < cap || candidates.size == batch.size + skipped) return Plan(batch, looked, skipped)
        // Full, and rows past it went unread: keep the boundary ms whole for the next sync.
        val boundary = batch.last().updatedMs
        val kept = batch.filter { it.updatedMs < boundary }
        if (kept.isEmpty()) return Plan(batch, boundary, skipped)
        return Plan(kept, boundary - 1, skipped)
    }
}
