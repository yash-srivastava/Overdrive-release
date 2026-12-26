package com.overdrive.app.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** procfs is optional on production builds. Never copy command lines or thread names. */
internal class ProcessStats(private val proc: File = File("/proc")) {
    private val cpu = mutableMapOf<String, Pair<Long, Long>>()
    private data class Task(val start: Long, val ticks: Long, val scheduler: LongArray?)
    private var threads = emptyMap<Int, Task>()
    private var lastComplete = false
    private val missing = mutableSetOf<String>()
    private val unavailable = mutableMapOf<String, String>()
    private var previousServices = emptyMap<Int, Pair<Long, Long>>()

    fun reset() {
        cpu.clear()
        threads = emptyMap()
        previousServices = emptyMap()
        lastComplete = false
    }

    private fun probe(file: String, out: JSONObject, read: (String) -> Unit) {
        if (file !in unavailable) {
            try {
                File(proc, file).forEachLine(action = read)
                missing.remove(file)
            } catch (_: SecurityException) {
                unavailable[file] = "denied"
            } catch (e: java.io.IOException) {
                if (e.message?.contains("EACCES") == true) unavailable[file] = "denied"
                else if (!missing.add(file)) unavailable[file] = "unavailable"
            }
        }
        out.put(file + "Source", unavailable[file] ?: if (file in missing) "missing" else "readable")
    }
    private var processes = emptyMap<Int, String>()
    private val self = File(proc, "self")
    private val spaces = Regex("\\s+")

    private fun lines(file: File, consume: (String) -> Unit) {
        try { file.forEachLine(action = consume) } catch (_: Exception) { }
    }

