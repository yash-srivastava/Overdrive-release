package com.overdrive.app.daemon

import com.overdrive.app.daemon.DaemonThreads.Tier
import java.io.File
import java.io.FileInputStream
import java.util.Locale

/**
 * The daemon's thread-time line, every [SECONDS] s: each core tier's busy share (/proc/stat), the time-critical and
 * feed threads' run and run-queue wait (`schedstat`) with the core each last ran on (`stat` field 39), and the same
 * totals for BYD's camera services and the app's cluster HUD threads. What the next drive shows about core placement.
 * Buffers are reused; one tick makes a few hundred small objects.
 */
internal class ThreadTimeLog {
    private val cpu = CpuStat()
    private val buf = ByteArray(1024)
    private val three = LongArray(3)
    private val watched = BYD_CAMERA.map { WatchedProcess(it, it, null, LOOKUP_MS) } +
        // The app's cluster HUD threads (CustomLayouts-hud), which follow this daemon's placement.
        WatchedProcess("cluster HUD", "com.overdrive.app", "CustomLayouts-h", SECONDS * 1000)
    private var atNs = 0L
    private var odTicks = -1L

    /** One sample; the line, or null on the first (the baseline). Sweeper thread only. */
    fun tick(threads: Collection<CpuPlacement.Tracked>, layout: CpuLayout, where: String): String? {
        val now = System.nanoTime()
        val secs = (now - atNs) / 1e9
        val first = atNs == 0L
        atNs = now
        val cpuRead = cpu.read()
        val tc = ArrayList<Sample>()
        val feed = ArrayList<Sample>()
        for (t in threads) {
            if (!t.alive()) continue
            val n = ProcText.read(t.schedstat, buf)
            if (n <= 0 || ProcText.longs(buf, 0, n, three) < 3) continue
            val known = t.read || t.fresh
            val run = three[0] - if (t.read) t.run else 0L
            val wait = three[1] - if (t.read) t.wait else 0L
            val turns = three[2] - if (t.read) t.turns else 0L
            t.run = three[0]; t.wait = three[1]; t.turns = three[2]; t.read = true
            if (first || !known || run < 0 || wait < 0) continue
            val s = Sample(t.name, run, wait, turns, lastCore(t.stat))
            if (t.tier == Tier.TIME_CRITICAL) tc += s else if (t.tier == Tier.ABOVE_NORMAL) feed += s
        }
        val od = odShare(secs)
        val procs = watched.mapNotNull { it.sample(buf, three) }
        if (first) return null
        val tiers = layout.tiers.map { it.mask to if (cpuRead) cpu.busyPct(it.mask) else -1 }
            .ifEmpty { listOf(layout.allMask to if (cpuRead) cpu.busyPct(layout.allMask) else -1) }
        return line(secs.toInt(), tiers, od, where, tc, feed, procs)
    }

    private fun lastCore(stat: String): Int {
        val n = ProcText.read(stat, buf)
        return if (n <= 0) -1 else ProcText.statField(buf, n, 39).toInt()
    }

    /** This process's CPU over [secs], in % of one core (utime + stime, fields 14-15 of /proc/self/stat). */
    private fun odShare(secs: Double): Int {
        val n = ProcText.read("/proc/self/stat", buf)
        if (n <= 0) return -1
        val ticks = ProcText.statField(buf, n, 14) + ProcText.statField(buf, n, 15)
        val before = odTicks
        odTicks = ticks
        if (before < 0 || secs <= 0) return -1
        return ((ticks - before) * 100.0 / CLOCK_HZ / secs).toInt()
    }

    internal class Sample(val name: String, val run: Long, val wait: Long, val turns: Long, val core: Int)

    internal class ProcSample(val name: String, val threads: Int, val run: Long, val wait: Long, val busiest: Sample?)

