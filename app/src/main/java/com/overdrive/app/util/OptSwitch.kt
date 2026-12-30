package com.overdrive.app.util

/**
 * Hidden kill switches for CPU savings: each saving is on unless `setprop debug.od.opt.<name> 0`, which puts back
 * the behaviour from before it. Read when the code path starts, never per sample. No user-facing setting.
 */
object OptSwitch {
    const val PREFIX = "debug.od.opt."

    /** Map puck: no gyro tap while the motion estimator's gyro fusion is compiled off. */
    const val PUCK_GYRO = "puck_gyro"

    /** RoadSense sidecar: the accelerometer and gyroscope at an explicit 100 Hz instead of "fastest". */
    const val IMU_100HZ = "imu100"

    /** Camera daemon: BYD SDK tags at info (no debug lines); "0" restores them at the next daemon start or ACC on. */
    const val SDK_LOGS = "sdk_logs"

    /** Clip indexing: the scan broadcast and MediaStore insert in-process; "0" spawns `am` and `content` again. */
    const val MEDIA_INDEX = "media_index"

    /**
     * CPU engine: the joined grid copy in 2-row stripes. Read once per process in native code
     * (CpuMosaicCompositor.cpp), not from Kotlin; "0" restores the 16-row stripes after a daemon restart.
     */
    const val GRID_ROWS = "grid_rows"

    /** Telemetry: one poll thread re-armed on a rate change, and the slow rate only 30 s after the overlay stops. */
    const val TELEMETRY_STEADY = "telemetry_steady"

    /** RoadSense fast dynamics poll: one read a second while the car stands (under 5 km/h), four while it moves. */
    const val FAST_POLL_STILL = "fast_poll_still"

    /** The ADAS register sweep (24 HAL reads a second while driving): off in every build unless set to "1". */
    const val ADAS_SWEEP = "adas_sweep"

    /** Logging: no logcat copy from the daemons (stdout is their log file) and only WARN/ERROR in logcat outside debug. */
    const val QUIET_LOGCAT = "quiet_logcat"

    /** OD map on the head unit, parked or driving: 20 fps below the 8155 class, 15 in a small pane (render and motion caps). */
    const val MAP_FPS = "map_fps"

    /** OD map: no camera move under one pixel or half a degree, and no puck move under half a pixel (they add up). */
    const val MAP_CAM_PX = "map_cam_px"

    /** Camera (legacy CPU-reader units): the HAL at the target rate in every state; 0 = native with even cadence as before. */
    const val HAL_TARGET = "hal_target"

    /**
     * Daemon status poll: only while a screen shows it, from one `ps` per tick. "0" restores the always-on poll
     * with per-launcher commands.
     */
    const val DAEMONS_POLL = "daemons_poll"

    /**
     * coldstart: the launcher compiled ahead of time after each install or update and once per boot (its baseline
     * profile, then `cmd package compile`), never while driving; "0" leaves compiling to Android's idle job.
     */
    const val LAUNCHER_AOT = "launcher_aot"

    /** coldstart: core's own APK compiled from its profile once per boot and update, with [LAUNCHER_AOT]; "0" only core's. */
    const val CORE_AOT = "core_aot"

    /** True only when [name]'s property is "1": for diagnostics that stay off unless asked for. */
    @JvmStatic
    fun optedIn(name: String): Boolean = prop(PREFIX + name) == "1"

    /** True unless [name]'s property is "0". */
    @JvmStatic
    fun on(name: String): Boolean = prop(PREFIX + name) != "0"

    private fun prop(key: String): String = try {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java)
            .invoke(null, key, "") as String
    } catch (_: Throwable) {
        ""
    }
}
