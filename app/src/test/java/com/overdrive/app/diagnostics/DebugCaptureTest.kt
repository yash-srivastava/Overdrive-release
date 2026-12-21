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
        val last = zip.values.last().trim().lines().last()
        assertEquals(180, JSONObject(last).getInt("seq"))
    }

    private fun contents(dir: File): Map<String, String> {
        val out = ByteArrayOutputStream()
        SessionJournal.export(dir, out)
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
