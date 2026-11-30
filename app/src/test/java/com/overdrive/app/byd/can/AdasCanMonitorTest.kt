package com.overdrive.app.byd.can

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.function.BooleanSupplier
import java.util.function.LongSupplier

class AdasCanMonitorTest {
    private val events = ArrayList<String>()
    private val logs = ArrayList<String>()
    private val markers = LinkedHashSet<CanKey>()
    private var now = 0L
    private var switchOn = true
    private var attachFails = false
    private var detachFails = false
    private var posts = 0
    private var client: OtaFrameBus.Client? = null
    // Like the bus: an attachment is forgotten on close, even when the SDK listener cannot be removed.
    private val attachments = LinkedHashMap<Int, OtaFrameBus.Client>()
    private var nextHandle = 0
    private var duringAttach: (() -> Unit)? = null
    private val queue = ArrayDeque<Runnable>()
    private var draining = false

    private val monitor = AdasCanMonitor(
        reports = { _, keys, attached ->
            duringAttach?.invoke()
            if (attachFails) throw IOException("dynamic report listener unavailable")
            events += "attach ${keys.size}"
            client = attached
            val handle = nextHandle++
            attachments[handle] = attached
            AutoCloseable {
                attachments.remove(handle)
                if (detachFails) throw IOException("report listener retained")
                events += "detach"
            }
        },
        tableFor = { _ -> CanReceiveTable(::write, Markers(), logs::add) },
        enabled = BooleanSupplier { switchOn },
        clock = LongSupplier { now },
        worker = object : AdasCanMonitor.Worker {
            // One thread: a task posted while another runs waits for it.
            override fun post(task: Runnable) {
                posts++
                queue.add(task)
                if (draining) return
                draining = true
                try {
                    while (queue.isNotEmpty()) queue.removeFirst().run()
                } finally {
                    draining = false
                }
            }
        },
        log = logs::add,
    )

    @Test
    fun withoutTheIgnitionNothingTouchesTheSdk() {
        monitor.open(null)
        monitor.setAccOn(false)
        assertEquals(0, posts)
        monitor.demand("cluster", setOf(AdasCanGroup.SIGN))
        assertTrue(events.isEmpty())
        assertSame(AdasCanSnapshot.EMPTY, monitor.snapshot())
        assertNull(monitor.blindSpotLevels())
    }

    @Test
    fun theIgnitionAttachesTheListenerBeforeTheBlindSpotEntryAndRemovesInReverse() {
        monitor.open(null)
        monitor.setAccOn(true)
        assertEquals(listOf("attach 21", "+418/0"), events)
        assertEquals(setOf(CanKey(0x418, 0)), markers)
        assertTrue(logs.contains("Reports on for BSD"))

        monitor.setAccOn(true)
        assertEquals(2, events.size)
        monitor.setAccOn(false)
        assertEquals(listOf("attach 21", "+418/0", "-418/0", "detach"), events)
        assertTrue(markers.isEmpty())
        assertTrue(logs.contains("Reports off"))
        val quiet = posts
        monitor.setAccOn(false)
        assertEquals(quiet, posts)
    }

    @Test
    fun theKillSwitchKeepsEveryEntryListenerAndTaskAway() {
        switchOn = false
        monitor.open(null)
        monitor.setAccOn(true)
        assertEquals(0, posts)
        assertTrue(events.isEmpty())
        assertSame(AdasCanSnapshot.EMPTY, monitor.snapshot())

        switchOn = true
        monitor.setAccOn(true)
        deliver(frame(0x418, 0, 1, 0b0001))
        assertNotNull(monitor.blindSpotLevels())
        switchOn = false
        monitor.setAccOn(true)
        assertEquals(listOf("attach 21", "+418/0", "-418/0", "detach"), events)
        assertSame(AdasCanSnapshot.EMPTY, monitor.snapshot())
        assertNull(monitor.blindSpotLevels())

        switchOn = true
        monitor.setAccOn(true)
        assertEquals(listOf("attach 21", "+418/0"), events.drop(4))
        assertNull(monitor.blindSpotLevels())
    }

    @Test
    fun entriesLeftByAPreviousRunAreRemovedEvenWithTheReportsOff() {
        markers += CanKey(0x2b4, 0)
        switchOn = false
        monitor.open(null)
        assertEquals(listOf("-2b4/0"), events)
        assertTrue(markers.isEmpty())
        val reclaimed = posts
        monitor.setAccOn(true)
        assertEquals(reclaimed, posts)
    }

