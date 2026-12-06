package com.overdrive.app.launcher

import com.overdrive.app.launcher.AdbShellExecutor.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** The daemon cards find AdbShellExecutor's English failure text inside launcher messages. */
class AdbErrorTextTest {

    @Test
    fun adbStateSentencesAreFoundInsideALauncherTemplate() {
        val prefix = "Échec du lancement : "
        val port = AdbErrorText.find("${prefix}Execution failed: ADB port not open")!!
        assertEquals(ErrorCode.ADB_PORT_CLOSED, port.code)
        assertEquals(prefix.length, port.start)
        assertEquals("${prefix}Execution failed: ADB port not open".length, port.end)

        val auth = "Execution failed: ADB auth pending - waiting for user to accept • retrying in 3 min"
        val pending = AdbErrorText.find(auth)!!
        assertEquals(ErrorCode.ADB_AUTH_PENDING, pending.code)
        assertEquals(" • retrying in 3 min", auth.substring(pending.end))
    }

    @Test
    fun deadlineMessagesKeepTheirDuration() {
        for (text in listOf(
            "Execution failed: deadline 60000ms exceeded after adb#12 (connection closed to unblock)",
            "Execution failed: deadline 60000ms exceeded before start",
            "Execution failed: deadline 60000ms exceeded (dedicated connection closed to unblock)",
        )) {
            val match = AdbErrorText.find(text)!!
            assertEquals(text, ErrorCode.DEADLINE_EXCEEDED, match.code)
            assertEquals(text, 60_000L, match.number)
            assertEquals(text, text.length, match.end)
        }
    }

    @Test
    fun prefixedFailuresKeepTheRawDetail() {
        val exit = AdbErrorText.find("Stop failed: Exit code 1: blockers_remain\n")!!
        assertEquals(ErrorCode.COMMAND_FAILED, exit.code)
        assertEquals(1L, exit.number)
        assertEquals("blockers_remain\n", exit.detail)

        val script = AdbErrorText.find("script-write failed: sh: can't create")!!
        assertEquals(ErrorCode.SCRIPT_WRITE_FAILED, script.code)
        assertEquals("sh: can't create", script.detail)

        val other = AdbErrorText.find("Execution failed: Connection refused")!!
        assertEquals(ErrorCode.EXECUTION_FAILED, other.code)
        assertEquals("Connection refused", other.detail)

        assertNull(AdbErrorText.find("Cloudflared launch timed out"))
    }

    @Test
    fun caughtExceptionsGetTheirCode() {
        assertEquals(ErrorCode.ADB_PORT_CLOSED, AdbErrorText.codeOf(Exception("ADB port not open")))
        assertEquals(ErrorCode.ADB_AUTH_PENDING,
            AdbErrorText.codeOf(Exception("ADB auth pending - waiting for user to accept")))
        assertEquals(ErrorCode.DEADLINE_EXCEEDED, AdbErrorText.codeOf(
            Exception("deadline 120000ms exceeded after adb#7 (connection closed to unblock)")))
        assertEquals(ErrorCode.EXECUTION_FAILED, AdbErrorText.codeOf(Exception()))
        assertEquals(ErrorCode.EXECUTION_FAILED, AdbErrorText.codeOf(Exception("Socket closed")))
    }

    @Test
    fun executorStillReportsTheTextsTheCardsRecognize() {
        val source = read("app/src/main/java/com/overdrive/app/launcher/AdbShellExecutor.kt")
        assertTrue(source.contains("throw Exception(\"ADB port not open\")"))
        assertTrue(source.contains("?: throw Exception(\"ADB auth pending - waiting for user to accept\")"))
        assertTrue(source.contains("throw Exception(\"deadline \${deadlineMs}ms exceeded after adb#\$seq \" +"))
        assertTrue(source.contains(
            "callback.onError(ErrorCode.COMMAND_FAILED, \"Exit code \${result.exitCode}: \${result.allOutput}\")"))
        assertTrue(source.contains(
            "callback.onError(ErrorCode.SCRIPT_WRITE_FAILED, \"script-write failed: \${writeResult.allOutput}\")"))
        assertTrue(source.contains("callback.onError(AdbErrorText.codeOf(e), \"Execution failed: \${e.message}\")"))
        assertTrue(source.contains("\"Execution failed: deadline \${deadlineMs}ms exceeded before start\")"))
    }

    private fun read(relativePath: String): String {
        var current: Path? = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize()
        while (current != null) {
            for (candidate in listOf(current.resolve(relativePath),
                    current.resolve(relativePath.removePrefix("app/")))) {
                if (Files.isRegularFile(candidate)) {
                    return String(Files.readAllBytes(candidate), Charsets.UTF_8).replace("\r\n", "\n")
                }
            }
            current = current.parent
        }
        throw AssertionError("Could not locate repository file: $relativePath")
    }
}
