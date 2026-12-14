package com.overdrive.app.byd.can

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

class AdasCanStateTest {
    @get:Rule val temp = TemporaryFolder()
    private val logs = ArrayList<String>()
    private val state = AdasCanState { synchronized(logs) { logs += it } }

    @Test
    fun anEmptyStateHasNoFields() {
        assertEquals(AdasCanSnapshot(5, null, null, null, null, null, null, null, emptyList(), emptySet()), state.snapshot(5))
        assertNull(state.blindSpotLevels(5))
        assertNull(state.accState(5))
        assertEquals(-1, AdasCanSnapshot.EMPTY.bsdLeft)
        assertEquals(-1, AdasCanSnapshot.EMPTY.bsdRight)
    }

    @Test
    fun repeatedReportsRefreshEveryFieldWithoutMutatingPriorSnapshots() {
        feedEverything(at = 100)
        val before = state.snapshot(100)
        feedEverything(at = 900)
        val after = state.snapshot(900)
        val priorFields = listOf(before.sign, before.signState, before.acc, before.ldw,
            before.iccEngaged, before.laneLeft, before.laneRight, before.bsd) + before.targets
        val latestFields = listOf(after.sign, after.signState, after.acc, after.ldw,
            after.iccEngaged, after.laneLeft, after.laneRight, after.bsd) + after.targets
        assertTrue(priorFields.all { it?.atMs == 100L })
        assertTrue(latestFields.all { it?.atMs == 900L })
        assertEquals(priorFields.map { it?.value }, latestFields.map { it?.value })
        state.accept(frame(0x418, 0, Bits().put(8, 2, 1).put(10, 2, 2)), 950)
        assertEquals(BlindSpotLevels(1, 2), state.snapshot(950).bsd!!.value)
        assertEquals(BlindSpotLevels(2, -1), before.bsd!!.value)
        assertEquals(BlindSpotLevels(2, -1), after.bsd!!.value)
        state.clearReadings()
        assertEquals(2, before.targets.size)
        assertTrue(state.snapshot(950).targets.isEmpty())
        assertNull(state.snapshot(950).bsd)
    }

    @Test
    fun eachFieldExpiresAfterItsOwnWindow() {
        feedEverything(at = 0)
        val windows = mapOf<String, Long>("targets" to 1_000, "bsd" to 1_000, "lanes" to 1_500,
            "acc" to 3_000, "ldw" to 3_000, "icc" to 3_000, "sign" to 3_000)
        for ((field, window) in windows) {
            assertTrue("$field fresh at its limit", present(state.snapshot(window), field))
            assertTrue("$field stale after it", !present(state.snapshot(window + 1), field))
        }
        assertNotNull(state.blindSpotLevels(1_000))
        assertNull(state.blindSpotLevels(1_001))
        assertNotNull(state.accState(3_000))
        assertNull(state.accState(3_001))
    }

    @Test
    fun fieldsCarryTheirValueTimeAgeAndSource() {
        feedEverything(at = 100)
        val snapshot = state.snapshot(400)
        assertEquals(Fresh(90, 100, 300, AdasCanSource.TSR), snapshot.sign)
        assertEquals(Fresh(AccState(true, 3, 110f, 2, 2), 100, 300, AdasCanSource.ACC), snapshot.acc)
        assertEquals(Fresh(LaneDeparture(left = true, right = false), 100, 300, AdasCanSource.LANE_STATE), snapshot.ldw)
        assertEquals(Fresh(true, 100, 300, AdasCanSource.LANE_STATE), snapshot.iccEngaged)
        assertEquals(LaneLineType.SOLID, snapshot.laneLeft!!.value.type)
        assertEquals(1.75f, snapshot.laneLeft!!.value.offsetM, 1e-4f)
        assertEquals(AdasCanSource.LANES, snapshot.laneLeft!!.source)
        assertEquals(-1.75f, snapshot.laneRight!!.value.offsetM, 1e-4f)
        assertEquals(Fresh(BlindSpotLevels(2, -1), 100, 300, AdasCanSource.BLIND_SPOT), snapshot.bsd)
        assertEquals(2, snapshot.bsdLeft)
        assertEquals(-1, snapshot.bsdRight)
        val targets = snapshot.targets
        assertEquals(listOf(TargetSlot.AHEAD, TargetSlot.BEHIND), targets.map { it.value.slot })
        assertEquals(listOf(AdasCanSource.FRONT_TARGETS, AdasCanSource.REAR_TARGETS), targets.map { it.source })
        assertEquals(TargetClass.TRUCK, targets[0].value.cls)
        assertEquals(0.5f, targets[0].value.x, 1e-4f)
        assertEquals(25f, targets[0].value.y, 1e-4f)
        assertTrue(targets[0].value.primary)
        assertEquals(300, targets[0].ageMs)
    }

