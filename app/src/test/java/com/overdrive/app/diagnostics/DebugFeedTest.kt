package com.overdrive.app.diagnostics

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.StringReader

class DebugFeedTest {
    private var now = 100L
    private val clock = object : TraceClock {
        override fun nanos() = now
        override fun threadCpuNanos() = now / 2
        override fun tid() = 32
    }
    private val capture = Capture("one", Detail.EXHAUSTIVE, "app", 12, clock)

    @After fun reset() { DebugTrace.active = null }

    @Test fun tripsAndWritesShareAnAliasAndExposeLogicalFailures() {
        DebugTrace.active = capture
        val trip = Any()
        VehicleTrace.trip(trip, 0)
        DebugTrace.tripResult(DebugTrace.tripStart(true), trip, null, 0)
        DebugTrace.tripResult(DebugTrace.tripStart(false), trip, null, 0)
        VehicleTrace.trip(Any(), 5)
        val rows = generateSequence { capture.poll() }.toList()
        assertEquals(1, rows.take(3).map { it.getLong("trip") }.toSet().size)
        assertNotEquals(rows[0].getLong("trip"), rows[3].getLong("trip"))
        assertEquals("missing_key", rows[1].getString("outcome"))
        assertEquals("zero_rows", rows[2].getString("outcome"))
        assertFalse(rows[1].getBoolean("success"))
        assertFalse(rows[2].getBoolean("success"))
    }

    @Test fun brokenAliasCannotMaskATripResultOrLeakItsSpan() {
        DebugTrace.active = capture
        val trip = object { override fun hashCode(): Int = throw AssertionError("alias") }
        val parent = DebugTrace.httpStart()
        DebugTrace.tripResult(DebugTrace.tripStart(true), trip, null, 1)
        val success = capture.poll()!!
        assertFalse(success.has("trip"))
        assertTrue(success.getBoolean("success"))
        DebugTrace.tripResult(DebugTrace.tripStart(false), trip, IOException("write"), 0)
        assertEquals("failed", capture.poll()!!.getString("outcome"))
        assertSame(parent, capture.currentSpan())
        DebugTrace.httpEnd(parent, 200, null, 0)
        assertNull(capture.currentSpan())
    }

    @Test fun parkedCadenceRequiresOneGenerationAndGenuineEnergyBookends() {
        DebugTrace.active = capture
        VehicleTrace.poll(1, 1, 90000, false, 0, true)
        assertFalse(capture.poll()!!.has("idleMs"))
        now += 5_000_000_000
        VehicleTrace.poll(now, 1, 90000, false, 0, true)
        assertEquals("parked_poll", capture.poll()!!.getString("anomaly"))
        VehicleTrace.poll(now, 2, 90000, false, 0, true)
        assertFalse(capture.poll()!!.has("anomaly"))
        VehicleTrace.parking(false, false, -1.0, 5.0, 1.0)
        assertFalse(capture.poll()!!.has("directDeltaWh"))
        VehicleTrace.parking(false, true, -1.0, 5.0, 1.0)
        assertEquals("energy_disagreement", capture.poll()!!.getString("anomaly"))
        VehicleTrace.charging(2, false, false, true)
        assertEquals("charging_write_pending", capture.poll()!!.getString("anomaly"))
    }

    @Test fun poolQueueTimeAndUpgradeAreSeparateFromSocketLifetime() {
        DebugTrace.active = capture
        val ticket = WorkTrace.submit()!!
        now += 2_000_000_000
        WorkTrace.enter(ticket)
        val http = DebugTrace.httpStart()
        now += 5_000_000
        DebugTrace.httpStream(true)
        now += 60_000_000_000
        DebugTrace.httpEnd(http, -1, null, 0)
        WorkTrace.leave(ticket)
        val row = capture.poll()!!
        assertEquals(101, row.getInt("status"))
        assertTrue(row.getBoolean("success"))
        assertEquals(5_000_000, row.getLong("durationNs"))
        assertEquals(2_000_000_000L, row.getLong("queueNs"))
        assertEquals(60_000_000_000L, row.getLong("streamNs"))
        assertEquals("queue_delay", row.getString("anomaly"))
        assertFalse(row.has("cpuNs"))
    }

    @Test fun handoffLinksBothRequestsAndExpiresAtSessionBoundary() {
        DebugTrace.active = capture
        val token = WorkTrace.submit()!!
        WorkTrace.enter(token)
        DebugTrace.loopback()
        DebugTrace.loopback()
        WorkTrace.leave(token)
        WorkTrace.dashboard(token, true, true, true)
        val rows = generateSequence { capture.poll() }.toList()
        assertEquals(3, rows.size)
        assertEquals(1, rows.map { it.getLong("flow") }.distinct().size)
        assertEquals("rendered", rows.last().getString("outcome"))
        val next = Capture("other", Detail.EXHAUSTIVE, "app", 12, clock)
        DebugTrace.active = next
        WorkTrace.dashboard(token, true, true, true)
        assertNull(next.poll())
        assertNull(WorkTrace.database("unexpected method"))
        WorkTrace.end(WorkTrace.database("executeQuery"), null, true)
        assertEquals("query", next.poll()!!.getString("event"))
    }

