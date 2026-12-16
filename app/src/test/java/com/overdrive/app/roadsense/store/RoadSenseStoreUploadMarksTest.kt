package com.overdrive.app.roadsense.store

import com.overdrive.app.roadsense.detect.HazardType
import com.overdrive.app.roadsense.detect.RoadSenseHazard
import com.overdrive.app.roadsense.detect.Severity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.sql.DriverManager

/** The upload marks against a real H2 store: the migration, a pass with nothing new, a change, the cursor inference. */
class RoadSenseStoreUploadMarksTest {

    @get:Rule val temp = TemporaryFolder()

    private val day = 24 * 60 * 60 * 1000L
    private val t0 = 1_765_000_000_000L
    private val minConfidence = 0.7
    private var store: RoadSenseStore? = null

    @After
    fun tearDown() {
        store?.stop()
    }

    private fun path(): String = File(temp.root, "roadsense").absolutePath

    private fun open(): RoadSenseStore = RoadSenseStore.openForTest(path()).also { store = it }

    private fun pothole(severity: Severity = Severity.MODERATE, confidence: Float = 0.82f, heading: Float = 90f) =
        RoadSenseHazard(12.97123, 77.59456, HazardType.POTHOLE, severity, heading, confidence, 40f, 6f, t0)

    /** One sync's upload, as RoadSenseController.runSync does it; returns the ids sent and the next cursor. */
    private fun sync(s: RoadSenseStore, cursor: Long, now: Long): Pair<List<String>, Long> {
        val plan = UploadSelection.plan(s.queryForUpload(minConfidence, cursor), cursor, now, 256)
        s.markUploaded(plan.batch, now)
        return plan.batch.map { it.id } to plan.cursor
    }

    @Test
    fun aRepeatPassSendsNothingAndAChangeSendsOnce() {
        val s = open()
        val id = s.upsertDetection(pothole(), t0)
        val (first, c1) = sync(s, 0L, t0 + 1_000)
        assertEquals(listOf(id), first)

        // A later pass over the same pothole: merged, re-stamped, nothing new.
        assertEquals(id, s.upsertDetection(pothole(), t0 + day))
        val (second, c2) = sync(s, c1, t0 + day + 1_000)
        assertTrue(second.isEmpty())
        assertEquals(t0 + day, c2)

        // A worse hit: severity up, so it goes.
        assertEquals(id, s.upsertDetection(pothole(severity = Severity.SEVERE), t0 + 2 * day))
        val (third, c3) = sync(s, c2, t0 + 2 * day + 1_000)
        assertEquals(listOf(id), third)

        // A week after that upload, the next pass reconfirms it once.
        s.upsertDetection(pothole(severity = Severity.SEVERE), t0 + 9 * day + 2_000)
        val (fourth, c4) = sync(s, c3, t0 + 9 * day + 3_000)
        assertEquals(listOf(id), fourth)
        s.upsertDetection(pothole(severity = Severity.SEVERE), t0 + 10 * day)
        assertTrue(sync(s, c4, t0 + 10 * day + 1_000).first.isEmpty())
    }

    @Test
    fun aHeadingAdoptedOnALaterPassIsSentOnce() {
        val s = open()
        val id = s.upsertDetection(pothole(heading = -1f), t0)
        val (first, c1) = sync(s, 0L, t0 + 1_000)
        assertEquals(listOf(id), first)
        // The merge adopts the real heading (the stored one was unknown): news for the backend.
        s.upsertDetection(pothole(heading = 135f), t0 + day)
        val (second, c2) = sync(s, c1, t0 + day + 1_000)
        assertEquals(listOf(id), second)
        s.upsertDetection(pothole(heading = 140f), t0 + 2 * day)
        assertTrue(sync(s, c2, t0 + 2 * day + 1_000).first.isEmpty())
    }