    @Test
    fun theShownTrafficSignWinsOverTheLimitReport() {
        state.accept(frame(0x237, 0, Bits().put(38, 5, 13)), 0)
        state.accept(frame(0x2b4, 0, Bits().put(24, 8, 19).put(5, 3, 2)), 0)
        assertEquals(Fresh(90, 0, 10, AdasCanSource.TSR), state.snapshot(10).sign)

        state.accept(frame(0x2b4, 0, Bits().put(24, 8, 19).put(5, 3, 0)), 20)
        assertEquals(Fresh(60, 0, 30, AdasCanSource.LIMIT), state.snapshot(30).sign)
        // Fresh but showing no sign: readers can tell a withdrawn sign from a silent camera.
        assertEquals(Fresh(0, 20, 10, AdasCanSource.TSR), state.snapshot(30).signState)
        assertNull(state.snapshot(3_021).signState)

        state.accept(frame(0x2b4, 0, Bits().put(24, 8, 19).put(5, 3, 1)), 40)
        assertEquals(1, state.snapshot(50).signState!!.value)
        state.demote(AdasCanGroup.SIGN, "test")
        assertNull(state.snapshot(50).signState)
        state.endIgnitionCycle()
        state.accept(frame(0x2b4, 0, Bits().put(24, 8, 19).put(5, 3, 1)), 40)
        assertEquals(AdasCanSource.TSR, state.snapshot(3_040).sign!!.source)
        assertNull(state.snapshot(3_041).sign)

        state.accept(frame(0x237, 0, Bits().put(38, 5, 0)), 3_100)
        state.accept(frame(0x2b4, 0, Bits().put(24, 8, 28).put(5, 3, 1)), 3_100)
        assertNull(state.snapshot(3_200).sign)
    }

    @Test
    fun legacyReportsNeverReplaceAFreshCurrentReading() {
        state.accept(frame(0x295, 2, Bits().put(0, 8, 2).put(8, 8, 120).put(40, 11, 300).put(20, 4, 1)), 0)
        state.accept(frame(0x374, 2, Bits().put(0, 8, 2).put(8, 8, 100).put(16, 8, 150).put(44, 4, 2)), 500)
        val kept = state.snapshot(600).targets.single()
        assertEquals(TargetClass.CAR, kept.value.cls)
        assertEquals(AdasCanSource.FRONT_TARGETS, kept.source)

        state.accept(frame(0x374, 2, Bits().put(0, 8, 2).put(8, 8, 100).put(16, 8, 150).put(44, 4, 2)), 1_001)
        val legacy = state.snapshot(1_100).targets.single()
        assertEquals(TargetClass.TRUCK, legacy.value.cls)
        assertEquals(50f, legacy.value.y, 1e-4f)
        assertEquals(AdasCanSource.FRONT_TARGETS_LEGACY, legacy.source)

        state.accept(frame(0x297, 1, Bits().put(0, 8, 1).put(8, 2, 2).put(12, 12, 2560)), 2_000)
        state.accept(frame(0x34b, 0, Bits().put(0, 2, 1).put(4, 12, 2048).put(2, 2, 1).put(16, 12, 1536)), 2_100)
        val snapshot = state.snapshot(2_200)
        assertEquals(LaneLineType.DASHED, snapshot.laneLeft!!.value.type)
        assertEquals(AdasCanSource.LANES, snapshot.laneLeft!!.source)
        assertEquals(AdasCanSource.LANES_LEGACY, snapshot.laneRight!!.source)
        assertEquals(-2f, snapshot.laneRight!!.value.offsetM, 1e-4f)
    }

