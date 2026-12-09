package com.overdrive.app.monitor

import com.overdrive.app.byd.bodywork.BodyworkConstants.*
import com.overdrive.app.monitor.Sealion7WirelessProjectionPolicy.Action.*
import com.overdrive.app.monitor.Sealion7WirelessProjectionPolicy.Receiver.*
import org.junit.Assert.*
import org.junit.Test

class Sealion7WirelessProjectionPolicyTest {
    private val policy = Sealion7WirelessProjectionPolicy.forVehicle("dilink5", "sealion7", "user")!!
    private val history = DiLink5IgnitionEvidence.History()

    // Same four car_service rows consumed by DiLink5IgnitionEvidence, times expressed in ms here.
    private fun row(id: String, ms: Long, value: Int, count: Long = ms) =
        "event count:$count, lastEvent:Property:0x2140$id,status: 0,timestamp:${ms * 1_000_000}," +
            "zone:0x0,floatValues: [],int32Values: [$value],int64Values: []"

    private fun ignition(ms: Long, power: Int, ready: Int, brake: Boolean = false) {
        val rows = listOf(row("500f", ms, power), row("5065", ms, ready), row("5091", ms, ready),
            row("3a05", ms, if (brake) 1 else 0, if (brake) 2L else 1L))
        val sample = DiLink5IgnitionEvidence.parse(rows.joinToString("\n"), ms * 1_000_000, null)
        policy.observeIgnition(history.admit(sample))
    }

    // In order: defaults, OFF only, remote only, both.
    private fun expect(offOnly: Boolean, remoteOnly: Boolean, both: Boolean) {
        assertEquals(NONE, policy.action(ELIGIBLE))
        assertEquals(offOnly, policy.action(ELIGIBLE, whileOff = true) == WITHHOLD_WIRELESS)
        assertEquals(remoteOnly, policy.action(ELIGIBLE, duringRemoteHeating = true) == WITHHOLD_WIRELESS)
        assertEquals(both, policy.action(ELIGIBLE, whileOff = true, duringRemoteHeating = true) == WITHHOLD_WIRELESS)
    }

    @Test fun requiresExplicitDiLink5Sealion7Selection() {
        for (source in listOf(null, "unset", "auto", "legacy")) {
            assertNull(Sealion7WirelessProjectionPolicy.forVehicle("dilink5", "sealion7", source))
        }
        assertNull(Sealion7WirelessProjectionPolicy.forVehicle("dilink5", "seal", "user"))
        assertNull(Sealion7WirelessProjectionPolicy.forVehicle("default", "sealion7", "user"))
    }

    @Test fun genuineOffSurvivesDoorAndAmbiguousWakeUntilDriverStart() {
        expect(false, false, false)
        ignition(100, 1, 0)
        policy.observeDoor(AREA_FRONT_DRIVER, STATE_CLOSED, 105)
        policy.observeDoor(AREA_FRONT_DRIVER, STATE_OPEN, 110)
        ignition(113, 3, 0) // IVI waking, incoherent tuple.
        ignition(114, 3, 1) // READY alone cannot distinguish remote from local.
        expect(true, false, true)
        ignition(115, 3, 1, brake = true)
        expect(false, false, false)
        ignition(116, 3, 1)
        expect(false, false, false)
    }

    @Test fun localStartOnEntryRequiresIndependentConfirmation() {
        ignition(100, 1, 0)
        policy.observeDoor(AREA_FRONT_DRIVER, STATE_CLOSED, 105)
        policy.observeDoor(AREA_FRONT_DRIVER, STATE_OPEN, 110)
        expect(true, false, true)
        policy.onConfirmedLocalStart(111)
        expect(false, false, false)
        ignition(200, 1, 0)
        policy.onConfirmedLocalStart(111)
        expect(true, false, true)
    }

    @Test fun shiftingToParkAndUnlockingAloneNeverChangeTheHold() {
        fun parkAndUnlock(ms: Long) {
            val dump = row("6407", ms, 1) + "\n" + row("4627", ms, 1)
            policy.observeIgnition(history.admit(DiLink5IgnitionEvidence.parse(dump, ms * 1_000_000, null)))
        }
        policy.onConfirmedLocalStart(90)
        parkAndUnlock(95)
        expect(false, false, false)
        ignition(100, 1, 0)
        parkAndUnlock(110)
        expect(true, false, true)
        policy.onConfirmedRemoteStart(120)
        parkAndUnlock(130)
        expect(true, true, true)
    }

