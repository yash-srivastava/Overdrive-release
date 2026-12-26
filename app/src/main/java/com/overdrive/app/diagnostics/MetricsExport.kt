package com.overdrive.app.diagnostics

import org.json.JSONObject
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Construct a fresh numeric projection. Unknown fields and nested objects stay local. */
internal class MetricsExport(private val zip: ZipOutputStream) {
    private var origin: Long? = null
    private var rows = 0L
    private var unreadable = 0
    private val counters = setOf("cpuPct", "rssKb", "heapBytes", "nativeBytes", "fds", "threads",
        "gcCount", "runnable", "sleepMs", "awakeMs", "windowMs", "frames", "maxFrameNs", "slow32ms",
        "slowCount", "slowThresholdMs", "anomalyThresholdMs", "fps", "missedCallbacks", "freeBytes", "sampleCpuNs", "writerCpuNs", "dropped", "queue",
        "bridgeCpuNs", "sampleNs", "delayMs", "pressureMs", "waitNs", "runtimeNs")

    init { entry("events-00000000.jsonl") }

    private fun entry(name: String) {
        zip.putNextEntry(ZipEntry(name).apply { time = 0 })
    }

    fun accept(line: String) {
        val row = try { JSONObject(line) } catch (_: Exception) { unreadable++; return }
        val category = row.optString("category")
        if (category !in categories) return
        val time = row.optLong("monoNs")
        val base = origin ?: time.also { origin = it }
        val camera = row.optString("process") == "camera"
        val kind = if (category == "frames") "window" else "sample"
        val site = when (row.optString("site")) {
            "camera.EGLCore#swapBuffers" -> "swaps"
            "ui.MainActivity#draw" -> "ui"
            "ai.YoloDetector#detect" -> "inference"
            else -> category
        }
        val out = JSONObject().put("session", "metrics").put("monoNs", time - base)
            .put("pid", if (camera) 2 else 1).put("process", if (camera) "camera" else "app")
            .put("seq", ++rows).put("category", category).put("event", kind)
            .put("severity", "INFO").put("site", site)
        for (key in counters) (row.opt(key) as? Number)?.let { out.put(key, it) }
        (row.optJSONObject("cpuBusyPct")?.opt("cpu") as? Number)?.let {
            out.put("cpuBusyPct", JSONObject().put("cpu", it))
        }
        zip.write((out.toString() + "\n").toByteArray())
    }

    fun finish(source: JSONObject) {
        entry("summary.json")
        val summary = JSONObject().put("session", "metrics").put("events", rows).put("projection", "metrics")
            .put("skippedSegments", source.optInt("skippedSegments"))
            .put("interrupted", source.optString("reason") != "stopped")
            .put("rotatedOut", source.optLong("rotatedOut")).put("unreadable", maxOf(unreadable, source.optInt("unreadable")))
        val drops = source.optJSONObject("dropped")
        summary.put("droppedTotal", drops?.keys()?.asSequence()?.sumOf { drops.optLong(it) } ?: 0L)
        zip.write(summary.toString().toByteArray())
    }

    private companion object {
        val categories = setOf("metrics", "frames", "overhead", "watchdog")
    }
}
