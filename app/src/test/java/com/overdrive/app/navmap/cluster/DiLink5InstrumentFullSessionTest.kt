package com.overdrive.app.navmap.cluster

import android.os.Bundle
import com.overdrive.app.launcher.dilink5.cluster.Sealion7HdmiProjection
import com.overdrive.app.monitor.BoundedShell
import com.overdrive.app.navmap.cluster.ClusterCommContract.RESULT_EXPIRED
import com.overdrive.app.navmap.cluster.ClusterCommContract.RESULT_INSTRUMENT_ALREADY_FULL
import com.overdrive.app.navmap.cluster.ClusterCommContract.RESULT_INSTRUMENT_GUARD_FAILED
import com.overdrive.app.navmap.cluster.ClusterCommContract.RESULT_INSTRUMENT_MODE_CHANGED
import com.overdrive.app.navmap.cluster.ClusterCommContract.RESULT_SENT
import com.overdrive.app.navmap.cluster.ClusterCommDispatcher.Reply
import com.overdrive.app.navmap.cluster.DiLink5InstrumentFullSession.Lifecycle
import com.overdrive.app.navmap.cluster.DiLink5InstrumentFullSession.MAP_OPENED
import com.overdrive.app.navmap.cluster.DiLink5InstrumentFullSession.MARKER
import com.overdrive.app.navmap.cluster.DiLink5InstrumentFullSession.Owner
import com.overdrive.app.navmap.cluster.DiLink5InstrumentFullSession.Reclaim
import com.overdrive.app.navmap.cluster.DiLink5InstrumentFullSession.SIMPLE_MARKER
import com.overdrive.app.navmap.cluster.DiLink5InstrumentFullSession.WAKE_MARKER
import com.overdrive.app.navmap.cluster.DiLink5InstrumentFullSession.commandBuilders
import com.overdrive.app.navmap.cluster.DiLink5InstrumentFullSession.evidence
import com.overdrive.app.navmap.cluster.DiLink5InstrumentFullSession.loadOwner
import com.overdrive.app.navmap.cluster.DiLink5InstrumentFullSession.ownerJournalValues
import com.overdrive.app.navmap.cluster.DiLink5InstrumentFullSession.readDaemonSavedMode
import com.overdrive.app.navmap.cluster.DiLink5InstrumentFullSession.reclaimKind
import com.overdrive.app.navmap.cluster.DiLink5InstrumentFullSession.sizeDoes
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DiLink5InstrumentFullSessionTest {
    private val owner = Owner(42, "boot-id")

    @Test
    fun offIsJournaledBeforeOpeningAndReleaseIsJournaledBeforeClosing() {
        val io = FakeIo()
        val lifecycle = Lifecycle(io)
        assertTrue(lifecycle.start(owner.generation, owner.bootId) { true })
        assertTrue(lifecycle.isSelectionCurrent(owner.generation))
        assertFalse(lifecycle.isSelectionCurrent(owner.generation + 1))
        assertEquals(1, io.mode)
        assertTrue(lifecycle.release(owner.generation, owner.bootId))
        assertEquals(listOf(owner, owner.copy(closing = true)), io.commands)
        assertEquals(io.commands + listOf(owner.copy(closing = true, savedOffPending = true), null), io.writes)
        assertNull(io.marker)
        assertEquals(1, io.mode)
        assertEquals(1, io.raiseAttempts)
        assertEquals(1, io.savedOffAttempts)
    }

    /** #1687: reclaim from CarPlay re-sends the live owner's open, and nothing else. */
    @Test
    fun reassertResendsTheLiveOpenOnlyForTheCurrentNonClosingOwner() {
        val io = FakeIo()
        val lifecycle = Lifecycle(io)
        assertFalse("no session yet", lifecycle.reassert(owner.generation))
        assertTrue(lifecycle.start(owner.generation, owner.bootId) { true })
        val sentBefore = io.commands.size
        assertTrue(lifecycle.reassert(owner.generation))
        assertEquals(owner, io.commands.last())
        assertEquals(sentBefore + 1, io.commands.size)
        assertFalse("other generation", lifecycle.reassert(owner.generation + 1))
        io.acc = false
        assertFalse("ACC off", lifecycle.reassert(owner.generation))
        io.acc = true
        assertTrue(lifecycle.release(owner.generation, owner.bootId))
        assertFalse("released", lifecycle.reassert(owner.generation))
    }

    /** A running session whose dash left the size (log F39WD8AC): its open goes out again until the app confirms it. */
    @Test
    fun aLostSizeIsOpenedAgainAndAnUnconfirmedOpenGoesOutOnceMoreUnderItsOwnEntry() {
        val unanswered = Reply(true, false, -1, "", 0, "app_unavailable")
        for (reply in listOf(unanswered, answered(RESULT_EXPIRED, 1), answered(RESULT_SENT, 3))) {
            val io = FakeIo()
            val lifecycle = Lifecycle(io)
            assertTrue(lifecycle.start(owner.generation, owner.bootId) { true })
            // Off to Simple under the projection: the watch's read lets go of the old entry, the take opens under a new one.
            io.mode = 2
            assertFalse(lifecycle.isSelectionCurrent(owner.generation))
            assertNull(io.marker)
            io.nextReply = reply
            assertFalse(lifecycle.take(owner.generation, owner.bootId) { true })
            val reopened = owner.copy(savedSimple = true)
            assertEquals(reopened, io.marker)
            // The setting stays at Simple, so only the reply said that nothing arrived.
            assertTrue(lifecycle.isSelectionCurrent(owner.generation))
            io.nextReply = null
            assertTrue(lifecycle.take(owner.generation, owner.bootId) { true })
            assertEquals(listOf(owner, reopened, reopened), io.commands)
            assertEquals(reopened, io.marker)
        }
    }

    @Test
    fun aTakeSendsNothingForASessionThatIsStoppingOrOnceTheCarIsOff() {
        val io = FakeIo()
        val lifecycle = Lifecycle(io)
        assertTrue(lifecycle.start(owner.generation, owner.bootId) { true })
        assertFalse("stopping", lifecycle.take(owner.generation, owner.bootId) { false })
        assertFalse("another session's entry", lifecycle.take(owner.generation + 1, owner.bootId) { true })
        io.acc = false
        assertFalse("ACC off", lifecycle.take(owner.generation, owner.bootId) { true })
        io.acc = true
        io.marker = owner.copy(closing = true)
        assertFalse("closing", lifecycle.take(owner.generation, owner.bootId) { true })
        assertEquals(listOf(owner), io.commands)
    }

    /** What the panel watch makes of a reading: only a definite other size is asked back. */
    @Test
    fun aRunningProjectionNeedsFullAndOnlyADefiniteOtherSizeIsALoss() {
        // Live, BYD's own request needs the setting at Full; before that any size will do, since it is about to be raised.
        assertEquals(listOf(4), (-1..5).filter { sizeDoes(byd = true, active = true, mode = it) })
        assertEquals(listOf(1, 2, 3, 4), (-1..5).filter { sizeDoes(byd = true, active = false, mode = it) })
        assertEquals("a direct open refuses Small", listOf(1, 2, 4), (-1..5).filter { sizeDoes(byd = false, active = false, mode = it) })

        assertEquals("a measured build's open leaves the setting at Off", true, evidence(current = true, active = true, mode = 1))
        for (mode in 1..3) assertEquals(false, evidence(current = false, active = true, mode = mode))
        for (unread in listOf(null, -1, 0, 5)) assertNull("$unread", evidence(current = false, active = true, mode = unread))
        assertNull("a Full the driver picked", evidence(current = false, active = true, mode = 4))
    }

    /** The reclaim's gate: the measured builds re-send the open as before; an unmeasured Sealion 7 only says that its map is up. */
    @Test
    fun reclaimGateResendsTheOpenOnMeasuredBuildsAndSaysThatTheMapIsUpOnAnUnmeasuredSealion7() {
        val unasked: () -> Boolean = { throw AssertionError("not asked") }
        // Measured builds: the open; whether this is an unmeasured Sealion 7 is never read.
        assertEquals(Reclaim.OPEN, reclaimKind(naviSize = false, unmeasuredSealion7 = unasked, straight = false) { true })
        // D50F and head units outside the HDMI family: nothing.
        assertEquals(Reclaim.NONE, reclaimKind(naviSize = false, unmeasuredSealion7 = unasked, straight = true) { false })
        // BYD's size request: the map on a Sealion 7, nothing on another head unit; no direct open is asked. A build that
        // must not hear more straight (#1426) keeps to the focus it always got.
        assertEquals(Reclaim.MAP_OPEN, reclaimKind(naviSize = true, unmeasuredSealion7 = { true }, straight = true, mayOpen = unasked))
        assertEquals(Reclaim.MAP_FOCUS, reclaimKind(naviSize = true, unmeasuredSealion7 = { true }, straight = false, mayOpen = unasked))
        for (straight in listOf(true, false)) {
            assertEquals(Reclaim.NONE, reclaimKind(naviSize = true, unmeasuredSealion7 = { false }, straight = straight, mayOpen = unasked))
        }

        val logs = mutableListOf<String>()
        val measured = FakeIo()
        val lifecycle = Lifecycle(measured) { logs += it }
        assertTrue(lifecycle.start(owner.generation, owner.bootId) { true })
        assertTrue(lifecycle.reclaim(Reclaim.OPEN, owner.generation, openGeneration = 0L))
        assertFalse(lifecycle.reclaim(Reclaim.NONE, owner.generation, openGeneration = owner.generation))
        assertEquals(listOf(owner, owner), measured.commands)
        assertTrue(measured.sends.isEmpty())
        assertTrue(logs.isEmpty())

        val unmeasured = FakeIo()
        assertTrue(Lifecycle(unmeasured) { logs += it }.reclaim(Reclaim.MAP_OPEN, 7L, openGeneration = 7L))
        assertTrue(Lifecycle(unmeasured).reclaim(Reclaim.MAP_FOCUS, 7L, openGeneration = 7L))
        assertEquals(listOf(MAP_OPENED, listOf(MAP_OPENED.last())), unmeasured.sends)
        assertTrue("no owner open, nothing journaled", unmeasured.commands.isEmpty() && unmeasured.writes.isEmpty())
        assertEquals(listOf("Instrument map focus request on an unmeasured build generation=7 sent=true result=sent"), logs)
    }

    /** [Lifecycle.reassert]'s rules for the map focus alone: this session's live open, no restore pending, ACC on. */
    @Test
    fun mapFocusReclaimNeedsTheSessionsLiveOpenNoPendingRestoreAndAccOn() {
        val logs = mutableListOf<String>()
        val io = FakeIo()
        val lifecycle = Lifecycle(io) { logs += it }
        // Another session's open, a closed one (0), or no session.
        for ((generation, open) in listOf(7L to 8L, 7L to 0L, 0L to 0L, -1L to -1L)) {
            assertFalse(lifecycle.reassertMapFocus(generation, open))
        }
        // An owner in the journal is an older direct open whose restore is still pending, in any phase.
        for (pending in listOf(
            owner, owner.copy(closing = true), owner.copy(closing = true, savedOffPending = true),
            owner.copy(closing = true, closeNotSent = true),
            owner.copy(savedFullWake = true, closing = true, savedFullPending = true),
        )) {
            io.marker = pending
            assertFalse(lifecycle.reassertMapFocus(7L, 7L))
        }
        io.marker = null
        io.acc = false
        assertFalse("ACC off", lifecycle.reassertMapFocus(7L, 7L))
        assertTrue(io.sends.isEmpty())
        assertEquals(List(4) { "no_open" } + List(5) { "restore_pending" } + "acc_off",
            logs.map { it.substringAfter(" sent=false result=") })
        // Not sent, or sent without the app confirming it: false.
        io.acc = true
        for (reply in listOf(
            Reply(true, false, -1, "", 0, "app_unavailable"), Reply(false, false, -1, "", 0, "broadcast_denied"),
            answered(RESULT_EXPIRED), answered(RESULT_SENT, 0),
        )) {
            io.nextReply = reply
            assertFalse(lifecycle.reassertMapFocus(7L, 7L))
        }
        assertEquals(List(4) { MAP_OPENED }, io.sends)
        assertEquals(listOf("app_unavailable", "broadcast_denied", "expired", "sent"),
            logs.takeLast(4).map { it.substringAfter(" generation=7 sent=false result=") })
        assertTrue(io.commands.isEmpty() && io.writes.isEmpty())
    }

    /** The reclaim says what a measured build's open says of its map (its content: DiLink5InstrumentFullCommandsTest). */
    @Test
    fun theReclaimSaysThatTheMapIsUpAndHasTheFocusAndNothingElse() {
        for (open in listOf(owner, owner.copy(savedFullWake = true), owner.copy(savedSimple = true))) {
            val builders = commandBuilders(open)
            assertEquals(open.expectedCommandCount, builders.size)
            assertEquals(listOf(builders[1], builders.last()), MAP_OPENED)
        }
    }

    /** Where BYD's size request opens the instrument, only an unmeasured Android 11 build with a picked Sealion 7 asks. */
    @Test
    fun onlyAnUnmeasuredAndroid11BuildWithAnOwnerPickedSealion7AsksForTheMapFocus() {
        fun vehicle(modelId: String, source: String) =
            JSONObject().put("vehicle", JSONObject().put("modelId", modelId).put("modelSource", source))
        val unmeasured = "eng.scm.20261101.120000"
        fun sealion7(model: String, config: JSONObject) =
            Sealion7HdmiProjection.isUnmeasuredSealion7("DX_BYD_AUTO", 30, unmeasured, model) { config }
        assertTrue(sealion7("SL7", vehicle("sealion7", "user")))
        // Not an owner-picked Sealion 7, e.g. another car of the family under the #1827 test mode.
        assertFalse(sealion7("BYD Shark 6", vehicle("shark6", "user")))
        assertFalse(sealion7("SL7", vehicle("sealion7", "auto")))
        assertFalse(sealion7("SL7", JSONObject()))
        // The measured builds keep the open; Android 12/13, D50F and other head units ask nothing, unread.
        val unread: () -> JSONObject = { throw AssertionError("config read") }
        fun headUnit(product: String, sdk: Int, incremental: String, model: String) =
            Sealion7HdmiProjection.isUnmeasuredSealion7(product, sdk, incremental, model, unread)
        assertFalse(headUnit("DX_BYD_AUTO", 30, "eng.scm.20260603.212028", "SL7"))
        assertFalse(headUnit("DX_BYD_AUTO", 30, "eng.scm.20260920.214554", "SL7"))
        for (sdk in 31..33) assertFalse(headUnit("DX_BYD_AUTO", sdk, unmeasured, "SL7"))
        assertFalse(headUnit("DX_BYD_AUTO", 30, unmeasured, "D50F_LC"))
        assertFalse(headUnit("sx328", 29, "eng.20250101", "BYD Atto 3"))
        // Off the car the Build fields are null.
        assertFalse(Sealion7HdmiProjection.isUnmeasuredSealion7())
    }

    @Test
    fun alreadyFullNeedsNoCommandOrOwnershipEvenWithoutAccConfirmation() {
        var output = "4"
        val io = FakeIo {
            readDaemonSavedMode { command, deadlineMs ->
                assertEquals("exec /system/bin/settings get global moet_extension_navi_display_mode", command)
                assertEquals(BoundedShell.DEFAULT_DEADLINE_MS, deadlineMs)
                output
            }
        }.apply { acc = false }
        val lifecycle = Lifecycle(io)
        assertTrue(lifecycle.start(owner.generation, owner.bootId) { true })
        assertTrue(lifecycle.isSelectionCurrent(owner.generation))
        output = "1"
        assertFalse(lifecycle.isSelectionCurrent(owner.generation))
        assertTrue(lifecycle.release(owner.generation, owner.bootId))
        assertTrue(io.commands.isEmpty())
        assertTrue(io.writes.isEmpty())
    }

    @Test
    fun offFromShellCanOpenAndFailedReadInvalidatesActiveSelection() {
        var output: String? = "1"
        val io = FakeIo { readDaemonSavedMode { _, _ -> output } }
        val lifecycle = Lifecycle(io)
        assertTrue(lifecycle.start(owner.generation, owner.bootId) { true })
        assertTrue(lifecycle.isSelectionCurrent(owner.generation))
        assertEquals(owner, io.marker)
        output = null
        assertFalse(lifecycle.isSelectionCurrent(owner.generation))
        assertEquals(owner, io.marker)
        assertEquals(listOf(owner), io.commands)
    }

    @Test
    fun offWithoutAccConfirmationDoesNotStartTemporaryFull() {
        val io = FakeIo().apply { acc = false }
        assertFalse(Lifecycle(io).start(owner.generation, owner.bootId) { true })
        assertTrue(io.commands.isEmpty())
        assertTrue(io.writes.isEmpty())
    }

    @Test
    fun unavailableMalformedOrSmallShellModeNeverStartsTemporaryFull() {
        for (output in listOf(null, "", "null", "-1", "0", "3", "4\nsettings: error", "4294967300")) {
            val io = FakeIo { readDaemonSavedMode { _, _ -> output } }
            val lifecycle = Lifecycle(io)
            assertFalse("Unexpected start for $output", lifecycle.start(owner.generation, owner.bootId) { true })
            assertFalse(lifecycle.isSelectionCurrent(owner.generation))
            assertTrue(io.commands.isEmpty())
            assertTrue(io.writes.isEmpty())
        }
    }

    @Test
    fun supersededStartBeforeDispatchClearsMarkerWithoutAnOemCommand() {
        val io = FakeIo()
        assertFalse(Lifecycle(io).start(owner.generation, owner.bootId) { io.marker == null })
        assertEquals(listOf(owner, null), io.writes)
        assertTrue(io.commands.isEmpty())
    }

    @Test
    fun interruptedOrPartiallySentOpenRemainsRecoverable() {
        val uncertain = Reply(true, false, -1, "", 0, "app_unavailable")
        val partial = answered(RESULT_EXPIRED, 1)
        for (reply in listOf(uncertain, partial)) {
            val io = FakeIo().apply { nextReply = reply }
            assertFalse(Lifecycle(io).start(owner.generation, owner.bootId) { true })
            assertEquals(owner, io.marker)
            io.nextReply = null
            assertTrue(Lifecycle(io).release(null, owner.bootId))
            assertEquals(listOf(owner, owner.copy(closing = true)), io.commands)
            assertNull(io.marker)
        }
    }

    @Test
    fun successfulReplyWithAnUnexpectedCountLeavesTheNewSessionRecoverable() {
        for (sent in listOf(3, 5)) {
            val io = FakeIo().apply { nextReply = answered(RESULT_SENT, sent) }
            val lifecycle = Lifecycle(io)
            assertFalse(lifecycle.start(owner.generation, owner.bootId) { true })
            assertEquals(owner, io.marker)
            assertFalse(lifecycle.release(owner.generation, owner.bootId))
            assertEquals(owner.copy(closing = true), io.marker)

            io.nextReply = null
            assertTrue(lifecycle.release(owner.generation, owner.bootId))
            assertNull(io.marker)
        }
    }

    @Test
    fun lateManualFullIsAdoptedWithoutRestoreOwnership() {
        val io = FakeIo().apply {
            nextReply = answered(RESULT_INSTRUMENT_ALREADY_FULL)
            observedModeAtDispatch = 4
        }
        assertTrue(Lifecycle(io).start(owner.generation, owner.bootId) { true })
        assertTrue(Lifecycle(io).isSelectionCurrent(owner.generation))
        assertNull(io.marker)
        assertTrue(Lifecycle(io).release(owner.generation, owner.bootId))
        assertEquals(listOf(owner), io.commands)
    }

    @Test
    fun manualSelectionDuringOwnedSessionDefersToDriverSelection() {
        val io = FakeIo().apply { marker = owner; mode = 4 }
        val lifecycle = Lifecycle(io)
        assertFalse(lifecycle.isSelectionCurrent(owner.generation))
        io.nextReply = answered(RESULT_INSTRUMENT_MODE_CHANGED)
        assertTrue(lifecycle.release(owner.generation, owner.bootId))
        assertNull(io.marker)
        assertEquals(4, io.mode)
        assertEquals(RESULT_INSTRUMENT_MODE_CHANGED,
            DiLink5InstrumentFullSession.savedModeDisposition(4, owner.copy(closing = true)))
        assertEquals(RESULT_INSTRUMENT_MODE_CHANGED,
            DiLink5InstrumentFullSession.savedModeDisposition(2, owner.copy(closing = true)))
        assertEquals(RESULT_INSTRUMENT_GUARD_FAILED,
            DiLink5InstrumentFullSession.savedModeDisposition(-1, owner.copy(closing = true)))
        assertNull(DiLink5InstrumentFullSession.savedModeDisposition(1, owner.copy(closing = true)))
    }

    @Test
    fun unmatchedGenerationAndOffAccDoNotTouchCurrentOwnership() {
        val io = FakeIo().apply { marker = owner; acc = false }
        val lifecycle = Lifecycle(io)
        assertTrue(lifecycle.release(81, owner.bootId))
        assertFalse(lifecycle.release(owner.generation, owner.bootId))
        assertFalse(lifecycle.release(null, ""))
        assertEquals(owner, io.marker)
        assertTrue(io.commands.isEmpty())
        assertTrue(io.writes.isEmpty())
    }

    @Test
    fun previousBootOpeningInFullRestoresOffAndRetriesIncompleteBatches() {
        for (legacy in listOf(false, true)) {
            val opening = owner.copy(legacyMapFocus = legacy)
            val closing = opening.copy(bootId = "next-boot", closing = true, rebootRestore = true)
            val io = FakeIo().apply { marker = opening; mode = 4; acc = false }
            val lifecycle = Lifecycle(io)

            assertFalse(lifecycle.release(null, "next-boot"))
            io.acc = true
            io.canWrite = false
            assertFalse(lifecycle.release(null, "next-boot"))
            assertEquals(opening, io.marker)
            assertTrue(io.commands.isEmpty())

            io.canWrite = true
            val expectedCount = if (legacy) 1 else 0
            io.nextReply = answered(RESULT_SENT, expectedCount + 1)
            assertFalse(lifecycle.release(null, "next-boot"))
            assertEquals(closing, io.marker)
            io.marker = Owner.decode(closing.encode())
            io.nextReply = answered(RESULT_SENT, expectedCount)
            assertTrue(Lifecycle(io).release(null, "next-boot"))
            assertEquals(listOf(closing, closing), io.commands)
            assertEquals(listOf(closing, closing.copy(savedOffPending = true), null), io.writes)
            assertEquals(1, io.mode)
            assertNull(io.marker)
        }
    }

    @Test
    fun previousBootClearsOtherSelectionsAndClosingOwnersWithoutCommands() {
        for (mode in listOf(1, 2, 3, 4)) {
            for (closing in listOf(false, true)) {
                if (mode == 4 && !closing) continue
                val io = FakeIo().apply { marker = owner.copy(closing = closing); this.mode = mode }
                assertTrue(Lifecycle(io).release(null, "next-boot"))
                assertNull(io.marker)
                assertTrue(io.commands.isEmpty())
            }
        }
    }

    @Test
    fun shutdownBroadcastFailureSurvivesEarlyOffUntilReadyFullThenRestoresExactlyOnce() {
        val io = FakeIo()
        assertTrue(Lifecycle(io).start(owner.generation, owner.bootId) { true })
        assertTrue(Lifecycle(io).isSelectionCurrent(owner.generation))
        io.mode = -1 // settings became unavailable during daemon shutdown
        io.nextReply = Reply(false, false, -1, "", 0, "broadcast_failed")
        assertFalse(Lifecycle(io).release(owner.generation, owner.bootId))
        val pending = owner.copy(closing = true, closeNotSent = true)
        assertEquals(pending, io.marker)
        io.marker = Owner.decode(pending.encode())
        val readsAtShutdown = io.modeReads
        io.mode = 1

        io.acc = false
        assertFalse(Lifecycle(io).release(null, "new-boot"))
        assertEquals(readsAtShutdown, io.modeReads)
        assertEquals(pending, io.marker)

        io.acc = true
        io.mode = 4
        io.nextReply = null
        assertTrue(Lifecycle(io).release(null, "new-boot"))
        assertTrue(Lifecycle(io).release(null, "new-boot"))
        val restore = owner.copy(bootId = "new-boot", closing = true, rebootRestore = true)
        assertEquals(listOf(owner, owner.copy(closing = true), restore), io.commands)
        assertEquals(listOf(owner, owner.copy(closing = true), pending, restore, restore.copy(savedOffPending = true), null), io.writes)
        assertEquals(1, io.mode)
        assertEquals(1, io.savedOffAttempts)
    }

    @Test
    fun observedDriverSelectionSurvivesLaterUnreadableShutdown() {
        for (selected in 2..4) {
            val io = FakeIo()
            val lifecycle = Lifecycle(io)
            assertTrue(lifecycle.start(owner.generation, owner.bootId) { true })
            io.mode = selected
            assertFalse(lifecycle.isSelectionCurrent(owner.generation))
            io.mode = -1
            assertTrue(lifecycle.release(null, owner.bootId))
            io.mode = 4
            assertTrue(lifecycle.release(null, "new-boot"))
            assertEquals(listOf(owner), io.commands)
            assertEquals(0, io.savedOffAttempts)
        }
    }

    @Test
    fun rebootSavedModeRetriesOnlyThePreferenceAfterUnconfirmedReadback() {
        val io = FakeIo().apply { marker = owner; mode = 4; modeAfterPut = 4 }
        assertFalse(Lifecycle(io).release(null, "new-boot"))
        val pending = owner.copy(bootId = "new-boot", closing = true, rebootRestore = true, savedOffPending = true)
        assertEquals(pending, io.marker)
        io.marker = Owner.decode(pending.encode())
        io.mode = -1
        assertFalse(Lifecycle(io).release(null, "new-boot"))
        io.mode = 4
        io.acc = false
        assertFalse(Lifecycle(io).release(null, "new-boot"))
        assertEquals(1, io.savedOffAttempts)
        io.acc = true
        io.modeAfterPut = 1
        assertTrue(Lifecycle(io).release(null, "new-boot"))
        assertEquals(2, io.savedOffAttempts)
        assertEquals(1, io.commands.size)
        assertNull(io.marker)
    }

    @Test
    fun confirmedHardwareCloseHonorsAnInterveningSelectionAndExpiresAtAnotherBoot() {
        for (selected in listOf(1, 2, 3, 4)) {
            val io = FakeIo().apply {
                marker = owner.copy(closing = true, rebootRestore = true, savedOffPending = true)
                mode = selected
            }
            val bootId = if (selected == 4) "another-boot" else owner.bootId
            assertTrue(Lifecycle(io).release(null, bootId))
            assertNull(io.marker)
            assertTrue(io.commands.isEmpty())
            assertEquals(0, io.savedOffAttempts)
            assertEquals(selected, io.mode)
        }
    }

    @Test
    fun failedRetryPermissionWriteOrUncertainDeliveryCannotOverrideFullAfterReboot() {
        val unknown = Reply(true, false, -1, "", 0, "app_unavailable")
        val unsent = Reply(false, false, -1, "", 0, "broadcast_failed")
        for (reply in listOf(unsent, unknown, answered(RESULT_EXPIRED, 2))) {
            val io = FakeIo().apply {
                marker = owner
                nextReply = reply
                if (reply === unsent) writeAllowed = { candidate -> candidate?.closeNotSent != true }
            }
            assertFalse(Lifecycle(io).release(null, owner.bootId))
            assertEquals(owner.copy(closing = true), io.marker)
            io.writeAllowed = { true }
            io.nextReply = unsent
            // One later failed attempt cannot prove the earlier close was never sent.
            assertFalse(Lifecycle(io).release(null, owner.bootId))
            assertEquals(owner.copy(closing = true), io.marker)
            io.mode = 4
            assertTrue(Lifecycle(io).release(null, "new-boot"))
            assertNull(io.marker)
            assertEquals(2, io.commands.size)
        }
    }

    @Test
    fun failedClearAfterCompletedOrSupersededClosePreservesDriverFullAcrossReboot() {
        for (driverSelectedFull in listOf(false, true)) {
            val io = FakeIo().apply {
                marker = owner.copy(closing = true, closeNotSent = true)
                observedModeAtDispatch = if (driverSelectedFull) 4 else 1
                writeAllowed = { candidate -> candidate != null }
            }
            assertFalse(Lifecycle(io).release(null, owner.bootId))
            assertEquals(owner.copy(closing = true, savedOffPending = !driverSelectedFull), io.marker)
            io.mode = 4
            io.writeAllowed = { true }
            assertTrue(Lifecycle(io).release(null, "new-boot"))
            assertNull(io.marker)
            assertEquals(1, io.commands.size)
        }
    }

    @Test
    fun unsentCloseFromManualFullDoesNotAcquireCrossBootPermission() {
        val io = FakeIo().apply {
            marker = owner
            mode = 4
            nextReply = Reply(false, false, -1, "", 0, "broadcast_failed")
        }
        assertFalse(Lifecycle(io).release(null, owner.bootId))
        assertEquals(owner.copy(closing = true), io.marker)
        assertTrue(Lifecycle(io).release(null, "new-boot"))
        assertNull(io.marker)
        assertEquals(1, io.commands.size)
    }

    @Test
    fun previousBootDefersAnUnreadableModeAndHonorsTheSelectionAtDispatch() {
        val io = FakeIo().apply { marker = owner; mode = -1 }
        val lifecycle = Lifecycle(io)
        assertFalse(lifecycle.release(null, "next-boot"))
        assertEquals(owner, io.marker)
        assertTrue(io.commands.isEmpty())

        io.mode = 4
        io.observedModeAtDispatch = -1
        assertFalse(lifecycle.release(null, "next-boot"))
        val closing = owner.copy(bootId = "next-boot", closing = true, rebootRestore = true)
        assertEquals(closing, io.marker)
        for (mode in listOf(1, 2, 3)) {
            assertEquals(RESULT_INSTRUMENT_MODE_CHANGED,
                DiLink5InstrumentFullSession.savedModeDisposition(mode, closing))
        }
        io.observedModeAtDispatch = 3
        assertTrue(lifecycle.release(null, "next-boot"))
        assertNull(io.marker)
        assertEquals(3, io.mode)
    }

    @Test
    fun missingDurableWritePreventsOpenAndFailedCloseRemainsPending() {
        val io = FakeIo().apply { canWrite = false }
        val lifecycle = Lifecycle(io)
        assertFalse(lifecycle.start(owner.generation, owner.bootId) { true })
        assertTrue(io.commands.isEmpty())

        io.marker = owner
        assertFalse(lifecycle.release(owner.generation, owner.bootId))
        assertEquals(owner, io.marker)
        assertTrue(io.commands.isEmpty())

        io.canWrite = true
        io.nextReply = answered(RESULT_INSTRUMENT_GUARD_FAILED)
        assertFalse(lifecycle.release(owner.generation, owner.bootId))
        assertEquals(owner.copy(closing = true), io.marker)
    }

    @Test
    fun ownerAndClosingPhaseRoundTripAsDistinctRequestIdentities() {
        val close = owner.copy(closing = true)
        assertEquals(owner, Owner.decode(owner.encode()))
        assertEquals(close, Owner.decode(close.encode()))
        assertFalse(Owner.decode(owner.encode()) == close)
        assertNull(Owner.decode(owner.copy(rebootRestore = true).encode()))
        assertNull(Owner.decode(owner.copy(closeNotSent = true).encode()))
        assertEquals(close.copy(savedOffPending = true), Owner.decode(close.copy(savedOffPending = true).encode()))
        assertNull(Owner.decode(owner.copy(savedOffPending = true).encode()))
        assertNull(Owner.decode(close.copy(rebootRestore = true, savedOffPending = true, closeNotSent = true).encode()))
        assertEquals(close, Owner.decode("""{"generation":42,"bootId":"boot-id","closing":true,"legacyMapFocus":false}"""))
        assertNull(Owner.decode("""{"generation":42,"bootId":"boot-id"}"""))

        val wake = owner.copy(savedFullWake = true)
        val wakeClose = wake.copy(closing = true)
        val wakePending = wakeClose.copy(savedFullPending = true)
        assertEquals(wake, Owner.decode(wake.encode()))
        assertEquals(wakeClose, Owner.decode(wakeClose.encode()))
        assertEquals(wakePending, Owner.decode(wakePending.encode()))
        assertNull(Owner.decode(wake.copy(savedFullPending = true).encode()))
        assertNull(Owner.decode(close.copy(savedFullPending = true).encode()))
        assertNull(Owner.decode(wakeClose.copy(savedOffPending = true).encode()))
        assertNull(Owner.decode(wake.copy(legacyMapFocus = true).encode()))
        assertNull(Owner.decode(wakeClose.copy(rebootRestore = true).encode()))
        assertNull(Owner.decode(wakeClose.copy(closeNotSent = true).encode()))
    }

    @Test
    fun savedFullWithAccOnWakesQnxAndClosesThroughSavedSetting() {
        val io = FakeIo().apply { mode = 4 }
        val lifecycle = Lifecycle(io)
        val wake = owner.copy(savedFullWake = true)
        val wakeClose = wake.copy(closing = true)
        val wakePending = wakeClose.copy(savedFullPending = true)
        assertEquals(4, wake.expectedCommandCount)
        assertEquals(0, wakeClose.expectedCommandCount)

        assertTrue(lifecycle.start(owner.generation, owner.bootId) { true })
        assertTrue(lifecycle.isSelectionCurrent(owner.generation))
        assertEquals(wake, io.marker)
        assertEquals(4, io.mode)

        assertTrue(lifecycle.release(owner.generation, owner.bootId))
        assertEquals(listOf(wake, wakeClose), io.commands)
        assertEquals(listOf(wake, wakeClose, wakePending, null), io.writes)
        assertNull(io.marker)
        assertEquals(4, io.mode)
        assertEquals(1, io.lowerAttempts)
        assertEquals(1, io.savedFullAttempts)
        assertEquals(0, io.raiseAttempts)
        assertEquals(0, io.savedOffAttempts)
    }

    @Test
    fun savedFullWakeLeavesFullAloneWhileCarPlayHoldsTheCluster() {
        // #1687: stopping while yielded to CarPlay must not step Full -> Off -> Full under CarPlay's map.
        val io = FakeIo().apply { mode = 4 }
        val lifecycle = Lifecycle(io)
        val wake = owner.copy(savedFullWake = true)
        val wakeClose = wake.copy(closing = true)
        val wakePending = wakeClose.copy(savedFullPending = true)
        assertTrue(lifecycle.start(owner.generation, owner.bootId) { true })

        assertTrue(lifecycle.release(owner.generation, owner.bootId, carPlayHoldsCluster = true))
        assertEquals(listOf(wake, wakeClose, wakePending, null), io.writes)
        assertNull(io.marker)
        assertEquals(4, io.mode)
        assertEquals(0, io.lowerAttempts)
        assertEquals(0, io.savedFullAttempts)
    }

    @Test
    fun carPlayHoldingTheClusterDoesNotSkipASavedOffRestore() {
        // A session that raised a saved Off to Full still puts the driver's Off back.
        val io = FakeIo()
        val lifecycle = Lifecycle(io)
        assertTrue(lifecycle.start(owner.generation, owner.bootId) { true })
        assertTrue(lifecycle.release(owner.generation, owner.bootId, carPlayHoldsCluster = true))
        assertEquals(listOf(owner, owner.copy(closing = true)), io.commands)
        assertNull(io.marker)
        assertEquals(1, io.mode)
        assertEquals(1, io.raiseAttempts)
        assertEquals(1, io.savedOffAttempts)
        assertEquals(0, io.lowerAttempts)
    }

    @Test
    fun savedFullWakeAcrossRebootBeforeLowerClearsOwnerWithoutSettingChanges() {
        for (closing in listOf(false, true)) {
            val wake = owner.copy(closing = closing, savedFullWake = true)
            val io = FakeIo().apply { marker = wake; mode = 4; acc = false }
            assertTrue(Lifecycle(io).release(null, "next-boot"))
            assertNull(io.marker)
            assertTrue(io.commands.isEmpty())
            assertEquals(0, io.lowerAttempts)
            assertEquals(0, io.savedFullAttempts)
            assertEquals(0, io.savedOffAttempts)
            assertEquals(4, io.mode)
        }
    }

    @Test
    fun interruptedSavedFullLowerRestoresFullAfterRebootWithoutReLowering() {
        val wake = owner.copy(savedFullWake = true)
        val wakePending = wake.copy(closing = true, savedFullPending = true)
        val io = FakeIo().apply {
            mode = 4
            modeAfterLower = -1
        }
        val lifecycle = Lifecycle(io)
        assertTrue(lifecycle.start(owner.generation, owner.bootId) { true })
        assertFalse(lifecycle.release(owner.generation, owner.bootId))
        assertEquals(wakePending, io.marker)
        assertEquals(1, io.lowerAttempts)
        assertEquals(0, io.savedFullAttempts)

        // Shutdown left the setting at Off; next boot waits for ACC on and restores Full directly.
        io.mode = 1
        io.acc = false
        assertFalse(Lifecycle(io).release(null, "next-boot"))
        assertEquals(wakePending, io.marker)

        io.acc = true
        assertTrue(Lifecycle(io).release(null, "next-boot"))
        assertNull(io.marker)
        assertEquals(4, io.mode)
        assertEquals(1, io.lowerAttempts)
        assertEquals(1, io.savedFullAttempts)

        // If shutdown interrupted before Off landed (next boot reads Full), clear owner cleanly.
        val alreadyFullIo = FakeIo().apply { marker = wakePending; mode = 4; acc = true }
        assertTrue(Lifecycle(alreadyFullIo).release(null, "next-boot"))
        assertNull(alreadyFullIo.marker)
        assertEquals(0, alreadyFullIo.lowerAttempts)
        assertEquals(0, alreadyFullIo.savedFullAttempts)
    }

    @Test
    fun savedFullWakeDefersWhenDriverChangesModeAwayFromFull() {
        val wake = owner.copy(savedFullWake = true)
        val wakeClose = wake.copy(closing = true)
        val io = FakeIo().apply { marker = wake; mode = 1 }
        assertFalse(Lifecycle(io).isSelectionCurrent(owner.generation))
        assertNull(io.marker)

        for (mode in listOf(1, 2, 3)) {
            assertEquals(RESULT_INSTRUMENT_MODE_CHANGED,
                DiLink5InstrumentFullSession.savedModeDisposition(mode, wake))
            assertEquals(RESULT_INSTRUMENT_MODE_CHANGED,
                DiLink5InstrumentFullSession.savedModeDisposition(mode, wakeClose))
        }
        assertNull(DiLink5InstrumentFullSession.savedModeDisposition(4, wake))
        assertNull(DiLink5InstrumentFullSession.savedModeDisposition(4, wakeClose))
    }

    @Test
    fun savedFullWithBlankBootIdOrNonPositiveGenerationStillSucceedsWithoutOwnership() {
        val io = FakeIo().apply { mode = 4; acc = true }
        val lifecycle = Lifecycle(io)
        assertTrue(lifecycle.start(owner.generation, "") { true })
        assertTrue(lifecycle.start(0L, owner.bootId) { true })
        assertFalse(lifecycle.start(owner.generation, "") { false })
        assertTrue(io.commands.isEmpty())
        assertTrue(io.writes.isEmpty())
    }

    @Test
    fun savedFullWakeUsesSeparateJournalKeySoDowngradesLeaveSettingAlone() {
        val wake = owner.copy(savedFullWake = true)
        val wakePending = wake.copy(closing = true, savedFullPending = true)

        val offValues = ownerJournalValues(owner)
        assertEquals(owner.encode(), offValues[MARKER])
        assertEquals("", offValues[WAKE_MARKER])
        assertEquals(owner, loadOwner(JSONObject(offValues)))

        for (candidate in listOf(wake, wakePending)) {
            val wakeValues = ownerJournalValues(candidate)
            assertEquals("", wakeValues[MARKER])
            assertEquals(candidate.encode(), wakeValues[WAKE_MARKER])
            assertEquals(candidate, loadOwner(JSONObject(wakeValues)))
        }

        val clearedValues = ownerJournalValues(null)
        assertEquals("", clearedValues[MARKER])
        assertEquals("", clearedValues[WAKE_MARKER])
        assertNull(loadOwner(JSONObject(clearedValues)))
        assertNull(loadOwner(null))

        val bothSet = JSONObject()
            .put(MARKER, owner.encode())
            .put(WAKE_MARKER, wake.encode())
        assertThrows(IllegalStateException::class.java) { loadOwner(bothSet) }

        val wakeUnderOffKey = JSONObject().put(MARKER, wake.encode())
        assertThrows(IllegalStateException::class.java) { loadOwner(wakeUnderOffKey) }

        val offUnderWakeKey = JSONObject().put(WAKE_MARKER, owner.encode())
        assertThrows(IllegalStateException::class.java) { loadOwner(offUnderWakeKey) }

        val corruptWake = JSONObject().put(WAKE_MARKER, "{not-json")
        assertThrows(IllegalStateException::class.java) { loadOwner(corruptWake) }
    }

    @Test
    fun savedSimpleOpensFullAndPutsSimpleBackThroughFull() {
        val io = FakeIo().apply { mode = 2 }
        val lifecycle = Lifecycle(io)
        val simple = owner.copy(savedSimple = true)
        val simpleClose = simple.copy(closing = true)
        assertEquals(4, simple.expectedCommandCount)
        assertEquals(0, simpleClose.expectedCommandCount)

        assertTrue(lifecycle.start(owner.generation, owner.bootId) { true })
        assertEquals(simple, io.marker)
        assertTrue(lifecycle.isSelectionCurrent(owner.generation))
        assertEquals(2, io.mode)

        assertTrue(lifecycle.release(owner.generation, owner.bootId))
        assertEquals(listOf(simple, simpleClose), io.commands)
        assertEquals(listOf(simple, simpleClose, simpleClose.copy(savedOffPending = true), null), io.writes)
        assertNull(io.marker)
        assertEquals(2, io.mode)
        assertEquals(1, io.raiseAttempts)
        assertEquals(1, io.savedOffAttempts)
        assertEquals(0, io.lowerAttempts)
        assertEquals(0, io.savedFullAttempts)
    }

    @Test
    fun savedSimpleWithoutAccConfirmationDoesNotStartTemporaryFull() {
        val io = FakeIo().apply { mode = 2; acc = false }
        assertFalse(Lifecycle(io).start(owner.generation, owner.bootId) { true })
        assertTrue(io.commands.isEmpty())
        assertTrue(io.writes.isEmpty())
    }

    @Test
    fun driverSelectionDuringSavedSimpleSessionIsLeftAlone() {
        for (selected in listOf(1, 3, 4)) {
            val io = FakeIo().apply { mode = 2 }
            val lifecycle = Lifecycle(io)
            assertTrue(lifecycle.start(owner.generation, owner.bootId) { true })
            io.mode = -1
            assertFalse(lifecycle.isSelectionCurrent(owner.generation))
            assertEquals(owner.copy(savedSimple = true), io.marker)
            io.mode = selected
            assertFalse(lifecycle.isSelectionCurrent(owner.generation))
            assertNull(io.marker)
            assertTrue(lifecycle.release(owner.generation, owner.bootId))
            assertEquals(1, io.commands.size)
            assertEquals(selected, io.mode)
            assertEquals(0, io.raiseAttempts)
            assertEquals(0, io.savedOffAttempts)
        }
    }

    @Test
    fun savedSimpleAcceptsOnlySimpleAtDispatch() {
        val simple = owner.copy(savedSimple = true)
        val simpleClose = simple.copy(closing = true)
        assertNull(DiLink5InstrumentFullSession.savedModeDisposition(2, simple))
        assertNull(DiLink5InstrumentFullSession.savedModeDisposition(2, simpleClose))
        assertEquals(RESULT_INSTRUMENT_ALREADY_FULL, DiLink5InstrumentFullSession.savedModeDisposition(4, simple))
        assertEquals(RESULT_INSTRUMENT_MODE_CHANGED, DiLink5InstrumentFullSession.savedModeDisposition(4, simpleClose))
        for (mode in listOf(1, 3)) {
            assertEquals(RESULT_INSTRUMENT_MODE_CHANGED, DiLink5InstrumentFullSession.savedModeDisposition(mode, simple))
            assertEquals(RESULT_INSTRUMENT_MODE_CHANGED,
                DiLink5InstrumentFullSession.savedModeDisposition(mode, simpleClose))
        }
        assertEquals(RESULT_INSTRUMENT_GUARD_FAILED, DiLink5InstrumentFullSession.savedModeDisposition(-1, simple))
        assertEquals(RESULT_INSTRUMENT_MODE_CHANGED, DiLink5InstrumentFullSession.savedModeDisposition(2, owner))
        val reboot = simpleClose.copy(rebootRestore = true)
        assertNull(DiLink5InstrumentFullSession.savedModeDisposition(4, reboot))
        assertEquals(RESULT_INSTRUMENT_MODE_CHANGED, DiLink5InstrumentFullSession.savedModeDisposition(2, reboot))
    }

    @Test
    fun savedSimpleRaiseThatLandsElsewhereKeepsTheDriverSelectionAndAFailedRaiseRetries() {
        for (after in listOf(1, 3)) {
            val io = FakeIo().apply { mode = 2; modeAfterRaise = after }
            val lifecycle = Lifecycle(io)
            assertTrue(lifecycle.start(owner.generation, owner.bootId) { true })
            assertTrue(lifecycle.release(owner.generation, owner.bootId))
            assertNull(io.marker)
            assertEquals(after, io.mode)
            assertEquals(0, io.savedOffAttempts)
        }
        val io = FakeIo().apply { mode = 2; modeAfterRaise = 2 }
        val lifecycle = Lifecycle(io)
        assertTrue(lifecycle.start(owner.generation, owner.bootId) { true })
        assertFalse(lifecycle.release(owner.generation, owner.bootId))
        assertEquals(owner.copy(savedSimple = true, closing = true, savedOffPending = true), io.marker)
        io.modeAfterRaise = 4
        assertTrue(lifecycle.release(owner.generation, owner.bootId))
        assertNull(io.marker)
        assertEquals(2, io.mode)
        assertEquals(2, io.raiseAttempts)
        assertEquals(1, io.savedOffAttempts)
    }

    @Test
    fun previousBootSavedSimpleInFullRestoresSimpleAndOtherwiseClears() {
        val simple = owner.copy(savedSimple = true)
        val closing = simple.copy(bootId = "next-boot", closing = true, rebootRestore = true)
        val io = FakeIo().apply { marker = simple; mode = 4 }
        assertTrue(Lifecycle(io).release(null, "next-boot"))
        assertEquals(listOf(closing), io.commands)
        assertEquals(listOf(closing, closing.copy(savedOffPending = true), null), io.writes)
        assertNull(io.marker)
        assertEquals(2, io.mode)
        assertEquals(0, io.raiseAttempts)
        assertEquals(1, io.savedOffAttempts)

        for (mode in listOf(1, 2, 3)) {
            val other = FakeIo().apply { marker = simple; this.mode = mode }
            assertTrue(Lifecycle(other).release(null, "next-boot"))
            assertNull(other.marker)
            assertTrue(other.commands.isEmpty())
            assertEquals(mode, other.mode)
        }
    }

    @Test
    fun savedSimpleRoundTripsUnderItsOwnJournalKey() {
        val simple = owner.copy(savedSimple = true)
        val simplePending = simple.copy(closing = true, savedOffPending = true)
        for (candidate in listOf(simple, simplePending, simplePending.copy(rebootRestore = true))) {
            assertEquals(candidate, Owner.decode(candidate.encode()))
            val values = ownerJournalValues(candidate)
            assertEquals("", values[MARKER])
            assertEquals("", values[WAKE_MARKER])
            assertEquals(candidate.encode(), values[SIMPLE_MARKER])
            assertEquals(candidate, loadOwner(JSONObject(values)))
        }
        assertNull(Owner.decode(simple.copy(savedFullWake = true).encode()))
        assertNull(Owner.decode(simple.copy(legacyMapFocus = true).encode()))
        assertEquals("", ownerJournalValues(owner)[SIMPLE_MARKER])
        assertEquals("", ownerJournalValues(owner.copy(savedFullWake = true))[SIMPLE_MARKER])
        assertEquals("", ownerJournalValues(null)[SIMPLE_MARKER])

        assertThrows(IllegalStateException::class.java) { loadOwner(JSONObject().put(MARKER, simple.encode())) }
        assertThrows(IllegalStateException::class.java) { loadOwner(JSONObject().put(SIMPLE_MARKER, owner.encode())) }
        assertThrows(IllegalStateException::class.java) { loadOwner(JSONObject().put(SIMPLE_MARKER, "{not-json")) }
    }

    @Test
    fun ownerAnOlderBuildWroteBesideAStaleSavedSimpleWins() {
        // An older build never blanks SIMPLE_MARKER, so its own owner is the newer one.
        val simple = owner.copy(savedSimple = true)
        val wake = owner.copy(savedFullWake = true)
        assertEquals(owner, loadOwner(JSONObject().put(MARKER, owner.encode()).put(SIMPLE_MARKER, simple.encode())))
        assertEquals(wake, loadOwner(JSONObject().put(WAKE_MARKER, wake.encode()).put(SIMPLE_MARKER, simple.encode())))
        assertThrows(IllegalStateException::class.java) {
            loadOwner(JSONObject().put(MARKER, owner.encode()).put(WAKE_MARKER, wake.encode())
                .put(SIMPLE_MARKER, simple.encode()))
        }
    }

    @Test
    fun sameBootRecoveryRetainsLegacyMapFocusCleanupUntilItsCommandIsSent() {
        for (closing in listOf(false, true)) {
            val legacy = Owner.decode("""{"generation":42,"bootId":"boot-id","closing":$closing}""")
            assertEquals(owner.copy(closing = closing, legacyMapFocus = true), legacy)
            val io = FakeIo().apply { marker = legacy }
            val lifecycle = Lifecycle(io)
            val expectedClose = owner.copy(closing = true, legacyMapFocus = true)

            io.nextReply = Reply(true, false, -1, "", 0, "app_unavailable")
            assertFalse(lifecycle.release(null, owner.bootId))
            assertEquals(expectedClose, io.marker)
            assertEquals(expectedClose, Owner.decode(expectedClose.encode()))
            io.nextReply = answered(RESULT_SENT, 1)
            assertTrue(lifecycle.release(null, owner.bootId))
            assertEquals(listOf(expectedClose, expectedClose), io.commands)
            assertNull(io.marker)
        }
    }

    private class FakeIo(private val shellMode: (() -> Int)? = null) : DiLink5InstrumentFullSession.Io {
        var marker: Owner? = null
        var mode = 1
        var modeReads = 0
        var savedOffAttempts = 0
        var raiseAttempts = 0
        var lowerAttempts = 0
        var savedFullAttempts = 0
        // Null puts back the owner's saved mode.
        var modeAfterPut: Int? = null
        var modeAfterRaise = 4
        var modeAfterLower = 1
        var modeAfterFullRestore = 4
        var acc = true
        var canWrite = true
        var writeAllowed: (Owner?) -> Boolean = { true }
        var observedModeAtDispatch: Int? = null
        // Null answers with the full batch for the dispatched phase.
        var nextReply: Reply? = null
        val writes = mutableListOf<Owner?>()
        val commands = mutableListOf<Owner>()
        // Owner-less sends, never built here: a Bundle needs the framework.
        val sends = mutableListOf<List<() -> Bundle>>()

        override fun readOwner() = marker

        override fun writeOwner(owner: Owner?): Boolean {
            if (!canWrite || !writeAllowed(owner)) return false
            marker = owner
            writes += owner
            return true
        }

        override fun readMode(): Int {
            modeReads++
            return shellMode?.invoke() ?: mode
        }

        override fun raiseSavedToFull(saved: Int): Boolean {
            assertEquals(true, marker?.savedOffPending)
            assertEquals(false, marker?.rebootRestore)
            assertEquals(marker?.savedMode, saved)
            assertEquals(saved, mode)
            raiseAttempts++
            mode = modeAfterRaise
            return true
        }

        override fun restoreSavedIfFull(saved: Int): Boolean {
            assertEquals(true, marker?.savedOffPending)
            assertEquals(marker?.savedMode, saved)
            assertEquals(4, mode)
            savedOffAttempts++
            mode = modeAfterPut ?: saved
            return true
        }

        override fun lowerSavedFullToOff(): Boolean {
            assertEquals(true, marker?.savedFullPending)
            assertEquals(true, marker?.savedFullWake)
            assertEquals(4, mode)
            lowerAttempts++
            mode = modeAfterLower
            return modeAfterLower == 1
        }

        override fun restoreSavedFullIfOff(): Boolean {
            assertEquals(true, marker?.savedFullPending)
            assertEquals(true, marker?.savedFullWake)
            assertEquals(1, mode)
            savedFullAttempts++
            mode = modeAfterFullRestore
            return modeAfterFullRestore == 4
        }

        override fun accOn() = acc

        override fun dispatch(owner: Owner): Reply {
            assertEquals(marker, owner)
            commands += owner
            observedModeAtDispatch?.let { mode = it }
            val reply = nextReply ?: answered(RESULT_SENT, owner.expectedCommandCount)
            if (!reply.dispatched) return reply
            val declined = DiLink5InstrumentFullSession.savedModeDisposition(mode, owner)
            return if (declined != null) answered(declined) else reply
        }

        override fun dispatch(commands: List<() -> Bundle>): Reply {
            sends += commands
            return nextReply ?: answered(RESULT_SENT, commands.size)
        }
    }

    companion object {
        private fun answered(code: Int, sent: Int = 0) = Reply(true, true, code, "service/1", sent, "")
    }

    @Test
    fun theSizeBetweenTwoPanelLooksIsReadOnlyWhereItSaysSomething() {
        var reads = 0
        fun now(applies: Boolean, value: () -> String?) = DiLink5InstrumentFullSession.sizeNow(applies) { reads++; value() }
        // A measured build's open leaves the setting as it was: it would read as lost all the time.
        assertNull(now(applies = false) { "1" })
        assertEquals(0, reads)
        assertEquals(4, now(applies = true) { "4" })
        assertEquals(1, now(applies = true) { " 1\n" })
        assertNull(now(applies = true) { null })
        assertNull(now(applies = true) { "null" })
        assertNull(now(applies = true) { throw IllegalStateException("no settings") })
        assertEquals(5, reads)
    }

    @Test
    fun anInstrumentThatTakesStraightMessagesHearsTheSizeTwiceAndThatAMapIsOpen() {
        val size = DiLink5InstrumentFullSession.Message.SIZE
        val straight = DiLink5InstrumentFullSession.Message.SIZE_STRAIGHT
        val up = DiLink5InstrumentFullSession.Message.MAP_UP
        val focus = DiLink5InstrumentFullSession.Message.MAP_FOCUS
        assertEquals(listOf(size, straight, up, focus), DiLink5InstrumentFullSession.messages(straight = true, opens = true))
        // The owner's size going back, a step on the way, or a phone's map that keeps the cluster: the size alone.
        assertEquals(listOf(size, straight), DiLink5InstrumentFullSession.messages(straight = true, opens = false))
        // Any other HDMI car, and a Sealion 7 older than June 2026 (#1426), keeps to BYD's own request.
        for (opens in listOf(true, false)) {
            assertEquals(listOf(size), DiLink5InstrumentFullSession.messages(straight = false, opens = opens))
        }
    }
}