    @Test
    fun demandsAddGroupsReleaseRemovesThemAndTheySurviveTheIgnition() {
        monitor.demand("cluster", setOf(AdasCanGroup.SIGN))
        monitor.open(null)
        monitor.setAccOn(true)
        assertEquals(listOf("attach 21", "+237/0", "+2b4/0", "+418/0"), events)

        monitor.demand("cluster", setOf(AdasCanGroup.SIGN))
        monitor.demand("scene", setOf(AdasCanGroup.ACC, AdasCanGroup.SIGN))
        assertEquals("+32d/0", events.last())
        monitor.release("cluster")
        assertEquals(5, events.size)
        monitor.release("scene")
        assertEquals(listOf("-237/0", "-2b4/0", "-32d/0"), events.drop(5))
        assertEquals(setOf(CanKey(0x418, 0)), markers)
        monitor.release("nobody")
        assertEquals(8, events.size)
    }

    @Test
    fun framesFeedTheSnapshotOnlyWhileTheReportsAreOn() {
        monitor.open(null)
        monitor.setAccOn(true)
        now = 100
        deliver(frame(0x418, 0, 1, 0b0110))
        deliver(frame(0x2b4, 0, 3, 0, 0, 19))
        now = 200
        assertEquals(BlindSpotLevels(2, 1), monitor.blindSpotLevels())
        val snapshot = monitor.snapshot()
        assertEquals(Fresh(BlindSpotLevels(2, 1), 100, 100, AdasCanSource.BLIND_SPOT), snapshot.bsd)
        assertNull(snapshot.sign)

        monitor.noteBlindSpotAggregate(true, 1)
        monitor.setAccOn(false)
        assertNull(monitor.blindSpotLevels())
        assertSame(AdasCanSnapshot.EMPTY, monitor.snapshot())
        monitor.noteBlindSpotAggregate(true, 1)
    }