    /**
     * Another process's threads, found by name: [process] is its cmdline's first word, without the directory (its
     * comm holds the first 15 characters for a native program, the last 15 for an app). Only the threads whose comm
     * starts with [threadPrefix] count when one is given; their times are summed. The pid is looked up again when it
     * ends, at most every [lookupMs]; unreadable /proc entries are simply missing.
     */
    internal class WatchedProcess(val label: String, private val process: String, private val threadPrefix: String?,
                                  private val lookupMs: Long) {
        private val comms = setOf(process.take(15), process.takeLast(15))
        private var pid = 0
        private var lookedUpMs = -lookupMs
        private var tids = IntArray(0)
        private var runs = LongArray(0)
        private var waits = LongArray(0)
        private var count = -1

        fun sample(buf: ByteArray, three: LongArray): ProcSample? {
            if (pid != 0 && comm(pid, 0, buf) !in comms) pid = 0
            if (pid == 0) {
                val now = System.currentTimeMillis()
                if (now - lookedUpMs < lookupMs) return null
                lookedUpMs = now
                pid = find(buf)
                count = -1
                if (pid == 0) return null
            }
            val names = File("/proc/$pid/task").list() ?: return null
            val newTids = IntArray(names.size)
            val newRuns = LongArray(names.size)
            val newWaits = LongArray(names.size)
            var n = 0
            var run = 0L
            var wait = 0L
            var topTid = 0
            var topRun = -1L
            var topWait = 0L
            for (s in names) {
                val tid = s.toIntOrNull() ?: continue
                if (threadPrefix != null && comm(pid, tid, buf)?.startsWith(threadPrefix) != true) continue
                val len = ProcText.read("/proc/$pid/task/$tid/schedstat", buf)
                if (len <= 0 || ProcText.longs(buf, 0, len, three) < 2) continue
                newTids[n] = tid; newRuns[n] = three[0]; newWaits[n] = three[1]; n++
                if (count < 0) continue
                val i = java.util.Arrays.binarySearch(tids, 0, count, tid)
                val dr = three[0] - if (i >= 0) runs[i] else 0L
                val dw = three[1] - if (i >= 0) waits[i] else 0L
                if (dr < 0 || dw < 0) continue
                run += dr
                wait += dw
                if (dr > topRun) { topRun = dr; topWait = dw; topTid = tid }
            }
            val wasBaseline = count < 0
            sortTogether(newTids, newRuns, newWaits, n)
            tids = newTids; runs = newRuns; waits = newWaits; count = n
            if (wasBaseline || n == 0) return null
            var busiest: Sample? = null
            if (topTid != 0) {
                val name = comm(pid, topTid, buf) ?: "?"
                val len = ProcText.read("/proc/$pid/task/$topTid/stat", buf)
                busiest = Sample(name, topRun, topWait, 0, if (len > 0) ProcText.statField(buf, len, 39).toInt() else -1)
            }
            return ProcSample(label, n, run, wait, busiest)
        }

        private fun find(buf: ByteArray): Int {
            for (s in File("/proc").list() ?: return 0) {
                val p = s.toIntOrNull() ?: continue
                if (comm(p, 0, buf) !in comms) continue
                if (process.length <= 15 || firstWord(p, buf) == process) return p
            }
            return 0
        }

        /** The cmdline's first word without its directory: "mm-qcamera-daemon", "com.overdrive.app". */
        private fun firstWord(pid: Int, buf: ByteArray): String? {
            val n = ProcText.read("/proc/$pid/cmdline", buf)
            if (n <= 0) return null
            var end = 0
            while (end < n && buf[end].toInt() != 0) end++
            var start = end
            while (start > 0 && buf[start - 1].toInt() != '/'.code) start--
            return String(buf, start, end - start, Charsets.UTF_8)
        }

        private fun comm(pid: Int, tid: Int, buf: ByteArray): String? {
            val n = ProcText.read(if (tid == 0) "/proc/$pid/comm" else "/proc/$pid/task/$tid/comm", buf)
            return if (n <= 0) null else String(buf, 0, n, Charsets.UTF_8).trim()
        }

        private fun sortTogether(t: IntArray, a: LongArray, b: LongArray, n: Int) {
            for (i in 1 until n) {
                val kt = t[i]; val ka = a[i]; val kb = b[i]
                var j = i - 1
                while (j >= 0 && t[j] > kt) { t[j + 1] = t[j]; a[j + 1] = a[j]; b[j + 1] = b[j]; j-- }
                t[j + 1] = kt; a[j + 1] = ka; b[j + 1] = kb
            }
        }
    }

