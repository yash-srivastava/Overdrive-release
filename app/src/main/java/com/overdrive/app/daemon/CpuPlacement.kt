package com.overdrive.app.daemon

import android.os.Handler
import android.os.Process
import com.overdrive.app.daemon.DaemonThreads.Tier
import com.overdrive.app.logging.DaemonLogger
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/**
 * Core placement of [Tier.TIME_CRITICAL] threads: on the fast cores ([CpuLayout.fast]) while those have headroom. EAS
 * puts short, frequent threads on the efficient cores, which BYD's camera services can keep 85-90% busy while the
 * fast ones idle, so a camera frame there waits for a core.
 *
 * - Only the camera daemon places: its sweep ([DaemonThreads.startSweep]) starts it and owns the guard. Elsewhere tiered
 *   threads are only listed, for [ThreadTimeLog].
 * - A thread is placed as it takes its tier; each sweep puts back what drifted. Nothing else is restricted: a thread
 *   that inherited the fast cores from a placed thread that started it goes back to all of them.
 * - The guard ([PlacementGuard]): above 80% busy on the fast cores for three 10 s samples widens the threads to all
 *   cores; under 60% for 30 s narrows them again. Every change is logged with its reason.
 * - `setprop debug.od.threads.placement 0` puts them all back at the next sweep, in any build.
 * - The daemon publishes where they are in [PUBLISHED] ("4-7", or "all"); an app thread follows it ([follow]).
 */
internal object CpuPlacement {
    const val SWITCH = "debug.od.threads.placement"
    const val PUBLISHED = "debug.od.threads.fast"
    /** Debug builds: per-core capacities ("572,1024") instead of sysfs, to try placement on a uniform emulator. */
    const val DEBUG_LAYOUT = "debug.od.threads.layout"
    const val GUARD_SECONDS = 10L
    const val FOLLOW_MS = 10_000L

    private val logger: DaemonLogger by lazy { DaemonLogger.getInstance("DaemonThreads") }

    @Volatile private var layout: CpuLayout? = null
    @Volatile private var placing = false
    @Volatile private var switchedOff = false
    @Volatile private var narrow = true
    @Volatile private var everNarrowed = false
    private val guard = PlacementGuard()
    private val cpu = CpuStat()
    private var published: String? = null
    private var publishFailed = false
    private var strayCount = 0
    private val strayNames = LinkedHashSet<String>()
    private var strayLoggedMs = 0L

    /** This process's time-critical and feed threads, by tid. */
    internal val tracked = ConcurrentHashMap<Int, Tracked>()

    /** A listed thread. Its previous times are [ThreadTimeLog]'s (sweeper thread only). */
    internal class Tracked(
        @JvmField val tid: Int,
        @JvmField val name: String,
        @Volatile @JvmField var tier: Tier,
        private val thread: WeakReference<Thread>?,
        /** Listed as it started: its times since the thread began are all in this window. */
        @JvmField val fresh: Boolean,
    ) {
        @JvmField val schedstat = "/proc/self/task/$tid/schedstat"
        @JvmField val stat = "/proc/self/task/$tid/stat"
        @JvmField var run = 0L
        @JvmField var wait = 0L
        @JvmField var turns = 0L
        @JvmField var read = false
        /** A library thread the sweep matched by name this pass. */
        @Volatile @JvmField var matched = true

        fun javaThread(): Thread? = thread?.get()
        fun alive(): Boolean = thread == null || thread.get()?.isAlive == true
    }

    fun layout(): CpuLayout = layout ?: synchronized(this) { layout ?: readLayout().also { layout = it } }

    private fun fastMask(): Long = layout?.fast ?: 0L

    private fun allMask(): Long = layout?.allMask?.takeIf { it != 0L } ?: Long.MAX_VALUE

    private fun active(): Boolean = placing && !switchedOff && fastMask() != 0L && CpuAffinity.isLoaded()

    /** Where a [tier] thread goes now: the fast cores, or 0 for all of them. */
    private fun want(tier: Tier): Long = if (tier == Tier.TIME_CRITICAL && narrow && active()) fastMask() else 0L

    // ── Threads ──────────────────────────────────────────────────────────────────────────────────────────────────