    @Test fun remoteWakeThenEntryAndShutdownForAllOptionCombinations() {
        ignition(100, 1, 0)
        expect(true, false, true)
        policy.onConfirmedRemoteStart(201)
        ignition(201, 3, 1)
        expect(true, true, true)
        // Unlock is a different collector event. Relocking or opening a lid supplies no cabin edge.
        for (area in listOf(AREA_TRUNK, AREA_HOOD, AREA_FUEL_CAP)) {
            policy.observeDoor(area, STATE_CLOSED, 203)
            policy.observeDoor(area, STATE_OPEN, 204)
        }
        expect(true, true, true)
        policy.observeDoor(AREA_REAR_RIGHT, STATE_CLOSED, 205)
        policy.observeDoor(AREA_REAR_RIGHT, STATE_OPEN, 206)
        expect(true, false, false)
        policy.observeDoor(AREA_REAR_RIGHT, STATE_CLOSED, 207)
        policy.onConfirmedRemoteStart(201) // Same episode replayed.
        expect(true, false, false)
        ignition(211, 3, 1, brake = true)
        expect(false, false, false)
        ignition(300, 1, 0)
        policy.onConfirmedRemoteStart(201)
        expect(true, false, true)
        policy.onConfirmedRemoteStart(401)
        expect(true, true, true)
    }

    @Test fun allFourCabinDoorsCanReleaseRemoteHold() {
        for (area in listOf(AREA_FRONT_DRIVER, AREA_FRONT_PASSENGER, AREA_REAR_LEFT, AREA_REAR_RIGHT)) {
            val fresh = Sealion7WirelessProjectionPolicy.forVehicle("dilink5", "sealion7", "user")!!
            fresh.onConfirmedRemoteStart(100)
            fresh.observeDoor(area, STATE_CLOSED, 101)
            fresh.observeDoor(area, STATE_OPEN, 102)
            assertEquals(RELEASE_OWN_HOLD, fresh.action(HELD_BY_POLICY, duringRemoteHeating = true))
        }
    }

    @Test fun delayedShutdownSnapshotCannotUndoRemoteWakeOrForgetOffOnlyRule() {
        policy.onConfirmedRemoteStart(200)
        ignition(100, 1, 0)
        policy.observeDoor(AREA_FRONT_PASSENGER, STATE_CLOSED, 201)
        policy.observeDoor(AREA_FRONT_PASSENGER, STATE_OPEN, 202)
        expect(true, false, false)
    }

    @Test fun polledOpeningAcrossWakeIsAmbiguousButTimestampedBodyworkEdgeCanReleaseImmediately() {
        policy.observeDoor(AREA_REAR_LEFT, STATE_CLOSED, 99)
        policy.onConfirmedRemoteStart(100)
        policy.observeDoor(AREA_REAR_LEFT, STATE_OPEN, 101)
        policy.onDoorEdge(AREA_TRUNK, STATE_OPEN, 102)
        policy.onDoorEdge(AREA_FRONT_DRIVER, STATE_OPEN, 98)
        policy.onDoorEdge(AREA_FRONT_DRIVER, STATE_CLOSED, 103)
        expect(false, true, true)
        policy.onDoorEdge(AREA_FRONT_DRIVER, STATE_OPEN, 104)
        expect(false, false, false)
    }

    @Test fun coldOpenOldDoorEdgesAndDuplicatesCannotReleaseANewRemoteEpisode() {
        policy.observeDoor(AREA_REAR_LEFT, STATE_CLOSED, 20)
        policy.observeDoor(AREA_REAR_LEFT, STATE_OPEN, 30)
        policy.onConfirmedRemoteStart(100)
        policy.observeDoor(AREA_REAR_LEFT, STATE_OPEN, 110)
        policy.observeDoor(AREA_FRONT_DRIVER, STATE_OPEN, 120)
        policy.observeDoor(AREA_FRONT_DRIVER, 255, 121)
        policy.observeDoor(AREA_FRONT_DRIVER, STATE_CLOSED, 119)
        policy.observeDoor(AREA_FRONT_DRIVER, STATE_OPEN, 122)
        expect(false, true, true)
        policy.observeDoor(AREA_FRONT_DRIVER, STATE_CLOSED, 130)
        policy.observeDoor(AREA_FRONT_DRIVER, STATE_OPEN, 131)
        expect(false, false, false)
    }

    @Test fun recoveryAndOptOutCanOnlyReleaseThatReceiversOwnHold() {
        // A restart yields no live power evidence. Keep an existing hold pending reconciliation.
        assertEquals(NONE, policy.action(HELD_BY_POLICY, whileOff = true))
        assertEquals(RELEASE_OWN_HOLD, policy.action(HELD_BY_POLICY))
        ignition(100, 1, 0)
        assertEquals(WITHHOLD_WIRELESS, policy.action(ELIGIBLE, whileOff = true))
        assertEquals(NONE, policy.action(LEAVE_ALONE, whileOff = true))
        assertEquals(NONE, policy.action(HELD_BY_POLICY, whileOff = true))
        policy.onConfirmedLocalStart(150)
        assertEquals(RELEASE_OWN_HOLD, policy.action(HELD_BY_POLICY, whileOff = true))
        assertEquals(NONE, policy.action(LEAVE_ALONE, whileOff = true))
        assertEquals(NONE, policy.action(ELIGIBLE, whileOff = true))
    }
}