    companion object {
        const val SECONDS = 120L
        /** BYD's camera services on DiLink 3 head units: the camera HAL daemon and BYD's camera server. */
        val BYD_CAMERA = listOf("mm-qcamera-daemon", "bmmcameraserver")
        internal const val LOOKUP_MS = 600_000L
        internal const val CLOCK_HZ = 100.0
        private const val LISTED = 10
        private const val MIN_LISTED_NS = 50_000_000L

        /**
         * `Thread time over 120 s: cores 0-3 87% busy, 4-7 41%; daemon 52% of a core; time-critical on 4-7 |
         * time-critical, 9 threads: ran 38.1 s, waited 2.0 s (5%, 0.09 ms a turn); ran/waited s, last core:
         * CpuRecordLane 11.9/0.60/5, ... | feed, ... | mm-qcamera-daemon, 58 threads: ran 64.0 s, waited 9.3 s (15%);
         * busiest CAM_c2d 50.6/7.7/2 | ...`
         */
        internal fun line(secs: Int, tiers: List<Pair<Long, Int>>, odPct: Int, where: String, tc: List<Sample>,
                          feed: List<Sample>, procs: List<ProcSample>): String {
            val b = StringBuilder(1024).append("Thread time over ").append(secs).append(" s: cores ")
            for ((i, t) in tiers.withIndex()) {
                if (i > 0) b.append(", ")
                b.append(CpuLayout.list(t.first)).append(' ').append(if (t.second < 0) "?" else "${t.second}%")
                if (i == 0) b.append(" busy")
            }
            b.append("; daemon ").append(if (odPct < 0) "?" else "$odPct%").append(" of a core; time-critical on ").append(where)
            group(b, "time-critical", tc)
            group(b, "feed", feed)
            for (p in procs) {
                b.append(" | ").append(p.name).append(", ").append(p.threads).append(if (p.threads == 1) " thread: " else " threads: ")
                totals(b, p.run, p.wait, -1)
                p.busiest?.let { b.append("; busiest "); entry(b, it) }
            }
            return b.toString()
        }

        private fun group(b: StringBuilder, what: String, all: List<Sample>) {
            var run = 0L
            var wait = 0L
            var turns = 0L
            for (s in all) { run += s.run; wait += s.wait; turns += s.turns }
            b.append(" | ").append(what).append(", ").append(all.size).append(if (all.size == 1) " thread: " else " threads: ")
            totals(b, run, wait, turns)
            val shown = all.filter { it.run >= MIN_LISTED_NS || it.wait >= MIN_LISTED_NS }.sortedByDescending { it.run }
            if (shown.isEmpty()) return
            b.append("; ran/waited s, last core: ")
            for ((i, s) in shown.take(LISTED).withIndex()) {
                if (i > 0) b.append(", ")
                entry(b, s)
            }
            if (shown.size > LISTED) b.append(", +").append(shown.size - LISTED)
        }

        private fun totals(b: StringBuilder, run: Long, wait: Long, turns: Long) {
            b.append("ran ").append(duration(run)).append(", waited ").append(duration(wait)).append(" (")
                .append(if (run > 0) "${wait * 100 / run}%" else "-")
            if (turns > 0) b.append(String.format(Locale.ROOT, ", %.2f ms a turn", wait / 1e6 / turns))
            b.append(')')
        }

        private fun entry(b: StringBuilder, s: Sample) {
            b.append(s.name).append(' ').append(secs(s.run)).append('/').append(secs(s.wait)).append('/')
                .append(if (s.core < 0) "?" else s.core.toString())
        }

        /** Seconds, with two decimals under one. */
        private fun secs(ns: Long): String = String.format(Locale.ROOT, if (ns < 1_000_000_000L) "%.2f" else "%.1f", ns / 1e9)

        /** "38.1 s", or "45 ms" under a second. */
        private fun duration(ns: Long): String =
            if (ns < 1_000_000_000L) "${ns / 1_000_000} ms" else String.format(Locale.ROOT, "%.1f s", ns / 1e9)
    }
}

