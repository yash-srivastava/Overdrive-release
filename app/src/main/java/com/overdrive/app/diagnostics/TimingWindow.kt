package com.overdrive.app.diagnostics

import org.json.JSONObject

/** The render thread updates only primitive counters. The sampler formats one row per nonempty window. */
internal class TimingWindow(
    val site: String,
    private val slowMs: Int = 32,
    private val anomalyMs: Int = 100,
    private val anomaly: String = "slow_frame"
) {
    companion object {
        // DiLink 3 CPU inference normally takes 200 to 300 ms.
        fun inference() = TimingWindow("ai.YoloDetector#detect", 350, 600, "slow_inference")
    }

    private var count = 0L
    private var total = 0L
    private var maximum = 0L
    private var slow = 0L
    private var missed = 0L
    private var maxDraw = -1L
    private var maxLayout = -1L
    private var maxGpu = -1L

    @Synchronized
    fun add(ns: Long, dropped: Int = 0, draw: Long = -1, layout: Long = -1, gpu: Long = -1) {
        if (ns < 0) return
        count++
        total += ns
        maximum = maxOf(maximum, ns)
        if (ns > slowMs * 1_000_000L) slow++
        missed += dropped
        maxDraw = maxOf(maxDraw, draw)
        maxLayout = maxOf(maxLayout, layout)
        maxGpu = maxOf(maxGpu, gpu)
    }

    fun drain(ms: Long): JSONObject? {
        val values = synchronized(this) {
            if (count == 0L || ms <= 0) return null
            val row = longArrayOf(count, total, maximum, slow, missed, maxDraw, maxLayout, maxGpu)
            count = 0; total = 0; maximum = 0; slow = 0; missed = 0
            maxDraw = -1; maxLayout = -1; maxGpu = -1
            row
        }
        return JSONObject().apply {
            put("windowMs", ms).put("frames", values[0]).put("fps", values[0] * 1000.0 / ms)
            put("meanNs", values[1] / values[0]).put("maxFrameNs", values[2])
            put("slowThresholdMs", slowMs).put("anomalyThresholdMs", anomalyMs)
            put("slowCount", values[3]).put("missedCallbacks", values[4])
            if (slowMs == 32) put("slow32ms", values[3])
            if (values[5] >= 0) put("maxDrawNs", values[5])
            if (values[6] >= 0) put("maxLayoutNs", values[6])
            if (values[7] >= 0) put("maxGpuNs", values[7])
            if (values[2] > anomalyMs * 1_000_000L) put("anomaly", anomaly)
        }
    }
}
