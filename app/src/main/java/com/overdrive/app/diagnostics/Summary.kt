package com.overdrive.app.diagnostics

import org.json.JSONObject

/** All keys come from code sites or sampler constants. Cap cardinality even on long sessions. */
internal class Summary {
    private class Stats {
        var count = 0L
        var total = 0L
        var cpu = 0L
        var maximum = 0L
        var lastBucket = -1L
        var burst = 0
        fun add(row: JSONObject) {
            val ns = row.optLong("durationNs")
            count++
            total += ns
            cpu += row.optLong("cpuNs")
            maximum = maxOf(maximum, ns)
            val bucket = row.optLong("monoNs") / 1_000_000_000
            burst = if (bucket == lastBucket) burst + 1 else 1
            lastBucket = bucket
        }
        fun json() = JSONObject().put("calls", count).put("meanNs", total / count)
            .put("maxNs", maximum).put("cpuNs", cpu)
    }

    private val operations = mutableMapOf<String, Stats>()
    private val errors = mutableMapOf<String, Long>()
    private val alerts = mutableMapOf<String, Long>()
    private val categories = mutableMapOf<String, Long>()
    private val severities = mutableMapOf<String, Long>()
    private val peaks = mutableMapOf<String, Long>()
    private val drops = mutableMapOf<String, Long>()
    private val integrity = mutableMapOf<String, Long>()
    private var first = Long.MAX_VALUE
    private var last = 0L
    private var count = 0L
    private var session = ""
    private var detail = ""
    private var system: JSONObject? = null

    private fun increment(map: MutableMap<String, Long>, key: String): Long {
        val bounded = if (map.size < 128 || key in map) key else "other"
        val n = 1 + (map[bounded] ?: 0L)
        map[bounded] = n
        return n
    }

    fun accept(row: JSONObject) {
        count++
        session = row.optString("session")
        if (row.has("detail")) detail = row.optString("detail")
        if (system == null && row.has("system")) system = row.optJSONObject("system")
        first = minOf(first, row.optLong("timeMs"))
        last = maxOf(last, row.optLong("timeMs"))
        val process = row.optString("process")
        val key = "$process/${row.optString("site")}/${row.optString("event")}"
        val severity = row.optString("severity")
        increment(categories, row.optString("category"))
        increment(severities, severity)
        if (severity == "ERROR" || severity == "FATAL") {
            if (increment(errors, key) == 3L && !row.has("anomaly")) row.put("anomaly", "recurring_error")
        }
        if (row.has("durationNs")) {
            val stats = operations.getOrPut(if (operations.size < 2048 || key in operations) key else "other") { Stats() }
            stats.add(row)
            if (stats.burst == 50 && !row.has("anomaly") && row.optString("category") !in expectedFast) {
                row.put("anomaly", "repeated_call")
            }
        }
        val flags = row.optJSONArray("anomalies")
        if (flags != null) {
            for (i in 0 until flags.length()) increment(alerts, flags.getString(i) + "/" + key)
        } else if (row.has("anomaly")) increment(alerts, row.optString("anomaly") + "/" + key)
        val event = row.optString("event")
        if (event in issues) increment(integrity, event)
        if (event != "coverage_gap" && (row.optString("anomaly") == "coverage_gap" ||
                (flags != null && (0 until flags.length()).any { flags.optString(it) == "coverage_gap" }))) {
            increment(integrity, "coverage_gap")
        }
        if (row.has("dropped")) {
            val source = "$process/" + row.optString("epoch", row.optInt("pid").toString())
            if (drops.size < 256 || source in drops) drops[source] = row.optLong("dropped")
            else integrity["sourceLimit"] = 1L
        }
        for (field in metrics) if (row.has(field)) {
            val name = if (field == "maxFrameNs") "$process/${row.optString("site")}/$field" else "$process/$field"
            peaks[name] = maxOf(peaks[name] ?: 0, row.optLong(field))
        }
    }

    fun json(reason: String): JSONObject {
        val top = JSONObject()
        operations.entries.sortedByDescending { it.value.total }.take(40).forEach { top.put(it.key, it.value.json()) }
        return JSONObject().put("integrity", JSONObject(integrity)).put("schema", 1).put("session", session).put("detail", detail)
            .put("system", system).put("reason", reason).put("events", count)
            .put("startMs", if (count > 0) first else 0).put("endMs", last)
            .put("categories", JSONObject(categories)).put("severities", JSONObject(severities))
            .put("errors", JSONObject(errors)).put("anomalies", JSONObject(alerts))
            .put("peaks", JSONObject(peaks)).put("dropped", JSONObject(drops)).put("topSites", top)
    }

    companion object {
        private val issues = setOf("incomplete_tail", "daemon_unavailable", "daemon_drain_timeout", "coverage_gap")
        private val expectedFast = setOf("render", "camera")
        private val metrics = listOf("rssKb", "heapBytes", "nativeBytes", "threads", "fds", "cpuPct",
            "maxFrameNs", "delayMs", "queue", "sampleNs", "writeNs", "pending", "queueNs",
            "pressureMs", "runnable", "waitNs", "sleepMs", "sampleCpuNs", "writerCpuNs", "bridgeCpuNs")
    }
}
