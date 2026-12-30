package com.overdrive.app.byd.can

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.function.BooleanSupplier
import java.util.function.IntSupplier
import java.util.function.LongSupplier

class AdasCanMonitorTest {
    @get:Rule val temp = TemporaryFolder()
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
    private var ticks: Runnable? = null
    private var lamp = 1
    private var lampReads = 0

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
        accLamp = IntSupplier {
            lampReads++
            if (lamp == Int.MAX_VALUE) throw IllegalStateException("instrument device gone")
            lamp
        },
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

            override fun startTicks(periodMs: Long, task: Runnable) {
                assertEquals(1_000L, periodMs)
                assertNull(ticks)
                ticks = task
            }

            override fun stopTicks() {
                ticks = null
            }
        },
        log = logs::add,
    )

    @Test
    fun aTimedDemandEndsByItselfAndEachCallExtendsIt() {
        monitor.open(null)
        monitor.setAccOn(true)
        val before = markers.toSet()
        monitor.demandFor("poller", setOf(AdasCanGroup.ACC), 10_000)
        tickAt(9_000)
        monitor.demandFor("poller", setOf(AdasCanGroup.ACC), 10_000)
        tickAt(18_999)
        assertTrue(CanKey(0x32d, 0) in markers)
        tickAt(19_000)
        assertEquals(before, markers.toSet())
        // One that ran out while the ignition was off does not come back with it.
        monitor.demandFor("poller", setOf(AdasCanGroup.ACC), 10_000)
        monitor.setAccOn(false)
        now = 40_000
        monitor.setAccOn(true)
        assertEquals(before, markers.toSet())
        // Another reader's demand is left alone.
        monitor.demand("cluster", setOf(AdasCanGroup.ACC))
        monitor.demandFor("poller", setOf(AdasCanGroup.ACC), 1_000)
        tickAt(50_000)
        assertTrue(CanKey(0x32d, 0) in markers)
    }

    @Test
    fun ticksRunOnlyWhileTheReportsAreOn() {
        monitor.open(null)
        assertNull(ticks)
        monitor.setAccOn(true)
        assertNotNull(ticks)
        monitor.setAccOn(true)
        monitor.setAccOn(false)
        assertNull(ticks)
        monitor.tick()
        assertEquals(listOf("attach 21", "+418/0", "-418/0", "detach"), events)
    }

    @Test
    fun theTickReAddsAStalledEntryButNotWhileTheListenerIsDown() {
        monitor.open(null)
        monitor.setAccOn(true)
        for (t in 0L..1_000L step 100) {
            now = t
            deliver(frame(0x418, 0, 1, 0))
        }
        tickAt(3_000)
        assertEquals(2, events.size)
        tickAt(3_001)
        assertEquals("+418/0", events.last())
        assertEquals(1, logs.count { it.startsWith("No frames for") })

        attachFails = true
        client!!.onError()
        assertEquals("detach", events.last())
        for (t in 3_100L..12_999L step 500) tickAt(t)
        assertEquals("detach", events.last())
        attachFails = false
        tickAt(13_101)
        assertEquals("attach 21", events.last())
        tickAt(15_101)
        assertEquals("attach 21", events.last())
        tickAt(15_102)
        assertEquals("+418/0", events.last())
        assertEquals(2, logs.count { it.startsWith("No frames for") })
        assertTrue(logs.none { it.startsWith("Frames resumed") })
    }

    @Test
    fun cruiseActiveAgainstAnUnlitLampIsDistrustedAndTheLampIsReadOnlyWhileCruising() {
        monitor.open(null)
        monitor.setAccOn(true)
        lamp = 0
        for (t in 1_000L..10_000L step 1_000) {
            now = t
            deliver(frame(0x32d, 0, 200, 0, 0, 0, 0, 0x40))
            tickAt(t)
        }
        assertEquals(0, lampReads)
        assertTrue(monitor.snapshot().demoted.isEmpty())
        monitor.demand("cluster", setOf(AdasCanGroup.ACC))

        lamp = Int.MAX_VALUE
        for (t in 11_000L..16_000L step 1_000) {
            now = t
            deliver(frame(0x32d, 0, 200, 0, 0, 0, 0, 0x40))
            tickAt(t)
        }
        assertTrue(monitor.snapshot().demoted.isEmpty())
        assertEquals(6, lampReads)

        // Lamps seen lit with the report on two checks are proven: off for over 3 s after that contradicts it.
        lamp = 1
        for (t in 17_000L..18_000L step 1_000) {
            now = t
            deliver(frame(0x32d, 0, 200, 0, 0, 0, 0, 0x40))
            tickAt(t)
        }
        assertTrue(monitor.cruiseLampsProven())
        lamp = 0
        for (t in 19_000L..23_000L step 1_000) {
            now = t
            deliver(frame(0x32d, 0, 200, 0, 0, 0, 0, 0x40))
            tickAt(t)
        }
        assertNull(monitor.snapshot().acc)
        assertEquals(setOf(AdasCanGroup.ACC), monitor.snapshot().demoted)
        assertEquals(1, logs.count { it.startsWith("Distrusting CAN ACC") })
    }

    @Test
    fun cruiseLampsThatNeverLightLeaveCanCruiseTrustedForTheDrive() {
        // Field log 2026-12-02 (DiLink 3): the cruise registers read 0 all drive while CAN reported cruise.
        monitor.open(null)
        monitor.setAccOn(true)
        monitor.demand("cluster", setOf(AdasCanGroup.ACC))
        lamp = 0
        for (t in 1_000L..600_000L step 1_000) {
            now = t
            deliver(frame(0x32d, 0, 200, 0, 0, 0, 0, 0x40))
            tickAt(t)
        }
        assertEquals(600, lampReads)
        assertTrue(monitor.snapshot().demoted.isEmpty())
        assertEquals(100f, monitor.snapshot().acc!!.value.setKmh)
        assertEquals(1, logs.count { it.startsWith("CAN cruise active for over 3 s with cruise lamps not proven") })
        assertFalse(monitor.cruiseLampsProven())
        assertTrue(logs.none { it.startsWith("Distrusting") })
    }

    @Test
    fun diagnosticsLogEveryMinuteWithRatesAndDemotions() {
        monitor.open(null)
        monitor.setAccOn(true)
        for (i in 0 until 1_200) {
            now = i * 50L
            deliver(frame(0x418, 0, 1, 0b0100))
        }
        deliver(frame(0x297, 1, 1, 0x01, 0x40, 0x0a))
        tickAt(59_999)
        assertTrue(logs.none { it.startsWith("Diagnostics:") })
        tickAt(60_000)
        val line = logs.single { it.startsWith("Diagnostics:") }
        assertEquals("Diagnostics: Hz [297/1=0.0 418/0=20.0]; groups BSD; owned 1; fresh bsd; stalls 0; re-adds 0; demoted none; lag 0 ms", line)
        tickAt(61_000)
        assertEquals(1, logs.count { it.startsWith("Diagnostics:") })
        monitor.state.demote(AdasCanGroup.SIGN, "test")
        monitor.demand("scene", setOf(AdasCanGroup.TARGETS))
        deliver(frame(0x291, 1, 1, 0, 0, 0, 0, 0, 0x09))
        tickAt(120_000)
        assertTrue(logs.last(), logs.last().endsWith("demoted SIGN; lag 0 ms; unknown classes 0x200"))
    }

    @Test
    fun withoutTheIgnitionNothingTouchesTheSdk() {
        monitor.open(null)
        monitor.setAccOn(false)
        assertEquals(0, posts)
        monitor.demand("cluster", setOf(AdasCanGroup.SIGN))
        assertTrue(events.isEmpty())
        assertNull(ticks)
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
    fun anOnChangeBlindSpotIsHeldAndReAddedWhenAnOccupiedStateBringsNoFrame() {
        monitor.open(null)
        monitor.setAccOn(true)
        deliver(frame(0x418, 0, 1, 0b0001))
        tickAt(3_000)
        assertTrue(logs.contains("418/0 arrives only on change"))
        now = 5_000
        assertEquals(BlindSpotReading(BlindSpotLevels(1, 0), held = true), monitor.blindSpotReading())
        assertNull(monitor.blindSpotLevels())

        monitor.observeBlindSpotState(1)
        monitor.observeBlindSpotState(2)
        tickAt(6_500)
        assertEquals(1, events.count { it == "+418/0" })
        monitor.observeBlindSpotState(2)
        tickAt(6_501)
        assertEquals(2, events.count { it == "+418/0" })
        assertEquals(1, logs.count { it == "Blind-spot state occupied with no 418/0 frame for 1.5 s; re-added" })

        now = 7_000
        monitor.observeBlindSpotState(1)
        monitor.observeBlindSpotState(2)
        tickAt(9_000)
        assertEquals(2, events.count { it == "+418/0" })

        now = 70_000
        monitor.observeBlindSpotState(1)
        monitor.observeBlindSpotState(2)
        now = 70_500
        deliver(frame(0x418, 0, 1, 0b0100))
        tickAt(72_000)
        assertEquals(2, events.count { it == "+418/0" })
        now = 72_001
        monitor.observeBlindSpotState(1)
        monitor.observeBlindSpotState(2)
        tickAt(73_502)
        assertEquals(3, events.count { it == "+418/0" })

        now = 80_501
        assertNull(monitor.blindSpotReading())
        monitor.setAccOn(false)
        assertNull(monitor.blindSpotReading())
    }

    @Test
    fun aChangeFrameThatPrecedesTheOccupiedStateAnswersIt() {
        monitor.open(null)
        monitor.setAccOn(true)
        deliver(frame(0x418, 0, 1, 0))
        tickAt(3_000)
        assertTrue(logs.contains("418/0 arrives only on change"))
        now = 10_000
        monitor.observeBlindSpotState(1)
        now = 10_100
        deliver(frame(0x418, 0, 1, 0b0001))
        now = 10_300
        monitor.observeBlindSpotState(2)
        tickAt(11_900)
        tickAt(12_000)
        assertEquals(1, events.count { it == "+418/0" })
        assertTrue(logs.none { it.startsWith("Blind-spot state occupied") })

        now = 20_000
        monitor.observeBlindSpotState(1)
        now = 20_300
        monitor.observeBlindSpotState(2)
        tickAt(21_801)
        assertEquals(2, events.count { it == "+418/0" })
    }

    @Test
    fun readsAreStampedWhenTheyStartAndUnknownReadsAreIgnored() {
        monitor.open(null)
        monitor.setAccOn(true)
        deliver(frame(0x418, 0, 1, 0))
        tickAt(3_000)
        // An idle read starts at 10 000, the change frame lands at 10 100 and the read returns at 10 250.
        now = 10_100
        deliver(frame(0x418, 0, 1, 0b0001))
        now = 10_250
        monitor.observeBlindSpotState(1, 10_000)
        now = 10_300
        monitor.observeBlindSpotState(2, 10_300)
        monitor.observeBlindSpotState(Int.MIN_VALUE, 10_500)
        monitor.observeBlindSpotState(2, 10_700)
        tickAt(12_000)
        tickAt(13_000)
        assertEquals(1, events.count { it == "+418/0" })
        assertEquals(BlindSpotLevels(1, 0), monitor.blindSpotReading()!!.levels)
    }

    @Test
    fun readersCanAskHowAnOwnedEntryArrives() {
        monitor.open(null)
        monitor.setAccOn(true)
        monitor.demand("reader", setOf(AdasCanGroup.TARGETS))
        val ahead = CanKey(0x295, 2)
        val rearLeft = CanKey(0x291, 1)
        assertEquals(CanReceiveTable.Delivery.UNKNOWN, monitor.delivery(ahead))
        deliver(frame(0x291, 1, 0, 0, 0, 0, 0, 0, 0x10))
        for (t in 0L..3_000L step 50) {
            now = t
            deliver(frame(0x295, 2, 0, 0x64))
        }
        deliver(frame(0x291, 1, 0, 0, 0, 0, 0, 0, 0x10))
        assertEquals(CanReceiveTable.Delivery.PERIODIC, monitor.delivery(ahead))
        assertEquals(CanReceiveTable.Delivery.ON_CHANGE, monitor.delivery(rearLeft))
        // Not this monitor's entry: nothing is known about it.
        assertEquals(CanReceiveTable.Delivery.UNKNOWN, monitor.delivery(CanKey(0x123, 0)))
    }

    @Test
    fun aPeriodicBlindSpotIsNeverHeldOrEventChecked() {
        monitor.open(null)
        monitor.setAccOn(true)
        for (t in 0L..3_000L step 50) {
            now = t
            deliver(frame(0x418, 0, 1, 0b0001))
        }
        assertTrue(logs.contains("418/0 arrives every 50 ms"))
        now = 4_001
        assertNull(monitor.blindSpotReading())
        monitor.observeBlindSpotState(1)
        monitor.observeBlindSpotState(2)
        tickAt(4_100)
        tickAt(6_000)
        assertTrue(logs.none { it.startsWith("Blind-spot state occupied") })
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
    fun anOnChangeSignStaysTheReadingUntilItsNextFrame() {
        // Field log 2026-12-02: 0x2B4 arrived only on change, so a 3 s window showed each sign for 3 s.
        monitor.open(null)
        monitor.setAccOn(true)
        monitor.demand("cluster", setOf(AdasCanGroup.SIGN))
        now = 1_000
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 19))
        // Not classified yet: still the reading after 3 s, so the first sign of a drive never blinks off.
        now = 4_500
        assertEquals(90, monitor.snapshot().sign!!.value)
        tickAt(5_000)
        assertTrue(logs.contains("2b4/0 arrives only on change"))
        for (later in longArrayOf(10_000L, 60_000L, 300_000L)) {
            now = 1_000 + later
            assertEquals("$later ms", Fresh(90, 1_000L, later, AdasCanSource.TSR), monitor.snapshot().sign)
        }
        now = 1_000 + AdasCanState.SIGN_HOLD_MS
        assertNotNull(monitor.snapshot().sign)
        now++
        assertNull(monitor.snapshot().sign)

        // The next frame replaces it, and the ignition going off clears it.
        now = 700_000
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 21))
        now = 760_000
        assertEquals(100, monitor.snapshot().sign!!.value)
        monitor.setAccOn(false)
        monitor.setAccOn(true)
        assertNull(monitor.snapshot().sign)
    }

    @Test
    fun aPeriodicSignReportThatStopsStillExpires() {
        monitor.open(null)
        monitor.setAccOn(true)
        monitor.demand("cluster", setOf(AdasCanGroup.SIGN))
        for (t in 0L..4_000L step 100) {
            now = t
            deliver(frame(0x2b4, 0, 0x20, 0, 0, 19))
        }
        assertTrue(logs.contains("2b4/0 arrives every 100 ms"))
        now = 7_000
        assertEquals(90, monitor.snapshot().sign!!.value)
        now = 7_001
        assertNull(monitor.snapshot().sign)
        assertNull(monitor.snapshot().signState)
    }

    @Test
    fun aHeldSignGoesWhenItsReportMayHaveMissedAChange() {
        monitor.open(null)
        monitor.setAccOn(true)
        monitor.demand("cluster", setOf(AdasCanGroup.SIGN))
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 19))
        tickAt(3_000)
        now = 60_000
        assertNotNull(monitor.snapshot().sign)
        // Released, then demanded again: the changes in between were never seen.
        monitor.release("cluster")
        assertNull(monitor.snapshot().sign)
        monitor.demand("cluster", setOf(AdasCanGroup.SIGN))
        assertNull(monitor.snapshot().sign)
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 19))
        now = 120_000
        assertNotNull(monitor.snapshot().sign)
        // A listener error can lose frames, and the report never repeats a change.
        client!!.onError()
        assertNull(monitor.snapshot().sign)
    }

    /** A held 0x2B4 sign beside a periodic 0x32D at 10 Hz, both classified, with frames up to [until]. */
    private fun heldSignBesidePeriodicCruise(until: Long) {
        monitor.open(null)
        monitor.setAccOn(true)
        monitor.demand("cluster", setOf(AdasCanGroup.SIGN, AdasCanGroup.ACC))
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 19))
        for (t in 0L..until step 100) {
            now = t
            deliver(frame(0x32d, 0, 200, 0, 0, 0, 0, 0x40))
            if (t % 1_000 == 0L) tickAt(t)
        }
        assertTrue(logs.contains("2b4/0 arrives only on change"))
        assertTrue(logs.contains("32d/0 arrives every 100 ms"))
    }

    @Test
    fun aReportStallDropsAHeldSignThatNoReAddConfirmsAndItsEndAsksAgain() {
        // Field logs 2026-12-02: every periodic entry went silent at once for 3-7 s, with no listener error.
        heldSignBesidePeriodicCruise(until = 5_000)
        val adds = events.count { it == "+2b4/0" }
        tickAt(7_000)
        assertEquals(adds, events.count { it == "+2b4/0" })
        // 3 s of silence: the watchdog re-adds 0x32D, and the sign entry is added again to ask for its frame.
        tickAt(8_000)
        assertEquals(1, logs.count { it.startsWith("No frames for") })
        assertEquals(adds + 1, events.count { it == "+2b4/0" })
        tickAt(9_000)
        assertNotNull(monitor.snapshot().sign)
        // No sign frame since that add: a change may have been lost, so the hold goes.
        tickAt(10_000)
        assertNull(monitor.snapshot().sign)
        assertEquals(1, logs.count { it == "No 2b4/0 frame after a report stall and a re-add: the held sign is dropped" })

        // The stream comes back; its end asks again, and the frame that answers brings the sign back.
        for (t in 10_500L..11_000L step 100) {
            now = t
            deliver(frame(0x32d, 0, 200, 0, 0, 0, 0, 0x40))
        }
        tickAt(11_000)
        assertEquals(1, logs.count { it.startsWith("Frames resumed on 32d/0") })
        assertEquals(adds + 2, events.count { it == "+2b4/0" })
        now = 11_300
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 19))
        now = 70_000
        assertEquals(90, monitor.snapshot().sign!!.value)
    }

    @Test
    fun aStallBeforeTheSignReportIsClassifiedStillChecksItsHold() {
        monitor.open(null)
        monitor.setAccOn(true)
        monitor.demand("cluster", setOf(AdasCanGroup.SIGN, AdasCanGroup.ACC))
        for (t in 0L..4_000L step 100) {
            now = t
            deliver(frame(0x32d, 0, 200, 0, 0, 0, 0, 0x40))
            if (t % 1_000 == 0L) tickAt(t)
        }
        now = 4_500
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 19))
        // Silence since 4 s is a stall at 7 s, while 0x2B4 is still unclassified (and held as on-change).
        tickAt(7_000)
        assertEquals(CanReceiveTable.Delivery.UNKNOWN, monitor.delivery(CanKey(0x2B4, 0)))
        assertEquals(2, events.count { it == "+2b4/0" })
        tickAt(8_000)
        tickAt(9_000)
        assertNull(monitor.snapshot().sign)
    }

    @Test
    fun aReAddThatBringsTheSignFrameKeepsTheHoldThroughAStall() {
        heldSignBesidePeriodicCruise(until = 5_000)
        tickAt(8_000)
        // The add is answered at once, as adds were in five of six cases in the field logs.
        now = 8_400
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 21))
        tickAt(10_000)
        tickAt(11_000)
        now = 300_000
        assertEquals(Fresh(100, 8_400L, 291_600L, AdasCanSource.TSR), monitor.snapshot().sign)
        assertTrue(logs.none { it.contains("the held sign is dropped") })
    }

    @Test
    fun aSignReportSilentForAMinuteIsAskedAgainAndOnlyAnAnswerChangesTheHold() {
        monitor.open(null)
        monitor.setAccOn(true)
        monitor.demand("cluster", setOf(AdasCanGroup.SIGN))
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 19))
        var adds = events.count { it == "+2b4/0" }
        for (t in 1_000L..59_000L step 1_000) tickAt(t)
        assertEquals(adds, events.count { it == "+2b4/0" })
        tickAt(60_000)
        assertEquals(++adds, events.count { it == "+2b4/0" })
        // The add brings the current frame: the hold now runs from it, past the first frame's 10 minutes.
        now = 60_300
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 19))
        for (t in 61_000L..120_000L step 1_000) tickAt(t)
        assertTrue(logs.last { it.startsWith("Diagnostics:") }.endsWith("; sign adds 1, 1 answered within 1.5 s"))
        tickAt(121_000)
        assertEquals(++adds, events.count { it == "+2b4/0" })
        // An unanswered ask never drops the sign; only the cap does, 10 min after the latest frame.
        for (t in 122_000L..130_000L step 1_000) tickAt(t)
        now = 600_001
        assertNotNull(monitor.snapshot().sign)
        now = 60_300 + AdasCanState.SIGN_HOLD_MS + 1
        assertNull(monitor.snapshot().sign)
        // No re-add counted: the asks are routine, and the watchdog's count stays its own.
        assertTrue(logs.last { it.startsWith("Diagnostics:") }.contains("; re-adds 0;"))
    }

    @Test
    fun droppedSdkEventsAskForTheSignAgainAndDropAHeldSignNoFrameConfirms() {
        monitor.open(null)
        monitor.setAccOn(true)
        monitor.demand("cluster", setOf(AdasCanGroup.SIGN))
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 19))
        tickAt(3_000)
        tickAt(4_000)
        assertNotNull(monitor.snapshot().sign)
        val removes = events.count { it == "-2b4/0" }
        // The SDK's queue was 3 s behind and its events were dropped (BydDispatchWatch): a sign change may be gone.
        monitor.onSdkEventsDropped(3_000)
        tickAt(5_000)
        assertEquals(removes + 1, events.count { it == "-2b4/0" })
        assertEquals(listOf("-2b4/0", "+2b4/0"), events.takeLast(2))
        tickAt(6_000)
        assertNotNull(monitor.snapshot().sign)
        tickAt(7_000)
        assertNull(monitor.snapshot().sign)
        assertEquals(1, logs.count { it == "No 2b4/0 frame after a report stall and a re-add: the held sign is dropped" })

        // Answered this time: the frame that comes keeps the sign.
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 21))
        monitor.onSdkEventsDropped(3_000)
        tickAt(8_000)
        now = 8_300
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 21))
        tickAt(10_000)
        assertEquals(100, monitor.snapshot().sign!!.value)
        assertEquals(1, logs.count { it.contains("the held sign is dropped") })
    }

    @Test
    fun anUnansweredAskNeverKeepsAskingFasterThanOnceAMinute() {
        monitor.open(null)
        monitor.setAccOn(true)
        monitor.demand("cluster", setOf(AdasCanGroup.SIGN))
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 19))
        for (t in 1_000L..180_000L step 1_000L) tickAt(t)
        // Each ask removes the entry and adds it again, once a minute while nothing answers.
        assertEquals(3, events.count { it == "-2b4/0" })
        assertEquals(4, events.count { it == "+2b4/0" })
    }

    @Test
    fun aListenerErrorIsLoggedOncePerPeriodAndCountedInTheDiagnostics() {
        monitor.open(null)
        monitor.setAccOn(true)
        client!!.onError()
        client!!.onError()
        assertEquals(1, logs.count { it.startsWith("Report listener error (1 so far): a fresh listener is attached") })
        tickAt(60_000)
        assertTrue(logs.last { it.startsWith("Diagnostics:") }.endsWith("; listener errors 2"))
        monitor.setAccOn(false)
        monitor.setAccOn(true)
        client!!.onError()
        assertEquals(1, logs.count { it.startsWith("Report listener error (3 so far)") })
    }

    @Test
    fun aDemotedReportStillShowsLampsThatStoppedWorking() {
        monitor.open(null)
        monitor.setAccOn(true)
        monitor.demand("cluster", setOf(AdasCanGroup.ACC))
        // Proven on an earlier drive: lit on two checks with the report.
        lamp = 1
        for (t in 1_000L..2_000L step 1_000L) {
            now = t
            deliver(frame(0x32d, 0, 200, 0, 0, 0, 0, 0x40))
            tickAt(t)
        }
        assertTrue(monitor.cruiseLampsProven())
        now = 3_000
        deliver(frame(0x32d, 0, 200))
        tickAt(3_000)
        // Now the lamps read off whatever cruise does: distrusted after 3 s, and still read while the report says cruise.
        lamp = 0
        for (t in 4_000L..40_000L step 1_000L) {
            now = t
            deliver(frame(0x32d, 0, 200, 0, 0, 0, 0, 0x40))
            tickAt(t)
        }
        assertEquals(setOf(AdasCanGroup.ACC), monitor.snapshot().demoted)
        assertEquals(2 + 37, lampReads)
        assertFalse(monitor.cruiseLampsProven())
        assertEquals(1, logs.count { it.startsWith("Cruise lamps no longer proven") })
    }

    @Test
    fun theDiagnosticsCountOnlyAddsAFrameAnswersWithinOneAndAHalfSeconds() {
        monitor.open(null)
        monitor.setAccOn(true)
        monitor.demand("cluster", setOf(AdasCanGroup.SIGN))
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 19))
        for (t in 1_000L..60_000L step 1_000L) tickAt(t)
        // The minute's add is answered at 1.8 s: the hold takes the frame, the count does not.
        now = 61_800
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 19))
        for (t in 62_000L..122_000L step 1_000L) tickAt(t)
        assertEquals(61_800L, monitor.snapshot().sign!!.atMs)
        now = 122_400
        deliver(frame(0x2b4, 0, 0x20, 0, 0, 19))
        for (t in 123_000L..180_000L step 1_000L) tickAt(t)
        assertTrue(logs.last { it.startsWith("Diagnostics:") }.endsWith("; sign adds 2, 1 answered within 1.5 s"))
    }

    @Test
    fun aMonitorChecksCruiseWithTheLampsProofItIsGiven() {
        val file = File(temp.root, CruiseLampProof.FILE_NAME)
        file.writeText(CruiseLampProof.stamp("build-1") + "\n")
        val proven = AdasCanMonitor(
            reports = { _, _, _ -> AutoCloseable {} }, tableFor = { _ -> CanReceiveTable({ true }, Markers(), logs::add) },
            enabled = BooleanSupplier { true }, accLamp = IntSupplier { 0 }, clock = LongSupplier { now },
            worker = object : AdasCanMonitor.Worker {
                override fun post(task: Runnable) = task.run()
                override fun startTicks(periodMs: Long, task: Runnable) {}
                override fun stopTicks() {}
            },
            log = logs::add, lampProof = CruiseLampProof(file) { "build-1" },
        )
        assertTrue(proven.cruiseLampsProven())
        assertFalse(monitor.cruiseLampsProven())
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
        assertNull(ticks)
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

    private fun frame(id: Int, mux: Int, vararg payload: Int): ByteArray {
        val out = ByteArray(CanKey.HEADER_BYTES + 8)
        out[2] = (id ushr 8).toByte()
        out[3] = id.toByte()
        out[4] = mux.toByte()
        payload.forEachIndexed { i, b -> out[CanKey.HEADER_BYTES + i] = b.toByte() }
        return out
    }
}