    /** The calling thread took [tier] ([DaemonThreads.applyTier]): listed or not, then placed. Never throws. */
    fun onTier(tier: Tier, fresh: Boolean = true) {
        val tid = myTid()
        if (tid <= 0) return
        if (tier == Tier.TIME_CRITICAL || tier == Tier.ABOVE_NORMAL) {
            val me = Thread.currentThread()
            val old = tracked[tid]
            if (old != null && old.javaThread() === me) old.tier = tier
            else tracked[tid] = Tracked(tid, me.name, tier, WeakReference(me), fresh)
        } else {
            tracked.remove(tid)
        }
        place(tid, tier)
    }

    /** What [lend] changed on a borrowed thread. */
    class Lease internal constructor(internal val tid: Int, internal val entry: Tracked?, internal val mask: Long)

    /** [DaemonThreads.during]: [tier] for a while on this borrowed thread; [giveBack] restores its listing and cores. */
    fun lend(tier: Tier): Lease? {
        val tid = myTid()
        if (tid <= 0) return null
        val lease = Lease(tid, tracked[tid], if (placing) CpuAffinity.get(tid) else -1L)
        onTier(tier, fresh = false)
        return lease
    }

    fun giveBack(lease: Lease?) {
        if (lease == null) return
        if (lease.entry != null) tracked[lease.tid] = lease.entry else tracked.remove(lease.tid)
        if (lease.mask > 0L && CpuAffinity.get(lease.tid) != lease.mask) CpuAffinity.set(lease.tid, lease.mask)
    }

    private fun place(tid: Int, tier: Tier) {
        if (!placing || !CpuAffinity.isLoaded()) return
        val want = want(tier)
        if (want != 0L) {
            if (CpuAffinity.get(tid) != want && CpuAffinity.set(tid, want) == 0) everNarrowed = true
        } else if (everNarrowed) {
            widenIfPlaced(tid)
        }
    }

    /** All cores for [tid] if it is on the fast cores only, where nothing but placement puts a thread. */
    private fun widenIfPlaced(tid: Int): Boolean {
        val fast = fastMask()
        val now = CpuAffinity.get(tid)
        if (fast == 0L || now <= 0L || now and fast.inv() != 0L) return false
        return CpuAffinity.set(tid, allMask()) == 0
    }

    /** Every listed time-critical thread where it belongs now; how many moved. */
    private fun applyAll(): Int {
        var moved = 0
        for (t in tracked.values) {
            if (t.tier != Tier.TIME_CRITICAL || !t.alive()) continue
            val want = want(t.tier)
            if (want != 0L) {
                if (CpuAffinity.get(t.tid) != want && CpuAffinity.set(t.tid, want) == 0) {
                    everNarrowed = true
                    moved++
                }
            } else if (widenIfPlaced(t.tid)) {
                moved++
            }
        }
        return moved
    }

    // ── The daemon's sweep ───────────────────────────────────────────────────────────────────────────────────────

    /** Sweep start: placement begins on the first, the kill switch is read on each. True when strays are checked. */
    fun sweepBegin(): Boolean {
        if (!placing) begin()
        readSwitch()
        for (t in tracked.values) if (t.javaThread() == null) t.matched = false
        return everNarrowed && CpuAffinity.isLoaded()
    }

    /** A library thread the sweep matched to a time-critical rule ([DaemonThreads.NAME_RULES]). */
    fun matched(tid: Int, comm: String) {
        val t = tracked[tid]
        if (t != null) {
            t.matched = true
            return
        }
        tracked[tid] = Tracked(tid, comm, Tier.TIME_CRITICAL, null, fresh = false)
    }

    /** A thread no rule or tier lists: back on all cores if it inherited the fast ones. */
    fun stray(tid: Int, comm: String) {
        if (tracked.containsKey(tid) || !widenIfPlaced(tid)) return
        strayCount++
        if (strayNames.size < 6) strayNames += comm
    }

    /** Sweep end: drops what ended, puts back what drifted, logs. [live] holds this process's tids, sorted. */
    fun sweepEnd(live: IntArray, liveCount: Int) {
        val it = tracked.values.iterator()
        while (it.hasNext()) {
            val t = it.next()
            if (!t.alive() || !t.matched || java.util.Arrays.binarySearch(live, 0, liveCount, t.tid) < 0) it.remove()
        }
        val moved = applyAll()
        if (moved > 0) logger.info("Thread placement: $moved time-critical thread(s) put back on ${where()}")
        val now = System.currentTimeMillis()
        if (strayCount > 0 && now - strayLoggedMs >= 600_000L) {
            logger.info("Thread placement: $strayCount thread(s) started by time-critical ones back on all cores " +
                "(${strayNames.joinToString(", ")})")
            strayCount = 0
            strayNames.clear()
            strayLoggedMs = now
        }
    }

