package com.overdrive.app.ui.util

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecordingsStorageVolumeTest {
    private fun storage(vararg pairs: Pair<String, Any>): JSONObject {
        val o = JSONObject().put("success", true)
            .put("internalFreeSpace", 95_000L).put("internalTotalSpace", 110_000L)
        for ((k, v) in pairs) o.put(k, v)
        return o
    }

    @Test
    fun usbRecordingsUseTheUsbVolumeNotInternal() {
        val v = RecordingsApiClient.parseStorageVolume(storage(
            "recordingsStorageTypeActive" to "USB", "surveillanceStorageTypeActive" to "USB",
            "usbFreeSpace" to 40_000L, "usbTotalSpace" to 64_000L,
            "recordingsSize" to 12_000L, "surveillanceSize" to 3_000L))!!
        assertEquals(15_000L, v.usedBytes)
        assertEquals(40_000L, v.availableBytes)
        assertEquals(64_000L, v.totalBytes)
    }

    @Test
    fun sentryOnAnotherVolumeIsNotCountedAgainstThisOne() {
        val v = RecordingsApiClient.parseStorageVolume(storage(
            "recordingsStorageTypeActive" to "SD_CARD", "surveillanceStorageTypeActive" to "INTERNAL",
            "sdCardFreeSpace" to 20_000L, "sdCardTotalSpace" to 32_000L,
            "recordingsSize" to 5_000L, "surveillanceSize" to 9_000L))!!
        assertEquals(5_000L, v.usedBytes)
        assertEquals(20_000L, v.availableBytes)
        assertEquals(32_000L, v.totalBytes)
    }

    @Test
    fun internalIsTheDefaultVolume() {
        val v = RecordingsApiClient.parseStorageVolume(storage("recordingsSize" to 1_000L))!!
        assertEquals(1_000L, v.usedBytes)
        assertEquals(95_000L, v.availableBytes)
        assertEquals(110_000L, v.totalBytes)
    }

    @Test
    fun missingVolumeFiguresOrFailureFallBackToNull() {
        // USB active but its figures absent (unmounted between reads): let the caller fall back.
        assertNull(RecordingsApiClient.parseStorageVolume(storage("recordingsStorageTypeActive" to "USB")))
        assertNull(RecordingsApiClient.parseStorageVolume(JSONObject().put("success", false)))
    }
}
