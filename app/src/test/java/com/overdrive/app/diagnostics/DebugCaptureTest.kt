package com.overdrive.app.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

class DebugCaptureTest {
    @get:Rule val folder = TemporaryFolder()
    private var now = 100L
    private val clock = object : TraceClock {
        override fun nanos() = now
        override fun threadCpuNanos() = now / 2
        override fun tid() = 32
    }
    private val capture = Capture("one", Detail.EXHAUSTIVE, "app", 12, clock)
    private val site = "trips.TripDatabase#read@TripDatabase.java:123"

    @Test fun finalBatchCanDrainConcurrentlyAndReconnectWithFreshEpoch() {
        val remote = Capture("one", Detail.EXHAUSTIVE, "camera", 98, clock)
        assertNotEquals(remote.epoch, Capture("one", Detail.EXHAUSTIVE, "camera", 98, clock).epoch)
        repeat(512) { capture.event("session", "local") }
        val consumer = thread {
            repeat(1025) { checkNotNull(capture.poll(1500)) }
        }
        repeat(513) {
            remote.event("session", if (it == 512) "disconnected" else "operation")
            val row = remote.poll()!!
            assertEquals(it + 1L, row.getLong("rowSeq"))
            assertTrue(capture.receive(row, true))
        }
        consumer.join(3000)
        assertFalse(consumer.isAlive)
        assertEquals(0, capture.drops.get())
        assertEquals(0, capture.pending)
    }

    @Test fun strongerIncidentsPreemptFollowUpAndCooldownAndSurviveLaterNoise() {
        val root = folder.newFolder()
        SessionJournal(root, "one", 16L * 1024 * 1024).use { journal ->
            fun append(second: Int, level: Int) {
                now = second * 1_000_000_000L
                capture.event("session", "test", level) { if (level == 3) put("anomaly", "slow_frame") }
                journal.append(capture.poll()!!)
            }
            append(0, 3)
            append(5, 4)
            java.util.zip.GZIPInputStream(File(journal.directory, "incident.z").inputStream()).bufferedReader().use {
                assertEquals(5_000_000_000L, JSONObject(it.readLine()).getLong("triggerNs"))
            }
            append(40, 5)
            append(140, 4)
            append(240, 3)
            journal.finish("stopped")
        }
        val context = contents(SessionJournal.history(root).single()).getValue("context.jsonl").trim().lines()
        assertEquals(40_000_000_000L, JSONObject(context.first()).getLong("triggerNs"))
        assertEquals(listOf("WARN", "ERROR", "FATAL"), context.drop(1).map { JSONObject(it).getString("severity") })
    }

    @Test fun remoteCrashEvictsOrdinaryRowAndDoesNotReleaseLocalCrashWait() {
        capture.event("session", "uncaught", 5)
        repeat(511) { capture.event("session", "normal") }
        val remote = Capture("one", Detail.EXHAUSTIVE, "camera", 98, clock)
        remote.event("session", "uncaught", 5)
        assertTrue(capture.receive(remote.poll()!!))
        assertEquals(1L, capture.drops.get())
        val rows = generateSequence { capture.poll() }.toList()
        assertEquals(512, rows.size)
        assertEquals("camera", rows.last().getString("process"))
        SessionJournal(folder.newFolder(), "one", 16L * 1024 * 1024).use { journal ->
            journal.append(rows.last())
            assertEquals(1L, journal.crashFlushed.count)
            assertTrue(File(journal.directory, "incident.part").mkdir())
            now += 100_000_000_000L
            rows.first().put("monoNs", now)
            assertThrows(IOException::class.java) { journal.append(rows.first()) }
            assertEquals(0L, journal.crashFlushed.count)
            val lines = journal.directory.listFiles()!!.single { it.extension == "jsonl" }.readLines()
            assertEquals(listOf("camera", "app"), lines.map { JSONObject(it).getString("process") })
        }
    }