    @Test
    fun emptySlotsHideTheirTargetAndUnknownClassesAreCounted() {
        state.accept(frame(0x291, 1, Bits().put(0, 8, 1).put(8, 8, 150).put(16, 11, 120).put(48, 4, 4)), 0)
        assertEquals(TargetSlot.REAR_LEFT, state.snapshot(10).targets.single().value.slot)
        state.accept(frame(0x291, 1, Bits().put(0, 8, 1).put(48, 4, 0)), 20)
        assertTrue(state.snapshot(30).targets.isEmpty())
        state.accept(frame(0x291, 3, Bits().put(0, 8, 3).put(48, 4, 9)), 40)
        state.accept(frame(0x291, 2, Bits().put(0, 8, 2).put(48, 4, 12)), 40)
        assertTrue(state.snapshot(50).targets.isEmpty())
        assertEquals((1 shl 9) or (1 shl 12), state.drainUnknownClasses())
        assertEquals(0, state.drainUnknownClasses())
    }

    @Test
    fun cruiseActiveAgainstAnUnlitLampDemotesCanCruiseForTheCycle() {
        state.accept(frame(0x32d, 0, Bits().put(44, 4, 4).put(0, 9, 200)), 0)
        for (t in longArrayOf(0, 1_000, 2_000, 3_000)) state.noteAccLamp(true, 0, t)
        assertNotNull(state.snapshot(3_000).acc)
        // Lit on two checks in a row: the lamps have proven themselves.
        state.noteAccLamp(true, 1, 3_400)
        state.noteAccLamp(true, 1, 3_500)
        for (t in longArrayOf(4_000, 5_000, 6_000, 7_000)) state.noteAccLamp(true, 0, t)
        state.noteAccLamp(true, Int.MIN_VALUE, 7_500)
        for (t in longArrayOf(8_000, 9_000, 12_000, 13_000, 14_000, 15_000)) state.noteAccLamp(true, 0, t)
        assertTrue(state.demotions().isEmpty())
        state.noteAccLamp(true, 0, 16_000)
        state.noteAccLamp(true, 0, 17_000)

        state.accept(frame(0x32d, 0, Bits().put(44, 4, 4).put(0, 9, 200)), 17_000)
        val snapshot = state.snapshot(17_100)
        assertNull(snapshot.acc)
        assertNull(state.accState(17_100))
        assertEquals(setOf(AdasCanGroup.ACC), snapshot.demoted)
        assertEquals(1, logs.count { it.startsWith("Distrusting CAN ACC") })

        state.endIgnitionCycle()
        state.accept(frame(0x32d, 0, Bits().put(44, 4, 4).put(0, 9, 200)), 20_000)
        assertNotNull(state.snapshot(20_100).acc)
        assertTrue(state.snapshot(20_100).demoted.isEmpty())
        assertEquals(1, logs.count { it.startsWith("Trust restored for CAN ACC") })
    }

    @Test
    fun aCruiseLampThatNeverLightsNeverDemotesCanCruise() {
        // Field log 2026-12-02 (DiLink 3): CAN reported cruise while every cruise register stayed 0 for the whole drive.
        var t = 0L
        while (t <= 60_000L) {
            state.accept(frame(0x32d, 0, Bits().put(44, 4, 4).put(0, 9, 200)), t)
            state.noteAccLamp(true, 0, t)
            t += 1_000L
        }
        assertTrue(state.demotions().isEmpty())
        assertFalse(state.cruiseLampsProven())
        assertEquals(100f, state.snapshot(60_000).acc!!.value.setKmh)
        assertEquals(1, logs.count { it.startsWith("CAN cruise active for over 3 s with cruise lamps not proven") })
        assertTrue(logs.none { it.startsWith("Distrusting") })

        // A single lit reading is no proof: it could be a stray value from a register that is otherwise dead.
        state.noteAccLamp(true, 1, 61_000)
        for (at in longArrayOf(62_000, 63_000, 64_000, 65_000, 66_000)) state.noteAccLamp(true, 0, at)
        assertTrue(state.demotions().isEmpty())
        // Lit on two checks in a row it is proven, and lamps that stay off then contradict the report.
        state.noteAccLamp(true, 1, 67_000)
        state.noteAccLamp(true, 1, 68_000)
        assertTrue(state.cruiseLampsProven())
        assertEquals(1, logs.count { it.startsWith("Cruise lamps proven") })
        for (at in longArrayOf(69_000, 70_000, 71_000, 72_000)) state.noteAccLamp(true, 0, at)
        assertTrue(state.demotions().isEmpty())
        state.noteAccLamp(true, 0, 73_000)
        assertEquals(setOf(AdasCanGroup.ACC), state.demotions().keys)

        // The proof outlives the cycle: the next one checks the report from its first second.
        state.endIgnitionCycle()
        assertTrue(state.demotions().isEmpty())
        for (at in longArrayOf(80_000, 81_000, 82_000, 83_000)) state.noteAccLamp(true, 0, at)
        assertTrue(state.demotions().isEmpty())
        state.noteAccLamp(true, 0, 84_000)
        assertEquals(setOf(AdasCanGroup.ACC), state.demotions().keys)
        assertEquals(1, logs.count { it.startsWith("Cruise lamps proven") })
    }