/**
 * The process-time line, logged with the thread-time line every [ThreadTimeLog.SECONDS] s: how many core-seconds were
 * busy and how many went to interrupts (/proc/stat), the processes that used the most (utime + stime of
 * /proc/<pid>/stat; a process is its pid and start time, so a reused pid is a new process), the busiest threads of the
 * heaviest few and always of the app and the launcher, reaped children's time, and what no process shows (processes that
 * ended unreaped). Names come from the cmdline's first word without its directory; kernel threads, which have none,
 * are their comm in brackets. One /proc scan a window; thread tables only for the few processes worth splitting.
 */
internal class ProcessTimeLog(private val proc: String = "/proc", private val listed: Int = LISTED,
                              private val detailed: Int = DETAILED) {
    private val cpu = CpuStat("$proc/stat")
    private val buf = ByteArray(1024)
    private val got = LongArray(FIELDS.size)
    private val cpuTicks = LongArray(3)
    private var last = HashMap<Int, Proc>(512)
    private var next = HashMap<Int, Proc>(512)
    private val spare = ArrayList<Proc>(512)
    private var tables = HashMap<Int, ThreadTable>()
    private var scanTicks = -1L
    private var atNs = 0L
    private var first = true

    private class Proc {
        var pid = 0
        var start = 0L
        var ticks = 0L
        var children = 0L
        var comm = ""
        /** This window's utime + stime, in ticks; -1 when unknown (not seen in the last scan, nor started since). */
        var delta = -1L
        var childDelta = 0L
        fun ours() = comm in OUR_COMMS
    }

    /** One process's threads at the last scan: tid to its start time and ticks. */
    private class ThreadTable(val start: Long, val threads: HashMap<Int, LongArray>)

    /** One sample; the line, or null on the first (the baseline). One caller at a time. */
    fun tick(): String? {
        val nowNs = System.nanoTime()
        val since = scanTicks
        val up = ProcText.read("$proc/uptime", buf).let { if (it > 0) ProcText.hundredths(buf, it) else -1L }
        scanTicks = up
        val secs = if (since >= 0 && up > since) (up - since) / CLOCK_HZ else (nowNs - atNs) / 1e9
        atNs = nowNs
        val cpuRead = cpu.read()
        scan(since)
        val all = last.values
        val known = all.filter { it.delta >= 0 }.sortedByDescending { it.delta }
        val ours = all.filter { it.ours() }
        // Thread tables for the heaviest few (by lifetime on the baseline) and ours; shown for fewer of them.
        val tabled = LinkedHashSet<Proc>()
        (if (first) all.sortedByDescending { it.ticks } else known).take(detailed + 2).forEach { tabled += it }
        tabled += ours
        val splitFor = HashSet<Proc>(known.take(detailed)).apply { addAll(ours) }
        val split = HashMap<Proc, Threads>()
        val fresh = HashMap<Int, ThreadTable>()
        for (p in tabled) {
            val out = if (p in splitFor) ArrayList<Pair<String, Long>>() else null
            val table = readThreads(p, since, out) ?: continue
            fresh[p.pid] = table.first
            if (out != null && table.second) split[p] = top(out, if (p.ours()) OUR_THREADS else THREADS)
        }
        tables = fresh
        if (first) {
            first = false
            return null
        }
        val shownProcs = ArrayList<Proc>(known.asSequence().filter { it.delta > 0 }.take(listed).toList())
        for (p in ours) if (p.delta >= 0 && p !in shownProcs) shownProcs += p
        val shown = shownProcs.map { Shown(name(it), it.delta, split[it]) }
        var attributed = 0L
        var children = 0L
        for (p in known) { attributed += p.delta; children += p.childDelta }
        val parents = known.filter { it.childDelta >= MIN_CHILDREN_TICKS }.sortedByDescending { it.childDelta }
            .take(2).map { name(it) to it.childDelta }
        val others = known.size - shownProcs.size
        val othersTicks = attributed - shownProcs.sumOf { it.delta }
        val haveCpu = cpuRead && cpu.ticks(cpuTicks)
        val busy = if (haveCpu) cpuTicks[0] else -1L
        val total = if (haveCpu) cpuTicks[1] else -1L
        val irq = if (haveCpu) cpuTicks[2] else -1L
        val unaccounted = if (haveCpu) busy - irq - attributed - children else null
        return line(Math.round(secs).toInt(), secs, busy, total, irq, shown, others, othersTicks, children, parents,
            unaccounted)
    }

    /** Every /proc/<pid>/stat once: each process's ticks since the last scan into [last] (the previous scan's table). */
    private fun scan(since: Long) {
        // An unreadable /proc leaves no table: the next window starts from nothing, never from stale times.
        val names = File(proc).list() ?: emptyArray()
        for (s in names) {
            if (s.isEmpty() || s[0] < '0' || s[0] > '9') continue
            val pid = s.toIntOrNull() ?: continue
            val n = ProcText.read("$proc/$pid/stat", buf)
            if (n <= 0 || !ProcText.statFields(buf, n, FIELDS, got) || !timesRead()) continue
            val p = if (spare.isEmpty()) Proc() else spare.removeAt(spare.size - 1)
            p.pid = pid
            p.start = got[4]
            p.ticks = got[0] + got[1]
            p.children = maxOf(0L, got[2]) + maxOf(0L, got[3])
            p.comm = ProcText.comm(buf, n) ?: ""
            val old = last[pid]
            when {
                old != null && old.start == p.start -> {
                    p.delta = if (p.ticks >= old.ticks) p.ticks - old.ticks else -1L
                    p.childDelta = maxOf(0L, p.children - old.children)
                }
                since >= 0 && p.start >= since -> { p.delta = p.ticks; p.childDelta = p.children }
                else -> { p.delta = -1L; p.childDelta = 0L }
            }
            next[pid] = p
        }
        spare.addAll(last.values)
        last.clear()
        val t = last
        last = next
        next = t
    }

    /**
     * [p]'s threads: its new table, and whether [out] got this window's ticks per thread (named by comm; the main
     * thread as "main"). A thread missing from the last table started since, as did every thread of a process that
     * started since; without a table and older than the last scan, there is no split this time.
     */
    private fun readThreads(p: Proc, since: Long, out: ArrayList<Pair<String, Long>>?): Pair<ThreadTable, Boolean>? {
        val names = File("$proc/${p.pid}/task").list() ?: return null
        val old = tables[p.pid]?.takeIf { it.start == p.start }
        val counts = old != null || (since >= 0 && p.start >= since)
        val now = HashMap<Int, LongArray>(names.size * 2)
        for (s in names) {
            val tid = s.toIntOrNull() ?: continue
            val n = ProcText.read("$proc/${p.pid}/task/$tid/stat", buf)
            if (n <= 0 || !ProcText.statFields(buf, n, FIELDS, got) || !timesRead()) continue
            val ticks = got[0] + got[1]
            now[tid] = longArrayOf(got[4], ticks)
            if (out == null || !counts) continue
            val base = old?.threads?.get(tid)?.takeIf { it[0] == got[4] }
            val d = if (base != null) ticks - base[1] else ticks
            if (d > 0) out += (if (tid == p.pid) "main" else ProcText.comm(buf, n) ?: "?") to d
        }
        return ThreadTable(p.start, now) to (out != null && counts)
    }

    /** utime, stime and the start time are numbers (the children's times may be missing). */
    private fun timesRead() = got[0] >= 0 && got[1] >= 0 && got[4] >= 0

    private fun top(all: List<Pair<String, Long>>, shown: Int): Threads {
        val sorted = all.sortedByDescending { it.second }
        val rest = sorted.drop(shown)
        return Threads(sorted.take(shown), rest.size, rest.sumOf { it.second })
    }

    private fun name(p: Proc): String {
        val n = ProcText.read("$proc/${p.pid}/cmdline", buf)
        if (n < 0) return p.comm
        var end = 0
        while (end < n && buf[end].toInt() != 0) end++
        if (end == 0) return "[${p.comm}]"
        var start = end
        while (start > 0 && buf[start - 1].toInt() != '/'.code) start--
        return String(buf, start, end - start, Charsets.UTF_8)
    }

    internal class Threads(val top: List<Pair<String, Long>>, val restCount: Int, val restTicks: Long)

    internal class Shown(val name: String, val ticks: Long, val threads: Threads?)

    companion object {
        /** utime, stime, cutime, cstime, starttime: proc(5)'s fields 14-17 and 22, in clock ticks. */
        private val FIELDS = intArrayOf(14, 15, 16, 17, 22)
        private const val CLOCK_HZ = ThreadTimeLog.CLOCK_HZ
        private const val LISTED = 8
        private const val DETAILED = 4
        private const val THREADS = 5
        /** The app's and the launcher's busiest threads shown: more, to see what fills their share. */
        internal const val OUR_THREADS = 12
        private const val MIN_CHILDREN_TICKS = 50L
        /** The app's and the launcher's comm: an app's is the last 15 characters of its process name. */
        private val OUR_COMMS = setOf("com.overdrive.app".takeLast(15), "com.overdrive.launcher".takeLast(15))

        /**
         * `Process time over 120 s: busy 951 of 960 core-s (99%), interrupts 21 s | com.overdrive.app 186.2 s (155%):
         * GLThread 3 61.2, main 40.1, +38 9.9 | surfaceflinger 98.0 s (82%) | ... | 210 others 60.0 s; children 3.1 s
         * (sh 2.0); unaccounted 25.0 s`. Ticks are hundredths of a second; -1 (or null) is unknown.
         */
        internal fun line(secs: Int, window: Double, busy: Long, total: Long, irq: Long, shown: List<Shown>, others: Int,
                          othersTicks: Long, children: Long, parents: List<Pair<String, Long>>, unaccounted: Long?): String {
            val b = StringBuilder(1024).append("Process time over ").append(secs).append(" s: busy ")
            if (busy < 0 || total <= 0) b.append("? core-s")
            else b.append(Math.round(busy / CLOCK_HZ)).append(" of ").append(Math.round(total / CLOCK_HZ))
                .append(" core-s (").append((busy * 100 + total / 2) / total).append("%), interrupts ")
                .append(Math.round(irq / CLOCK_HZ)).append(" s")
            for (p in shown) {
                b.append(" | ").append(p.name).append(' ').append(seconds(p.ticks)).append(" s (")
                    .append(if (window > 0) Math.round(p.ticks / CLOCK_HZ * 100 / window) else 0).append("%)")
                val t = p.threads ?: continue
                if (t.top.isEmpty()) continue
                b.append(": ")
                for ((i, e) in t.top.withIndex()) {
                    if (i > 0) b.append(", ")
                    b.append(e.first).append(' ').append(seconds(e.second))
                }
                if (t.restCount > 0) b.append(", +").append(t.restCount).append(' ').append(seconds(t.restTicks))
            }
            b.append(" | ").append(others).append(if (others == 1) " other " else " others ").append(seconds(othersTicks))
                .append(" s")
            if (children >= MIN_CHILDREN_TICKS * 2) {
                b.append("; children ").append(seconds(children)).append(" s")
                if (parents.isNotEmpty()) b.append(parents.joinToString(", ", " (", ")") { "${it.first} ${seconds(it.second)}" })
            }
            if (unaccounted != null) b.append("; unaccounted ").append(seconds(unaccounted)).append(" s")
            return b.toString()
        }

        /** Seconds from ticks, with two decimals under one. */
        private fun seconds(ticks: Long): String {
            val s = ticks / CLOCK_HZ
            return String.format(Locale.ROOT, if (Math.abs(s) < 1.0) "%.2f" else "%.1f", s)
        }
    }
}