    @Test fun contextSurvivesRotationAndExcludesDistantEvents() {
        val root = folder.newFolder()
        SessionJournal(root, "one", 16L * 1024 * 1024, 1024).use { journal ->
            for (second in 0..100) {
                now = second * 1_000_000_000L
                capture.event("session", "test", if (second == 70) 4 else 2)
                journal.append(capture.poll()!!)
            }
            journal.finish("stopped")
        }
        val rows = contents(SessionJournal.history(root).single()).getValue("context.jsonl")
            .trim().lines().map { JSONObject(it) }
        assertTrue(rows.first().getBoolean("followUpComplete"))
        assertEquals(81, rows.first().getInt("rows"))
        assertEquals(10_000_000_000L, rows[1].getLong("monoNs"))
        assertEquals(90_000_000_000L, rows.last().getLong("monoNs"))
    }

    @Test fun reducedArchiveExcludesIdentityWallTimeAndUnexpectedStrings() {
        val root = folder.newFolder()
        val marker = "sample_private_value"
        SessionJournal(root, "one", 1048576, 1024).use { journal ->
            capture.event("metrics", "test", site = marker) {
                put("stack", marker).put("rssKb", marker).put("cpuPct", 17)
                put("hardware", JSONObject().put("name", marker))
            }
            journal.append(capture.poll()!!)
            journal.finish("stopped")
        }
        val output = ByteArrayOutputStream()
        SessionJournal.export(SessionJournal.history(root).single(), output, false)
        ZipInputStream(output.toByteArray().inputStream()).use { input ->
            assertEquals("events-00000000.jsonl", input.nextEntry.name)
            val text = input.readBytes().toString(Charsets.UTF_8)
            assertFalse(text.contains(marker))
            assertFalse(text.contains("timeMs"))
            assertEquals(0, JSONObject(text).getLong("monoNs"))
            assertEquals(17, JSONObject(text).getInt("cpuPct"))
            assertEquals("summary.json", input.nextEntry.name)
            assertFalse(input.readBytes().toString(Charsets.UTF_8).contains(marker))
        }
    }

    @Test fun filteringAndNestedSpans() {
        val low = Capture("one", Detail.STANDARD, "app", 12, clock)
        for (level in 0..5) low.event("test", "call", level)
        assertEquals(listOf("INFO", "WARN", "ERROR", "FATAL"),
            generateSequence { low.poll() }.map { it.getString("severity") }.toList())
        val http = capture.begin(site, "http", "request")
        val query = capture.begin(site, "database", "query")
        now += 105_000_000
        capture.end(query, null, null)
        capture.end(http, null, 204)
        capture.event("ui", "resume")
        val child = capture.poll()!!
        val parent = capture.poll()!!
        assertEquals(parent.getString("trace"), child.getString("trace"))
        assertEquals(parent.getLong("span"), child.getLong("parent"))
        assertEquals("slow_operation", child.getString("anomaly"))
        assertEquals(52_500_000L, child.getLong("cpuNs"))
        assertEquals(204, parent.getInt("status"))
        assertFalse(capture.poll()!!.has("trace"))
    }

    @Test fun framesExcludeMessagesAndRejectForeignSessions() {
        val secret = "sample_private_value"
        val error = IOException(secret, IllegalArgumentException(secret))
        error.addSuppressed(IllegalStateException(secret))
        capture.event("session", "uncaught", 5, site, error)
        val stack = capture.poll()!!.getString("stack")
        assertFalse(stack.contains(secret))
        for (s in listOf("IOException", "IllegalArgumentException", "IllegalStateException", "DebugCaptureTest.kt"))
            assertTrue(s, stack.contains(s))
        val row = JSONObject().put("session", "other").put("process", "camera")
        assertThrows(IllegalArgumentException::class.java) { capture.receive(row) }
    }

    @Test fun fullQueueDoesNotBlockOrLoseFatal() {
        val start = CountDownLatch(1)
        val workers = List(6) { thread { start.await(); repeat(3000) { capture.event("log", "test") } } }
        start.countDown()
        workers.forEach { it.join(5000); assertFalse(it.isAlive) }
        capture.event("session", "fatal", 5)
        assertTrue(capture.pending <= 512)
        val rows = generateSequence { capture.poll() }.toList()
        assertEquals(18001L, rows.size + capture.drops.get())
        assertEquals("FATAL", rows.last().getString("severity"))
        assertEquals(rows.size, rows.map { it.getLong("seq") }.toSet().size)
    }