    fun read(out: JSONObject, detailed: Boolean) {
        lines(File(self, "status")) { line ->
            val field = when (line.substringBefore(':')) {
                "VmSize" -> "virtualKb"
                "VmRSS" -> "rssKb"
                "VmSwap" -> "swapKb"
                "Threads" -> "threads"
                "voluntary_ctxt_switches" -> "voluntarySwitches"
                "nonvoluntary_ctxt_switches" -> "involuntarySwitches"
                else -> return@lines
            }
            out.put(field, line.substringAfter(':').trim().substringBefore(' ').toLongOrNull())
        }
        lines(File(self, "io")) { line ->
            val field = line.substringBefore(':')
            if (field in ioFields) out.put(field, line.substringAfter(':').trim().toLongOrNull())
        }
        File(self, "fd").list()?.let { out.put("fds", it.size) }
        val cpus = JSONObject()
        probe("stat", out) { line ->
            if (line.startsWith("procs_running ")) out.put("runnable", line.substringAfter(' ').trim().toIntOrNull())
            if (line.startsWith("procs_blocked ")) out.put("blocked", line.substringAfter(' ').trim().toIntOrNull())
            if (!line.startsWith("cpu")) return@probe
            val parts = line.trim().split(spaces)
            val ticks = parts.drop(1).take(8).map { it.toLongOrNull() ?: return@probe }
            if (ticks.size < 4) return@probe
            if (parts.first() == "cpu") out.put("cpuTicks", JSONArray(ticks))
            val total = ticks.sum()
            val idle = ticks[3] + ticks.getOrElse(4) { 0 }
            cpu.put(parts.first(), total to idle)?.let { (old, wasIdle) ->
                if (total > old && idle - wasIdle in 0..(total - old)) {
                    cpus.put(parts.first(), 100.0 - 100.0 * (idle - wasIdle) / (total - old))
                } else out.put("counterReset", true)
            }
        }
        if (cpus.length() > 0) out.put("cpuBusyPct", cpus)
        if (!detailed) return
        for (resource in pressureFiles) {
            probe("pressure/$resource", out) { line ->
                val parts = line.split(' ')
                if (parts.first() in listOf("some", "full")) {
                    val micros = parts.last().substringAfter("total=").toLongOrNull()
                    if (micros != null) out.put("psi_${resource}_${parts.first()}_us", micros)
                }
            }
        }
        probe("meminfo", out) { line ->
            val field = line.substringBefore(':')
            if (field in memoryFields) out.put(field + "Kb", line.substringAfter(':').trim().substringBefore(' ').toLongOrNull())
        }
        probe("vmstat", out) { line ->
            val field = line.substringBefore(' ')
            if (field in vmFields) out.put(field, line.substringAfter(' ').trim().toLongOrNull())
        }
        val tasks = File(self, "task").listFiles() ?: return
        val fresh = mutableMapOf<Int, Task>()
        val rows = ArrayList<JSONObject>()
        val roles = linkedMapOf<String, JSONObject>()
        val mainTid = runCatching { File(self, "stat").bufferedReader().use { it.readLine()?.substringBefore(' ')?.toIntOrNull() } }.getOrNull()
        var waiting = 0L
        var running = 0L
        var valid = 0
        // Cap the payload, not the identity scan. Camera threads can start late.
        for (dir in tasks) {
            val tid = dir.name.toIntOrNull() ?: continue
            lines(File(dir, "stat")) { line ->
                val fields = line.substringAfterLast(") ").split(' ')
                val ticks = fields[11].toLong() + fields[12].toLong()
                val start = fields[19].toLong()
                val old = threads[tid]?.takeIf { it.start == start && it.ticks <= ticks }
                val name = line.substringAfter('(').substringBeforeLast(") ")
                val role = when {
                    tid == mainTid || name == "main" -> "main"
                    name.startsWith("GLThread ") && name.substring(9).toLongOrNull() != null -> "GLThread"
                    else -> threadNames[name]
                }
                val selected = role != null && role !in roles
                if (!selected && rows.size >= MAX_ROWS) {
                    fresh[tid] = Task(start, ticks, null)
                    return@lines
                }
                val item = JSONObject().put("tid", tid).put("state", fields[0]).put("cpuTicks", ticks)
                    .put("startTicks", start).put("deltaTicks", old?.let { ticks - it.ticks })
                    .put("core", fields[36].toIntOrNull()).put("role", role)
                var stat: LongArray? = null
                if (selected) {
                    roles[role] = item
                    lines(File(dir, "schedstat")) { counters ->
                        val values = counters.trim().split(spaces).take(3).map { it.toLong() }.toLongArray()
                        if (values.size == 3 && values[0] > 0) stat = values
                    }
                    val prior = old?.scheduler
                    val next = stat
                    if (next != null && prior != null && next.indices.all { next[it] >= prior[it] }) {
                        val run = next[0] - prior[0]
                        val wait = next[1] - prior[1]
                        item.put("runtimeNs", run).put("waitNs", wait).put("slices", next[2] - prior[2])
                        waiting += wait
                        running += run
                        valid++
                    }
                }
                fresh[tid] = Task(start, ticks, stat)
                if (!selected) rows.add(item)
            }
        }
        out.put("tasks", JSONArray(roles.values + rows.take(MAX_ROWS - roles.size)))
            .put("taskScanLimited", tasks.size != fresh.size).put("taskDetailsLimited", fresh.size > MAX_ROWS)
        out.put("schedulerSamples", valid)
        if (valid > 0) out.put("waitNs", waiting).put("runtimeNs", running)
        val complete = tasks.size == fresh.size
        if (lastComplete && complete) {
            out.put("startedTids", JSONArray(fresh.keys.filter { threads[it]?.start != fresh[it]?.start }))
                .put("endedTids", JSONArray(threads.keys.filter { threads[it]?.start != fresh[it]?.start }))
        }
        lastComplete = complete
        threads = fresh
    }

