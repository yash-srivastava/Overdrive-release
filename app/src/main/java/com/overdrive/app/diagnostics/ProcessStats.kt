package com.overdrive.app.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** procfs is optional on production builds. Never copy command lines or thread names. */
internal class ProcessStats(private val proc: File = File("/proc")) {
    private val cpu = mutableMapOf<String, Pair<Long, Long>>()
    private var threads = emptyMap<Int, Long>()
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
        lines(File(proc, "stat")) { line ->
            if (!line.startsWith("cpu")) return@lines
            val parts = line.trim().split(spaces)
            val ticks = parts.drop(1).take(8).map { it.toLong() }
            val total = ticks.sum()
            val idle = ticks[3] + ticks.getOrElse(4) { 0 }
            cpu.put(parts.first(), total to idle)?.let { (old, wasIdle) ->
                if (total > old) cpus.put(parts.first(), (100 - 100 * (idle - wasIdle) / (total - old)).coerceIn(0, 100))
            }
        }
        if (cpus.length() > 0) out.put("cpuBusyPct", cpus)
        if (!detailed) return
        val tasks = File(self, "task").listFiles() ?: return
        val fresh = mutableMapOf<Int, Long>()
        val rows = JSONArray()
        for (dir in tasks.take(192)) {
            val tid = dir.name.toIntOrNull() ?: continue
            lines(File(dir, "stat")) { line ->
                val fields = line.substringAfterLast(") ").split(' ')
                val ticks = fields[11].toLong() + fields[12].toLong()
                val old = threads[tid]
                fresh[tid] = ticks
                rows.put(JSONObject().put("tid", tid).put("state", fields[0]).put("cpuTicks", ticks)
                    .put("deltaTicks", old?.let { ticks - it }).put("core", fields[36].toIntOrNull()))
            }
        }
        out.put("tasks", rows).put("taskScanLimited", tasks.size > 192)
        if (threads.isNotEmpty()) out.put("startedTids", JSONArray(fresh.keys - threads.keys))
            .put("endedTids", JSONArray(threads.keys - fresh.keys))
        threads = fresh
    }

    fun daemons(out: JSONObject) {
        val fresh = mutableMapOf<Int, String>()
        for (dir in proc.listFiles() ?: return) {
            val pid = dir.name.toIntOrNull() ?: continue
            lines(File(dir, "comm")) { text ->
                val name = known[text.trim()] ?: return@lines
                fresh[pid] = name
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
        out.put("daemons", list)
        if (processes.isNotEmpty()) out.put("startedPids", JSONArray(fresh.keys - processes.keys))
            .put("endedPids", JSONArray(processes.keys - fresh.keys))
        if (fresh.values.toSet().size < fresh.size) out.put("anomaly", "duplicate_daemon")
        processes = fresh
    }

    companion object {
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