    @Test fun rotatingJournalExportsCompleteReadableRowsAndSummary() {
        val dir = folder.newFolder()
        val original = mutableListOf<String>()
        SessionJournal(dir, "rotation", 1048576, 1024).use { journal ->
            repeat(80) {
                capture.event("database", "write", 4, site)
                val row = capture.poll()!!
                journal.append(row)
                original.add(row.toString())
            }
            journal.finish("stopped")
        }
        val session = SessionJournal.history(dir).single()
        assertTrue(session.listFiles()!!.count { it.extension == "gz" } > 1)
        val archive = contents(session)
        val report = JSONObject(archive.getValue("summary.json"))
        assertEquals(80, report.getInt("events"))
        assertEquals(80, report.getJSONObject("errors").getInt("app/$site/write"))
        assertTrue(report.getJSONObject("anomalies").has("recurring_error/app/$site/write"))
        assertEquals(original, archive.filterKeys { it.endsWith(".jsonl") }.values.flatMap { it.trim().lines() })
    }

    @Test fun abandonedWriterRecoversOnceAndExcludesPartialLine() {
        val dir = folder.newFolder()
        SessionJournal(dir, "crash", 1048576, 1024).use { journal ->
            repeat(15) { capture.event("log", "prelude"); journal.append(capture.poll()!!) }
            journal.flush(true)
            journal.directory.listFiles()!!.first { it.extension == "jsonl" }.appendText("{\"partial\":")
        }
        val session = SessionJournal.history(dir).single()
        val report = JSONObject(File(session, "summary.json").readText())
        assertEquals("interrupted", report.getString("reason"))
        assertEquals(15, report.getInt("events"))
        assertEquals(1, report.getInt("unreadable"))
        assertEquals(session, SessionJournal.history(dir).single())
        assertFalse(contents(session).values.any { "partial" in it })
    }

    @Test fun globalQuotaRetainsNewestEvidence() {
        val dir = folder.newFolder()
        val old = File(dir, "older").apply { mkdir() }
        File(old, "old.gz").writeBytes(ByteArray(12000))
        val quota = 256L * 1024 + 6200
        SessionJournal(dir, "bounded", quota, 1024).use { journal ->
            repeat(180) { capture.event("session", "test"); journal.append(capture.poll()!!) }
            assertTrue(journal.rotatedOut > 0)
            journal.finish("stopped")
        }
        assertFalse(old.exists())
        assertTrue(dir.walk().filter { it.isFile }.sumOf { it.length() } <= quota)
        val zip = contents(SessionJournal.history(dir).single())
        val last = zip.filterKeys { it.endsWith(".jsonl") }.values.last().trim().lines().last()
        assertEquals(180, JSONObject(last).getInt("seq"))
    }

    @Test fun brokenTrailerSkipsOnlyThatSegmentAndOutputFailuresStillPropagate() {
        val root = folder.newFolder()
        SessionJournal(root, "bad", 1048576, 1).use { journal ->
            repeat(3) { capture.event("log", "test"); journal.append(capture.poll()!!) }
            journal.finish("stopped")
        }
        val dir = SessionJournal.history(root).single()
        val middle = dir.listFiles()!!.filter { it.extension == "gz" }.sorted()[1]
        middle.writeBytes(middle.readBytes().dropLast(4).toByteArray())
        val zip = contents(dir)
        assertEquals(1, JSONObject(zip.getValue("summary.json")).getInt("skippedSegments"))
        assertEquals(listOf(1, 3), zip.filterKeys { it.endsWith(".jsonl") }.values.map { JSONObject(it).getInt("seq") })
        assertThrows(IOException::class.java) {
            SessionJournal.export(dir, object : java.io.OutputStream() {
                override fun write(b: Int) { throw IOException("full") }
            })
        }
    }

