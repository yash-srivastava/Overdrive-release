package com.overdrive.app.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

internal fun JSONObject.flag(name: String) {
    val flags = optJSONArray("anomalies") ?: JSONArray().also { put("anomalies", it) }
    if (!has("anomaly")) put("anomaly", name)
    flags.put(name)
}

/** All deltas are local to one producer. Pressure needs continuous, awake observation. */
internal class SystemPressure(private val interval: Long) {
    private var elapsed = -1L
    private var uptime = 0L
    private var wall = 0L
    private var busy = 0L
    private var writingSince = -1L
    private var generation = -1L
    private var stalled = false
    private var resume = 0L

    fun clocks(out: JSONObject, now: Long, awake: Long, civil: Long): Boolean {
        val span = now - elapsed
        val active = awake - uptime
        val gap = elapsed < 0 || span !in 1..(interval * 2 + 500) || active < 0 || abs(span - active) > 100
        out.put("uptimeMs", awake)
        if (elapsed >= 0) {
            out.put("elapsedMs", span).put("awakeMs", active).put("sleepMs", maxOf(0L, span - active))
            if (abs(civil - wall - span) > 2000) {
                out.put("wallJumpMs", civil - wall - span)
                out.flag("clock_jump")
            }
            if (gap) {
                out.put("coverageGap", true)
                if (span - active <= 100) out.flag("coverage_gap")
            }
        }
        if (gap) {
            busy = 0
            writingSince = -1
            resume = now
        }
        elapsed = now
        uptime = awake
        wall = civil
        return gap
    }

    fun observe(out: JSONObject): Boolean {
        val cpu = out.optJSONObject("cpuBusyPct")?.optDouble("cpu") ?: Double.NaN
        val prior = busy
        val saturated = cpu > 95.0
        busy = if (saturated && !out.optBoolean("coverageGap")) busy + out.optLong("awakeMs") else 0
        out.put("pressureMs", busy)
        if (busy >= 20_000 && prior < 20_000) out.flag("system_pressure")
        if (busy == 0L && prior >= 20_000) out.put("pressureEndedMs", prior)
        return saturated
    }

    fun encoder(out: JSONObject, writing: Boolean, id: Long, last: Long) {
        if (id != generation || !writing || writingSince < 0) {
            generation = id
            writingSince = if (writing) elapsed else -1
            stalled = false
        }
        val age = elapsed - maxOf(last, writingSince, resume)
        val delayed = writing && age > 5000 && last <= elapsed
        if (delayed && !stalled) out.flag(if (last >= writingSince) "encoder_stall" else "encoder_start_delay")
        if (stalled && !delayed) out.put("encoderRecovered", true)
        stalled = delayed
    }
}