    private fun begin() {
        placing = true
        val l = layout()
        logger.info("CPU layout: ${l.describe()}")
        switchedOff = prop(SWITCH).trim() == "0"
        when {
            l.fast == 0L -> logger.info("Thread placement: none (${if (l.tiers.isEmpty()) "no layout" else "one cluster"})")
            !CpuAffinity.isLoaded() -> logger.warn("Thread placement unavailable: libodthreads ${CpuAffinity.loadError()}")
            switchedOff -> logger.info("Thread placement: off ($SWITCH 0)")
            else -> {
                val n = applyAll()
                val names = tracked.values.filter { it.tier == Tier.TIME_CRITICAL }.joinToString(", ") { it.name }
                logger.info("Thread placement: $n time-critical thread(s) on the fast cores ${CpuLayout.list(l.fast)}" +
                    " ($names); widened while those are over 80% busy")
            }
        }
        publish()
    }

    private fun readSwitch() {
        val off = prop(SWITCH).trim() == "0"
        if (off == switchedOff) return
        switchedOff = off
        if (fastMask() == 0L || !CpuAffinity.isLoaded()) {
            logger.info("Thread placement ${if (off) "off" else "on"} ($SWITCH): nothing is placed here anyway")
            return
        }
        if (!off) {
            guard.reset()
            narrow = true
        }
        val n = applyAll()
        logger.info(if (off) "Thread placement off ($SWITCH 0): $n time-critical thread(s) back on all cores"
            else "Thread placement on again: $n time-critical thread(s) on ${where()}")
        publish()
    }

    /** Every [GUARD_SECONDS] on the sweeper: the fast cores' share, and the guard's decision. */
    fun guardTick() {
        val read = cpu.read()
        if (!active()) {
            if (guard.wide) {
                guard.reset()
                narrow = true
            }
            return
        }
        val pct = if (read) cpu.busyPct(fastMask()) else -1
        if (pct < 0 || !guard.sample(pct)) return
        narrow = !guard.wide
        val fast = CpuLayout.list(fastMask())
        val n = applyAll()
        logger.info(if (guard.wide) "Thread placement: fast cores $fast busy ${guard.reason()} in 30 s (over " +
            "${guard.widenAbovePct}%): $n time-critical thread(s) widened to all cores"
            else "Thread placement: fast cores $fast under ${guard.narrowBelowPct}% for 30 s (${guard.reason()}): " +
            "$n time-critical thread(s) back on $fast")
        publish()
    }

    private val timeLog by lazy { ThreadTimeLog() }
    private val processLog by lazy { ProcessTimeLog() }
    @Volatile private var processLogOff = false

    /**
     * Every [ThreadTimeLog.SECONDS] on the sweeper: the thread-time line, then the process-time line (the first call only
     * takes the baselines). The process line stops for good after an unexpected error; the thread line goes on.
     */
    fun timeTick() {
        val line = timeLog.tick(tracked.values, layout(), where())
        if (line != null) logger.info(line)
        if (processLogOff) return
        try {
            processLog.tick()?.let { logger.info(it) }
        } catch (unexpected: Throwable) {
            processLogOff = true
            logger.warn("Process time line off: ${unexpected.javaClass.simpleName}")
        }
    }

    /** Where time-critical threads are now, for the time line. */
    fun where(): String {
        val l = layout ?: return "all cores"
        return when {
            l.fast == 0L -> "all cores (no placement: ${if (l.tiers.isEmpty()) "no layout" else "one cluster"})"
            !CpuAffinity.isLoaded() -> "all cores (no placement library)"
            !placing -> "all cores (placement not started)"
            switchedOff -> "all cores ($SWITCH 0)"
            !narrow -> "all cores (fast cores busy)"
            else -> CpuLayout.list(l.fast)
        }
    }

    private fun publish() {
        val value = if (want(Tier.TIME_CRITICAL) != 0L) CpuLayout.list(fastMask()) else "all"
        if (value == published) return
        published = value
        try {
            Class.forName("android.os.SystemProperties").getMethod("set", String::class.java, String::class.java)
                .invoke(null, PUBLISHED, value)
        } catch (t: Throwable) {
            if (!publishFailed) logger.warn("Thread placement: $PUBLISHED not set (${t.javaClass.simpleName}); app threads stay on all cores")
            publishFailed = true
        }
    }