    @Test fun peakTimesAreScopedToTheWindowSource() {
        val summary = Summary()
        for ((source, ns) in listOf("swap" to 40, "inference" to 300, "swap" to 20)) {
            capture.event("frames", "window", site = source) { put("maxFrameNs", ns) }
            summary.accept(capture.poll()!!)
        }
        val peaks = summary.json("stopped").getJSONObject("peaks")
        assertEquals(40, peaks.getInt("app/swap/maxFrameNs"))
        assertEquals(300, peaks.getInt("app/inference/maxFrameNs"))
        assertFalse(peaks.has("app/maxFrameNs"))
    }

    @Test fun failedRenamePreservesPlainSegmentForRecovery() {
        val root = folder.newFolder()
        SessionJournal(root, "cut", 1048576, 1024).use { journal ->
            capture.event("log", "before")
            journal.append(capture.poll()!!)
            val plain = journal.directory.listFiles()!!.single { it.extension == "jsonl" }
            File(plain.path + ".gz").mkdir()
            assertThrows(IOException::class.java) { journal.finish("stopped") }
            assertTrue(plain.isFile)
        }
        val zip = contents(SessionJournal.history(root).single())
        assertEquals(1, JSONObject(zip.getValue("summary.json")).getInt("events"))
        assertEquals("before", JSONObject(zip.values.first()).getString("event"))
    }

    @Test fun damagedIncidentAndSegmentDoNotBlockEitherExport() {
        val root = folder.newFolder()
        SessionJournal(root, "bad", 16L * 1024 * 1024, 1).use { journal ->
            repeat(3) { capture.event("metrics", "test", 4); journal.append(capture.poll()!!) }
            journal.finish("stopped")
        }
        val dir = SessionJournal.history(root).single()
        File(dir, "incident.z").writeText("broken")
        dir.listFiles()!!.filter { it.extension == "gz" }.sorted()[1].writeText("broken")
        val full = contents(dir)
        assertFalse(full.containsKey("context.jsonl"))
        assertTrue(JSONObject(full.getValue("summary.json")).getBoolean("skippedContext"))
        val reduced = contents(dir, false)
        val summary = JSONObject(reduced.getValue("summary.json"))
        assertEquals(1, summary.getInt("skippedSegments"))
        assertEquals(2, summary.getInt("events"))
        assertFalse(reduced.containsKey("context.jsonl"))
    }

    @Test fun watchdogReportsOneAlarmAndTheFullDelayInBothExports() {
        val watch = MainWatchdog()
        assertTrue(watch.start(100))
        assertFalse(watch.start(600))
        assertNull(watch.check(1099, false))
        val first = watch.check(1100, false)!!
        assertNull(watch.check(9100, false))
        val last = watch.check(10100, true)!!
        assertTrue(last.recovered)
        assertNull(watch.check(10101, true))
        val root = folder.newFolder()
        SessionJournal(root, "one", 1048576, 4096).use { journal ->
            for (stall in listOf(first, last)) {
                val row = stall.fields().put("category", "watchdog").put("process", "app").put("event", "main")
                journal.append(row)
            }
            journal.finish("stopped")
        }
        val dir = SessionJournal.history(root).single()
        val full = contents(dir)
        val summary = JSONObject(full.getValue("summary.json"))
        assertEquals(1, summary.getJSONObject("anomalies").getInt("main_stall/app//main"))
        assertEquals(10000, summary.getJSONObject("peaks").getInt("app/delayMs"))
        val metrics = contents(dir, false).getValue("events-00000000.jsonl").trim().lines()
        assertEquals(listOf(1000, 10000), metrics.map { JSONObject(it).getInt("delayMs") })
        assertTrue(watch.start(20000))
        assertNull(watch.check(20010, true))
        assertTrue(watch.start(30000))
        assertEquals("main_stall", watch.check(31001, true)!!.fields().getString("anomaly"))
    }

    private fun contents(dir: File, full: Boolean = true): Map<String, String> {
        val out = ByteArrayOutputStream()
        SessionJournal.export(dir, out, full)
        val result = linkedMapOf<String, String>()
        ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                result[entry.name] = zip.readBytes().decodeToString()
            }
        }
        return result
    }
}
