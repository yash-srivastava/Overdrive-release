package com.overdrive.app.daemon

import com.overdrive.app.daemon.DaemonThreads.Tier
import com.overdrive.app.daemon.DaemonThreads.Work
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