    @Test fun onlyDefiniteWritesAndCommitsReportIncompleteWrites() {
        DebugTrace.active = capture
        for (method in listOf("executeQuery", "prepareStatement", "close", "rollback", "execute", "setAutoCommit",
                "executeUpdate", "executeLargeUpdate", "executeBatch", "executeLargeBatch", "commit")) {
            WorkTrace.end(WorkTrace.database(method), IOException("failure"), false)
            val row = capture.poll()!!
            assertFalse(row.getBoolean("success"))
            val write = method.endsWith("Update") || method.endsWith("Batch") || method == "commit"
            assertEquals(method, if (write) "write_incomplete" else "operation_incomplete", row.getString("anomaly"))
        }
        DebugTrace.tripResult(DebugTrace.tripStart(false), Any(), null, 0)
        assertEquals("write_incomplete", capture.poll()!!.getString("anomaly"))
    }

    @Test fun supervisorMetadataOnlyFollowsTheObservedPeer() {
        val first = "CameraDaemon: [2026-01-01 01:02:03.004] PID: 42, UID: 2000\n"
        val next = first.replace("PID: 42", "PID: 79")
        val start = "[date] Starting CameraDaemon...\n"
        val exit = "[date] Daemon exited with code 137 after 19s (attempt 1), retrying in 3s...\n"
        val log = first + "private\n" + exit + start + next
        val row = CameraExit.parse(log, 42, 79)!!
        assertEquals(137, row.getInt("exitStatus"))
        assertEquals(19L, row.getLong("lifetimeSec"))
        assertEquals(2, row.length())
        assertNull(CameraExit.parse(log, 17, 79))
        assertNull(CameraExit.parse(log, 42, 17))
        assertNull(CameraExit.parse(log, 42, 42))
        assertNull(CameraExit.parse(log.dropLast(1), 42, 79))
        assertNull(CameraExit.parse(log.removePrefix(first), 42, 79))
        assertNull(CameraExit.parse(log.replace(start, start + start), 42, 79))
        assertNull(CameraExit.parse(log.replace("137", "256"), 42, 79))
        assertNull(CameraExit.parse(log.replace("137", "137 private"), 42, 79))
        val clean = "[date] Daemon exited cleanly (code 0), restarting in 10s...\n"
        val success = CameraExit.parse(log.replace(exit, clean), 42, 79)!!
        assertEquals(0, success.getInt("exitStatus"))
        assertFalse(success.has("lifetimeSec"))
    }

    @Test fun noActiveProbesByDefault() {
        assertNull(DebugTrace.active)
        assertNull(DebugTrace.sampler)
        assertNull(DebugTrace.httpStart())
        assertNull(DebugTrace.tripStart(true))
        assertNull(DebugTrace.loopback())
    }

    @Test fun tripErrorsCarryNoValuesAndStayLinkedToTheirRequest() {
        DebugTrace.active = capture
        val http = DebugTrace.httpStart()
        val token = DebugTrace.tripStart(false)
        now += 120_000_000L
        DebugTrace.tripEnd(token, IOException("private-trip-data"))
        DebugTrace.httpEnd(http, 500, null, 0)
        val trip = capture.poll()!!
        assertEquals("UPDATE", trip.getString("event"))
        assertEquals("slow_operation", trip.getString("anomaly"))
        assertFalse(trip.toString().contains("private-trip-data"))
        assertEquals(capture.poll()!!.getLong("span"), trip.getLong("parent"))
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

    @Test fun httpDurationStopsAtUpgradeOrFileBodyAndKeepsRealErrors() {
        DebugTrace.active = capture
        for (status in listOf(101, 200, 206)) {
            val token = DebugTrace.httpStart()
            now += 5_000_000L
            DebugTrace.httpStream(status == 101)
            now += 60_000_000_000L
            DebugTrace.httpEnd(token, if (status == 101) -1 else status, null, 0)
            val row = capture.poll()!!
            assertEquals(status, row.getInt("status"))
            assertTrue(row.getBoolean("success"))
            assertEquals(5_000_000L, row.getLong("durationNs"))
            assertEquals(60_000_000_000L, row.getLong("streamNs"))
            assertFalse(row.has("anomaly"))
        }
        val failed = DebugTrace.httpStart()
        now += 2_000_000_000L
        DebugTrace.httpEnd(failed, 500, IOException("private"), 0)
        val row = capture.poll()!!
        assertEquals("ERROR", row.getString("severity"))
        assertEquals("slow_operation", row.getString("anomaly"))
        assertFalse(row.has("streamNs"))
    }

    @Test fun peerAbortIsNeitherASuccessNorAServerFailure() {
        DebugTrace.active = capture
        val token = DebugTrace.httpStart()
        now += 2_000_000_000L
        DebugTrace.httpDisconnected(token)
        DebugTrace.httpEnd(token, 200, null, 0)
        val row = capture.poll()!!
        assertTrue(row.getBoolean("peerDisconnected"))
        assertFalse(row.getBoolean("success"))
        assertFalse(row.has("stack"))
        assertFalse(row.has("anomaly"))
        assertEquals("INFO", row.getString("severity"))
    }

    @Test fun boundedIpcLinesRejectTruncationAndOversize() {
        assertEquals("ok", StringReader("ok\n").buffered().boundedLine(2))
        assertThrows(IllegalArgumentException::class.java) { StringReader("abc").buffered().boundedLine(2) }
        assertThrows(IOException::class.java) { StringReader("ab").buffered().boundedLine(2) }
    }
}
