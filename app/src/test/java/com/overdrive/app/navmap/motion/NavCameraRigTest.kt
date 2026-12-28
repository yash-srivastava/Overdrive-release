package com.overdrive.app.navmap.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class NavCameraRigTest {

    private val inf = Double.POSITIVE_INFINITY

    private fun pose(zoom: Double, tilt: Double, bearing: Double) = NavCameraRig.Pose().apply {
        lat = 52.37; lng = 4.89; this.zoom = zoom; this.tilt = tilt; this.bearing = bearing; paddingTop = 0.0
    }

    @Test fun freeDriveKeepsTheDriversZoomAndTiltWithTheCarInTheMiddle() {
        val rig = NavCameraRig()
        rig.freeDrive(15.2, 34.0)
        assertTrue(rig.freeDrive)
        assertTrue(rig.needsEntry)
        rig.follow(1_000L, null, 0L)
        var p = rig.update(1_050L, 52.37, 4.89, 123.0, 25.0, inf, inf, 720, false, false)!!
        // whatever the speed: no speed zoom, no guidance tilt, no anchor padding; heading-up
        repeat(40) { i -> p = rig.update(1_100L + i * 50L, 52.37, 4.89, 123.0, 25.0, inf, inf, 720, false, false)!! }
        assertEquals(15.2, p.zoom, 1e-9)
        assertEquals(34.0, p.tilt, 1e-9)
        assertEquals(0.0, p.paddingTop, 1e-9)
        assertEquals(123.0, p.bearing, 1e-9)
    }

    @Test fun freeDrivesZoomKeyLandsInAboutHalfASecond() {
        val rig = NavCameraRig()
        rig.freeDrive(15.0, 0.0)
        rig.follow(1_000L, null, 0L)
        rig.update(1_000L, 52.37, 4.89, 0.0, 0.0, inf, inf, 720, false, false)
        rig.zoomFreeDrive(16.0)
        assertEquals(16.0, rig.freeDriveZoom, 0.0)
        var p = rig.update(1_050L, 52.37, 4.89, 0.0, 0.0, inf, inf, 720, false, false)!!
        assertTrue(p.zoom > 15.0 && p.zoom < 16.0)
        // nine tenths of the way in about half a second, there in a second, never past it
        repeat(10) { i -> p = rig.update(1_100L + i * 50L, 52.37, 4.89, 0.0, 0.0, inf, inf, 720, false, false)!! }
        assertTrue("zoom ${p.zoom}", abs(p.zoom - 16.0) < 0.15)
        repeat(10) { i ->
            p = rig.update(1_600L + i * 50L, 52.37, 4.89, 0.0, 0.0, inf, inf, 720, false, false)!!
            assertTrue(p.zoom <= 16.0)
        }
        assertTrue("zoom ${p.zoom}", abs(p.zoom - 16.0) < 0.02)
    }

    @Test fun freeDriveEasesInFromTheCameraTheShortWayAndATripEndsIt() {
        val rig = NavCameraRig()
        rig.freeDrive(16.0, 0.0)
        // the first follow frame eases from where the camera is (north-up at 350°) to the heading (20°)
        rig.follow(1_000L, pose(16.0, 0.0, 350.0), 1_000L)
        assertTrue(rig.transitioning)
        val mid = rig.update(1_500L, 52.37, 4.89, 20.0, 10.0, inf, inf, 720, false, false)!!
        assertTrue("bearing ${mid.bearing}", mid.bearing > 350.0 || mid.bearing < 20.0)
        val end = rig.update(2_100L, 52.37, 4.89, 20.0, 10.0, inf, inf, 720, false, false)!!
        assertFalse(rig.transitioning)
        assertEquals(20.0, end.bearing, 1e-9)
        // a trip's camera: back to the guidance profile (speed zoom, guidance tilt, the puck low on the screen)
        rig.reset()
        assertFalse(rig.freeDrive)
        rig.follow(3_000L, null, 0L)
        val g = rig.update(3_050L, 52.37, 4.89, 20.0, 0.0, inf, inf, 720, false, false)!!
        assertEquals(17.8, g.zoom, 1e-9)
        assertEquals(NavCameraRig.GUIDANCE_TILT, g.tilt, 1e-9)
        assertTrue(g.paddingTop > 0.0)
    }

    @Test fun northUpHoldsInFreeDriveToo() {
        val rig = NavCameraRig()
        rig.freeDrive(16.0, 0.0)
        rig.follow(1_000L, null, 0L)
        rig.setNorthUp(1_000L, null, true, 0L)
        val p = rig.update(1_050L, 52.37, 4.89, 250.0, 10.0, inf, inf, 720, false, false)!!
        assertEquals(0.0, p.bearing, 0.0)
        assertTrue(rig.northUp)
    }
}
