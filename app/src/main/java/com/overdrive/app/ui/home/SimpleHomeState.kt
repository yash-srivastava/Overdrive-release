package com.overdrive.app.ui.home

import androidx.annotation.StringRes
import com.overdrive.app.R
import com.overdrive.app.ui.model.DaemonState
import com.overdrive.app.ui.model.DaemonType
import org.json.JSONObject

/**
 * What Home says in the new interface, from the daemon's own answers. It never claims more than they
 * hold, and says nothing at all about what was not read.
 */
object SimpleHomeState {

    data class Say(@StringRes val id: Int)

    enum class Tone { ON, IDLE, WARN }

    data class Row(val text: Say, val tone: Tone)

    enum class Action(@StringRes val label: Int) {
        SERVICES(R.string.home_see_why),
        DASHCAM(R.string.home_open_dashcam),
        KEEP_RUNNING(R.string.home_keep_running),
        SENTRY(R.string.home_open_sentry),
        PARKING_HISTORY(R.string.home_history_on),
    }

    data class Home(val title: Say, val sub: Say?, val action: Action?, val dashcam: Row, val sentry: Row)

    /** Null = not answered. [faultBefore]: a reading some seconds ago already found the dashcam not writing. */
    class Input(
        val status: JSONObject?,
        val sentry: JSONObject?,
        val parking: JSONObject? = null,
        val inviteDismissed: Boolean = false,
        val waiting: Boolean = false,
        val faultBefore: Boolean = false,
        val dashcamPaused: Boolean = false,
        val serviceDown: Boolean = false,
        /** The windshield camera records every drive by itself. */
        val windshield: Boolean = false,
    )

    fun of(i: Input): Home {
        val dashcam = dashcam(i)
        val sentry = sentry(i)
        fun home(@StringRes title: Int, sub: Say? = null, action: Action? = null) =
            Home(Say(title), sub, action, dashcam, sentry)

        if (i.status == null) {
            return if (i.waiting) home(R.string.home_checking)
            else home(R.string.home_no_answer, Say(R.string.home_no_answer_sub), Action.SERVICES)
        }
        val driving = isDriving(i.status)
        if (isFault(i) && i.faultBefore) {
            return home(R.string.home_not_recording, Say(R.string.home_not_recording_sub), Action.DASHCAM.takeUnless { driving })
        }
        if (driving) return home(if (dashcam.tone == Tone.ON) R.string.home_recording else R.string.home_car_on)
        if (i.serviceDown) return home(R.string.home_service, Say(R.string.home_service_sub), Action.SERVICES)
        val block = block(i.sentry)
        // Cameras kept off: whatever is changed on the simple Sentry page, it would not watch. Only the row says it.
        if (block != null && carBlock(i.sentry!!) != Block.CAMERAS) {
            val why = if (block == Block.STOP) R.string.home_block_stop else R.string.home_block_power
            // The one-tap button only when it is enough.
            return home(R.string.home_sentry_cant, Say(why), if (applies(Action.KEEP_RUNNING, i.sentry, null)) Action.KEEP_RUNNING else Action.SENTRY)
        }
        if (applies(Action.PARKING_HISTORY, null, i.parking) && !i.inviteDismissed) {
            val sub = if (i.parking!!.optBoolean("snapshots", true)) R.string.home_history_sub else R.string.home_history_sub_off
            return home(R.string.home_history_title, Say(sub), Action.PARKING_HISTORY)
        }
        return home(if (dashcam.tone == Tone.ON) R.string.home_recording else R.string.home_your_car)
    }

    /** Whether the setting behind a button still needs it, whatever else Home has to say by now. */
    fun applies(action: Action, sentry: JSONObject?, parking: JSONObject?) = when (action) {
        Action.KEEP_RUNNING -> block(sentry) == Block.STOP && carBlock(sentry!!) == null
        Action.PARKING_HISTORY -> parking != null && !parking.optBoolean("enabled")
        else -> false
    }

    /** Whether the car already has the setting [action] saves. */
    fun isDone(action: Action, sentry: JSONObject?, parking: JSONObject?) = when (action) {
        Action.KEEP_RUNNING -> sentry?.optString("operatingMode") == "onAndOff"
        Action.PARKING_HISTORY -> parking?.optBoolean("enabled") == true
        else -> false
    }

    /**
     * [stopped]: the services OverDrive can't do without that were last found stopped. An old answer says nothing, and
     * neither does a check that finds the camera service stopped, since that is the service giving the status.
     */
    fun isServiceDown(stopped: List<DaemonState>, now: Long) =
        stopped.none { it.type == DaemonType.CAMERA_DAEMON } && stopped.any { now - it.lastUpdated in 0 until SERVICE_CHECK_MS }