    // ── An app thread following the daemon ───────────────────────────────────────────────────────────────────────

    /**
     * Keeps the calling Looper thread ([handler] is its own) on the cores the daemon gives its time-critical threads,
     * checked again every [FOLLOW_MS]; [log] hears each change. Stops with the Looper. Never throws.
     */
    @JvmStatic
    fun follow(handler: Handler, log: (String) -> Unit) {
        try {
            if (!CpuAffinity.load(null)) {
                log("stays on all cores: libodthreads ${CpuAffinity.loadError()}")
                return
            }
            handler.post(Follower(handler, log))
        } catch (t: Throwable) {
            log("stays on all cores: ${t.javaClass.simpleName}")
        }
    }

    private class Follower(private val handler: Handler, private val log: (String) -> Unit) : Runnable {
        private var tid = 0
        private var last = -1L

        override fun run() {
            try {
                if (tid == 0) tid = Process.myTid()
                val want = followerMask(prop(SWITCH), prop(PUBLISHED))
                val now = CpuAffinity.get(tid)
                var failed = 0
                if (want != 0L) {
                    if (now != want) failed = CpuAffinity.set(tid, want)
                } else if (last > 0L && now > 0L && now and last.inv() == 0L) {
                    failed = CpuAffinity.set(tid, Long.MAX_VALUE)
                }
                if (want != last) {
                    last = want
                    log((if (want != 0L) "on cores ${CpuLayout.list(want)}" else "on all cores") +
                        ", as the daemon's time-critical threads" + if (failed != 0) " (refused: $failed)" else "")
                }
                handler.postDelayed(this, FOLLOW_MS)
            } catch (t: Throwable) {
                log("placement check failed: ${t.javaClass.simpleName}")
            }
        }
    }

    /** A follower's cores from [SWITCH] and [PUBLISHED]: the daemon's fast cores, or 0 (all) when off or unplaced. */
    @JvmStatic
    internal fun followerMask(switch: String, published: String): Long {
        if (switch.trim() == "0") return 0L
        val p = published.trim()
        return if (p.isEmpty() || p == "all") 0L else CpuLayout.parseList(p)
    }

    // ── Plumbing ─────────────────────────────────────────────────────────────────────────────────────────────────

    private fun readLayout(): CpuLayout {
        if (com.overdrive.app.BuildConfig.DEBUG) {
            val fake = prop(DEBUG_LAYOUT).trim()
            if (fake.isNotEmpty()) {
                val caps = fake.split(',').mapNotNull { it.trim().toIntOrNull()?.takeIf { c -> c > 0 } }
                if (caps.isNotEmpty() && caps.size <= 62) {
                    logger.info("CPU layout from $DEBUG_LAYOUT ($fake), not sysfs")
                    return CpuLayout.of((1L shl caps.size) - 1, caps.toIntArray(), IntArray(caps.size))
                }
            }
        }
        return CpuLayout.read()
    }

    private fun myTid(): Int = try {
        Process.myTid()
    } catch (unavailable: Throwable) {
        0
    }

    internal fun prop(key: String): String = try {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java)
            .invoke(null, key, "") as? String ?: ""
    } catch (unavailable: Throwable) {
        ""
    }
}

/**
 * The guard's hysteresis: [samples] busy shares in a row above [widenAbovePct] widen; as many below [narrowBelowPct]
 * narrow again. A sample on the other side starts the count over.
 */
class PlacementGuard @JvmOverloads constructor(
    @JvmField val widenAbovePct: Int = 80,
    @JvmField val narrowBelowPct: Int = 60,
    @JvmField val samples: Int = 3,
) {
    var wide = false
        private set
    private val run = IntArray(samples)
    private var n = 0

    /** One busy share (0-100). True when [wide] changed with it. */
    fun sample(pct: Int): Boolean {
        val beyond = if (wide) pct < narrowBelowPct else pct > widenAbovePct
        if (!beyond) {
            n = 0
            return false
        }
        run[n++] = pct
        if (n < samples) return false
        wide = !wide
        n = 0
        return true
    }

    /** The shares of the run that changed the state: "86%, 84%, 91%". */
    fun reason(): String = run.joinToString(", ") { "$it%" }

    fun reset() {
        wide = false
        n = 0
    }
}
