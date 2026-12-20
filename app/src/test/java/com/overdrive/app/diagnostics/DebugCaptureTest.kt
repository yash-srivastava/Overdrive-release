package com.overdrive.app.diagnostics

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.sql.DriverManager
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

    @After fun reset() { DebugTrace.active = null }

    @Test fun offByDefaultAndFiltering() {
        assertNull(DebugTrace.active)
        DebugTrace.log(null, 5, site)
        assertNull(DebugTrace.begin(site, "database", "query"))
        val low = Capture("low", Detail.STANDARD, "app", 1, clock)
        DebugTrace.active = low
        for (i in 0..5) DebugTrace.log(null, i, site)
        assertEquals(listOf("INFO", "WARN", "ERROR", "FATAL"),
            generateSequence { low.poll() }.map { it.getString("severity") }.toList())
    }

    @Test fun nestedSpansShareATraceAndClearTheThread() {
        DebugTrace.active = capture
        val http = DebugTrace.httpStart()
        val query = DebugTrace.begin(site, "database", "query")
        now += 105_000_000
        DebugTrace.finish(query)
        DebugTrace.httpEnd(http, 204, null, 0)
        DebugTrace.log(null, 1, site)
        val child = capture.poll()!!
        val parent = capture.poll()!!
        assertEquals(parent.getString("trace"), child.getString("trace"))
        assertEquals(parent.getLong("span"), child.getLong("parent"))
        assertEquals("slow_operation", child.getString("anomaly"))
        assertEquals(52_500_000L, child.getLong("cpuNs"))
        assertEquals(204, parent.getInt("status"))
        assertFalse(capture.poll()!!.has("trace"))
    }

    @Test fun crossProcessLinkUsesOnlyTheSessionCounterAndRouteClass() {
        DebugTrace.active = capture
        val header = DebugTrace.loopback()!!
        val opening = capture.poll()!!
        val remote = Capture("one", Detail.DETAILED, "camera", 42, clock)
        DebugTrace.active = remote
        val http = DebugTrace.httpStart()
        DebugTrace.httpLink(http, "X-OD-Trace: $header")
        DebugTrace.httpRoute(http, "GET", "/api/vehicle/secret?token=private")
        DebugTrace.httpEnd(http, 200, null, 0)
        val response = remote.poll()!!
        assertEquals(opening.getLong("link"), response.getLong("link"))
        assertEquals("GET vehicle", response.getString("route"))
        assertFalse(response.toString().contains("private"))
        val other = DebugTrace.httpStart()
        DebugTrace.httpLink(other, "X-OD-Trace: other.42")
        DebugTrace.httpEnd(other, 200, null, 0)
        assertFalse(remote.poll()!!.has("link"))
    }

    @Test fun databaseResultsErrorsAndSecrets() {
        val secret = "sample_private_value"
        DebugTrace.active = capture
        DriverManager.getConnection("jdbc:h2:mem:trace").use { db ->
            prepareStatement(db, "SELECT '$secret'", site).use { stmt ->
                executeQuery(stmt, site).use { rs -> assertTrue(rs.next()); assertEquals(secret, rs.getString(1)) }
            }
            db.createStatement().use { stmt ->
                assertThrows(java.sql.SQLException::class.java) { execute(stmt, "INVALID $secret", site) }
            }
        }
        val nested = IOException(secret, IllegalArgumentException(secret))
        nested.addSuppressed(IllegalStateException(secret))
        DebugTrace.fatal(nested)
        val rows = generateSequence { capture.poll() }.toList()
        assertTrue(rows.any { it.optString("event") == "prepare.SELECT" })
        assertTrue(rows.any { it.optString("severity") == "ERROR" })
        assertFalse(rows.toString().contains(secret))
        val stack = rows.last().getString("stack")
        for (s in listOf("IOException", "IllegalArgumentException", "IllegalStateException", "DebugCaptureTest.kt"))
            assertTrue(s, stack.contains(s))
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

    @Test fun procSamplesHandleMissingFilesAndDoNotLeakTaskNames() {
        val dir = folder.newFolder()
        val reader = ProcessStats(dir)
        reader.read(JSONObject(), true)
        val task = File(dir, "self/task/77/stat")
        task.parentFile!!.mkdirs()
        task.writeText("77 (sensitive ) name) R " + List(44) { "2" }.joinToString(" "))
        val cpu = File(dir, "stat")
        cpu.writeText("cpu0 50 0 0 50\n")
        reader.read(JSONObject(), true)
        cpu.writeText("cpu0 80 0 0 60\n")
        val row = JSONObject()
        reader.read(row, true)
        assertEquals(75, row.getJSONObject("cpuBusyPct").getInt("cpu0"))
        assertEquals(4, row.getJSONArray("tasks").getJSONObject(0).getInt("cpuTicks"))
        assertFalse(row.toString().contains("sensitive"))
    }

    @Test fun growthRequiresEvidenceAndGc() {
        val trend = Trends()
        repeat(7) { assertNull(trend.observe(it * 3000000L, 0, 20, 3)) }
        assertNull(trend.observe(22000000, 0, 20, 3))
        assertEquals("heap_growth_after_gc", trend.observe(23000000, 1, 20, 3))
        val files = Trends()
        repeat(7) { files.observe(0, 0, it + 1L, 3) }
        assertEquals("descriptor_growth", files.observe(0, 0, 30, 3))
    }

    @Test fun boundedIpcLinesRejectTruncationAndOversize() {
        assertEquals("ok", StringReader("ok\n").buffered().boundedLine(2))
        assertThrows(IllegalArgumentException::class.java) { StringReader("abc").buffered().boundedLine(2) }
        assertThrows(IOException::class.java) { StringReader("ab").buffered().boundedLine(2) }
    }
}
