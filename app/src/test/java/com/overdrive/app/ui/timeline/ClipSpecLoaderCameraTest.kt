package com.overdrive.app.ui.timeline

import org.json.JSONObject
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipSpecLoaderCameraTest {
    private fun replay(layout: String?) = TlSegment(
        "r1", "replay", 0L, 60_000L, "", true, null, 0, layout, 0, 0, "fp", "", "", "", null,
        emptyList(), emptyMap(), null, null, null, null, false,
    )

    @Test
    fun savedOneCameraVideoPlaysWhole() {
        val fromSidecar = ClipSpecLoader.build(replay("camera"), JSONObject("{\"version\":3,\"layout\":\"camera\",\"camera\":\"rear\"}"))
        assertTrue(fromSidecar.single)
        assertNull(fromSidecar.layout)
        val beforeSidecar = ClipSpecLoader.fallback(replay("camera"))
        assertTrue(beforeSidecar.single)
        assertNull(beforeSidecar.layout)
    }
}
