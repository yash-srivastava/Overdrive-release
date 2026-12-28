package com.overdrive.app.roadsense.source

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** RoadSense's detection steps back while BYD's camera view is up and through the ACC-on start-up. */
class VehicleStateGateYieldTest {

    @Test
    fun nothingWaitsWhileNothingHolds() {
        for (fast in booleanArrayOf(true, false)) {
            for (runningFast in booleanArrayOf(true, false)) {
                assertFalse(VehicleStateGate.sidecarWaits(fast, runningFast, held = false))
            }
        }
    }

    @Test
    fun whileHeldNothingThatAddsWorkStarts() {
        // The 100 Hz stream (D under the ACC-on start-up, or D in a parking shuffle with BYD's view up).
        assertTrue(VehicleStateGate.sidecarWaits(fast = true, runningFast = false, held = true))
        // The resident service's first start (P at ACC-on).
        assertTrue(VehicleStateGate.sidecarWaits(fast = false, runningFast = false, held = true))
    }

    @Test
    fun whileHeldTheStreamStillStops() {
        // D to R with BYD's view coming up: FAST to SLOW unregisters the sensors, so it goes through.
        assertFalse(VehicleStateGate.sidecarWaits(fast = false, runningFast = true, held = true))
    }
}