    @Test
    fun aProofOnDiskArmsTheLampCheckInTheNextDaemonLifeOnTheSameFirmware() {
        val file = File(temp.root, CruiseLampProof.FILE_NAME)
        var build = "byd/di3/1.0"
        val firstLogs = ArrayList<String>()
        val first = AdasCanState(CruiseLampProof(file) { build }) { firstLogs += it }
        first.noteAccLamp(true, 1, 0)
        first.noteAccLamp(true, 1, 1_000)
        assertTrue(first.cruiseLampsProven())
        assertEquals(1, firstLogs.count { it.startsWith("Cruise lamps proven") })
        assertEquals(CruiseLampProof.stamp("byd/di3/1.0"), file.readText().trim())

        // A new daemon life on the same firmware starts proven: off for over 3 s demotes at once.
        val second = AdasCanState(CruiseLampProof(file) { build }) {}
        assertTrue(second.cruiseLampsProven())
        for (at in longArrayOf(0, 1_000, 2_000, 3_000, 4_000)) second.noteAccLamp(true, 0, at)
        assertEquals(setOf(AdasCanGroup.ACC), second.demotions().keys)

        // A firmware update starts over, as the dead-register car always is: CAN cruise stays trusted.
        build = "byd/di3/1.1"
        val updated = AdasCanState(CruiseLampProof(file) { build }) {}
        assertFalse(updated.cruiseLampsProven())
        for (at in longArrayOf(0, 1_000, 2_000, 3_000, 4_000, 5_000)) updated.noteAccLamp(true, 0, at)
        assertTrue(updated.demotions().isEmpty())
        // No build to key it by, or no file: proven for this life only.
        val unkeyed = CruiseLampProof(file) { null }
        assertFalse(unkeyed.proven())
        assertTrue(unkeyed.confirm())
        assertTrue(unkeyed.proven())
        assertFalse(unkeyed.confirm())
        assertEquals(CruiseLampProof.stamp("byd/di3/1.0"), file.readText().trim())
        val unwritable = CruiseLampProof(File(File(temp.root, "missing"), CruiseLampProof.FILE_NAME)) { build }
        assertTrue(unwritable.confirm())
        assertTrue(unwritable.proven())
    }

    @Test
    fun lampsThatStopWorkingOnTheSameBuildLoseTheirProof() {
        val file = File(temp.root, CruiseLampProof.FILE_NAME)
        file.writeText(CruiseLampProof.stamp("b1") + "\n")
        val car = AdasCanState(CruiseLampProof(file) { "b1" }) { logs += it }
        assertTrue(car.cruiseLampsProven())
        // CAN cruise with the lamps off is distrusted after 3 s, as before, and the lamp check carries on.
        var t = 0L
        while (t < AdasCanState.DISARM_MS) {
            car.noteAccLamp(true, 0, t)
            t += 1_000L
        }
        assertEquals(setOf(AdasCanGroup.ACC), car.demotions().keys)
        assertTrue(car.cruiseLampsProven())
        // 30 s with no lamp lit: they no longer work, so their proof goes, from disk too. This cycle keeps its demotion.
        car.noteAccLamp(true, 0, AdasCanState.DISARM_MS)
        assertFalse(car.cruiseLampsProven())
        assertFalse(file.exists())
        car.noteAccLamp(true, 0, AdasCanState.DISARM_MS + 1_000L)
        assertEquals(1, logs.count { it.startsWith("Cruise lamps no longer proven") })
        assertEquals(setOf(AdasCanGroup.ACC), car.demotions().keys)
        // The next ignition starts unproven, and so does the next daemon life: CAN decides.
        car.endIgnitionCycle()
        for (at in 100_000L..110_000L step 1_000L) car.noteAccLamp(true, 0, at)
        assertTrue(car.demotions().isEmpty())
        assertFalse(CruiseLampProof(file) { "b1" }.proven())
    }

