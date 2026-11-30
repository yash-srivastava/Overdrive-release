package com.overdrive.app.ui.model

import com.overdrive.app.ui.model.RecordingFile.RecordingType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale

class RecordingFileParsingTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun writerFormatsKeepTheirTimestampAndCameraIdAcrossLocales() {
        val cases = listOf(
            Triple("cam_20260105_131415.mp4", RecordingType.NORMAL, 0),
            Triple("cam3_20260105_131415_2.mp4", RecordingType.NORMAL, 3),
            Triple("event_20260105_131415_2.mp4", RecordingType.SENTRY, 0),
            Triple("proximity_20260105_131415_2.mp4", RecordingType.PROXIMITY, 0),
            Triple("dvr_20260105_131415.mp4", RecordingType.OEM_DASHCAM, 0),
            Triple("dvr_p_20260105_131415_2.mp4", RecordingType.OEM_DASHCAM, 0),
            Triple("replay_20260105_131415_2.mp4", RecordingType.REPLAY, 0)
        )
        val expected = GregorianCalendar(2026, Calendar.JANUARY, 5, 13, 14, 15).timeInMillis
        val previous = Locale.getDefault(Locale.Category.FORMAT)
        try {
            Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("th-TH"))
            for ((name, type, cameraId) in cases) {
                val file = folder.newFile(name).apply { writeBytes(byteArrayOf(1, 2, 3)) }
                val row = RecordingFile.parseFileMetadata(file, type)!!
                assertEquals(name, expected, row.timestamp)
                assertEquals(name, cameraId, row.cameraId)
                assertEquals(name, type, row.type)
                assertEquals(name, 3L, row.sizeBytes)
                assertEquals(name, 0L, row.durationMs)
                for (other in RecordingType.values().filter { it != type }) {
                    assertNull("$name must not be retagged as $other",
                        RecordingFile.parseFileMetadata(file, other))
                }
            }
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, previous)
        }
    }

    @Test
    fun unmatchedMp4KeepsModificationTimeFallbackWithoutRetaggingKnownPrefixes() {
        val malformed = folder.newFile("dvr_unrecognized.mp4")
        val unknown = folder.newFile("unknown.mp4")
        val nonVideo = folder.newFile("unknown.txt")
        val row = RecordingFile.parseFileMetadata(malformed, RecordingType.OEM_DASHCAM)!!
        assertEquals(malformed.lastModified(), row.timestamp)
        assertEquals(0, row.cameraId)
        assertNull(RecordingFile.parseFileMetadata(malformed, RecordingType.NORMAL))
        for (type in RecordingType.values()) {
            val fallback = RecordingFile.parseFileMetadata(unknown, type)!!
            assertEquals(unknown.lastModified(), fallback.timestamp)
            assertEquals(type, fallback.type)
            assertNull(RecordingFile.parseFileMetadata(nonVideo, type))
        }
    }
}
