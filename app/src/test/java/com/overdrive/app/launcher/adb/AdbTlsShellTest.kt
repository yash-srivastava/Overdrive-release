package com.overdrive.app.launcher.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A shell command over wireless debugging: its output and exit status come back in one stream. */
class AdbTlsShellTest {
    private val command = "pidof byd_cam_daemon"
    /** What the shell prints last for exit status [code], taken from the wrapped command itself. */
    private fun exitLine(code: Int): String {
        val format = AdbTlsShell.wrap(command).substringAfter("printf '").substringBefore("'")
        return format.replace("\\n", "\n").replace("%d", code.toString())
    }

    @Test fun theCommandRunsInItsOwnShellSoAnExitInItStillReports() {
        assertTrue(AdbTlsShell.wrap(command).startsWith("(\n$command\n)\n"))
    }

    @Test fun outputAndExitStatusAreToldApart() {
        assertEquals(AdbTlsShell.Response("4711\n", 0), AdbTlsShell.parse(("4711\n" + exitLine(0)).toByteArray()))
        assertEquals("no newline of its own", AdbTlsShell.Response("4711", 1), AdbTlsShell.parse(("4711" + exitLine(1)).toByteArray()))
        assertEquals(AdbTlsShell.Response("", 127), AdbTlsShell.parse(exitLine(127).toByteArray()))
        assertEquals("ü ok", AdbTlsShell.parse(("ü ok" + exitLine(0)).toByteArray()).output)
    }

    @Test fun aShellThatWasKilledHasNoExitStatus() {
        assertEquals(AdbTlsShell.Response("half", -1), AdbTlsShell.parse("half".toByteArray()))
    }

    @Test fun onlyTheExitLineEndsTheStream() {
        val line = exitLine(0).toByteArray()
        assertTrue(AdbTlsShell.endsWithExitLine("output".toByteArray() + line))
        assertFalse(AdbTlsShell.endsWithExitLine(line + "more".toByteArray()))
        assertFalse(AdbTlsShell.endsWithExitLine("__OD_TLS_EXIT_guess_0__\n".toByteArray()))
        assertFalse(AdbTlsShell.endsWithExitLine(ByteArray(0)))
    }
}