    @Test
    fun aReportStuckOnAfterRealCruiseOrUnknownLampsKeepTheProof() {
        state.noteAccLamp(true, 1, 0)
        state.noteAccLamp(true, 1, 1_000)
        assertTrue(state.cruiseLampsProven())
        // The driver cancels, but the report stays on: the episode began with a lamp lit, so it is the report that is wrong.
        for (at in 2_000L..62_000L step 1_000L) state.noteAccLamp(true, 0, at)
        assertTrue(state.cruiseLampsProven())
        assertEquals(setOf(AdasCanGroup.ACC), state.demotions().keys)
        // Lamps that do not answer say nothing either way.
        state.noteAccLamp(false, 0, 63_000)
        for (at in 64_000L..100_000L step 1_000L) state.noteAccLamp(true, Int.MIN_VALUE, at)
        assertTrue(state.cruiseLampsProven())
        assertTrue(logs.none { it.startsWith("Cruise lamps no longer proven") })
    }

    @Test
    fun aProofFromAnotherLampReaderStartsOver() {
        val file = File(temp.root, CruiseLampProof.FILE_NAME)
        file.writeText(CruiseLampProof.stamp("b1", reader = CruiseLampProof.READER_VERSION - 1) + "\n")
        assertFalse(CruiseLampProof(file) { "b1" }.proven())
        file.writeText(CruiseLampProof.stamp("b1") + "\n")
        assertTrue(CruiseLampProof(file) { "b1" }.proven())
        assertEquals("reader ${CruiseLampProof.READER_VERSION}, build b1", CruiseLampProof.stamp(" b1\n"))
        // Withdrawn once; where the folder refuses the delete, the record is overwritten, so it never loads again.
        val dir = temp.newFolder("locked")
        val locked = File(dir, CruiseLampProof.FILE_NAME)
        locked.writeText(CruiseLampProof.stamp("b1") + "\n")
        dir.setWritable(false)
        try {
            val stuck = CruiseLampProof(locked) { "b1" }
            assertTrue(stuck.proven())
            assertTrue(stuck.disarm())
            assertFalse(stuck.disarm())
            assertFalse(CruiseLampProof(locked) { "b1" }.proven())
        } finally {
            dir.setWritable(true)
        }
    }

    @Test
    fun aDroppedHoldKeepsAFrameStoredWhileTheDropWasDecided() {
        state.accept(frame(0x2b4, 0, Bits().put(24, 8, 17).put(5, 3, 1)), 1_000)
        state.accept(frame(0x237, 0, Bits().put(38, 5, 13)), 1_000)
        // A check whose first add was at 5 s drops the readings from before it...
        assertTrue(state.clearSignsBefore(5_000))
        assertNull(state.snapshot(6_000, tsrOnChange = true, limitOnChange = true).sign)
        assertFalse(state.clearSignsBefore(5_000))
        // ...but not a frame stored from then on, which answered it while the drop was being decided.
        state.accept(frame(0x2b4, 0, Bits().put(24, 8, 21).put(5, 3, 1)), 5_000)
        assertFalse(state.clearSignsBefore(5_000))
        assertEquals(100, state.snapshot(6_000, tsrOnChange = true).sign!!.value)
    }

