package com.overdrive.app.byd.dilink5

import com.overdrive.app.byd.CarSvcTelemetry
import com.overdrive.app.logging.DaemonLogger
import org.json.JSONObject

/**
 * DI5 speed/gear/pedal samples read in the app process from BYD's `CarAdapterService`
 * ([DiLink5CarAdapterDynamicsFeed]) and relayed to the daemon over the existing vehicle-ingress
 * socket (`DILINK5_DYNAMICS`, #1869).
 *
 * The daemon cannot reach the adapter (shell uid, no Context) and, on firmware without the
 * autoservice dynamics owner, otherwise reads speed and gear from a full `dumpsys car_service`
 * that can be seconds old. [CarSvcTelemetry] prefers a sample from here over that dump while it is
 * at most [MAX_AGE_MS] old; the app process never stores samples, so its own reads are unchanged.
 *
 * A sample always carries a valid speed and a valid gear (1..6); pedals are -1 when the adapter
 * did not report them in range.
 */
object DiLink5AdapterDynamics {
    const val COMMAND = "DILINK5_DYNAMICS"
    /** Newest sample age the daemon still prefers over car_service. */
    const val MAX_AGE_MS = 1_000L
    const val MAX_SPEED_KMH = 300.0
    /** Cabin adapter `getGear()` domain: 1 P, 2 R, 3 N, 4 D, 5 M, 6 S (as `gearMode`). */
    const val GEAR_P = 1
    const val UNAVAILABLE = -1

    private val logger = DaemonLogger.getInstance("DiLink5AdapterDynamics")

    class Sample(
        @JvmField val speedKmh: Double,
        @JvmField val gear: Int,
        @JvmField val accelPercent: Int,
        @JvmField val brakePercent: Int,
        @JvmField val observedAtElapsedMs: Long
    ) {
        fun sameValues(other: Sample?): Boolean =
            other != null && speedKmh == other.speedKmh && gear == other.gear &&
                accelPercent == other.accelPercent && brakePercent == other.brakePercent
    }

    // ── Validation (pure) ────────────────────────────────────────────────────

    /** 1..6, else [UNAVAILABLE] (adapter error sentinel -10, 0 = not hydrated, out of range). */
    @JvmStatic
    fun gearOrUnavailable(raw: Int): Int = if (raw in 1..6) raw else UNAVAILABLE

    @JvmStatic
    fun pedalOrUnavailable(raw: Int): Int = if (raw in 0..100) raw else UNAVAILABLE

    /**
     * A finite 0..300 km/h reading (the -10 sentinel and NaN fail), else null. A 0.0 is the value
     * an unhydrated adapter (or a firmware whose getter never updates) returns, so it is only known
     * with live gear P, or once this connection has reported a moving speed ([speedProven]).
     */
    @JvmStatic
    fun speedOrNull(raw: Double, gear: Int, speedProven: Boolean): Double? {
        if (!raw.isFinite() || raw < 0.0 || raw > MAX_SPEED_KMH) return null
        if (raw == 0.0 && gear != GEAR_P && !speedProven) return null
        return raw
    }

    /** A complete sample from raw adapter reads, or null without a known speed and gear. */
    @JvmStatic
    fun sampleFromRaw(
        speedRaw: Double,
        gearRaw: Int,
        accelRaw: Int,
        brakeRaw: Int,
        speedProven: Boolean,
        observedAtElapsedMs: Long
    ): Sample? {
        if (observedAtElapsedMs <= 0L) return null
        val gear = gearOrUnavailable(gearRaw)
        if (gear == UNAVAILABLE) return null
        val speed = speedOrNull(speedRaw, gear, speedProven) ?: return null
        return Sample(
            speed, gear, pedalOrUnavailable(accelRaw), pedalOrUnavailable(brakeRaw),
            observedAtElapsedMs
        )
    }

    // ── Payload (pure) ───────────────────────────────────────────────────────

    @JvmStatic
    fun encodeInto(request: JSONObject, sample: Sample): JSONObject {
        request.put("observedElapsedMs", sample.observedAtElapsedMs)
        request.put("speedKmh", sample.speedKmh)
        request.put("gear", sample.gear)
        request.put("accel", sample.accelPercent)
        request.put("brake", sample.brakePercent)
        return request
    }

