package com.overdrive.app.roadsense.store

import com.overdrive.app.roadsense.detect.HazardType
import com.overdrive.app.roadsense.detect.RoadSenseHazard
import com.overdrive.app.roadsense.detect.Severity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

/** A store file that no longer opens is replaced at start instead of leaving RoadSense without a store. */
class RoadSenseStoreCorruptFileTest {

    @get:Rule val temp = TemporaryFolder()

    private val t0 = 1_765_000_000_000L
    private var store: RoadSenseStore? = null

    @After
    fun tearDown() {
        store?.stop()
    }

    private fun pothole() =
        RoadSenseHazard(12.97123, 77.59456, HazardType.POTHOLE, Severity.MODERATE, 90f, 0.82f, 40f, 6f, t0)

    private fun path(): String = File(temp.root, "roadsense").absolutePath

    private fun incidents(): List<String> = temp.root.list()!!.filter { it.startsWith("roadsense.corrupt-") }

    /** A store with one hazard whose file then loses both header copies (H2 answers 90030). */
    private fun corruptStore(): String {
        val path = path()
        RoadSenseStore.openForTest(path).apply {
            assertTrue(upsertDetection(pothole(), t0).isNotEmpty())
            stop()
        }
        RandomAccessFile("$path.mv.db", "rw").use { it.write(ByteArray(8192)) }
        return path
    }

    @Test
    fun aStoreWhoseFileNoLongerOpensTakesWritesAgain() {
        val s = RoadSenseStore.openForTest(corruptStore()).also { store = it }

        assertTrue(s.upsertDetection(pothole(), t0 + 1_000).isNotEmpty())
        assertEquals(1, incidents().size)
    }

    @Test
    fun aReplacedFileIsReportedOnceSoTheCrowdHazardsAreFetchedAgain() {
        val s = RoadSenseStore.openForTest(corruptStore()).also { store = it }

        assertTrue(s.takeFileReplaced())
        assertFalse(s.takeFileReplaced())
    }

    @Test
    fun aHealthyStoreIsNotReportedReplaced() {
        val s = RoadSenseStore.openForTest(path()).also { store = it }

        assertFalse(s.takeFileReplaced())
    }

    @Test
    fun deletingTheLocalHazardsAlsoDeletesTheCorruptCopy() {
        val s = RoadSenseStore.openForTest(corruptStore()).also { store = it }
        assertEquals(1, incidents().size)

        assertTrue(s.deleteAllLocal() >= 0)
        assertTrue(incidents().isEmpty())
    }
}
