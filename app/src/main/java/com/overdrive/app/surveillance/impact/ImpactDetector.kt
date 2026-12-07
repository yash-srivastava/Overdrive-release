package com.overdrive.app.surveillance.impact

import kotlin.math.sqrt

/**
 * Parked bump detector over raw accelerometer samples (m/s², device frame).
 *
 * Gravity is tracked with a slow low-pass; the residual |a − ĝ| is the shock channel, which
 * absorbs the head unit's mount tilt. At 50 Hz a hit needs two consecutive samples over the
 * threshold so a single-sample glitch cannot fire; at slow rates (the 10 Hz DiLink 5 sensor) one
 * sample already spans [SLOW_RATE_PERIOD_MS] or more, so one is enough. Nothing fires during the
 * initial settle window while ĝ is still converging. Pure logic — no Android types — so it can be
 * replayed off-device.
 */
class ImpactDetector(
    private val thresholdMs2: Float,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val settleMs: Long = DEFAULT_SETTLE_MS,
    samplePeriodMs: Float = NOMINAL_PERIOD_MS,
) {
    private val gravityAlpha = gravityAlphaFor(samplePeriodMs)
    private val confirmSamples = confirmSamplesFor(samplePeriodMs)
    private var gx = 0f
    private var gy = 0f
    private var gz = 0f
    private var seeded = false
    private var firstSampleMs = 0L
    private var consecutiveOver = 0
    private var runPeak = 0f
    private var lastFireMs = Long.MIN_VALUE / 2

    /** Feed one sample. Returns the peak residual when a hit is confirmed, otherwise NaN. */
    fun onSample(ax: Float, ay: Float, az: Float, nowMs: Long): Float {
        if (!seeded) {
            gx = ax; gy = ay; gz = az
            seeded = true
            firstSampleMs = nowMs
            return Float.NaN
        }
        val rx = ax - gx
        val ry = ay - gy
        val rz = az - gz
        val residual = sqrt(rx * rx + ry * ry + rz * rz)
        gx += gravityAlpha * rx
        gy += gravityAlpha * ry
        gz += gravityAlpha * rz

        if (nowMs - firstSampleMs < settleMs) {
            consecutiveOver = 0
            runPeak = 0f
            return Float.NaN
        }
        if (residual >= thresholdMs2) {
            consecutiveOver++
            if (residual > runPeak) runPeak = residual
        } else {
            consecutiveOver = 0
            runPeak = 0f
            return Float.NaN
        }
        if (consecutiveOver >= confirmSamples && nowMs - lastFireMs >= cooldownMs) {
            val peak = runPeak
            lastFireMs = nowMs
            consecutiveOver = 0
            runPeak = 0f
            return peak
        }
        return Float.NaN
    }

    companion object {
        /** ~1 s time constant at the 50 Hz sampling rate the service requests. */
        const val GRAVITY_ALPHA = 0.02f
        const val CONFIRM_SAMPLES = 2
        const val NOMINAL_PERIOD_MS = 20f
        /** At or above this sample period one sample over the threshold confirms a hit. */
        const val SLOW_RATE_PERIOD_MS = 60f
        const val DEFAULT_COOLDOWN_MS = 30_000L
        const val DEFAULT_SETTLE_MS = 3_000L

        /** Keeps the ~1 s gravity time constant at any rate; exactly [GRAVITY_ALPHA] at 50 Hz. */
        fun gravityAlphaFor(periodMs: Float): Float {
            if (!(periodMs > 0f)) return GRAVITY_ALPHA
            return (periodMs / NOMINAL_PERIOD_MS * GRAVITY_ALPHA).coerceAtMost(0.5f)
        }

        fun confirmSamplesFor(periodMs: Float): Int =
            if (periodMs >= SLOW_RATE_PERIOD_MS) 1 else CONFIRM_SAMPLES

        /**
         * Period the service will really see: the requested one, unless the sensor cannot go
         * that fast (the DiLink 5 SMI230 reports minDelay 100000 µs, i.e. a fixed 10 Hz).
         */
        fun effectivePeriodMs(requestedUs: Int, sensorMinDelayUs: Int): Float =
            maxOf(requestedUs, sensorMinDelayUs) / 1000f

        /**
         * Residual thresholds per sensitivity. The measured driving noise floor on this sensor is
         * ±0.18 m/s² and a speed bump peaks near 3.5 m/s², so even "high" sits well above noise.
         */
        fun thresholdFor(sensitivity: String?): Float = when (sensitivity) {
            "high" -> 1.0f
            "low" -> 3.0f
            else -> 1.8f
        }
    }
}