    @Test
    fun anOnChangeSignIsHeldUntilItsNextFrameForAtMostTenMinutes() {
        state.accept(frame(0x2b4, 0, Bits().put(24, 8, 17).put(5, 3, 1)), 1_000)
        for (later in longArrayOf(10_000, 60_000, 5 * 60_000)) {
            assertEquals("$later ms", Fresh(80, 1_000, later, AdasCanSource.TSR), state.snapshot(1_000 + later, tsrOnChange = true).sign)
            assertEquals(1, state.snapshot(1_000 + later, tsrOnChange = true).signState!!.value)
        }
        assertNotNull(state.snapshot(1_000 + AdasCanState.SIGN_HOLD_MS, tsrOnChange = true).sign)
        assertNull(state.snapshot(1_001 + AdasCanState.SIGN_HOLD_MS, tsrOnChange = true).sign)
        assertNull(state.snapshot(1_001 + AdasCanState.SIGN_HOLD_MS, tsrOnChange = true).signState)
        // A periodic report's reading still expires with its frames.
        assertNotNull(state.snapshot(4_000).sign)
        assertNull(state.snapshot(4_001).sign)
        assertNull(state.snapshot(4_001).signState)

        // The next frame replaces the reading: a withdrawn sign stays withdrawn, its state held as the sign was.
        state.accept(frame(0x2b4, 0, Bits().put(24, 8, 17).put(5, 3, 0)), 100_000)
        assertNull(state.snapshot(400_000, tsrOnChange = true).sign)
        assertEquals(Fresh(0, 100_000, 300_000, AdasCanSource.TSR), state.snapshot(400_000, tsrOnChange = true).signState)
        // The limit report holds on its own delivery.
        state.accept(frame(0x237, 0, Bits().put(38, 5, 13)), 100_000)
        assertNull(state.snapshot(400_000, tsrOnChange = true).sign)
        assertEquals(Fresh(60, 100_000, 300_000, AdasCanSource.LIMIT), state.snapshot(400_000, limitOnChange = true).sign)

        state.clearSigns()
        assertNull(state.snapshot(100_001, tsrOnChange = true, limitOnChange = true).sign)
        assertNull(state.snapshot(100_001, tsrOnChange = true).signState)
        state.accept(frame(0x2b4, 0, Bits().put(24, 8, 17).put(5, 3, 1)), 200_000)
        state.demote(AdasCanGroup.SIGN, "test")
        assertNull(state.snapshot(200_100, tsrOnChange = true).sign)
        assertNull(state.snapshot(200_100, tsrOnChange = true).signState)
    }

    @Test
    fun aWarningAgainstAnIdleBlindSpotStateDemotesCanBlindSpot() {
        state.accept(frame(0x418, 0, Bits().put(8, 2, 1)), 0)
        var t = 0L
        while (t <= 3_000) {
            state.noteBlindSpotAggregate(true, 1, t)
            t += 250
        }
        assertNotNull(state.blindSpotLevels(900))
        state.noteBlindSpotAggregate(true, 2, 3_100)
        state.noteBlindSpotAggregate(true, 0, 3_200)
        state.noteBlindSpotAggregate(false, 1, 3_300)
        state.noteBlindSpotAggregate(true, 1, 3_400)
        state.noteBlindSpotAggregate(true, Int.MIN_VALUE, 3_500)
        state.noteBlindSpotAggregate(true, 1, 3_600)
        state.noteBlindSpotAggregate(true, 1, 5_000)
        state.noteBlindSpotAggregate(true, 1, 7_000)
        assertTrue(state.demotions().isEmpty())
        t = 7_000
        while (t <= 10_500) {
            state.noteBlindSpotAggregate(true, 0, t)
            t += 500
        }
        state.accept(frame(0x418, 0, Bits().put(8, 2, 1)), 10_000)
        assertNull(state.blindSpotLevels(10_100))
        assertNull(state.snapshot(10_100).bsd)
        assertEquals(setOf(AdasCanGroup.BSD), state.demotions().keys)
        state.clearReadings()
        state.accept(frame(0x418, 0, Bits().put(8, 2, 1)), 11_000)
        assertNull(state.blindSpotLevels(11_100))
    }

    @Test
    fun anOnChangeBlindSpotIsHeldForTenSecondsOnlyThroughTheReading() {
        state.accept(frame(0x418, 0, Bits().put(8, 2, 2)), 0)
        val levels = BlindSpotLevels(2, 0)
        assertEquals(BlindSpotReading(levels, held = false), state.blindSpotReading(1_000, onChange = true))
        assertEquals(BlindSpotReading(levels, held = true), state.blindSpotReading(1_001, onChange = true))
        assertEquals(BlindSpotReading(levels, held = true), state.blindSpotReading(10_000, onChange = true))
        assertNull(state.blindSpotReading(10_001, onChange = true))
        assertNull(state.blindSpotReading(1_001, onChange = false))
        assertNull(state.blindSpotLevels(1_001))
        assertNull(state.snapshot(1_001).bsd)
        state.demote(AdasCanGroup.BSD, "test")
        assertNull(state.blindSpotReading(500, onChange = true))
    }

