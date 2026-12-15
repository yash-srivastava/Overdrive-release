package com.overdrive.app.roadsense.sidecar

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

class RoadSenseImuSidecarResourceContractTest {

    @Test
    fun relaxedModeKeepsServiceResidentWithoutStreamingSensors() {
        val source = readSource()
        val slowBranch = source.substringAfter("if (rate == ImuRate.SLOW)")
            .substringBefore("val activeAccel")
        val sensorCallback = source.substringAfter(
            "override fun onSensorChanged(event: SensorEvent)"
        ).substringBefore("override fun onAccuracyChanged")

        assertTrue(slowBranch.contains("closeIpcSocket()"))
        assertTrue(slowBranch.contains("registeredRate = ImuRate.SLOW"))
        assertTrue(slowBranch.contains("return"))
        assertTrue(sensorCallback.contains("registeredRate != ImuRate.FAST"))
        assertFalse(source.contains("SensorManager.SENSOR_DELAY_NORMAL"))
    }

    @Test
    fun detectionAsksForAnExplicit100Hz() {
        val register = readSource().substringAfter("val delay = ").substringBefore("sm.registerListener(this, activeAccel")
        assertTrue(register.contains("OptSwitch.IMU_100HZ"))
        assertTrue(register.contains("DETECTION_PERIOD_US"))
        assertTrue(register.contains("SensorManager.SENSOR_DELAY_FASTEST"))
        org.junit.Assert.assertEquals(10_000, RoadSenseImuSidecarService.DETECTION_PERIOD_US)
    }

    @Test
    fun mapPuckRunsNoGyroTapWhileFusionIsOff() {
        // The estimator never uses the gyro while fusion is compiled off: the puck must not pay for the tap then,
        // and must start it again on its own if fusion is ever switched back on.
        assertFalse(com.overdrive.app.navmap.nav.VehicleMotionEstimator.GYRO_FUSION_ENABLED)
        val start = read("navmap/RoadSenseMapActivity.kt").substringAfter("private fun startGyroFusion()")
            .substringBefore("val t = android.os.HandlerThread(\"puck-gyro\"")
        assertTrue(start.contains("!com.overdrive.app.navmap.nav.VehicleMotionEstimator.GYRO_FUSION_ENABLED"))
        assertTrue(start.contains("OptSwitch.PUCK_GYRO"))
        assertTrue(start.contains("return"))
    }

    @Test
    fun optimisationSwitchesDefaultOn() {
        // Off the device there is no system property: every saving is on.
        assertTrue(com.overdrive.app.util.OptSwitch.on(com.overdrive.app.util.OptSwitch.PUCK_GYRO))
        assertTrue(com.overdrive.app.util.OptSwitch.on(com.overdrive.app.util.OptSwitch.IMU_100HZ))
    }

    private fun read(relative: String): String {
        val current = Paths.get("").toAbsolutePath()
        val path = listOf(
            current.resolve("src/main/java/com/overdrive/app/$relative"),
            current.resolve("app/src/main/java/com/overdrive/app/$relative"),
        ).firstOrNull(Files::exists) ?: error("Could not locate $relative")
        return String(Files.readAllBytes(path), StandardCharsets.UTF_8)
    }

    private fun readSource(): String {
        val current = Paths.get("").toAbsolutePath()
        val candidates = listOf(
            current.resolve(
                "src/main/java/com/overdrive/app/roadsense/sidecar/" +
                    "RoadSenseImuSidecarService.kt"
            ),
            current.resolve(
                "app/src/main/java/com/overdrive/app/roadsense/sidecar/" +
                    "RoadSenseImuSidecarService.kt"
            ),
        )
        val path: Path = candidates.firstOrNull(Files::exists)
            ?: error("Could not locate RoadSenseImuSidecarService.kt")
        return String(Files.readAllBytes(path), StandardCharsets.UTF_8)
    }
}
