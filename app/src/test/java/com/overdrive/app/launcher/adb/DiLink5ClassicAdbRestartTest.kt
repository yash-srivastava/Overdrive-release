package com.overdrive.app.launcher.adb

import com.overdrive.app.launcher.DiLink5OemAdbEnableClient
import com.overdrive.app.launcher.DiLink5OemAdbEnableClient.Outcome as Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiLink5ClassicAdbRestartTest {

    private class FakeGateway(
        var committed: Boolean = true,
        var usable: Boolean = false,
        var otherRecovery: Boolean = false,
        var recordingNow: Boolean = false,
        var stage: Stage = Stage.VERIFIED,
        var portOpens: Boolean = true,
        var connects: Boolean = true,
        var throwOnRequest: Boolean = false,
    ) : DiLink5ClassicAdbRestart.Gateway {
        var requests = 0
        val waits = mutableListOf<Long>()
        var connectAttempts = 0
        var helperStarts = 0
        var stillNeededSeen: Boolean? = null
        val logs = mutableListOf<String>()

        override fun diLink5Committed() = committed
        override fun adbUsable() = usable
        override fun otherRecoveryActive() = otherRecovery
        override fun recording() = recordingNow
        override fun requestClassic(stillNeeded: () -> Boolean): DiLink5OemAdbEnableClient.StageResult {
            requests++
            if (throwOnRequest) throw IllegalStateException("boom")
            stillNeededSeen = stillNeeded()
            return DiLink5OemAdbEnableClient.StageResult(stage, "detail")
        }
        override fun waitForPort(timeoutMs: Long): Boolean {
            waits += timeoutMs
            return portOpens
        }
        override fun connect(): Boolean {
            connectAttempts++
            return connects
        }
        override fun startHelpers() {
            helperStarts++
        }
        override fun log(message: String) {
            logs += message
        }
    }

    private fun run(gateway: FakeGateway) = DiLink5ClassicAdbRestart(gateway).run().outcome

    @Test fun refusalsHappenBeforeAnyServiceCall() {
        val cases = listOf(
            FakeGateway(committed = false) to DiLink5ClassicAdbRestart.Outcome.MODE_UNAVAILABLE,
            FakeGateway(usable = true) to DiLink5ClassicAdbRestart.Outcome.NOT_NEEDED,
            FakeGateway(otherRecovery = true) to DiLink5ClassicAdbRestart.Outcome.BUSY,
            FakeGateway(recordingNow = true) to DiLink5ClassicAdbRestart.Outcome.RECORDING,
        )
        for ((gateway, expected) in cases) {
            assertEquals(expected, run(gateway))
            assertEquals(0, gateway.requests)
            assertEquals(0, gateway.helperStarts)
        }
    }

    @Test fun verifiedOpenPortAndConnectionRestoresAndStartsHelpersOnce() {
        val gateway = FakeGateway()
        assertEquals(DiLink5ClassicAdbRestart.Outcome.RESTORED, run(gateway))
        assertEquals(listOf(DiLink5ClassicAdbRestart.PORT_WAIT_MS), gateway.waits)
        assertEquals(1, gateway.connectAttempts)
        assertEquals(1, gateway.helperStarts)
        // The in-lock re-check asks whether ADB is still unusable.
        assertEquals(true, gateway.stillNeededSeen)
    }

    @Test fun portThatStaysClosedIsReportedAndNothingConnects() {
        val gateway = FakeGateway(portOpens = false)
        assertEquals(DiLink5ClassicAdbRestart.Outcome.PORT_STILL_CLOSED, run(gateway))
        assertEquals(0, gateway.connectAttempts)
        assertEquals(0, gateway.helperStarts)
    }

    @Test fun openPortWithoutAConnectionDoesNotStartHelpers() {
        val gateway = FakeGateway(connects = false)
        assertEquals(DiLink5ClassicAdbRestart.Outcome.PORT_OPEN_NOT_CONNECTED, run(gateway))
        assertEquals(0, gateway.helperStarts)
    }

    @Test fun unverifiedReadBackStillGetsAShortPortCheck() {
        val opens = FakeGateway(stage = Stage.NOT_VERIFIED)
        assertEquals(DiLink5ClassicAdbRestart.Outcome.RESTORED, run(opens))
        assertEquals(listOf(DiLink5ClassicAdbRestart.UNVERIFIED_PORT_WAIT_MS), opens.waits)

        val closed = FakeGateway(stage = Stage.NOT_VERIFIED, portOpens = false)
        assertEquals(DiLink5ClassicAdbRestart.Outcome.NOT_VERIFIED, run(closed))

        val stuck = FakeGateway(stage = Stage.TRIGGER_STUCK, portOpens = false)
        assertEquals(DiLink5ClassicAdbRestart.Outcome.NOT_RESTARTED, run(stuck))
        assertEquals(0, stuck.helperStarts)
    }

    @Test fun serviceOutcomesMapWithoutWaitingForThePort() {
        val cases = mapOf(
            Stage.SKIPPED to DiLink5ClassicAdbRestart.Outcome.NOT_NEEDED,
            Stage.UNAVAILABLE to DiLink5ClassicAdbRestart.Outcome.SERVICE_UNAVAILABLE,
            Stage.TIMEOUT to DiLink5ClassicAdbRestart.Outcome.SERVICE_UNAVAILABLE,
            Stage.DENIED to DiLink5ClassicAdbRestart.Outcome.DENIED,
            Stage.FAILED to DiLink5ClassicAdbRestart.Outcome.FAILED,
            Stage.SENT to DiLink5ClassicAdbRestart.Outcome.FAILED,
        )
        for ((stage, expected) in cases) {
            val gateway = FakeGateway(stage = stage)
            assertEquals(expected, run(gateway))
            assertTrue(gateway.waits.isEmpty())
            assertEquals(0, gateway.helperStarts)
        }
    }

    @Test fun anUnexpectedErrorIsReportedAndLoggedNotSwallowed() {
        val gateway = FakeGateway(throwOnRequest = true)
        val result = DiLink5ClassicAdbRestart(gateway).run()
        assertEquals(DiLink5ClassicAdbRestart.Outcome.FAILED, result.outcome)
        assertEquals("IllegalStateException", result.detail)
        assertFalse(gateway.logs.isEmpty())
        assertEquals(0, gateway.helperStarts)
    }
}
