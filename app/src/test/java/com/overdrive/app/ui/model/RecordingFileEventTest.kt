package com.overdrive.app.ui.model

import com.overdrive.app.ui.util.RecordingsApiClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class RecordingFileEventTest {
    private fun rec(name: String, partners: List<RecordingFile> = emptyList(), offsetMs: Long? = null) = RecordingFile(
        file = File("/rec/$name"), cameraId = 0, timestamp = 0L, durationMs = 0L, sizeBytes = 1L,
        type = RecordingFile.RecordingType.SENTRY, partners = partners, offsetMs = offsetMs
    )

    private fun json(name: String, vararg fields: Pair<String, Any>) =
        JSONObject().put("filename", name).put("path", "/rec/$name").apply { fields.forEach { (k, v) -> put(k, v) } }

    @Test
    fun anEventSharesIts360VideoFirstThenItsDashcamFrontVideo() {
        val event = rec("event_1.mp4", listOf(rec("dvr_p_1.mp4")))
        assertEquals(listOf("event_1.mp4", "dvr_p_1.mp4"), event.videosToShare.map { it.name })
    }

    @Test
    fun anUnpairedRecordingSharesItselfOnly() {
        assertEquals(listOf("cam_1.mp4"), rec("cam_1.mp4").videosToShare.map { it.name })
    }

    @Test
    fun theDashcamFrontStartIsToldOnlyWhenItIsAtLeastASecondLater() {
        fun later(offsetMs: Long?) = rec("event_1.mp4", listOf(rec("dvr_p_1.mp4", offsetMs = offsetMs))).frontStartsLaterSec
        assertEquals(6, later(5_999))
        assertEquals(1, later(500))
        assertNull(later(400))
        assertNull(later(-60_000))   // pairing allows a dashcam front video that starts first
        assertNull(later(null))      // the server sends no offset when a start is unknown
        assertNull(rec("cam_1.mp4").frontStartsLaterSec)
    }

    @Test
    fun aPartnerLastsItsOwnSpanAndAMissingOffsetStaysUnknown() {
        val event = RecordingsApiClient.jsonToRecording(json("event_1.mp4", "start" to 1_000L, "end" to 66_000L,
            "partners" to JSONArray()
                .put(json("dvr_p_1.mp4", "start" to 6_000L, "end" to 79_000L, "offsetMs" to 5_000L))
                .put(json("dvr_p_2.mp4", "end" to 90_000L))))!!
        assertEquals(listOf(73_000L, 0L), event.partners.map { it.durationMs })
        assertEquals(listOf(5_000L, null), event.partners.map { it.offsetMs })
    }
}