    @Test
    fun markingAnUploadLeavesTheRowAsItWas() {
        val s = open()
        val id = s.upsertDetection(pothole(), t0)
        val before = s.queryForUpload(minConfidence, 0L).single()
        assertNull(before.mark)
        s.markUploaded(listOf(before.hazard), t0 + 5_000)
        val after = s.queryForUpload(minConfidence, 0L).single()
        assertEquals(id, after.hazard.id)
        assertEquals(before.hazard.updatedMs, after.hazard.updatedMs)   // not re-stamped
        assertEquals(UploadSelection.markOf(before.hazard, t0 + 5_000), after.mark)
    }

    @Test
    fun anOldStoreGetsTheColumnsAndItsRowsReadAsNeverSent() {
        // A store from before upload marks: the table as the previous build made it, with one row.
        DriverManager.getConnection("jdbc:h2:file:${path()};FILE_LOCK=FS;DB_CLOSE_ON_EXIT=FALSE", "sa", "").use { c ->
            c.createStatement().use { st ->
                st.execute(
                    "CREATE TABLE roadsense_hazards (id VARCHAR(40) PRIMARY KEY, lat DOUBLE NOT NULL, lng DOUBLE NOT NULL, " +
                        "tile BIGINT NOT NULL, type INT NOT NULL, severity INT NOT NULL, heading DOUBLE, confidence DOUBLE, " +
                        "speed_kmh DOUBLE, a_vert_peak DOUBLE, altitude DOUBLE, observations INT DEFAULT 1, status INT DEFAULT 0, " +
                        "human_verified INT DEFAULT 0, source INT DEFAULT 0, device_id VARCHAR(64), created_ms BIGINT NOT NULL, " +
                        "updated_ms BIGINT NOT NULL)"
                )
                st.execute(
                    "INSERT INTO roadsense_hazards (id, lat, lng, tile, type, severity, heading, confidence, speed_kmh, " +
                        "a_vert_peak, observations, status, source, created_ms, updated_ms) VALUES " +
                        "('old', 12.97123, 77.59456, 1, 1, 2, 90, 0.82, 40, 6, 2, 1, 0, $t0, $t0)"
                )
            }
        }
        val s = open()
        val c = s.queryForUpload(minConfidence, 0L).single()
        assertEquals("old", c.hazard.id)
        assertNull(c.mark)
    }

    @Test
    fun rowsTheCursorAlreadyPassedAreMarkedSentOnce() {
        val s = open()
        val sentBefore = s.upsertDetection(pothole(), t0)
        val belowBar = s.upsertDetection(
            RoadSenseHazard(12.98, 77.60, HazardType.BREAKER, Severity.MINOR, 90f, 0.4f, 40f, 6f, t0), t0 + 10)
        val notYet = s.upsertDetection(
            RoadSenseHazard(12.99, 77.61, HazardType.POTHOLE, Severity.SEVERE, 90f, 0.9f, 40f, 6f, t0), t0 + 2 * day)
        val cursor = t0 + day                 // the old build had uploaded up to here

        assertEquals(1, s.markInferredUploads(cursor, minConfidence))
        assertEquals(0, s.markInferredUploads(cursor, minConfidence))   // nothing left to infer

        val all = s.queryForUpload(0.0, 0L).associateBy { it.hazard.id }
        assertNotNull(all.getValue(sentBefore).mark)
        assertEquals(t0, all.getValue(sentBefore).mark!!.atMs)          // timed at its last change
        assertNull(all.getValue(belowBar).mark)                         // under the upload bar: never went
        assertNull(all.getValue(notYet).mark)                           // above the cursor: not sent yet

        // The inferred row isn't sent again for a pass with nothing new; the new row goes.
        s.upsertDetection(pothole(), t0 + 2 * day + 5)
        val (sent, _) = sync(s, cursor, t0 + 2 * day + 1_000)
        assertEquals(listOf(notYet), sent)
    }

    @Test
    fun aStoreWithoutACursorInfersNothing() {
        val s = open()
        s.upsertDetection(pothole(), t0)
        assertEquals(0, s.markInferredUploads(0L, minConfidence))
        assertNull(s.queryForUpload(minConfidence, 0L).single().mark)
    }
}
