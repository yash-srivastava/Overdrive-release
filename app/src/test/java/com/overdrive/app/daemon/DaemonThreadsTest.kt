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
import java.io.File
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
    fun theSweepSlowsToFiveMinutesOnlyWhileAccIsKnownOffAndPastTheFirstFive() {
        val five = 300_000L
        val start = 1_000L
        // ACC on or unknown: every tick sweeps.
        assertTrue(DaemonThreads.shouldSweep(start + 10 * five, start + 10 * five - 30_000L, start, false))
        // ACC off, first 5 min after the start: every tick sweeps.
        assertTrue(DaemonThreads.shouldSweep(start + five - 1, start + five - 31_000L, start, true))
        // ACC off, past the first 5 min: skipped until the last sweep is 5 min old.
        assertFalse(DaemonThreads.shouldSweep(start + five + 30_000L, start + five, start, true))
        assertFalse(DaemonThreads.shouldSweep(start + 2 * five - 1, start + five, start, true))
        assertTrue(DaemonThreads.shouldSweep(start + 2 * five, start + five, start, true))
    }

    @Test
    fun theCameraDaemonReportsEveryAccEdgeToTheSweep() {
        val rel = "app/src/main/java/com/overdrive/app/daemon/CameraDaemon.java"
        val src = (java.io.File(rel).takeIf { it.exists() } ?: java.io.File("..", rel)).readText()
        assertTrue(src.substringAfter("ACC state changed:").take(200).contains("DaemonThreads.accChanged(accIsOff);"))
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
    fun anSm6125IsFourEfficientAndFourFastCores() {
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
            " CpuRecordLane 11.9/0.60/5, GL-RenderLoop 9.2/0.40/6" +
            " | feed, 1 thread: ran 2.4 s, waited 600 ms (25%, 0.25 ms a turn); ran/waited s, last core: CLFeedFast 2.4/0.60/1" +
            " | mm-qcamera-daemon, 58 threads: ran 64.0 s, waited 9.3 s (14%); busiest CAM_c2d 50.6/7.7/2", line)
        val quiet = ThreadTimeLog.line(120, listOf(0x3L to -1), -1, "all cores (no placement: one cluster)",
            emptyList(), emptyList(), emptyList())
        assertEquals("Thread time over 120 s: cores 0-1 ? busy; daemon ? of a core; time-critical on all cores " +
            "(no placement: one cluster) | time-critical, 0 threads: ran 0 ms, waited 0 ms (-) | feed, 0 threads: " +
            "ran 0 ms, waited 0 ms (-)", quiet)
    }

    @Test
    fun statFieldsCommAndUptimeAreReadInPlace() {
        val fields = (3..52).joinToString(" ") { when (it) { 3 -> "S"; 14 -> "1400"; 15 -> "15"; 16 -> "16"; 22 -> "2200"; else -> "$it" } }
        val stat = "4242 (GL (Render) 1) $fields\n".toByteArray()
        val out = LongArray(5)
        assertTrue(ProcText.statFields(stat, stat.size, intArrayOf(14, 15, 16, 17, 22), out))
        assertEquals(listOf(1400L, 15L, 16L, 17L, 2200L), out.toList())
        assertEquals("GL (Render) 1", ProcText.comm(stat, stat.size))
        val short = "1 (sh) S 0 0\n".toByteArray()
        assertFalse(ProcText.statFields(short, short.size, intArrayOf(14, 15), out))
        assertEquals(-1L, out[0])
        assertNull(ProcText.comm("no comm".toByteArray(), 7))
        fun hundredths(text: String) = text.toByteArray().let { ProcText.hundredths(it, it.size) }
        assertEquals(8537488L, hundredths("85374.88 533268.29\n"))
        assertEquals(1250L, hundredths("12.5 3\n"))
        assertEquals(700L, hundredths("7 1\n"))
        assertEquals(-1L, hundredths("x"))
        // irq + softirq per core, when asked for.
        val busy = LongArray(63)
        val total = LongArray(63)
        val irq = LongArray(63)
        val line = "cpu  1 2 3 4\ncpu1 1200 0 400 300 0 100 50 0 0 0\nintr 1\n".toByteArray()
        assertEquals(0x2L, ProcText.cpuTimes(line, line.size, busy, total, LongArray(8), irq))
        assertEquals(150L, irq[1])
    }

    @Test
    fun theProcessTimeLine() {
        val line = ProcessTimeLog.line(120, 120.0, 95_100, 96_000, 2_100, listOf(
            ProcessTimeLog.Shown("com.overdrive.app", 18_620, ProcessTimeLog.Threads(
                listOf("GLThread 3" to 6_120L, "main" to 4_010L), 38, 990)),
            ProcessTimeLog.Shown("surfaceflinger", 9_800, null),
            ProcessTimeLog.Shown("[kworker/u16:3]", 45, ProcessTimeLog.Threads(emptyList(), 0, 0))),
            210, 6_000, 310, listOf("sh" to 200L), 2_500)
        assertEquals("Process time over 120 s: busy 951 of 960 core-s (99%), interrupts 21 s" +
            " | com.overdrive.app 186.2 s (155%): GLThread 3 61.2, main 40.1, +38 9.9" +
            " | surfaceflinger 98.0 s (82%) | [kworker/u16:3] 0.45 s (0%)" +
            " | 210 others 60.0 s; children 3.1 s (sh 2.0); unaccounted 25.0 s", line)
        val unknown = ProcessTimeLog.line(120, 120.0, -1, -1, -1, emptyList(), 1, 40, 60, emptyList(), null)
        assertEquals("Process time over 120 s: busy ? core-s | 1 other 0.40 s", unknown)
    }

    @Test
    fun processTimeComesFromOneProcScan() {
        val root = java.nio.file.Files.createTempDirectory("proc").toFile()
        try {
            fun write(path: String, text: String) = File(root, path).apply { parentFile?.mkdirs() }.writeText(text)
            fun stat(pid: Int, comm: String, utime: Long, stime: Long = 0, cutime: Long = 0, start: Long = 0) =
                "$pid ($comm) " + (3..52).joinToString(" ") {
                    when (it) { 3 -> "S"; 14 -> "$utime"; 15 -> "$stime"; 16 -> "$cutime"; 22 -> "$start"; else -> "0" }
                } + "\n"
            fun process(pid: Int, comm: String, cmdline: String, utime: Long, stime: Long = 0, cutime: Long = 0,
                        start: Long = 0, threads: List<Triple<Int, String, Long>> = listOf(Triple(pid, comm, utime + stime)),
                        threadStart: (Int) -> Long = { start }) {
                write("$pid/stat", stat(pid, comm, utime, stime, cutime, start))
                write("$pid/cmdline", if (cmdline.isEmpty()) "" else cmdline + "\u0000")
                for ((tid, name, ticks) in threads) write("$pid/task/$tid/stat", stat(tid, name, ticks, 0, 0, threadStart(tid)))
            }
            val log = ProcessTimeLog(root.path, listed = 3, detailed = 1)
            write("stat", "cpu  0 0 0 0\ncpu0 1000 0 0 1000 0 0 0 0 0 0\ncpu1 1000 0 0 1000 0 0 0 0 0 0\nintr 0\n")
            write("uptime", "1000.00 0.00\n")
            process(100, "surfaceflinger", "/system/bin/surfaceflinger", 500, 500, start = 10)
            process(200, "m.overdrive.app", "com.overdrive.app", 2000, start = 50, threads = listOf(
                Triple(200, "m.overdrive.app", 1000L), Triple(201, "GLThread 7", 900L), Triple(202, "RenderThread", 100L)))
            process(300, "kgsl_worker_thr", "", 0, 300, start = 5)
            process(400, "dumpsys", "/system/bin/dumpsys", 10, start = 99_000)
            process(600, "rdrive.launcher", "com.overdrive.launcher", 100, start = 70)
            process(700, "vhds", "/vendor/bin/vhds", 50, start = 20)
            assertNull(log.tick())
            // 120 s on: busy 110 + 100 core-s of 240, 10 s of them interrupts; dumpsys ended, sh started.
            write("stat", "cpu  0 0 0 0\ncpu0 12000 0 0 2000 0 0 0 0 0 0\ncpu1 10000 0 0 3000 0 600 400 0 0 0\nintr 0\n")
            write("uptime", "1120.00 0.00\n")
            process(100, "surfaceflinger", "/system/bin/surfaceflinger", 2000, 2000, start = 10)
            process(200, "m.overdrive.app", "com.overdrive.app", 14000, start = 50, threads = listOf(
                Triple(200, "m.overdrive.app", 3000L), Triple(201, "GLThread 7", 8900L), Triple(202, "RenderThread", 1600L),
                Triple(203, "mbgl-worker", 500L)), threadStart = { if (it == 203) 105_000L else 50L })
            process(300, "kgsl_worker_thr", "", 0, 1300, start = 5)
            File(root, "400").deleteRecursively()
            process(500, "sh", "/system/bin/sh", 200, start = 110_000)
            process(600, "rdrive.launcher", "com.overdrive.launcher", 700, start = 70)
            process(700, "vhds", "/vendor/bin/vhds", 150, cutime = 300, start = 20)
            assertEquals("Process time over 120 s: busy 210 of 240 core-s (88%), interrupts 10 s" +
                " | com.overdrive.app 120.0 s (100%): GLThread 7 80.0, main 20.0, RenderThread 15.0, mbgl-worker 5.0" +
                " | surfaceflinger 30.0 s (25%) | [kgsl_worker_thr] 10.0 s (8%)" +
                " | com.overdrive.launcher 6.0 s (5%): main 6.0" +
                " | 2 others 3.0 s; children 3.0 s (vhds 3.0); unaccounted 28.0 s", log.tick())
            // A reused pid is a new process: only what it ran since it started counts.
            write("uptime", "1240.00 0.00\n")
            process(500, "sh", "/system/bin/sh", 30, start = 123_000)
            val reused = log.tick()!!
            // Idle processes are not listed, except ours.
            assertTrue(reused, reused.contains(" | sh 0.30 s (0%): main 0.30 | "))
            assertTrue(reused, reused.contains(" | com.overdrive.app 0.00 s (0%)"))
            assertFalse(reused, reused.contains("surfaceflinger"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun ourProcessesListTwelveThreadsOthersFive() {
        val root = java.nio.file.Files.createTempDirectory("proc").toFile()
        try {
            fun write(path: String, text: String) = File(root, path).apply { parentFile?.mkdirs() }.writeText(text)
            fun stat(pid: Int, comm: String, utime: Long) =
                "$pid ($comm) " + (3..52).joinToString(" ") {
                    when (it) { 3 -> "S"; 14 -> "$utime"; 22 -> "10"; else -> "0" }
                } + "\n"
            fun process(pid: Int, comm: String, cmdline: String, threads: Int, perThread: Long) {
                write("$pid/stat", stat(pid, comm, threads * perThread))
                write("$pid/cmdline", cmdline + "\u0000")
                for (i in 0 until threads) write("$pid/task/${pid + i}/stat", stat(pid + i, "t$i", perThread * (i + 1)))
            }
            val log = ProcessTimeLog(root.path, listed = 3, detailed = 1)
            write("stat", "cpu  0 0 0 0\ncpu0 1000 0 0 1000 0 0 0 0 0 0\nintr 0\n")
            write("uptime", "1000.00 0.00\n")
            process(200, "m.overdrive.app", "com.overdrive.app", 14, 0)
            process(300, "surfaceflinger", "/system/bin/surfaceflinger", 7, 0)
            assertNull(log.tick())
            write("stat", "cpu  0 0 0 0\ncpu0 20000 0 0 2000 0 0 0 0 0 0\nintr 0\n")
            write("uptime", "1120.00 0.00\n")
            process(200, "m.overdrive.app", "com.overdrive.app", 14, 10)
            process(300, "surfaceflinger", "/system/bin/surfaceflinger", 7, 100)
            val line = log.tick()!!
            val app = line.substringAfter("com.overdrive.app ").substringBefore(" | ")
            val sf = line.substringAfter("surfaceflinger ").substringBefore(" | ")
            assertEquals(line, ProcessTimeLog.OUR_THREADS, Regex("""t\d+ """).findAll(app).count())
            assertTrue(line, app.endsWith("+2 0.30"))
            assertEquals(line, 5, Regex("""t\d+ """).findAll(sf).count())
            assertTrue(line, sf.endsWith("+2 3.0"))
        } finally {
            root.deleteRecursively()
        }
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
