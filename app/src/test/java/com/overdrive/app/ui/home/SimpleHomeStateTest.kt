package com.overdrive.app.ui.home

import com.overdrive.app.R
import com.overdrive.app.ui.home.SimpleHomeState.Action
import com.overdrive.app.ui.home.SimpleHomeState.Input
import com.overdrive.app.ui.home.SimpleHomeState.Tone
import com.overdrive.app.ui.model.DaemonState
import com.overdrive.app.ui.model.DaemonType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SimpleHomeStateTest {

    private val hour = 3_600_000L

    private fun json(vararg pairs: Pair<String, Any?>) = JSONObject().apply { pairs.forEach { put(it.first, it.second) } }

    private fun status(acc: Boolean = false, gear: String = "P", mode: String = "DRIVE_MODE", vararg rec: Pair<String, Any?>) = json(
        "acc" to acc,
        "recordingStatus" to json("configuredMode" to mode, "accOn" to acc, "gear" to gear, "modeActive" to false).apply {
            rec.forEach { put(it.first, it.second) }
        },
    )

    private val sentry = json("enabled" to true, "operatingMode" to "both", "accOffMode" to "smart", "armMode" to "lock")

    private fun title(i: Input) = SimpleHomeState.of(i).title.id

    @Test fun nothingIsClaimedWithoutAnAnswer() {
        val first = SimpleHomeState.of(Input(null, null, waiting = true))
        assertEquals(listOf(R.string.home_checking, R.string.home_checking_row, R.string.home_checking_row), listOf(first.title.id, first.dashcam.text.id, first.sentry.text.id))
        val none = SimpleHomeState.of(Input(null, null))
        assertEquals(R.string.home_no_answer, none.title.id)
        assertEquals(Action.SERVICES, none.action)
        assertEquals(R.string.home_cant_check, none.dashcam.text.id)
        assertEquals(R.string.home_cant_check, none.sentry.text.id)
    }

    @Test fun aDashcamThatDoesNotWriteIsSaidOnTheSecondReading() {
        val idle = status(true, "D")
        assertTrue(SimpleHomeState.isFault(Input(idle, sentry)))
        assertEquals(R.string.home_checking_row, SimpleHomeState.of(Input(idle, sentry)).dashcam.text.id)
        val sure = SimpleHomeState.of(Input(idle, sentry, faultBefore = true))
        assertEquals("nothing is said to be recorded", R.string.home_car_on, sure.title.id)
        assertNull("no button at the wheel", sure.action)
        assertEquals(R.string.home_dash_fault, sure.dashcam.text.id)
        assertEquals(Tone.WARN, sure.dashcam.tone)

        // Off, close-by only, paused by Service Mode, parked: nothing is due.
        for (s in listOf(status(true, "D", "NONE"), status(true, "D", "PROXIMITY_GUARD"), status(true, "P"), status(true, "R"))) {
            assertFalse(SimpleHomeState.isFault(Input(s, sentry)))
        }
        val paused = Input(idle, sentry, dashcamPaused = true, faultBefore = true)
        assertFalse(SimpleHomeState.isFault(paused))
        assertEquals(R.string.home_dash_service, SimpleHomeState.of(paused).dashcam.text.id)
    }

    @Test fun aSentryClipIsNotTheDashcam() {
        val s = status(rec = arrayOf("isRecording" to true, "clip" to json("kind" to "SURVEILLANCE"))).put("gpuSurveillance", true)
        val home = SimpleHomeState.of(Input(s, sentry))
        assertEquals(R.string.home_dash_driving, home.dashcam.text.id)
        assertEquals(R.string.home_sentry_now, home.sentry.text.id)
        // Each of the two signs is enough alone.
        val clip = status(rec = arrayOf("isRecording" to true, "clip" to json("kind" to "SURVEILLANCE")))
        assertEquals(R.string.home_dash_driving, SimpleHomeState.of(Input(clip, sentry)).dashcam.text.id)
        val watching = status(rec = arrayOf("isRecording" to true)).put("gpuSurveillance", true)
        assertEquals(R.string.home_dash_driving, SimpleHomeState.of(Input(watching, sentry)).dashcam.text.id)
    }

    @Test fun aStuckRecorderIsNeverSaidToRecord() {
        val stuck = Input(status(true, "D", rec = arrayOf("isRecording" to true, "wedged" to true)), sentry, faultBefore = true)
        assertTrue(SimpleHomeState.isFault(stuck))
        assertEquals(R.string.home_car_on, title(stuck))
        assertEquals(R.string.home_dash_fault, SimpleHomeState.of(stuck).dashcam.text.id)
        assertTrue("due as soon as the car is on", SimpleHomeState.isFault(Input(status(true, "P", "CONTINUOUS"), sentry)))
    }

    @Test fun nothingIsSaidToBeRecordedBeforeTheLock() {
        fun row(off: String, arm: String) = SimpleHomeState.of(Input(status(), JSONObject(sentry.toString()).put("accOffMode", off).put("armMode", arm))).sentry.text.id
        assertEquals(R.string.home_sentry_lock, row("continuous", "lock"))
        assertEquals(R.string.home_sentry_always, row("continuous", "power"))
        assertEquals(R.string.home_sentry_power, row("smart", "power"))
    }

    @Test fun atTheWheelOnlyTheDashcamIsSaid() {
        val writing = SimpleHomeState.of(Input(status(true, "D", rec = arrayOf("isRecording" to true)), sentry, serviceDown = true))
        assertEquals(R.string.home_recording, writing.title.id)
        assertNull(writing.sub)
        assertNull(writing.action)
        assertEquals(R.string.home_car_on, title(Input(status(true, "D", "NONE"), sentry)))
    }

    @Test fun aServiceIsSaidToBeStoppedOnlyOnAFreshAndSensibleCheck() {
        val old = DaemonState.stopped(DaemonType.SENTRY_DAEMON)
        assertTrue(SimpleHomeState.isServiceDown(listOf(old), old.lastUpdated + 15_000))
        assertFalse("not checked since", SimpleHomeState.isServiceDown(listOf(old), old.lastUpdated + hour))
        assertFalse("the clock stepped back", SimpleHomeState.isServiceDown(listOf(old), old.lastUpdated - hour))
        val camera = DaemonState.stopped(DaemonType.CAMERA_DAEMON).copy(lastUpdated = old.lastUpdated)
        assertFalse("the camera service is the one answering", SimpleHomeState.isServiceDown(listOf(old, camera), old.lastUpdated))
        assertFalse("never checked", SimpleHomeState.isServiceDown(listOf(old.copy(lastUpdated = 0)), old.lastUpdated))
        assertFalse(SimpleHomeState.isServiceDown(emptyList(), old.lastUpdated))
    }

    @Test fun onlyAFreshCameraCheckCanInvalidateAStoppedServiceReport() {
        val now = 2 * hour
        val camera = DaemonState.stopped(DaemonType.CAMERA_DAEMON)
        val sentry = DaemonState.stopped(DaemonType.SENTRY_DAEMON).copy(lastUpdated = now - 1_000)
        fun down(cameraTime: Long) = SimpleHomeState.isServiceDown(listOf(camera.copy(lastUpdated = cameraTime), sentry), now)
        assertTrue("camera not checked", down(0))
        assertTrue("camera check expired", down(now - 60_000))
        assertTrue("camera check from the future", down(now + 1))
        assertFalse("camera check still fresh", down(now - 59_999))
    }

    @Test fun drivesAreNotSaidUnrecordedWhenTheWindshieldCameraRecordsThem() {
        val off = status().apply { getJSONObject("recordingStatus").put("configuredMode", "NONE") }
        assertEquals(R.string.home_dash_off, SimpleHomeState.of(Input(off, sentry)).dashcam.text.id)
        assertEquals(R.string.home_dash_off_windshield, SimpleHomeState.of(Input(off, sentry, windshield = true)).dashcam.text.id)
    }

    @Test fun aStoppedServiceIsSaid() {
        val down = SimpleHomeState.of(Input(status(), sentry, serviceDown = true))
        assertEquals(R.string.home_service, down.title.id)
        assertEquals(Action.SERVICES, down.action)
    }

    @Test fun sentryIsNotSaidOnWhenItCantWatchAParkedCar() {
        fun row(vararg change: Pair<String, Any?>) = SimpleHomeState.of(Input(status(), JSONObject(sentry.toString()).apply { change.forEach { put(it.first, it.second) } })).sentry
        assertEquals(R.string.home_sentry_lock, row().text.id)
        for (blocked in listOf(row("operatingMode" to "onOnly"), row("cameraMode" to "dilink5"), row("byd100fParkedSentrySupported" to true))) {
            assertEquals(R.string.home_sentry_blocked, blocked.text.id)
            assertEquals(Tone.WARN, blocked.tone)
        }
        assertEquals(R.string.home_sentry_lock, row("cameraMode" to "dilink5", "di5ParkedKeepAlive" to true).text.id)
        assertEquals("off by choice is not a problem", R.string.home_sentry_off, row("operatingMode" to "onOnly", "enabled" to false).text.id)
    }

    @Test fun whereTheCarIsStaysOffTheScreen() {
        val s = status().put("safeZoneSuppressed", true).put("safeZoneName", "Home, 3 Main Street")
        val row = SimpleHomeState.of(Input(s, sentry)).sentry
        assertEquals(R.string.home_sentry_paused, row.text.id)
    }
}