/** Per-core busy shares from /proc/stat between two reads. One reader per instance. */
internal class CpuStat(private val path: String = "/proc/stat") {
    private val buf = ByteArray(4096)
    private val scratch = LongArray(8)
    private val busy = LongArray(63)
    private val total = LongArray(63)
    private val prevBusy = LongArray(63)
    private val prevTotal = LongArray(63)
    private val irq = LongArray(63)
    private val prevIrq = LongArray(63)
    private var mask = 0L
    private var prevMask = 0L

    /** Reads /proc/stat; false when it cannot. [busyPct] then covers the time since the previous read. */
    fun read(): Boolean {
        System.arraycopy(busy, 0, prevBusy, 0, busy.size)
        System.arraycopy(total, 0, prevTotal, 0, total.size)
        System.arraycopy(irq, 0, prevIrq, 0, irq.size)
        prevMask = mask
        val n = ProcText.read(path, buf)
        mask = if (n > 0) ProcText.cpuTimes(buf, n, busy, total, scratch, irq) else 0L
        return mask != 0L
    }

    /**
     * Busy, all and interrupt (irq + softirq) jiffies between the last two reads, summed over the cores in both, into
     * [out]; false when there are none.
     */
    fun ticks(out: LongArray): Boolean {
        val cores = mask and prevMask
        var b = 0L
        var t = 0L
        var q = 0L
        for (c in 0 until 63) {
            if (cores and (1L shl c) == 0L) continue
            val dt = total[c] - prevTotal[c]
            val db = busy[c] - prevBusy[c]
            if (dt <= 0 || db < 0) continue
            b += minOf(db, dt)
            t += dt
            q += (irq[c] - prevIrq[c]).coerceIn(0L, dt)
        }
        out[0] = b
        out[1] = t
        out[2] = q
        return t > 0
    }

