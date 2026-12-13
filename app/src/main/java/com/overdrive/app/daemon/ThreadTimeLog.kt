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

/** Per-core busy shares from /proc/stat between two reads. One reader per instance. */
internal class CpuStat {
    private val buf = ByteArray(4096)
    private val scratch = LongArray(8)
    private val busy = LongArray(63)
    private val total = LongArray(63)
    private val prevBusy = LongArray(63)
    private val prevTotal = LongArray(63)
    private var mask = 0L
    private var prevMask = 0L

    /** Reads /proc/stat; false when it cannot. [busyPct] then covers the time since the previous read. */
    fun read(): Boolean {
        System.arraycopy(busy, 0, prevBusy, 0, busy.size)
        System.arraycopy(total, 0, prevTotal, 0, total.size)
        prevMask = mask
        val n = ProcText.read("/proc/stat", buf)
        mask = if (n > 0) ProcText.cpuTimes(buf, n, busy, total, scratch) else 0L
        return mask != 0L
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
     * guest time already); idle and iowait are not busy. Returns the cores seen, as a mask.
     */
    fun cpuTimes(buf: ByteArray, len: Int, busy: LongArray, total: LongArray, scratch: LongArray): Long {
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

    private fun digit(c: Byte): Boolean = c >= '0'.code.toByte() && c <= '9'.code.toByte()
}