    @Test
    fun framesOfEntriesItDoesNotOwnAreNeverDecoded() {
        monitor.open(null)
        monitor.setAccOn(true)
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 19))
        assertNull(monitor.snapshot().sign)
        monitor.demand("cluster", setOf(AdasCanGroup.SIGN))
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 19))
        assertEquals(90, monitor.snapshot().sign!!.value)
    }

    @Test
    fun aBlindSpotSideAgainstAnIdleStateIsDistrustedThroughTheMonitor() {
        monitor.open(null)
        monitor.setAccOn(true)
        for (t in 0L..3_500L step 250) {
            now = t
            deliver(frame(0x418, 0, 1, 0b0001))
            monitor.noteBlindSpotAggregate(true, 1)
        }
        assertNull(monitor.blindSpotLevels())
        assertEquals(setOf(AdasCanGroup.BSD), monitor.snapshot().demoted)
        monitor.endIgnitionCycle()
        deliver(frame(0x418, 0, 1, 0b0001))
        assertNotNull(monitor.blindSpotLevels())
    }

    @Test
    fun aFailedCloseStillDetachesAndTheNextStartAttachesAgain() {
        monitor.open(null)
        monitor.setAccOn(true)
        detachFails = true
        monitor.setAccOn(false)
        assertTrue(attachments.isEmpty())
        monitor.setAccOn(true)
        assertEquals(listOf("attach 21", "+418/0", "-418/0", "attach 21", "+418/0"), events)
        deliver(frame(0x418, 0, 1, 0b0001))
        assertEquals(BlindSpotLevels(1, 0), monitor.blindSpotLevels())
        detachFails = false
        monitor.setAccOn(false)
        assertEquals("detach", events.last())
        assertTrue(attachments.isEmpty())
    }

    @Test
    fun anIgnitionOffWhileStartingIsNeverLost() {
        monitor.open(null)
        duringAttach = {
            duringAttach = null
            monitor.setAccOn(false)
        }
        monitor.setAccOn(true)
        assertSame(AdasCanSnapshot.EMPTY, monitor.snapshot())
        assertTrue(markers.isEmpty())
        assertTrue(attachments.isEmpty())
        assertEquals(listOf("attach 21", "+418/0", "-418/0", "detach"), events)
    }

    @Test
    fun aDemandOrReleaseWhileStartingIsApplied() {
        monitor.open(null)
        duringAttach = {
            duringAttach = null
            monitor.demand("cluster", setOf(AdasCanGroup.ACC))
        }
        monitor.setAccOn(true)
        assertEquals(setOf(CanKey(0x418, 0), CanKey(0x32d, 0)), markers)
        monitor.setAccOn(false)
        duringAttach = {
            duringAttach = null
            monitor.release("cluster")
        }
        monitor.setAccOn(true)
        assertEquals(setOf(CanKey(0x418, 0)), markers)
    }

    @Test
    fun aListenerErrorAttachesAFreshListenerAndKeepsTheEntries() {
        monitor.open(null)
        monitor.setAccOn(true)
        client!!.onError()
        assertEquals(listOf("attach 21", "+418/0", "detach", "attach 21"), events)
        assertEquals(setOf(CanKey(0x418, 0)), markers)
    }

    @Test
    fun anUnavailableListenerAddsNothingAndRetriesEveryTenSeconds() {
        attachFails = true
        monitor.open(null)
        monitor.setAccOn(true)
        now = 5_000
        monitor.setAccOn(true)
        attachFails = false
        now = 9_999
        monitor.setAccOn(true)
        assertTrue(events.isEmpty())
        assertEquals(1, logs.count { it.startsWith("Report listener unavailable") })

        now = 10_000
        monitor.setAccOn(true)
        assertEquals(listOf("attach 21", "+418/0"), events)
        assertEquals(1, logs.count { it == "Report listener attached" })
    }

    @Test
    fun aRetainedListenerKeepsCleanupPendingUntilItIsRemoved() {
        monitor.open(null)
        monitor.setAccOn(true)
        detachFails = true
        monitor.setAccOn(false)
        monitor.setAccOn(false)
        assertEquals(listOf("attach 21", "+418/0", "-418/0"), events)
        detachFails = false
        monitor.setAccOn(false)
        assertEquals("detach", events.last())
        val settled = posts
        monitor.setAccOn(false)
        assertEquals(settled, posts)
    }

    @Test
    fun closeRemovesEverythingAndOpenStartsAgain() {
        monitor.open(null)
        monitor.setAccOn(true)
        monitor.close()
        assertEquals(listOf("attach 21", "+418/0", "-418/0", "detach"), events)
        monitor.setAccOn(true)
        assertEquals(4, events.size)
        monitor.open(null)
        monitor.setAccOn(true)
        assertEquals(listOf("attach 21", "+418/0"), events.drop(4))
    }

    @Test
    fun theSwitchReadsTheConfigAndThePropertyEveryFiveSeconds() {
        var config: JSONObject? = null
        var property: String? = null
        var clock = 0L
        val switch = AdasCanSwitch({ config ?: throw IOException("unreadable") }, { property }, { clock })
        assertTrue(switch.asBoolean)
        config = JSONObject("""{"adas":{"canReports":false}}""")
        assertTrue(switch.asBoolean)
        clock = 5_000
        assertFalse(switch.asBoolean)
        config = null
        clock = 10_000
        assertFalse(switch.asBoolean)

        for ((json, value, expected) in listOf(
            Triple("""{}""", "", true), Triple("""{"adas":{}}""", null, true), Triple("""{"adas":{"canReports":true}}""", "1", true),
            Triple("""{"adas":{"canReports":true}}""", "0", false), Triple("""{"adas":{"canReports":true}}""", " 0\n", false),
            Triple("""{"adas":{"canReports":"false"}}""", "", false),
        )) {
            config = JSONObject(json)
            property = value
            clock += 5_000
            assertEquals("$json / $value", expected, switch.asBoolean)
        }
        val broken = AdasCanSwitch({ JSONObject() }, { throw IllegalStateException("no properties") }, { 0L })
        assertTrue(broken.asBoolean)
    }

    private fun deliver(frame: ByteArray) {
        for (attached in attachments.values.distinct()) attached.onFrame(frame)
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

    private fun frame(id: Int, mux: Int, vararg payload: Int): ByteArray {
        val out = ByteArray(CanKey.HEADER_BYTES + 8)
        out[2] = (id ushr 8).toByte()
        out[3] = id.toByte()
        out[4] = mux.toByte()
        payload.forEachIndexed { i, b -> out[CanKey.HEADER_BYTES + i] = b.toByte() }
        return out
    }
}