    /** [cores]' busy share (0-100) between the last two reads; -1 when unknown (a core offline, a first read). */
    fun busyPct(cores: Long): Int = ProcText.busyPct(cores and mask and prevMask, busy, total, prevBusy, prevTotal)
}

/** /proc text parsed in place, without strings. */
internal object ProcText {
    /** [path] into [buf]: the bytes read, or -1. */
    fun read(path: String, buf: ByteArray): Int = try {
        FileInputStream(path).use { input ->
            var n = 0
            while (n < buf.size) {
                val r = input.read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
            n
        }
    } catch (unreadable: Exception) {
        -1
    }

    /** Up to out.size unsigned numbers separated by blanks, from [from]: how many were read. */
    fun longs(buf: ByteArray, from: Int, len: Int, out: LongArray): Int {
        var i = from
        var k = 0
        while (k < out.size) {
            while (i < len && (buf[i].toInt() == ' '.code || buf[i].toInt() == '\t'.code)) i++
            if (i >= len || !digit(buf[i])) break
            var v = 0L
            while (i < len && digit(buf[i])) v = v * 10 + (buf[i++] - '0'.code.toByte())
            out[k++] = v
        }
        return k
    }

    /** Field [field] (1-based, as proc(5) counts) of a stat line, counted after the comm's ')': -1 when absent. */
    fun statField(buf: ByteArray, len: Int, field: Int): Long {
        var i = len - 1
        while (i >= 0 && buf[i].toInt() != ')'.code) i--
        if (i < 0 || field < 3) return -1
        i++
        var f = 2
        while (i < len) {
            while (i < len && buf[i].toInt() == ' '.code) i++
            if (i >= len) return -1
            if (++f == field) {
                if (!digit(buf[i])) return -1
                var v = 0L
                while (i < len && digit(buf[i])) v = v * 10 + (buf[i++] - '0'.code.toByte())
                return v
            }
            while (i < len && buf[i].toInt() != ' '.code) i++
        }
        return -1
    }

    /**
     * /proc/stat's per-core lines into [busy] and [total] jiffies (index = core; the first 8 columns, which include
     * guest time already), and irq + softirq into [irq] when given; idle and iowait are not busy. Returns the cores
     * seen, as a mask.
     */
    fun cpuTimes(buf: ByteArray, len: Int, busy: LongArray, total: LongArray, scratch: LongArray,
                 irq: LongArray? = null): Long {
        var mask = 0L
        var i = 0
        while (i < len) {
            val isCpu = i + 3 < len && buf[i].toInt() == 'c'.code && buf[i + 1].toInt() == 'p'.code &&
                buf[i + 2].toInt() == 'u'.code
            if (isCpu && digit(buf[i + 3])) {
                var j = i + 3
                var core = 0
                while (j < len && digit(buf[j])) core = core * 10 + (buf[j++] - '0'.code.toByte())
                for (k in scratch.indices) scratch[k] = 0L
                val n = ProcText.longs(buf, j, len, scratch)
                if (n >= 4 && core < busy.size) {
                    var all = 0L
                    for (k in 0 until minOf(n, 8)) all += scratch[k]
                    total[core] = all
                    busy[core] = all - scratch[3] - scratch[4]
                    if (irq != null && core < irq.size) irq[core] = scratch[5] + scratch[6]
                    mask = mask or (1L shl core)
                }
            } else if (!isCpu && mask != 0L) {
                break
            }
            while (i < len && buf[i].toInt() != '\n'.code) i++
            i++
        }
        return mask
    }

    /** [cores]' busy share (0-100) between two reads of [cpuTimes]; -1 when there is none. */
    fun busyPct(cores: Long, busy: LongArray, total: LongArray, prevBusy: LongArray, prevTotal: LongArray): Int {
        var b = 0L
        var t = 0L
        for (c in 0 until minOf(63, busy.size)) {
            if (cores and (1L shl c) == 0L) continue
            val dt = total[c] - prevTotal[c]
            val db = busy[c] - prevBusy[c]
            if (dt <= 0 || db < 0) continue
            b += minOf(db, dt)
            t += dt
        }
        return if (t <= 0) -1 else ((b * 100 + t / 2) / t).toInt()
    }

    /**
     * Fields [want] (1-based as proc(5) counts, ascending, each past the comm) of a stat line into [out], -1 where one is
     * not a number; false when the line ends before the last.
     */
    fun statFields(buf: ByteArray, len: Int, want: IntArray, out: LongArray): Boolean {
        for (k in want.indices) out[k] = -1L
        var i = len - 1
        while (i >= 0 && buf[i].toInt() != ')'.code) i--
        if (i < 0) return false
        i++
        var f = 2
        var k = 0
        while (k < want.size) {
            while (i < len && (buf[i].toInt() == ' '.code || buf[i].toInt() == '\n'.code)) i++
            if (i >= len) return false
            if (++f == want[k]) {
                if (digit(buf[i])) {
                    var v = 0L
                    while (i < len && digit(buf[i])) v = v * 10 + (buf[i++] - '0'.code.toByte())
                    out[k] = v
                }
                k++
            }
            while (i < len && buf[i].toInt() != ' '.code && buf[i].toInt() != '\n'.code) i++
        }
        return true
    }

    /** A stat line's comm: between the first '(' and the last ')'; null when there is none. */
    fun comm(buf: ByteArray, len: Int): String? {
        var a = 0
        while (a < len && buf[a].toInt() != '('.code) a++
        var z = len - 1
        while (z > a && buf[z].toInt() != ')'.code) z--
        return if (a >= len || z <= a) null else String(buf, a + 1, z - a - 1, Charsets.UTF_8)
    }

    /** The first number of [buf] ("85374.88 533268.29" in /proc/uptime) in hundredths; -1 when there is none. */
    fun hundredths(buf: ByteArray, len: Int): Long {
        var i = 0
        if (len <= 0 || !digit(buf[0])) return -1L
        var whole = 0L
        while (i < len && digit(buf[i])) whole = whole * 10 + (buf[i++] - '0'.code.toByte())
        var frac = 0L
        var places = 0
        if (i < len && buf[i].toInt() == '.'.code) {
            i++
            while (i < len && places < 2 && digit(buf[i])) { frac = frac * 10 + (buf[i++] - '0'.code.toByte()); places++ }
        }
        while (places < 2) { frac *= 10; places++ }
        return whole * 100 + frac
    }

    private fun digit(c: Byte): Boolean = c >= '0'.code.toByte() && c <= '9'.code.toByte()
}
