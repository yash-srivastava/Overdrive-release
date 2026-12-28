package com.overdrive.app.daemon

import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import com.overdrive.app.logging.DaemonLogger
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The camera daemon's thread priorities, in one place. A thread says what it does ([Work]); the tier, and so its
 * Linux nice, comes from here only.
 *
 * - [Tier.TIME_CRITICAL] (-4, THREAD_PRIORITY_DISPLAY): the car's events (BydEvents and the SDK thread that feeds it),
 *   the camera from capture to the encoder's file, and the windows the daemon draws on screen. Still under
 *   SurfaceFlinger and far under audio (-16, -19): nothing of ours is ever set above -4.
 * - [Tier.ABOVE_NORMAL] (-2): the consumers that must see fresh car data, the OverDrive Launcher's rails and the
 *   Custom Layouts feed, so they keep their rate while the CPU is full.
 * - [Tier.NORMAL] (0): control, servers, monitors and the recording's own file work.
 * - [Tier.BACKGROUND] (10): model inference, RoadSense, databases, telemetry, cloud and uploads, housekeeping. At 10
 *   the CFS weight is 110 against 1024 at 0 and 2501 at -4, so this work only takes what the others leave. On
 *   Android 10 a thread at 10 also gets 40 ms of timer slack; its cgroups do not change on the Seal (all daemon
 *   threads stay in the root cpuset, cores 0-7, checked 2026-12-05).
 *
 * [factory], [thread] and [handlerThread] put a thread on its tier as it starts, before its first task; [apply] sets
 * the calling thread's; [during] lends a tier to a borrowed thread (an HTTP worker streaming a feed) and gives the old
 * one back. A tier is the thread's own: every tiered thread keeps the normal Java priority, which ART turns into nice
 * 0 for the threads it makes, so what any of them starts runs at normal until it asks for a tier itself. Threads that
 * libraries name and start themselves (H2's writers, MQTT, OkHttp) and the SDK's event thread are set by name every
 * [SWEEP_SECONDS] s, or every [PARKED_SWEEP_SECONDS] s while ACC is known off ([startSweep], [shouldSweep]). Runtime
 * and framework threads (GC, JIT, binder, codecs, HWUI) are left alone.
 *
 * Cores ([CpuPlacement]): in the camera daemon, time-critical threads also run on the fast cores while those have
 * headroom, and every other thread keeps all of them. Debug builds log [ThreadTimeLog]'s lines every two minutes.
 */
object DaemonThreads {
    private const val TAG = "DaemonThreads"
    const val SWEEP_SECONDS = 30L

    /** The sweep's period once ACC is known off and the daemon is past its first [PARKED_SWEEP_SECONDS] s. */
    const val PARKED_SWEEP_SECONDS = 300L

    /** Interpreter threads for the background models (Sentinel YOLO, Custom Layouts road and cover): one core each, see [Work.INFERENCE]. */
    const val INFERENCE_THREADS = 1

    /** [nice] is the thread's Linux nice. */
    enum class Tier(@JvmField val nice: Int) {
        TIME_CRITICAL(Process.THREAD_PRIORITY_DISPLAY),
        ABOVE_NORMAL(Process.THREAD_PRIORITY_FOREGROUND),
        NORMAL(Process.THREAD_PRIORITY_DEFAULT),
        BACKGROUND(Process.THREAD_PRIORITY_BACKGROUND),
    }

    /** What a thread does. Change a tier here and every thread doing that work moves with it. */
    enum class Work(@JvmField val tier: Tier) {
        /** BYD SDK vehicle events: BydEvents, and the SDK's own thread that hands them over. */
        CAR_EVENTS(Tier.TIME_CRITICAL),
        /** Camera frames on their way to the encoder and its file: capture callbacks, GL, the recording copy, drain, muxer. */
        CAMERA(Tier.TIME_CRITICAL),
        /** Windows the daemon draws on the head unit (the OverDrive bar, panes). */
        ON_SCREEN(Tier.TIME_CRITICAL),
        /** Consumers of fresh car data: the OverDrive Launcher's rails, the Custom Layouts feed, cluster warnings, the blind-spot trigger. */
        FEED(Tier.ABOVE_NORMAL),
        /** Control: lifecycles, servers, monitors, automations. */
        CONTROL(Tier.NORMAL),
        /** The recording's own file work: segment finalising, metadata, mounts. */
        RECORDING_IO(Tier.NORMAL),
        /** Camera work that may lag behind the frames: the AI lane's readback, downscaling, previews. */
        CAMERA_SIDE(Tier.NORMAL),
        /** Model inference (YOLO, the Custom Layouts road, cover and traffic models, signage OCR, motion analysis). */
        INFERENCE(Tier.BACKGROUND),
        /** RoadSense's processing, recording and store. */
        ROADSENSE(Tier.BACKGROUND),
        /** Database writers and journals (H2, SOC history, timelines). */
        DATABASE(Tier.BACKGROUND),
        /** Telemetry and diagnostics sampling. */
        TELEMETRY(Tier.BACKGROUND),
        /** Cloud, uploads, downloads, messaging, geocoding, updates. */
        CLOUD(Tier.BACKGROUND),
        /** Storage and log housekeeping, overlay rasters and stills, exports, bundle installs, sentry effects. */
        HOUSEKEEPING(Tier.BACKGROUND),
    }

    private val logger: DaemonLogger by lazy { DaemonLogger.getInstance(TAG) }

    /**
     * Puts the calling thread on [work]'s tier. Returns the nice it has now, or [Int.MIN_VALUE] where that cannot be
     * read (a JVM test). Never throws.
     */
    @JvmStatic
    fun apply(work: Work): Int = applyTier(work.tier)

    /** A daemon thread named [name] that starts on [work]'s tier; not started. */
    @JvmStatic
    fun thread(name: String, work: Work, body: Runnable): Thread = thread(name, work, true, body)

    /** A thread named [name] that starts on [work]'s tier; not started. */
    @JvmStatic
    fun thread(name: String, work: Work, daemon: Boolean, body: Runnable): Thread {
        val tier = work.tier
        return Thread({
            applyTier(tier)
            body.run()
        }, name).apply {
            isDaemon = daemon
            setJavaPriority(this)
        }
    }

    /**
     * Marks a not yet started [t], built elsewhere, as normal [work]: the normal Java priority, which ART turns into
     * nice 0 as it starts, whatever its maker's. Any other tier needs [thread] or [factory], which set the nice inside
     * the thread; here it is refused. Returns [t].
     */
    @JvmStatic
    fun prepare(t: Thread, work: Work): Thread {
        require(work.tier == Tier.NORMAL) { "prepare() is for normal work; use thread() for ${work.name}" }
        setJavaPriority(t)
        return t
    }

    /** [thread], started. */
    @JvmStatic
    fun start(name: String, work: Work, body: Runnable): Thread = thread(name, work, body).also { it.start() }

    /**
     * Threads for an executor: daemon threads on [work]'s tier, named [name] (one thread) and then "name-2",
     * "name-3"... as a pool grows.
     */
    @JvmStatic
    fun factory(name: String, work: Work): ThreadFactory = NamedFactory(name, work, true)

    /** [factory] with the daemon flag given. */
    @JvmStatic
    fun factory(name: String, work: Work, daemon: Boolean): ThreadFactory = NamedFactory(name, work, daemon)

    /**
     * A HandlerThread on [work]'s tier. It starts at the default priority (HandlerThread sets its constructor's priority
     * itself, and that call throws on some builds when a cgroup cannot be joined) and takes its tier as its Looper is
     * prepared, before any message runs.
     */
    @JvmStatic
    fun handlerThread(name: String, work: Work): HandlerThread = TieredHandlerThread(name, work.tier)

    /** Runs [block] on [work]'s tier on the calling, borrowed thread, then gives the thread its own priority and cores back. */
    @JvmStatic
    fun <T> during(work: Work, block: Callable<T>): T {
        val me = Thread.currentThread()
        val javaBefore = me.priority
        val niceBefore = niceNow()
        setJavaPriority(me)
        if (niceBefore != work.tier.nice) setNice(work.tier.nice)
        val lease = CpuPlacement.lend(work.tier)
        try {
            return block.call()
        } finally {
            try {
                me.priority = javaBefore
            } catch (ignored: Throwable) {
                // Best effort; the nice below is what the scheduler uses.
            }
            if (niceBefore != Int.MIN_VALUE) setNice(niceBefore)
            CpuPlacement.giveBack(lease)
        }
    }

    // ── Library and SDK threads, by name ──────────────────────────────────────────────────────────────────────────

    /** A thread that a library or the SDK starts itself, matched by its (15-character) name. */
    internal class NameRule(val work: Work, val describe: String, val matches: (String) -> Boolean)

    internal val NAME_RULES = listOf(
        // The BYD SDK's native observer thread: every vehicle event passes it on its way to BydEvents.
        NameRule(Work.CAR_EVENTS, "the BYD SDK's event thread") { it.startsWith("BYDAutoManager") },
        // H2's MVStore background writers ("MVStore background writer …/x.mv.db" shows its last 15 characters) and
        // its save, serialization and LOB pools.
        NameRule(Work.DATABASE, "H2 writers") { it.endsWith(".mv.db") || it.startsWith("H2-") },
        NameRule(Work.CLOUD, "MQTT and HTTP clients") {
            it.startsWith("MQTT ") || it.startsWith("OkHttp") || it == "Okio Watchdog"
        },
    )

    /** The rule for a thread named [comm], or null for a thread this policy leaves alone. */
    @JvmStatic
    internal fun ruleFor(comm: String): NameRule? = NAME_RULES.firstOrNull { it.matches(comm) }

    @Volatile private var sweeper: ScheduledThreadPoolExecutor? = null

    /**
     * Sets the library and SDK threads' tiers now and every [SWEEP_SECONDS] s ([PARKED_SWEEP_SECONDS] s while ACC is
     * known off, see [shouldSweep] and [accChanged]), and starts core placement with its
     * guard (every [CpuPlacement.GUARD_SECONDS] s) and, in debug builds, the time lines (every [ThreadTimeLog.SECONDS] s). The
     * camera daemon's start; once; never throws.
     */
    @JvmStatic
    @Synchronized
    fun startSweep() {
        if (sweeper != null) return
        try {
            val executor = ScheduledThreadPoolExecutor(1, factory("DaemonThreads", Work.HOUSEKEEPING))
            // The thread- and process-time lines are diagnostics for our own cars: debug builds only.
            if (com.overdrive.app.BuildConfig.DEBUG) every(executor, 1L, ThreadTimeLog.SECONDS) { CpuPlacement.timeTick() }
            startMs = SystemClock.elapsedRealtime()
            every(executor, 2L, SWEEP_SECONDS) {
                val now = SystemClock.elapsedRealtime()
                if (shouldSweep(now, lastSweepMs, startMs, accOff)) sweep(now)
            }
            every(executor, 3L, CpuPlacement.GUARD_SECONDS) { CpuPlacement.guardTick() }
            sweeper = executor
        } catch (unavailable: Throwable) {
            logger.warn("Thread tier sweep unavailable: ${unavailable.javaClass.simpleName}")
        }
    }

    @Volatile private var accOff = false
    private var startMs = 0L

    /** Written and read on the sweeper thread only. */
    private var lastSweepMs = 0L

    private fun sweep(now: Long) {
        lastSweepMs = now
        sweepOnce()
    }

    /**
     * The camera daemon's ACC edge. ACC unknown counts as on: only an OFF seen here slows the sweep. On ACC on, one
     * sweep runs now on the sweeper thread.
     */
    @JvmStatic
    fun accChanged(accIsOff: Boolean) {
        accOff = accIsOff
        if (accIsOff) return
        try {
            sweeper?.execute {
                try { sweep(SystemClock.elapsedRealtime()) } catch (unexpected: Throwable) { /* no every() guard here */ }
            }
        } catch (rejected: Throwable) {
            // Executor gone: the next tick sweeps.
        }
    }

    /** A tick skips only with ACC known off, past the first 5 min, and the last sweep under 5 min old. */
    @JvmStatic
    internal fun shouldSweep(nowMs: Long, lastSweepMs: Long, startMs: Long, accKnownOff: Boolean): Boolean {
        val parkedMs = PARKED_SWEEP_SECONDS * 1000L
        return !accKnownOff || nowMs - startMs < parkedMs || nowMs - lastSweepMs >= parkedMs
    }

    private fun every(executor: ScheduledThreadPoolExecutor, first: Long, seconds: Long, task: () -> Unit) {
        executor.scheduleWithFixedDelay({
            try {
                task()
            } catch (unexpected: Throwable) {
                // A periodic task that throws is cancelled for good.
            }
        }, first, seconds, TimeUnit.SECONDS)
    }

    private var live = IntArray(256)

    /** One pass over this process's threads: tiers by name, then cores ([CpuPlacement]). Returns how many it moved. */
    @JvmStatic
    @Synchronized
    fun sweepOnce(): Int {
        val tasks = File("/proc/self/task").listFiles() ?: return 0
        val strays = CpuPlacement.sweepBegin()
        var moved = 0
        val changes = StringBuilder()
        val scratch = ByteArray(COMM_READ_BYTES)
        if (live.size < tasks.size) live = IntArray(tasks.size + 64)
        var liveCount = 0
        for (task in tasks) {
            val tid = task.name.toIntOrNull() ?: continue
            live[liveCount++] = tid
            val comm = try {
                readComm(File(task, "comm"), scratch)
            } catch (gone: Exception) {
                continue
            }
            val rule = ruleFor(comm)
            if (rule == null) {
                if (strays) CpuPlacement.stray(tid, comm)
                continue
            }
            if (rule.work.tier == Tier.TIME_CRITICAL) CpuPlacement.matched(tid, comm)
            val want = rule.work.tier.nice
            val now = try {
                Process.getThreadPriority(tid)
            } catch (gone: Throwable) {
                continue
            }
            if (now == want) continue
            try {
                Process.setThreadPriority(tid, want)
            } catch (refused: Throwable) {
                // The nice may have applied while a cgroup could not be joined; read it back below.
            }
            val after = try {
                Process.getThreadPriority(tid)
            } catch (gone: Throwable) {
                continue
            }
            if (after != now) {
                moved++
                if (changes.length < 600) changes.append(if (changes.isEmpty()) "" else ", ").append("$comm $now → $after")
            }
        }
        if (moved > 0) logger.info("Thread tiers: $moved library/SDK thread(s) set: $changes")
        java.util.Arrays.sort(live, 0, liveCount)
        CpuPlacement.sweepEnd(live, liveCount)
        return moved
    }

    /** A comm file holds at most 15 name bytes and a newline; read them into [scratch] and decode once. */
    internal const val COMM_READ_BYTES = 64

    /**
     * `file.readText().trim()` without readText's 8 KB byte and 16 KB char buffers, which a sweep paid for every one
     * of the daemon's ~220 threads. Content that fills [scratch] (never a comm file) falls back to readText().
     */
    @JvmStatic
    internal fun readComm(file: File, scratch: ByteArray): String {
        java.io.FileInputStream(file).use { input ->
            var n = 0
            while (n < scratch.size) {
                val read = input.read(scratch, n, scratch.size - n)
                if (read < 0) return String(scratch, 0, n, Charsets.UTF_8).trim()
                n += read
            }
        }
        return file.readText().trim()
    }

    // ── Plumbing ──────────────────────────────────────────────────────────────────────────────────────────────────

    private class NamedFactory(private val name: String, private val work: Work, private val daemon: Boolean) : ThreadFactory {
        private val count = AtomicInteger()
        override fun newThread(r: Runnable): Thread {
            val n = count.incrementAndGet()
            return thread(if (n == 1) name else "$name-$n", work, daemon, r)
        }
    }

    private class TieredHandlerThread(name: String, private val tier: Tier) : HandlerThread(name) {
        init {
            setJavaPriority(this)
        }

        override fun onLooperPrepared() {
            applyTier(tier)
        }
    }

    // The normal Java priority (what this thread starts begins at normal), then the tier's nice, then its cores.
    @JvmStatic
    internal fun applyTier(tier: Tier): Int {
        setJavaPriority(Thread.currentThread())
        var nice = niceNow()
        if (nice != tier.nice) {
            setNice(tier.nice)
            nice = niceNow()
        }
        CpuPlacement.onTier(tier)
        return nice
    }

    private fun setJavaPriority(t: Thread) {
        try {
            t.priority = Thread.NORM_PRIORITY
        } catch (refused: Throwable) {
            // Capped by its group or refused: the nice is still set when it runs.
        }
    }

    private fun setNice(nice: Int) {
        try {
            Process.setThreadPriority(nice)
        } catch (refused: Throwable) {
            // Some builds throw after setting the nice when a cgroup cannot be joined; the caller reads it back.
        }
    }

    private fun niceNow(): Int = try {
        Process.getThreadPriority(Process.myTid())
    } catch (unavailable: Throwable) {
        Int.MIN_VALUE
    }
}
