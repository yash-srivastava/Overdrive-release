package com.overdrive.app.ui.daemon

import com.overdrive.app.ui.model.DaemonStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class DaemonCallbackTest {
    private class Recorder : DaemonCallback {
        val events = mutableListOf<String>()
        override fun onStatusChanged(status: DaemonStatus, message: String) {
            events.add("$status:$message")
        }
        override fun onError(error: String) {
            events.add("error:$error")
        }
    }

    @Test
    fun startReportsProgressAndResolvesSuccessMessageAtCompletion() {
        val recorder = Recorder()
        var message = "before"
        val callback = recorder.startCallback(message = { message })
        callback.onLog("starting")
        message = "after"
        callback.onLaunched()
        callback.onError("failed")
        assertEquals(listOf("STARTING:starting", "RUNNING:after", "error:failed"), recorder.events)
    }

    @Test
    fun silentStartIgnoresProgressButStillReportsOutcome() {
        val recorder = Recorder()
        val callback = recorder.startCallback(message = { "Running" }, reportProgress = false)
        callback.onLog("starting")
        callback.onLaunched()
        callback.onError("failed")
        assertEquals(listOf("RUNNING:Running", "error:failed"), recorder.events)
    }

    @Test
    fun stopPreservesBothExistingFailurePolicies() {
        for (legacy in listOf(false, true)) {
            val recorder = Recorder()
            val callback = recorder.stopCallback("Stopped", reportFailureAsStopped = legacy)
            callback.onLog("stopping")
            callback.onLaunched()
            callback.onError("failed")
            val failure = if (legacy) "STOPPED:Stopped" else "error:failed"
            assertEquals(listOf("STOPPED:Stopped", failure), recorder.events)
        }
    }

    @Test
    fun probeKeepsWhitespaceAndFailureSemantics() {
        val results = mutableListOf<Boolean>()
        val callback = runningProbeCallback { results.add(it) }
        callback.onLog("  ")
        callback.onLog(" 123 ")
        callback.onLaunched()
        callback.onError("failed")
        assertEquals(listOf(false, true, false), results)
    }
}
