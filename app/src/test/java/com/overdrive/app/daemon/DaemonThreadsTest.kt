package com.overdrive.app.daemon

import com.overdrive.app.daemon.DaemonThreads.Tier
import com.overdrive.app.daemon.DaemonThreads.Work
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DaemonThreadsTest {

    @Test
    fun tiersAreTheAgreedNiceValues() {
        assertEquals(-4, Tier.TIME_CRITICAL.nice)
        assertEquals(-2, Tier.ABOVE_NORMAL.nice)
        assertEquals(0, Tier.NORMAL.nice)
        assertEquals(10, Tier.BACKGROUND.nice)
    }

    @Test
    fun noWorkIsSetAboveTheCameraTierLetAloneAudio() {
        val audio = -16 // Process.THREAD_PRIORITY_AUDIO
        for (work in Work.values()) {
            assertTrue("$work", work.tier.nice >= Tier.TIME_CRITICAL.nice)
            assertTrue("$work", work.tier.nice > audio)
        }
    }

    @Test
    fun eachKindOfWorkHasItsTier() {
        for (w in listOf(Work.CAR_EVENTS, Work.CAMERA, Work.ON_SCREEN)) assertSame(w.name, Tier.TIME_CRITICAL, w.tier)
        assertSame(Tier.ABOVE_NORMAL, Work.FEED.tier)
        for (w in listOf(Work.CONTROL, Work.RECORDING_IO, Work.CAMERA_SIDE)) assertSame(w.name, Tier.NORMAL, w.tier)
        for (w in listOf(Work.INFERENCE, Work.ROADSENSE, Work.DATABASE, Work.TELEMETRY, Work.CLOUD, Work.HOUSEKEEPING)) {
            assertSame(w.name, Tier.BACKGROUND, w.tier)
        }
    }

    /** ART's Java priority → nice table (art/runtime/thread_android.cc kNiceValues), priorities 1..10. */
    private val artNice = intArrayOf(19, 16, 13, 10, 0, -2, -4, -5, -6, -8)

    @Test
    fun theNormalJavaPriorityThatTieredThreadsKeepStartsWhatTheyMakeAtNiceZero() {
        assertEquals(Tier.NORMAL.nice, artNice[Thread.NORM_PRIORITY - 1])
    }

    @Test
    fun factoryNamesItsThreadsAndPutsThemOnTheirTier() {
        val factory = DaemonThreads.factory("TestPool", Work.DATABASE)
        val first = factory.newThread {}
        val second = factory.newThread {}
        assertEquals("TestPool", first.name)
        assertEquals("TestPool-2", second.name)
        assertTrue(first.isDaemon)
        assertEquals(Thread.NORM_PRIORITY, first.priority)

        val feed = DaemonThreads.factory("TestFeed", Work.FEED, false).newThread {}
        assertFalse(feed.isDaemon)
        assertEquals(Thread.NORM_PRIORITY, feed.priority)
    }

    @Test
    fun aThreadRunsItsBodyOnceAndStartsOnItsTier() {
        val ran = AtomicInteger()
        val priority = AtomicInteger()
        val done = CountDownLatch(1)
        val t = DaemonThreads.thread("TestBody", Work.HOUSEKEEPING) {
            priority.set(Thread.currentThread().priority)
            ran.incrementAndGet()
            done.countDown()
        }
        assertEquals("TestBody", t.name)
        assertTrue(t.isDaemon)
        t.start()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        t.join(5_000L)
        assertEquals(1, ran.get())
        assertEquals(Thread.NORM_PRIORITY, priority.get())
    }

    @Test
    fun whatATieredThreadStartsBeginsAtNormal() {
        for (work in listOf(Work.CLOUD, Work.CAMERA, Work.FEED)) {
            val child = AtomicInteger()
            val done = CountDownLatch(1)
            val parent = Thread {
                // Started from a thread at minimum priority, as the old background threads were.
                DaemonThreads.start("TestParent", work) {
                    child.set(Thread {}.priority)
                    done.countDown()
                }
            }
            parent.priority = Thread.MIN_PRIORITY
            parent.start()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(work.name, Thread.NORM_PRIORITY, child.get())
        }
    }

    @Test
    fun prepareMarksNormalWorkAndRefusesEveryOtherTier() {
        val t = Thread {}
        t.priority = Thread.MIN_PRIORITY
        assertSame(t, DaemonThreads.prepare(t, Work.RECORDING_IO))
        assertEquals(Thread.NORM_PRIORITY, t.priority)
        for (work in listOf(Work.CAMERA, Work.FEED, Work.DATABASE)) {
            try {
                DaemonThreads.prepare(Thread {}, work)
                fail("$work needs its nice set inside the thread")
            } catch (expected: IllegalArgumentException) {
                // refused
            }
        }
    }

    @Test
    fun duringLendsATierAndGivesTheThreadItsOwnBack() {
        val me = Thread.currentThread()
        val before = me.priority
        try {
            me.priority = 3
            val inside = DaemonThreads.during(Work.HOUSEKEEPING, Callable { me.priority })
            assertEquals(Thread.NORM_PRIORITY, inside)
            assertEquals(3, me.priority)
            try {
                DaemonThreads.during(Work.FEED, Callable<Unit> { throw IllegalStateException("boom") })
                fail("the block's exception propagates")
            } catch (expected: IllegalStateException) {
                assertEquals(3, me.priority)
            }
        } finally {
            me.priority = before
        }
    }

    @Test
    fun applyNeverThrowsWithoutAndroid() {
        val me = Thread.currentThread()
        val before = me.priority
        try {
            assertEquals(Int.MIN_VALUE, DaemonThreads.apply(Work.CAMERA))
            assertEquals(Thread.NORM_PRIORITY, me.priority)
            me.priority = 2
            assertEquals(Int.MIN_VALUE, DaemonThreads.apply(Work.INFERENCE))
            assertEquals(Thread.NORM_PRIORITY, me.priority)
        } finally {
            me.priority = before
        }
    }

    @Test
    fun libraryAndSdkThreadsAreKnownByTheirShortNames() {
        assertSame(Work.CAR_EVENTS, DaemonThreads.ruleFor("BYDAutoManagerT")?.work)
        for (h2 in listOf("dsense_h2.mv.db", "_trips_h2.mv.db", "H2-save", "H2-serializatio", "H2-lob-cleaner", "H2-commit")) {
            assertSame(h2, Work.DATABASE, DaemonThreads.ruleFor(h2)?.work)
        }
        for (net in listOf("MQTT Call: over", "MQTT Rec: overs", "MQTT Snd: overs", "MQTT Ping: over", "OkHttp TaskRunn", "Okio Watchdog")) {
            assertSame(net, Work.CLOUD, DaemonThreads.ruleFor(net)?.work)
        }
        for (left in listOf("main", "HeapTaskDaemon", "Jit thread pool", "Binder:3641_1", "HwBinder:3641_1", "pool-1-thread-1",
                "MediaCodec_loop", "RenderThread", "RailsReader", "BydEvents", "GL-RenderLoop", "Signal Catcher")) {
            assertNull(left, DaemonThreads.ruleFor(left))
        }
    }

    @Test
    fun theSweepIsHarmlessWhereThereIsNoProcFs() {
        // A JVM on a Mac has no /proc/self/task: nothing to move, nothing thrown.
        if (!java.io.File("/proc/self/task").isDirectory) assertEquals(0, DaemonThreads.sweepOnce())
    }

    @Test
    fun backgroundModelsRunOnOneInterpreterThread() {
        assertEquals(1, DaemonThreads.INFERENCE_THREADS)
    }

    @Test
    fun sentinelYoloUsesTheBackgroundInterpreterThreadCount() {
        val rel = "app/src/main/java/com/overdrive/app/ai/YoloDetector.kt"
        val src = (java.io.File(rel).takeIf { it.exists() } ?: java.io.File("..", rel)).readText()
        assertTrue(src.contains("setNumThreads(DaemonThreads.INFERENCE_THREADS)"))
        // No fixed count: with 4, three pool workers cost ~11 ms of CPU per run on DiLink 3.
        assertFalse(Regex("""setNumThreads\(\d""").containsMatchIn(src))
    }

    @Test
    fun threadNamesReadThroughTheSmallBufferMatchReadText() {
        val dir = java.nio.file.Files.createTempDirectory("comm").toFile()
        try {
            val scratch = ByteArray(DaemonThreads.COMM_READ_BYTES)
            val names = listOf("BydEvents\n", "pool-1-thread-1\n", "HwBinder:2500_1\n", "", "\n", "  spaced  \n",
                "caf\u00e9\n", "x".repeat(DaemonThreads.COMM_READ_BYTES - 1), "y".repeat(DaemonThreads.COMM_READ_BYTES),
                "z".repeat(3 * DaemonThreads.COMM_READ_BYTES) + "\n")
            for ((i, name) in names.withIndex()) {
                val file = java.io.File(dir, "comm$i")
                file.writeText(name)
                assertEquals(name, file.readText().trim(), DaemonThreads.readComm(file, scratch))
            }
            // The sweep reads its own task directory through it.
            val self = java.io.File("/proc/self/task")
            if (self.isDirectory) {
                for (task in self.listFiles()!!) {
                    val comm = java.io.File(task, "comm")
                    val expected = try { comm.readText().trim() } catch (gone: java.io.IOException) { continue }
                    val actual = try { DaemonThreads.readComm(comm, scratch) } catch (gone: java.io.IOException) { continue }
                    assertEquals(expected, actual)
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    // ── Core placement ───────────────────────────────────────────────────────────────────────────────────────────

    /** A sysfs cpu directory: `possible`, and each core's capacity and max kHz (null = file absent). */
    private fun sysfs(possible: String?, vararg cores: Pair<Int?, Int?>): java.io.File {
        val dir = java.nio.file.Files.createTempDirectory("cpu").toFile()
        if (possible != null) java.io.File(dir, "possible").writeText("$possible\n")
        for ((i, c) in cores.withIndex()) {
            val core = java.io.File(dir, "cpu$i").apply { mkdirs() }
            c.first?.let { java.io.File(core, "cpu_capacity").writeText("$it\n") }
            c.second?.let { java.io.File(core, "cpufreq").apply { mkdirs() }.resolve("cpuinfo_max_freq").writeText("$it\n") }
        }
        return dir
    }

    @Test
    fun theSealsTrinketIsFourEfficientAndFourFastCores() {
        val dir = sysfs("0-7", *Array(4) { 572 to 1804800 }, *Array(4) { 1024 to 2016000 })
        try {
            val l = CpuLayout.read(dir)
            assertEquals(2, l.tiers.size)
            assertEquals(0x0fL, l.tiers[0].mask)
            assertEquals(0xf0L, l.fast)
            assertEquals(0xffL, l.allMask)
            assertEquals("8 cores, efficient 0-3 (1.80 GHz, cap 572), fast 4-7 (2.02 GHz, cap 1024)", l.describe())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun oneClusterOrNoReadingsMeansNoPlacement() {
        val uniform = sysfs("0-7", *Array(8) { 1024 to 2000000 })
        val bare = sysfs(null, null to null, null to null)
        try {
            val one = CpuLayout.read(uniform)
            assertEquals(0L, one.fast)
            assertEquals("8 cores, one cluster 0-7 (2.00 GHz, cap 1024): no placement", one.describe())
            // Cores within 5% are one tier.
            assertEquals(0L, CpuLayout.of(0x3, intArrayOf(1000, 1024), IntArray(2)).fast)
            val none = CpuLayout.read(bare)
            assertEquals(0L, none.fast)
            assertEquals(0x3L, none.allMask)
            assertEquals("2 cores, no capacity or frequency readings: no placement", none.describe())
        } finally {
            uniform.deleteRecursively()
            bare.deleteRecursively()
        }
    }

    @Test
    fun aLonePrimeCoreTakesTheTierBelowWithIt() {
        // 4 efficient + 3 mid + 1 prime: the prime alone is too few for every time-critical thread.
        val dir = sysfs("0-7", *Array(4) { 404 to 1785600 }, *Array(3) { 871 to 2419200 }, 1024 to 2841600)
        try {
            val l = CpuLayout.read(dir)
            assertEquals(3, l.tiers.size)
            assertEquals(listOf(0x0fL, 0x70L, 0x80L), l.tiers.map { it.mask })
            assertEquals(0xf0L, l.fast)
            assertEquals("8 cores, efficient 0-3 (1.79 GHz, cap 404), mid 4-6 (2.42 GHz, cap 871), fast 7 (2.84 GHz, " +
                "cap 1024); time-critical threads on 4-7", l.describe())
            // A top tier of two or more is the fast set alone; the lowest tier never joins.
            assertEquals(0xc0L, CpuLayout.of(0xff, intArrayOf(400, 400, 400, 400, 800, 800, 1024, 1024), IntArray(8)).fast)
            assertEquals(0x80L, CpuLayout.of(0xff, intArrayOf(500, 500, 500, 500, 500, 500, 500, 1024), IntArray(8)).fast)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun withoutCapacityTheMaxFrequencyDecides() {
        val dir = sysfs("0-3", null to 1804800, null to 1804800, null to 2016000, null to 2016000)
        try {
            val l = CpuLayout.read(dir)
            assertEquals(0x0cL, l.fast)
            assertEquals("4 cores, efficient 0-1 (1.80 GHz), fast 2-3 (2.02 GHz)", l.describe())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cpuListsAndMasks() {
        assertEquals(0xf0L, CpuLayout.parseList("4-7\n"))
        assertEquals(0x2dL, CpuLayout.parseList("0,2-3,5"))
        assertEquals(0L, CpuLayout.parseList("garbage"))
        assertEquals(0L, CpuLayout.parseList("3-1"))
        assertEquals("4-7", CpuLayout.list(0xf0))
        assertEquals("0,2-3,5", CpuLayout.list(0x2d))
        assertEquals("7", CpuLayout.list(0x80))
        assertEquals("none", CpuLayout.list(0))
        assertEquals("0-62", CpuLayout.list(Long.MAX_VALUE))
    }

    @Test
    fun theGuardWidensAfterThreeBusySamplesAndNarrowsAfterThreeQuietOnes() {
        val g = PlacementGuard()
        // 80% exactly is not over; one quiet sample starts the count over.
        for (pct in intArrayOf(80, 85, 90, 70, 85, 90)) assertFalse("$pct", g.sample(pct))
        assertFalse(g.wide)
        assertTrue(g.sample(91))
        assertTrue(g.wide)
        assertEquals("85%, 90%, 91%", g.reason())
        // Wide: 60-80 holds; 60% exactly is not under; one busy sample starts the 30 s over.
        for (pct in intArrayOf(75, 60, 59, 50, 65, 59, 50)) assertFalse("$pct", g.sample(pct))
        assertTrue(g.wide)
        assertTrue(g.sample(41))
        assertFalse(g.wide)
        assertEquals("59%, 50%, 41%", g.reason())
        g.sample(95); g.sample(95)
        g.reset()
        assertFalse(g.sample(95))
        assertFalse(g.wide)
    }

    @Test
    fun procStatGivesEachCoresBusyShare() {
        fun stat(vararg lines: String) = ("cpu  1 2 3 4 5 6 7 8 9 10\n" + lines.joinToString("\n") +
            "\nintr 12345 0 0 1\nctxt 999\n").toByteArray()
        val busy = LongArray(63)
        val total = LongArray(63)
        val prevBusy = LongArray(63)
        val prevTotal = LongArray(63)
        val scratch = LongArray(8)
        val a = stat("cpu0 100 0 100 800 0 0 0 0 0 0", "cpu1 500 0 300 200 0 0 0 0 0 0", "cpu3 0 0 0 1000 0 0 0 0")
        assertEquals(0x0bL, ProcText.cpuTimes(a, a.size, prevBusy, prevTotal, scratch))
        assertEquals(800L, prevBusy[1])
        assertEquals(1000L, prevTotal[1])
        // 10 s later: cpu0 busy 100 of 1000 more jiffies, cpu1 900 of 1000 (iowait is idle; guest is inside user).
        val b = stat("cpu0 150 0 150 1700 0 0 0 0 0 0", "cpu1 1200 0 400 300 0 100 0 0 50 0", "cpu3 0 0 0 2000 0 0 0 0")
        assertEquals(0x0bL, ProcText.cpuTimes(b, b.size, busy, total, scratch))
        assertEquals(10, ProcText.busyPct(0x1, busy, total, prevBusy, prevTotal))
        assertEquals(90, ProcText.busyPct(0x2, busy, total, prevBusy, prevTotal))
        assertEquals(50, ProcText.busyPct(0x3, busy, total, prevBusy, prevTotal))
        // A core with no change, or not listed, is no evidence.
        assertEquals(-1, ProcText.busyPct(0x4, busy, total, prevBusy, prevTotal))
        val idle = stat("cpu0 150 0 150 2700 300 0 0 0 0 0")
        ProcText.cpuTimes(idle, idle.size, prevBusy, prevTotal, scratch)
        assertEquals(0, ProcText.busyPct(0x1, prevBusy, prevTotal, busy, total))
    }

    @Test
    fun schedstatAndTheLastCoreAreReadInPlace() {
        val three = LongArray(3)
        val sched = "123456789 98765 4321\n".toByteArray()
        assertEquals(3, ProcText.longs(sched, 0, sched.size, three))
        assertEquals(listOf(123456789L, 98765L, 4321L), three.toList())
        // The comm may hold spaces and parentheses; fields count from after its last ')'.
        val fields = (3..52).joinToString(" ") { if (it == 3) "S" else if (it == 39) "6" else "$it" }
        val stat = "4242 (GL (Render) 1) $fields\n".toByteArray()
        assertEquals(6L, ProcText.statField(stat, stat.size, 39))
        assertEquals(14L, ProcText.statField(stat, stat.size, 14))
        assertEquals(-1L, ProcText.statField(stat, stat.size, 3))
        assertEquals(-1L, ProcText.statField(stat, stat.size, 60))
        assertEquals(-1L, ProcText.statField("no paren here".toByteArray(), 13, 39))
    }

    @Test
    fun appThreadsFollowWhatTheDaemonPublishes() {
        assertEquals(0xf0L, CpuPlacement.followerMask("", "4-7"))
        assertEquals(0xf0L, CpuPlacement.followerMask("1", "4-7\n"))
        assertEquals(0L, CpuPlacement.followerMask("0", "4-7"))
        assertEquals(0L, CpuPlacement.followerMask(" 0\n", "4-7"))
        assertEquals(0L, CpuPlacement.followerMask("", "all"))
        assertEquals(0L, CpuPlacement.followerMask("", ""))
        assertEquals(0L, CpuPlacement.followerMask("", "nonsense"))
    }

    @Test
    fun theThreadTimeLine() {
        val s = 1_000_000_000L
        fun t(name: String, run: Double, wait: Double, turns: Long, core: Int) =
            ThreadTimeLog.Sample(name, (run * s).toLong(), (wait * s).toLong(), turns, core)
        val line = ThreadTimeLog.line(120, listOf(0x0fL to 87, 0xf0L to 41), 52, "4-7",
            listOf(t("CpuRecordLane", 11.9, 0.6, 9000, 5), t("GL-RenderLoop", 9.2, 0.4, 12000, 6), t("Idle", 0.01, 0.0, 3, 1)),
            listOf(t("CLFeedFast", 2.4, 0.6, 2400, 1)),
            listOf(ThreadTimeLog.ProcSample("mm-qcamera-daemon", 58, (64.0 * s).toLong(), (9.3 * s).toLong(),
                t("CAM_c2d", 50.6, 7.7, 0, 2))))
        assertEquals("Thread time over 120 s: cores 0-3 87% busy, 4-7 41%; daemon 52% of a core; time-critical on 4-7" +
            " | time-critical, 3 threads: ran 21.1 s, waited 1.0 s (4%, 0.05 ms a turn); ran/waited s, last core:" +
            " CpuRecordLane 11.9/0.6/5, GL-RenderLoop 9.2/0.4/6" +
            " | feed, 1 thread: ran 2.4 s, waited 0.6 s (25%, 0.25 ms a turn); ran/waited s, last core: CLFeedFast 2.4/0.6/1" +
            " | mm-qcamera-daemon, 58 threads: ran 64.0 s, waited 9.3 s (14%); busiest CAM_c2d 50.6/7.7/2", line)
        val quiet = ThreadTimeLog.line(120, listOf(0x3L to -1), -1, "all cores (no placement: one cluster)",
            emptyList(), emptyList(), emptyList())
        assertEquals("Thread time over 120 s: cores 0-1 ? busy; daemon ? of a core; time-critical on all cores " +
            "(no placement: one cluster) | time-critical, 0 threads: ran 0.0 s, waited 0.0 s (-) | feed, 0 threads: " +
            "ran 0.0 s, waited 0.0 s (-)", quiet)
    }

    @Test
    fun placementIsInertOffTheDevice() {
        // No tid, no library: listing and placing do nothing and never throw.
        DaemonThreads.apply(Work.CAMERA)
        assertNull(CpuPlacement.lend(Tier.TIME_CRITICAL))
        CpuPlacement.giveBack(null)
        assertFalse(CpuAffinity.isLoaded())
        assertEquals(CpuAffinity.UNAVAILABLE.toLong(), CpuAffinity.get(1))
        assertEquals(CpuAffinity.UNAVAILABLE, CpuAffinity.set(1, 0x1))
        assertNotNull(CpuAffinity.loadError())
    }
}