    fun isDriving(status: JSONObject): Boolean {
        val gear = status.optJSONObject("recordingStatus")?.optString("gear").orEmpty()
        return status.optBoolean("acc") && gear in setOf("D", "S", "M", "N", "R")
    }

    /** On and supposed to write, but no video is being saved. Same rule as recording.js updateFromStatus(). */
    fun isFault(i: Input): Boolean {
        val rec = i.status?.optJSONObject("recordingStatus") ?: return false
        val mode = rec.optString("configuredMode")
        val due = rec.optBoolean("accOn") && (mode == "CONTINUOUS" || (mode == "DRIVE_MODE" && rec.optString("gear") in DRIVE_GEARS))
        return !i.dashcamPaused && mode !in setOf("NONE", "UNKNOWN", "PROXIMITY_GUARD") &&
            (rec.optBoolean("wedged") || (due && !isRecording(rec)))
    }

    /** Also true while a deferred start is under way; a Sentry clip is not the dashcam. */
    private fun isRecording(rec: JSONObject): Boolean {
        if (rec.optBoolean("wedged") || rec.optJSONObject("clip")?.optString("kind") == "SURVEILLANCE") return false
        val close = rec.optString("configuredMode") == "PROXIMITY_GUARD"
        return rec.optBoolean("isRecording") || (!close && rec.optBoolean("modeActive") && rec.optBoolean("pipelineRunning"))
    }

    private fun dashcam(i: Input): Row {
        val rec = i.status?.optJSONObject("recordingStatus")
        val mode = rec?.optString("configuredMode")
        return when {
            rec == null || mode == "UNKNOWN" -> Row(Say(if (i.waiting) R.string.home_checking_row else R.string.home_cant_check), Tone.IDLE)
            mode == "NONE" -> Row(Say(if (i.windshield) R.string.home_dash_off_windshield else R.string.home_dash_off), Tone.IDLE)
            i.dashcamPaused -> Row(Say(R.string.home_dash_service), Tone.IDLE)
            isFault(i) -> if (i.faultBefore) Row(Say(R.string.home_dash_fault), Tone.WARN) else Row(Say(R.string.home_checking_row), Tone.IDLE)
            isRecording(rec) && !i.status.optBoolean("gpuSurveillance") -> Row(Say(R.string.home_dash_now), Tone.ON)
            mode == "CONTINUOUS" -> Row(Say(R.string.home_dash_car_on), Tone.IDLE)
            mode == "PROXIMITY_GUARD" -> Row(Say(R.string.home_dash_close), Tone.IDLE)
            else -> Row(Say(R.string.home_dash_driving), Tone.IDLE)
        }
    }

    private enum class Block { STOP, POWER, CAMERAS }

    /** What keeps Sentry from watching a parked car. Same rule as surveillance.js _parkedBlock(). */
    private fun block(c: JSONObject?): Block? = when {
        c == null || !c.optBoolean("enabled") -> null
        c.optString("operatingMode") == "onOnly" -> Block.STOP
        else -> carBlock(c)
    }

    private fun carBlock(c: JSONObject): Block? = when {
        c.optString("cameraMode").equals("dilink5", true) && !c.optBoolean("di5ParkedKeepAlive") -> Block.POWER
        c.optBoolean("byd100fParkedSentrySupported") && !c.optBoolean("byd100fParkedSentry") -> Block.CAMERAS
        else -> null
    }

    private fun sentry(i: Input): Row {
        val status = i.status
        val c = i.sentry
        if (c == null || status == null) return Row(Say(if (i.waiting) R.string.home_checking_row else R.string.home_cant_check), Tone.IDLE)
        return when {
            !c.optBoolean("enabled") -> Row(Say(R.string.home_sentry_off), Tone.IDLE)
            block(c) != null -> Row(Say(R.string.home_sentry_blocked), Tone.WARN)
            status.optBoolean("gpuSurveillance") -> Row(Say(R.string.home_sentry_now), Tone.ON)
            // The place is not named: this screen is the one people photograph.
            status.optBoolean("safeZoneSuppressed") || status.optBoolean("inSafeZone") -> Row(Say(R.string.home_sentry_paused), Tone.IDLE)
            c.optBoolean("scheduleEnabled") -> Row(Say(R.string.home_sentry_hours), Tone.ON)
            c.optString("armMode") != "power" -> Row(Say(R.string.home_sentry_lock), Tone.ON)
            else -> Row(Say(if (c.optString("accOffMode") == "continuous") R.string.home_sentry_always else R.string.home_sentry_power), Tone.ON)
        }
    }

    private val DRIVE_GEARS = setOf("D", "S", "M", "N")

    private const val SERVICE_CHECK_MS = 60_000L
}