    /**
     * Re-validates a received payload. The producer shares this device's elapsedRealtime clock, so
     * the sample keeps its read time, capped at receipt; a time after receipt is not this boot's.
     */
    @JvmStatic
    fun decode(request: JSONObject?, receivedAtElapsedMs: Long): Sample? {
        if (request == null || request.optInt("protocol", -1) != 1) return null
        val observedAt = request.optLong("observedElapsedMs", 0L)
        if (observedAt <= 0L || observedAt > receivedAtElapsedMs) return null
        val gear = gearOrUnavailable(request.optInt("gear", UNAVAILABLE))
        if (gear == UNAVAILABLE) return null
        val speed = request.optDouble("speedKmh", Double.NaN)
        if (!speed.isFinite() || speed < 0.0 || speed > MAX_SPEED_KMH) return null
        return Sample(
            speed, gear,
            pedalOrUnavailable(request.optInt("accel", UNAVAILABLE)),
            pedalOrUnavailable(request.optInt("brake", UNAVAILABLE)),
            observedAt
        )
    }

    // ── Freshness (pure) ─────────────────────────────────────────────────────

    @JvmStatic
    fun isFresh(sample: Sample?, nowElapsedMs: Long): Boolean {
        if (sample == null) return false
        val age = nowElapsedMs - sample.observedAtElapsedMs
        return age in 0..MAX_AGE_MS
    }

    @JvmStatic
    fun isNewer(currentEpoch: Long, currentSequence: Long, epoch: Long, sequence: Long): Boolean =
        epoch > 0L && sequence > 0L &&
            (epoch > currentEpoch || (epoch == currentEpoch && sequence > currentSequence))

    @JvmStatic
    fun toObservation(sample: Sample, nowElapsedMs: Long): CarSvcTelemetry.DynamicObservation =
        CarSvcTelemetry.DynamicObservation(
            Math.round(sample.speedKmh).toInt(),
            sample.accelPercent,
            sample.brakePercent,
            sample.gear,
            nowElapsedMs - sample.observedAtElapsedMs
        )

    // ── Daemon state ─────────────────────────────────────────────────────────

    private val lock = Any()
    private var sourceEpoch = 0L
    private var sequence = 0L
    @Volatile private var latest: Sample? = null
    @Volatile private var live = false

    /** Daemon ingress for one `DILINK5_DYNAMICS` message; false when stale, old or malformed. */
    @JvmStatic
    fun accept(epoch: Long, seq: Long, sample: Sample?, nowElapsedMs: Long): Boolean {
        if (sample == null || !isFresh(sample, nowElapsedMs)) return false
        synchronized(lock) {
            if (!isNewer(sourceEpoch, sequence, epoch, seq)) return false
            sourceEpoch = epoch
            sequence = seq
            latest = sample
            if (!live) {
                live = true
                logger.info("DI5 dynamics: car adapter live (pedals "
                    + (if (sample.accelPercent >= 0 && sample.brakePercent >= 0) "valid" else "unavailable")
                    + ")")
            }
        }
        return true
    }

    /** The newest sample while at most [MAX_AGE_MS] old; null leaves the caller on car_service. */
    @JvmStatic
    fun current(nowElapsedMs: Long): Sample? {
        val sample = latest ?: return null
        if (isFresh(sample, nowElapsedMs)) return sample
        synchronized(lock) {
            if (live && latest === sample) {
                live = false
                logger.info("DI5 dynamics: car adapter lost; falling back to car_service")
            }
        }
        return null
    }

    /** [current] as a [CarSvcTelemetry.DynamicObservation] aged from its adapter read. */
    @JvmStatic
    fun currentObservation(): CarSvcTelemetry.DynamicObservation? {
        if (latest == null) return null
        val now = android.os.SystemClock.elapsedRealtime()
        return current(now)?.let { toObservation(it, now) }
    }

    @JvmStatic
    fun clearForTest() {
        synchronized(lock) {
            sourceEpoch = 0L
            sequence = 0L
            latest = null
            live = false
        }
    }
}
