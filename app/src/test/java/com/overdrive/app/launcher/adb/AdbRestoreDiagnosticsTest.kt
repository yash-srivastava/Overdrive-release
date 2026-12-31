package com.overdrive.app.launcher.adb

import org.junit.Assert.*
import org.junit.Test

class AdbRestoreDiagnosticsTest {
    private class Fixture {
        var daemonUp = false
        var now = 0L
        val delivered = mutableListOf<String>()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val log = AdbRestoreDiagnostics(
            send = { line -> daemonUp.also { up -> if (up) delivered.add(line) } },
            schedule = { delay, task -> scheduled.add(delay to task) },
            nowMs = { now },
            stamp = { "t$now" },
        )

        /** Runs the tasks queued so far, as one turn of the executor would. */
        fun tick() {
            val ready = scheduled.toList()
            scheduled.clear()
            ready.forEach { it.second() }
        }
    }

    @Test fun linesWaitWhileTheDaemonIsDownAndArriveInOrder() {
        val f = Fixture()
        f.log.add("write ok (0 -> 1)")
        f.tick()
        assertTrue(f.delivered.isEmpty())
        assertEquals(AdbRestoreDiagnostics.RETRY_MS, f.scheduled.single().first)
        f.now = 5_000
        f.log.add("write refused: SecurityException (now 0)")
        assertEquals(1, f.scheduled.size)
        f.daemonUp = true
        f.tick()
        assertEquals(
            listOf("[t0] write ok (0 -> 1)", "[t5000] write refused: SecurityException (now 0)"),
            f.delivered,
        )
        assertTrue(f.scheduled.isEmpty())
    }

    @Test fun theSameOutcomeWithinAMinuteIsOneFlap() {
        val f = Fixture().apply { daemonUp = true }
        f.log.add("no WRITE_SECURE_SETTINGS")
        f.tick()
        f.now = AdbRestoreDiagnostics.REPEAT_MS - 1
        f.log.add("no WRITE_SECURE_SETTINGS")
        f.tick()
        f.now = AdbRestoreDiagnostics.REPEAT_MS
        f.log.add("no WRITE_SECURE_SETTINGS")
        f.tick()
        assertEquals(
            listOf("[t0] no WRITE_SECURE_SETTINGS", "[t60000] no WRITE_SECURE_SETTINGS"),
            f.delivered,
        )
    }

    @Test fun deliveryStopsAfterItsRetryWindowAndAKickResumesIt() {
        val f = Fixture()
        f.log.add("write ignored: still 0")
        repeat(AdbRestoreDiagnostics.MAX_FAILURES) { f.tick() }
        assertTrue(f.scheduled.isEmpty())
        f.log.kick()
        assertEquals(1, f.scheduled.size)
        f.daemonUp = true
        f.tick()
        assertEquals(listOf("[t0] write ignored: still 0"), f.delivered)
        f.log.kick()
        assertTrue(f.scheduled.isEmpty())
    }

    @Test fun onlyTheNewestLinesWaitWhileTheDaemonStaysDown() {
        val f = Fixture()
        for (attempt in 1..AdbRestoreDiagnostics.MAX_PENDING + 2) {
            f.now = attempt * AdbRestoreDiagnostics.REPEAT_MS
            f.log.add("attempt $attempt")
        }
        f.daemonUp = true
        f.tick()
        assertEquals((3..AdbRestoreDiagnostics.MAX_PENDING + 2).map { "[t${it * 60_000}] attempt $it" }, f.delivered)
    }
}