    @Test
    fun aHeldWarningEndsWithItsOccupancyEpisodeButAHeldClearStays() {
        state.accept(frame(0x418, 0, Bits().put(8, 2, 1)), 0)
        state.noteBlindSpotState(2, 0)
        assertEquals(BlindSpotReading(BlindSpotLevels(1, 0), held = true), state.blindSpotReading(2_000, onChange = true))
        state.noteBlindSpotState(1, 3_000)
        assertEquals(BlindSpotReading(BlindSpotLevels(-1, 0), held = true), state.blindSpotReading(3_000, onChange = true))
        state.noteBlindSpotState(2, 4_000)
        assertEquals(BlindSpotLevels(-1, 0), state.blindSpotReading(4_000, onChange = true)!!.levels)

        state.accept(frame(0x418, 0, Bits().put(8, 2, 2).put(10, 2, 1)), 5_000)
        assertEquals(BlindSpotReading(BlindSpotLevels(2, 1), held = false), state.blindSpotReading(5_500, onChange = true))
        state.noteBlindSpotState(0, 6_000)
        assertNull(state.blindSpotReading(6_001, onChange = true))
        assertEquals(BlindSpotLevels(2, 1), state.blindSpotLevels(5_900))
    }

    @Test
    fun aReadInFlightAcrossAFrameNeverEndsThatFramesEpisode() {
        state.accept(frame(0x418, 0, Bits().put(8, 2, 1)), 1_000)
        state.noteBlindSpotState(1, 990)
        state.noteBlindSpotState(1, 1_049)
        assertEquals(BlindSpotLevels(1, 0), state.blindSpotReading(3_000, onChange = true)!!.levels)
        state.noteBlindSpotState(1, 1_050)
        assertEquals(BlindSpotLevels(-1, 0), state.blindSpotReading(3_000, onChange = true)!!.levels)
    }

    @Test
    fun aSingleUnknownReadNeverEndsAnEpisode() {
        state.accept(frame(0x418, 0, Bits().put(8, 2, 2)), 0)
        state.noteBlindSpotState(Int.MIN_VALUE, 100)
        assertEquals(BlindSpotLevels(2, 0), state.blindSpotReading(2_000, onChange = true)!!.levels)
        state.noteBlindSpotState(2, 200)
        state.noteBlindSpotState(3, 300)
        assertEquals(BlindSpotLevels(2, 0), state.blindSpotReading(2_000, onChange = true)!!.levels)
        state.noteBlindSpotState(Int.MIN_VALUE, 400)
        assertEquals(BlindSpotLevels(-1, 0), state.blindSpotReading(2_000, onChange = true)!!.levels)
    }

    @Test
    fun snapshotsAreImmutableAndSafeAgainstConcurrentFrames() {
        feedEverything(at = 0)
        val snapshot = state.snapshot(10)
        try {
            @Suppress("UNCHECKED_CAST")
            (snapshot.targets as MutableList<Fresh<AdasTarget>>).clear()
            fail("targets must be read-only")
        } catch (expected: UnsupportedOperationException) {
        }
        try {
            @Suppress("UNCHECKED_CAST")
            (snapshot.demoted as MutableSet<AdasCanGroup>).add(AdasCanGroup.SIGN)
            fail("demotions must be read-only")
        } catch (expected: UnsupportedOperationException) {
        }
        val failure = AtomicReference<Throwable>()
        val start = CountDownLatch(1)
        val writer = Thread {
            start.await()
            try {
                for (i in 0 until 20_000) {
                    val mux = 1 + i % 4
                    state.accept(frame(0x295, mux, Bits().put(0, 8, mux).put(20, 4, 1).put(40, 11, i % 1600)), i.toLong())
                }
            } catch (t: Throwable) {
                failure.set(t)
            }
        }
        writer.start()
        start.countDown()
        repeat(5_000) { state.snapshot(it.toLong() * 4).targets.size }
        writer.join()
        assertNull(failure.get())
        assertEquals(4, state.snapshot(20_000).targets.size)
    }

