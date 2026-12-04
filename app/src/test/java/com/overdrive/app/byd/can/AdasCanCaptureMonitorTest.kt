package com.overdrive.app.byd.can

import com.overdrive.app.byd.can.CaptureTestSupport.frame
import com.overdrive.app.byd.can.CaptureTestSupport.front
import com.overdrive.app.byd.can.CaptureTestSupport.rear
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.function.BooleanSupplier
import java.util.function.IntSupplier
import java.util.function.LongSupplier

/** The capture inside the monitor: the flag, the frame path, the shared table and the debug route. */
class AdasCanCaptureMonitorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val events = ArrayList<String>()
    private val logs = ArrayList<String>()
    private val markers = LinkedHashSet<CanKey>()
    private var now = 0L
    private var debugBuild = true
    // Like the bus: each attachment receives only its own keys' frames.
    private val attachments = LinkedHashMap<Int, Pair<Set<CanKey>, OtaFrameBus.Client>>()
    private var nextHandle = 0
    private val queue = ArrayDeque<Runnable>()
    private var draining = false
    private var ticks: Runnable? = null
    private val sessions = ArrayList<CaptureSession>()
    private val ego = FakeEgo()
    private val flag: File by lazy { File(tmp.root, AdasCanCaptureControl.FLAG_NAME) }
    private val dir: File by lazy { File(tmp.root, AdasCanCaptureControl.DIR_NAME) }
    private val monitor by lazy { build() }

    private val pump = object : CapturePump {
        override fun start(session: CaptureSession) {
            sessions += session
        }

        override fun stop(session: CaptureSession) {
            session.stopping = true
            session.finish()
        }

        override fun busy() = false
    }

    private fun build() = AdasCanMonitor(
        reports = { _, keys, client ->
            val handle = nextHandle++
            attachments[handle] = keys.toSet() to client
            events += "attach ${keys.size}"
            AutoCloseable {
                attachments.remove(handle)
                events += "detach ${keys.size}"
            }
        },
        tableFor = { _ -> CanReceiveTable(::write, Markers(), logs::add) },
        enabled = BooleanSupplier { true },
        accLamp = IntSupplier { 1 },
        clock = LongSupplier { now },
        worker = object : AdasCanMonitor.Worker {
            override fun post(task: Runnable) {
                queue.add(task)
                if (draining) return
                draining = true
                try {
                    while (queue.isNotEmpty()) queue.removeFirst().run()
                } finally {
                    draining = false
                }
            }

            override fun startTicks(periodMs: Long, task: Runnable) {
                ticks = task
            }

            override fun stopTicks() {
                ticks = null
            }
        },
        log = logs::add,
        captureFor = { host ->
            AdasCanCaptureControl(flag, dir, debugBuild, ego, LongSupplier { now * 1_000_000L }, LongSupplier { 1_764_590_000_000L },
                pump, logs::add, host)
        },
    )

    @Test
    fun withoutAFlagNothingRunsAndNoFileOrThreadAppears() {
        monitor.open(null)
        monitor.setAccOn(true)
        for (t in 1L..40L) {
            now = t * 250L
            deliver(frame(0x418, 0, ByteArray(8)))
            tickAt(now)
        }
        assertTrue(sessions.isEmpty())
        assertEquals(0, ego.reads)
        assertFalse(dir.exists())
        assertEquals(listOf("attach 21", "+418/0"), events)
        val status = monitor.captureControl!!.status()
        assertEquals(listOf(false, false, true), listOf(status.getBoolean("requested"), status.getBoolean("active"), status.getBoolean("reportsOn")))
    }

    @Test
    fun aFlagRecordsTheTargetsItDemandsAndItsRemovalStopsAndSummarises() {
        monitor.open(null)
        monitor.setAccOn(true)
        flag.writeText("")
        tickAt(1_000)
        assertEquals(1, sessions.size)
        val targets = AdasCanGroup.TARGETS.keys.map { "+$it" }
        assertTrue(events.toString(), events.containsAll(targets))
        assertTrue(logs.toString(), logs.any {
            it.startsWith("Capture on: ids 291,295,36f,374,418, 20 min, cap 20 MB, 1200 s left; writing ${dir.path}/cap-000001-*.odcan")
        })
        now = 1_100
        deliver(frame(0x295, 2, front(2, 120, 300, 1)))
        deliver(frame(0x291, 1, rear(1, 0, 0, 0)))
        // Routed and decoded for another reader, but not asked for.
        deliver(frame(0x316, 0, ByteArray(8)))
        sessions[0].pump()
        assertTrue(monitor.captureControl!!.status().getBoolean("active"))

        flag.delete()
        val stopAt = events.size
        tickAt(3_000)
        assertTrue(logs.toString(), logs.contains("Capture off: the flag was removed, after 2s"))
        assertTrue(events.drop(stopAt).containsAll(AdasCanGroup.TARGETS.keys.map { "-$it" }))
        assertEquals(setOf(CanKey(0x418, 0)), markers)
        assertEquals(listOf("295/2", "291/1"), CaptureTestSupport.read(dir).map { it.key })
        assertTrue(logs.toString(), logs.any { it.startsWith("Capture summary: session 1 ran 2s; 2 frames") })
        assertTrue(logs.contains("Capture 291/1: 1 frames, 0.0 Hz; type 0:1; objects 0; byte sd 0.0 0.0 0.0 0.0 0.0 0.0 0.0 0.0; " +
            "changed bits 00 00 00 00 00 00 00 00"))
        val status = monitor.captureControl!!.status()
        assertFalse(status.getBoolean("active"))
        assertEquals(2L, status.getJSONObject("last").getLong("frames"))
        assertEquals("cap-000001-000.odcan", status.getJSONArray("files").getJSONObject(0).getString("name"))
    }

    @Test
    fun extraSlotsAreProbedThenAddedAndRemovedSymmetricallyAroundAnotherAppsEntry() {
        monitor.open(null)
        monitor.setAccOn(true)
        flag.writeText("extra=1")
        tickAt(1_000)
        // The extra routes come before any extra entry.
        assertEquals("attach 7", events.last())
        assertTrue(events.none { it.startsWith("+295/5") })
        // Another app already holds 295/6: its frames arrive before this capture adds anything.
        now = 1_500
        deliver(frame(0x295, 6, front(6, 120, 300, 1)))
        tickAt(3_999)
        assertTrue(events.none { it.startsWith("+295/5") })
        val addAt = events.size
        tickAt(4_000)
        val ours = CaptureRequest.EXTRA_KEYS - CanKey(0x295, 6)
        assertEquals(ours.map { "+$it" }, events.drop(addAt))
        assertTrue(logs.contains("Capture extra slots: adding 295/5,295/7,295/8,291/4,291/5,291/6; already in the table, left alone: 295/6"))
        assertTrue(markers.containsAll(ours))
        now = 4_100
        deliver(frame(0x295, 5, front(5, 120, 300, 1)))
        deliver(frame(0x291, 4, rear(4, 0, 0, 0)))
        sessions[0].pump()

        flag.delete()
        val stopAt = events.size
        tickAt(6_000)
        val tail = events.drop(stopAt)
        // What it added goes, before its routes; the other app's entry was never touched.
        assertEquals(ours.map { "-$it" }, tail.take(ours.size))
        assertEquals("detach 7", tail[ours.size])
        assertTrue(events.none { it.endsWith("295/6") })
        assertEquals(setOf(CanKey(0x418, 0)), markers)
        val extras = CaptureTestSupport.read(dir).filter { it.flags and CaptureFormat.EXTRA != 0 }
        assertEquals(listOf("295/6" to 0, "295/5" to CaptureFormat.OWNED, "291/4" to CaptureFormat.OWNED),
            extras.map { it.key to (it.flags and CaptureFormat.OWNED) })
        assertTrue(attachments.values.none { it.first.size == 7 })
    }

    @Test
    fun theReportsGoingOffRemoveTheExtraEntriesWithTheRestAndCloseTheRoutes() {
        monitor.open(null)
        monitor.setAccOn(true)
        flag.writeText("extra=1")
        tickAt(1_000)
        tickAt(4_000)
        assertTrue(markers.containsAll(CaptureRequest.EXTRA_KEYS))
        now = 5_000
        monitor.setAccOn(false)
        assertTrue(markers.isEmpty())
        assertTrue(attachments.isEmpty())
        assertTrue(logs.contains("Capture paused with the reports after 4s; it resumes with the ignition"))
        // The entries went before both listeners.
        val firstDetach = events.indexOfFirst { it.startsWith("detach") }
        assertTrue(events.take(firstDetach).containsAll(CaptureRequest.EXTRA_KEYS.map { "-$it" }))
        assertEquals(listOf("detach 7", "detach 21"), events.filter { it.startsWith("detach") })
    }

    @Test
    fun releaseBuildsNeverRegisterTheExtraSlots() {
        debugBuild = false
        monitor.open(null)
        monitor.setAccOn(true)
        flag.writeText("extra=1")
        tickAt(1_000)
        tickAt(5_000)
        assertEquals(1, sessions.size)
        assertTrue(events.none { it == "attach 7" || it.startsWith("+295/5") || it.startsWith("+291/4") })
        assertTrue(logs.contains("Capture extra slots need a debug build; recording without them"))
    }

    @Test
    fun theBudgetSurvivesTheIgnitionAndADaemonRestartAndThenTheFlagGoes() {
        monitor.open(null)
        monitor.setAccOn(true)
        flag.writeText("minutes=1")
        tickAt(1_000)
        now = 2_000
        deliver(frame(0x418, 0, ByteArray(8)))
        sessions[0].pump()
        now = 31_000
        monitor.setAccOn(false)
        assertEquals("minutes=1\nmb=20\nids=291,295,36f,374,418\nspent=30000\n", flag.readText())

        // A new daemon: a fresh monitor resumes with what is left, in a new session.
        val restarted = build()
        restarted.open(null)
        now = 40_000
        restarted.setAccOn(true)
        tickAt(41_000)
        assertEquals(2, sessions.size)
        assertEquals(2, sessions[1].number)
        assertTrue(logs.toString(), logs.any { it.startsWith("Capture on: ids 291,295,36f,374,418, 1 min, cap 20 MB, 30 s left;") })
        tickAt(70_999)
        assertTrue(flag.exists())
        tickAt(71_000)
        assertFalse(flag.exists())
        assertTrue(logs.contains("Capture off: its 1 min are recorded, after 30s"))
        tickAt(73_000)
        assertEquals(2, sessions.size)
    }

    @Test
    fun theTimeSpentIsSavedWhileRecordingAndARewrittenFlagStartsAfresh() {
        monitor.open(null)
        monitor.setAccOn(true)
        flag.writeText("minutes=10")
        tickAt(1_000)
        tickAt(31_000)
        assertEquals("minutes=10\nmb=20\nids=291,295,36f,374,418\nspent=30000\n", flag.readText())
        tickAt(33_000)
        assertEquals(1, sessions.size)
        // The same request written again without its spent time starts over, as the debug route's start does.
        flag.writeText("minutes=10")
        tickAt(35_000)
        assertEquals(2, sessions.size)
        assertTrue(logs.contains("Capture off: the request changed, after 34s"))
        assertTrue(logs.toString(), logs.any { it.startsWith("Capture on: ids 291,295,36f,374,418, 10 min, cap 20 MB, 600 s left;") })
        // A different request replaces it too, and the flag stays as written.
        flag.writeText("minutes=5 ids=291")
        tickAt(37_000)
        assertEquals(3, sessions.size)
        assertTrue(logs.contains("Capture off: the request changed, after 2s"))
        assertTrue(logs.toString(), logs.any { it.startsWith("Capture on: ids 291, 5 min, cap 20 MB, 300 s left;") })
        assertEquals("minutes=5 ids=291", flag.readText())
    }

    @Test
    fun aCaptureWaitsInPPausesOnlyAfterALongPAndResumesItsBudgetOutOfP() {
        ego.gear = 1
        monitor.open(null)
        monitor.setAccOn(true)
        flag.writeText("minutes=10")
        for (t in listOf(1_000L, 3_000L, 5_000L)) tickAt(t)
        assertTrue(sessions.isEmpty())
        assertEquals(1, logs.count { it == "Capture armed: ids 291,295,36f,374,418, 10 min, cap 20 MB, 600 s left; waiting for the gear to leave P" })
        var status = monitor.captureControl!!.status()
        assertTrue(status.getBoolean("waitingForDrive"))
        assertEquals("armed; starts when the gear leaves P", status.getString("note"))
        assertEquals("drive", status.getJSONObject("request").getString("start"))

        // An unknown gear does not start it either.
        ego.gear = -1
        tickAt(7_000)
        assertTrue(sessions.isEmpty())

        ego.gear = 4
        tickAt(9_000)
        assertEquals(1, sessions.size)
        assertTrue(logs.toString(), logs.any { it.startsWith("Capture on: ids 291,295,36f,374,418, 10 min, cap 20 MB, 600 s left;") })
        assertFalse(monitor.captureControl!!.status().getBoolean("waitingForDrive"))
        now = 9_500
        deliver(frame(0x418, 0, ByteArray(8)))
        sessions[0].pump()

        // A short P, or an unknown gear, keeps it recording.
        ego.gear = 1
        for (t in 11_000L..21_000L step 2_000L) tickAt(t)
        ego.gear = -1
        for (t in 23_000L..41_000L step 2_000L) tickAt(t)
        ego.gear = 4
        tickAt(43_000)
        assertTrue(monitor.captureControl!!.status().getBoolean("active"))

        // 15 s since the gear was last seen out of P pauses it with its time saved; the flag stays.
        ego.gear = 1
        for (t in 45_000L..57_000L step 2_000L) tickAt(t)
        assertTrue(monitor.captureControl!!.status().getBoolean("active"))
        tickAt(59_000)
        assertTrue(logs.toString(), logs.contains("Capture off: the gear is in P; it resumes when the gear leaves P, after 50s"))
        assertEquals("minutes=10\nmb=20\nids=291,295,36f,374,418\nspent=50000\n", flag.readText())
        status = monitor.captureControl!!.status()
        assertFalse(status.getBoolean("active"))
        tickAt(61_000)
        assertTrue(monitor.captureControl!!.status().getBoolean("waitingForDrive"))
        assertTrue(logs.contains("Capture armed: ids 291,295,36f,374,418, 10 min, cap 20 MB, 550 s left; waiting for the gear to leave P"))

        // Out of P again: a new session with what is left.
        ego.gear = 2
        tickAt(63_000)
        assertEquals(2, sessions.size)
        assertEquals(2, sessions[1].number)
        assertTrue(logs.toString(), logs.any { it.startsWith("Capture on: ids 291,295,36f,374,418, 10 min, cap 20 MB, 550 s left;") })
    }

    @Test
    fun startNowRecordsInPAndARemovedFlagDisarmsAWaitingCapture() {
        ego.gear = 1
        monitor.open(null)
        monitor.setAccOn(true)
        flag.writeText("minutes=10 start=now")
        tickAt(1_000)
        assertEquals(1, sessions.size)
        assertTrue(logs.toString(), logs.any { it.startsWith("Capture on: ids 291,295,36f,374,418, 10 min, cap 20 MB, from ignition, 600 s left;") })
        for (t in 3_000L..41_000L step 2_000L) tickAt(t)
        assertTrue(monitor.captureControl!!.status().getBoolean("active"))

        flag.writeText("minutes=10")
        tickAt(43_000)
        assertTrue(logs.contains("Capture off: the request changed, after 42s"))
        assertTrue(monitor.captureControl!!.status().getBoolean("waitingForDrive"))
        flag.delete()
        tickAt(45_000)
        assertTrue(logs.contains("Capture disarmed: the flag was removed before the gear left P"))
        assertFalse(monitor.captureControl!!.status().getBoolean("waitingForDrive"))
        ego.gear = 4
        tickAt(47_000)
        assertEquals(1, sessions.size)

        val r = AdasCanCaptureApi.respond("POST", """{"action":"start","start":"now"}""", monitor)
        assertEquals(r.json, 200, r.status)
        assertEquals("minutes=20\nmb=20\nids=291,295,36f,374,418\nstart=now\n", flag.readText())
        assertEquals(400, AdasCanCaptureApi.respond("POST", """{"action":"start","start":"later"}""", monitor).status)
    }

    @Test
    fun entriesACrashedCaptureLeftGoAtTheNextStartEvenWithTheIgnitionOff() {
        markers += CanKey(0x295, 5)
        markers += CanKey(0x291, 4)
        monitor.open(null)
        assertEquals(listOf("-295/5", "-291/4"), events)
        assertTrue(markers.isEmpty())
        monitor.setAccOn(true)
        assertEquals(listOf("-295/5", "-291/4", "attach 21", "+418/0"), events)
        assertEquals(setOf(CanKey(0x418, 0)), markers)
    }

    @Test
    fun theDebugRouteStartsStopsAndRefusesBadRequests() {
        monitor.open(null)
        var r = AdasCanCaptureApi.respond("GET", null, monitor)
        assertEquals(200, r.status)
        assertFalse(JSONObject(r.json).getBoolean("requested"))
        assertEquals(flag.path, JSONObject(r.json).getString("flag"))

        r = AdasCanCaptureApi.respond("POST", """{"action":"start","minutes":5,"mb":10,"ids":"295, 291/5","extraSlots":true}""", monitor)
        assertEquals(r.json, 200, r.status)
        val written = "minutes=5\nmb=10\nids=295,291/5\nextra=1\n"
        assertEquals(written, flag.readText())
        val status = JSONObject(r.json)
        assertTrue(status.getBoolean("requested"))
        assertEquals("295,291/5", status.getJSONObject("request").getString("ids"))
        assertTrue(status.getString("note").startsWith("starts once the ADAS reports are on"))

        for ((body, error) in listOf(
            """{"action":"start","minutes":0}""" to "minutes must be 1..120",
            """{"action":"start","minutes":2.5}""" to "minutes must be a whole number",
            """{"action":"start","minutes":"5"}""" to "minutes must be a whole number",
            """{"action":"start","mb":500}""" to "mb must be 1..100",
            """{"action":"start","ids":"zz"}""" to "ids must be hex IDs or id/mux keys, comma separated, or all",
            """{"action":"start","ids":5}""" to "ids must be a string",
            """{"action":"start","extraSlots":"yes"}""" to "extraSlots must be true or false",
            """{"action":"jump"}""" to "action must be start or stop",
            """{}""" to "action must be start or stop",
            """not json""" to "the body must be a JSON object",
        )) {
            r = AdasCanCaptureApi.respond("POST", body, monitor)
            assertEquals(body, 400, r.status)
            assertEquals(body, error, JSONObject(r.json).getString("error"))
        }
        // A refused request leaves the flag as it was.
        assertEquals(written, flag.readText())

        r = AdasCanCaptureApi.respond("POST", """{"action":"stop"}""", monitor)
        assertEquals(200, r.status)
        assertFalse(flag.exists())
        assertEquals(405, AdasCanCaptureApi.respond("PUT", "{}", monitor).status)
        assertEquals(409, AdasCanCaptureApi.respond("GET", null, null).status)

        debugBuild = false
        r = AdasCanCaptureApi.respond("POST", """{"action":"start","extraSlots":true}""", build())
        assertEquals(400, r.status)
        assertEquals("extra slots need a debug build", JSONObject(r.json).getString("error"))
        assertFalse(flag.exists())
    }

    @Test
    fun aCaptureMonitorWithoutAControlIgnoresTheRoute() {
        val plain = AdasCanMonitor(
            reports = { _, _, _ -> AutoCloseable {} }, tableFor = { _ -> CanReceiveTable({ true }, Markers(), logs::add) },
            enabled = BooleanSupplier { true }, accLamp = IntSupplier { 1 }, clock = LongSupplier { now },
            worker = object : AdasCanMonitor.Worker {
                override fun post(task: Runnable) = task.run()
                override fun startTicks(periodMs: Long, task: Runnable) {}
                override fun stopTicks() {}
            },
            log = logs::add,
        )
        assertNull(plain.captureControl)
        assertEquals(409, AdasCanCaptureApi.respond("GET", null, plain).status)
    }

    private fun deliver(report: ByteArray) {
        val key = CanKey(CanKey.idOf(report), report[4].toInt() and 0xff)
        for ((keys, client) in attachments.values.toList()) if (key in keys) client.onFrame(report)
    }

    private fun tickAt(t: Long) {
        now = t
        ticks?.run()
    }

    private fun write(record: ByteArray): Boolean {
        val id = ((record[0].toInt() and 0xff) shl 24) or ((record[1].toInt() and 0xff) shl 16) or
            ((record[2].toInt() and 0xff) shl 8) or (record[3].toInt() and 0xff)
        events += (if (record[7].toInt() == CanReceiveTable.ADD) "+" else "-") + CanKey(id, record[4].toInt() and 0xff)
        return true
    }

    private inner class Markers : CanReceiveTable.Markers {
        override fun list() = markers.toSet()
        override fun exists(key: CanKey) = key in markers
        override fun create(key: CanKey) = markers.add(key)
        override fun delete(key: CanKey): Boolean {
            markers.remove(key)
            return true
        }
    }
}