    fun daemons(out: JSONObject) {
        val fresh = mutableMapOf<Int, String>()
        val services = JSONArray()
        val previous = mutableMapOf<Int, Pair<Long, Long>>()
        for (dir in proc.listFiles() ?: return) {
            val pid = dir.name.toIntOrNull() ?: continue
            lines(File(dir, "comm")) { text ->
                val name = text.trim()
                known[name]?.let { fresh[pid] = it }
                val role = serviceNames[name] ?: return@lines
                lines(File(dir, "stat")) { value ->
                    val fields = value.substringAfterLast(") ").split(' ')
                    val start = fields[19].toLong()
                    val ticks = fields[11].toLong() + fields[12].toLong()
                    val prior = previousServices[pid]?.takeIf { it.first == start && ticks >= it.second }
                    previous[pid] = start to ticks
                    services.put(JSONObject().put("role", role).put("cpuTicks", ticks)
                        .put("deltaTicks", prior?.let { ticks - it.second }).put("rssPages", fields[21].toLong()))
                }
            }
        }
        val list = JSONArray()
        for ((pid, name) in fresh) {
            val entry = JSONObject().put("pid", pid).put("role", name)
            lines(File(proc, "$pid/stat")) { line ->
                val fields = line.substringAfterLast(") ").split(' ')
                entry.put("state", fields[0]).put("parentPid", fields[1].toInt())
                    .put("cpuTicks", fields[11].toLong() + fields[12].toLong())
                    .put("threads", fields[17].toInt()).put("rssPages", fields[21].toLong())
            }
            list.put(entry)
        }
        previousServices = previous
        out.put("daemons", list).put("services", services)
        out.put("serviceCoverage", if (services.length() > 0) "observed_subset" else "unknown")
        if (processes.isNotEmpty()) out.put("startedPids", JSONArray(fresh.keys - processes.keys))
            .put("endedPids", JSONArray(processes.keys - fresh.keys))
        if (fresh.values.toSet().size < fresh.size) out.flag("duplicate_daemon")
        processes = fresh
    }

    companion object {
        private val pressureFiles = listOf("cpu", "io", "memory")
        private val memoryFields = setOf("MemAvailable", "SwapFree", "CmaFree", "Dirty", "Writeback", "Slab")
        private val vmFields = setOf("pgfault", "pgmajfault", "pgpgin", "pgpgout", "pswpin", "pswpout",
            "pgscan_kswapd", "pgscan_direct", "allocstall", "oom_kill")
        private val serviceNames = mapOf("surfaceflinger" to "compositor", "system_server" to "framework",
            "autoservice" to "vehicle_service", "bmmcameraserver" to "camera_server",
            "carplayserv" to "projection_host", ".byd.bydlogtool" to "vehicle_log",
            "cameraserver" to "camera_server", "media.codec" to "media_codec",
            "mm-qcamera-daem" to "camera_vendor", "audioserver" to "audio", "mediaserver" to "media",
            "ndroid.systemui" to "system_ui", "com.android.sys" to "system_ui_candidate")
        private const val MAX_ROWS = 192
        private val threadNames = listOf("RenderThread", "BydEvents", "BYDAutoManagerT", "CpuRecordLane",
            "CLFeedClient", "CLFeedFast", "CLFeedSlow", "GLThread", "GL-RenderLoop", "GL-EncoderLane",
            "GpuEncoderDrainer", "GpuDiskWriter").associateBy { it.take(15) }
        private val ioFields = setOf("rchar", "wchar", "syscr", "syscw", "read_bytes", "write_bytes", "cancelled_write_bytes")
        private val known = listOf("byd_cam_daemon", "sentry_daemon", "telegram_bot_daemon",
            "acc_sentry_daemon", "sentry_proxy").associateBy { it.take(15) }
    }
}

internal class Trends {
    private val samples = ArrayDeque<LongArray>()

    fun observe(heap: Long, gc: Long, fds: Long, threads: Long): String? {
        samples.addLast(longArrayOf(heap, gc, fds, threads))
        if (samples.size < 8) return null
        val start = samples.removeFirst()
        return when {
            gc > start[1] && heap - start[0] > 16 * 1024 * 1024 && samples.all { it[0] > start[0] } -> "heap_growth_after_gc"
            start[2] >= 0 && fds - start[2] >= 24 && samples.all { it[2] > start[2] } -> "descriptor_growth"
            start[3] >= 0 && threads - start[3] >= 20 -> "thread_growth"
            else -> null
        }
    }
}