    @Test
    fun lateReportsWithholdEveryReadingAndTheBlindSpotCheckUntilTheyCatchUp() {
        var at = 0L
        var counter = 0
        val sign = frame(0x2b4, 0, Bits().put(24, 8, 19).put(5, 3, 1))
        val ahead = frame(0x295, 2, Bits().put(0, 8, 2).put(8, 8, 125).put(40, 11, 350).put(20, 4, 2).put(19, 1, 1))
        fun blindSpot(t: Long) = state.accept(frame(0x418, 0, Bits().put(8, 2, 1).put(52, 4, counter++ and 0xF)), t)
        // On time, every 50 ms, long enough for the counter to be trusted.
        repeat(60) { at += 50; blindSpot(at) }
        state.accept(sign, at)
        state.accept(ahead, at)
        assertEquals(1, state.snapshot(at, tsrOnChange = true).targets.size)
        assertNotNull(state.snapshot(at, tsrOnChange = true).sign)
        assertNotNull(state.blindSpotLevels(at))
        assertEquals(0L, state.lagMs())

        // The queue falls behind: every frame still arrives, in order, but every 100 ms.
        repeat(40) {
            at += 100
            blindSpot(at)
            state.accept(ahead, at)
            // The car's own blind-spot state reads idle meanwhile: late frames must not distrust CAN for the ignition.
            state.noteBlindSpotAggregate(canWarns = true, aggregate = 1, nowMs = at)
        }
        assertTrue(state.lagging())
        assertEquals(2_000.0, state.lagMs().toDouble(), 100.0)
        val late = state.snapshot(at, tsrOnChange = true)
        assertTrue(late.targets.isEmpty())
        assertNull(late.sign)
        assertNull(late.bsd)
        assertNull(state.blindSpotLevels(at))
        assertNull(state.blindSpotReading(at, onChange = false))
        assertTrue(late.demoted.isEmpty())
        assertEquals(1, logs.count { it.startsWith("CAN reports arrive ") && it.endsWith(" s after the car sent them: every reading is withheld until they catch up") })

        // The queue drains, frames 10 ms apart: under half a second late, the readings come back.
        repeat(45) { at += 10; blindSpot(at) }
        assertFalse(state.lagging())
        state.accept(ahead, at)
        assertEquals(1, state.snapshot(at, tsrOnChange = true).targets.size)
        assertNotNull(state.snapshot(at, tsrOnChange = true).sign)
        assertEquals(1, logs.count { it.startsWith("CAN reports on time again after ") })
        assertTrue(logs.none { it.startsWith("Distrusting") })

        // The ignition ends: nothing is withheld at the next start.
        repeat(40) { at += 100; blindSpot(at) }
        assertTrue(state.lagging())
        state.endIgnitionCycle()
        assertFalse(state.lagging())
        assertEquals(0L, state.lagMs())
    }

    private fun feedEverything(at: Long) {
        state.accept(frame(0x2b4, 0, Bits().put(24, 8, 19).put(5, 3, 1)), at)
        state.accept(frame(0x32d, 0, Bits().put(44, 4, 3).put(0, 9, 220).put(13, 3, 2)), at)
        state.accept(frame(0x316, 0, Bits().put(4, 2, 3).put(34, 2, 0).put(36, 3, 3)), at)
        state.accept(frame(0x297, 1, Bits().put(0, 8, 1).put(8, 2, 1).put(12, 12, 2496)), at)
        state.accept(frame(0x297, 2, Bits().put(0, 8, 2).put(8, 2, 2).put(12, 12, 1600)), at)
        state.accept(frame(0x418, 0, Bits().put(8, 2, 2).put(10, 2, 3)), at)
        state.accept(frame(0x295, 2, Bits().put(0, 8, 2).put(8, 8, 125).put(40, 11, 350).put(20, 4, 2).put(19, 1, 1)), at)
        state.accept(frame(0x291, 2, Bits().put(0, 8, 2).put(8, 8, 120).put(16, 11, 150).put(48, 4, 1)), at)
    }

    private fun present(snapshot: AdasCanSnapshot, field: String): Boolean = when (field) {
        "targets" -> snapshot.targets.isNotEmpty()
        "bsd" -> snapshot.bsd != null
        "lanes" -> snapshot.laneLeft != null && snapshot.laneRight != null
        "acc" -> snapshot.acc != null
        "ldw" -> snapshot.ldw != null
        "icc" -> snapshot.iccEngaged != null
        "sign" -> snapshot.sign != null
        else -> error(field)
    }

    private class Bits {
        val bytes = ByteArray(8)
        fun put(start: Int, length: Int, value: Int): Bits {
            for (i in 0 until length) {
                val bit = start + i
                if ((value shr i) and 1 == 1) bytes[bit / 8] = (bytes[bit / 8].toInt() or (1 shl (bit % 8))).toByte()
            }
            return this
        }
    }

    private fun frame(id: Int, mux: Int, bits: Bits): ByteArray =
        byteArrayOf((id ushr 24).toByte(), (id ushr 16).toByte(), (id ushr 8).toByte(), id.toByte(), mux.toByte(), 0) + bits.bytes
}
