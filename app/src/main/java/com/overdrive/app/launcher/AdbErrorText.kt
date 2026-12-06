package com.overdrive.app.launcher

import android.content.Context
import com.overdrive.app.R
import com.overdrive.app.launcher.AdbShellExecutor.ErrorCode
import com.overdrive.app.util.AppLocaleContext

/**
 * App-language text for the failures [AdbShellExecutor] reports. Launchers pass its English
 * text on through callbacks that carry only text, and match on it, so the daemon cards find
 * that text in the message they show and replace it with the text for its [ErrorCode].
 */
object AdbErrorText {

    /** One [AdbShellExecutor] failure inside a message: its English text runs from [start] to [end]. */
    internal class Match(
        val code: ErrorCode,
        val start: Int,
        val end: Int,
        val number: Long = 0L,
        val detail: String = "",
    )

    private const val EXECUTION_FAILED = "Execution failed: "
    private const val SCRIPT_WRITE_FAILED = "script-write failed: "
    // The two messages AdbShellExecutor.acquireConnection throws.
    private const val PORT_CLOSED = "ADB port not open"
    private const val AUTH_PENDING = "ADB auth pending - waiting for user to accept"
    private val EXIT_CODE = Regex("""Exit code (-?\d+): """)
    private val DEADLINE = Regex(
        """deadline (\d+)ms exceeded(?: after adb#\d+)?(?: before start| \((?:dedicated )?connection closed to unblock\))?"""
    )

    /** Code of a failure caught around a command, from the exception's message. Never throws. */
    fun codeOf(e: Exception): ErrorCode = try {
        find(EXECUTION_FAILED + e.message)?.code ?: ErrorCode.EXECUTION_FAILED
    } catch (_: RuntimeException) {
        ErrorCode.EXECUTION_FAILED
    }

    /** The first [AdbShellExecutor] failure text in [text], or null when there is none. */
    internal fun find(text: String): Match? = listOfNotNull(
        text.indexOf(EXECUTION_FAILED).takeIf { it >= 0 }?.let { executionFailure(text, it) },
        EXIT_CODE.find(text)?.let {
            Match(ErrorCode.COMMAND_FAILED, it.range.first, text.length,
                number = it.groupValues[1].toLongOrNull() ?: 0L,
                detail = text.substring(it.range.last + 1))
        },
        text.indexOf(SCRIPT_WRITE_FAILED).takeIf { it >= 0 }?.let {
            Match(ErrorCode.SCRIPT_WRITE_FAILED, it, text.length,
                detail = text.substring(it + SCRIPT_WRITE_FAILED.length))
        },
    ).minByOrNull { it.start }

    private fun executionFailure(text: String, start: Int): Match {
        val from = start + EXECUTION_FAILED.length
        if (text.startsWith(PORT_CLOSED, from)) {
            return Match(ErrorCode.ADB_PORT_CLOSED, start, from + PORT_CLOSED.length)
        }
        if (text.startsWith(AUTH_PENDING, from)) {
            return Match(ErrorCode.ADB_AUTH_PENDING, start, from + AUTH_PENDING.length)
        }
        val deadline = DEADLINE.find(text, from)
        if (deadline != null && deadline.range.first == from) {
            return Match(ErrorCode.DEADLINE_EXCEEDED, start, deadline.range.last + 1,
                number = deadline.groupValues[1].toLongOrNull() ?: 0L)
        }
        return Match(ErrorCode.EXECUTION_FAILED, start, text.length, detail = text.substring(from))
    }

    /** [text] with its [AdbShellExecutor] failure in the app language; any other text is unchanged. */
    fun localize(context: Context, text: String): String = try {
        val match = find(text)
        if (match == null) text else {
            val strings = AppLocaleContext.of(context)
            val localized = when (match.code) {
                ErrorCode.ADB_PORT_CLOSED -> strings.getString(R.string.adb_error_port_closed)
                ErrorCode.ADB_AUTH_PENDING -> strings.getString(R.string.adb_error_auth_pending)
                ErrorCode.DEADLINE_EXCEEDED -> strings.getString(
                    R.string.adb_error_deadline, ((match.number + 999L) / 1000L).toInt())
                ErrorCode.COMMAND_FAILED -> strings.getString(
                    R.string.adb_error_exit_code, match.number.toInt(), match.detail)
                ErrorCode.SCRIPT_WRITE_FAILED ->
                    strings.getString(R.string.adb_error_script_write_failed, match.detail)
                ErrorCode.EXECUTION_FAILED ->
                    strings.getString(R.string.adb_error_execution_failed, match.detail)
            }
            text.substring(0, match.start) + localized + text.substring(match.end)
        }
    } catch (_: RuntimeException) {
        text
    }
}
