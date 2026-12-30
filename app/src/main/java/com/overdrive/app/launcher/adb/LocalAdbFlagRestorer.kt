package com.overdrive.app.launcher.adb

/**
 * Basic local recovery: read adb_enabled, require the existing
 * Settings permission, write 1, and read it back. This does not prove ADB authentication.
 */
internal class LocalAdbFlagRestorer(private val gateway: Gateway) {
    interface Gateway {
        fun readAdbEnabled(): Int?
        fun hasWriteSecureSettings(): Boolean
        fun writeAdbEnabled(): Boolean
    }

    enum class Outcome {
        ALREADY_ENABLED,
        ENABLED,
        MISSING_PERMISSION,
        READ_FAILED,
        WRITE_REJECTED,
        READBACK_FAILED,
        CANCELLED,
    }

    data class Result(
        val outcome: Outcome,
        val settingEnabled: Boolean = false,
        val writeAttempted: Boolean = false,
        /** For the log: adb_enabled before and after the write, and the failed call's exception class. */
        val before: Int? = null,
        val after: Int? = null,
        val error: String? = null,
    ) {
        /** One comma-free phrase for the log, e.g. "write refused: SecurityException (now 0)". */
        fun describe(): String = when (outcome) {
            Outcome.ALREADY_ENABLED -> "already 1"
            Outcome.ENABLED -> "write ok ($before -> 1)"
            Outcome.MISSING_PERMISSION -> "no WRITE_SECURE_SETTINGS"
            Outcome.READ_FAILED -> "read failed: ${error ?: "no value"}"
            Outcome.WRITE_REJECTED -> "write refused: ${error ?: "putInt false"} (now $after)"
            // SettingsProvider drops, with no error, a write that a user restriction forbids.
            Outcome.READBACK_FAILED ->
                if (error != null) "write sent; readback failed: $error" else "write ignored: still $after"
            Outcome.CANCELLED -> if (writeAttempted) "cancelled after write (now $after)" else "cancelled"
        }
    }

    fun restore(isCurrent: () -> Boolean): Result {
        fun current(): Boolean = try { isCurrent() } catch (_: Exception) { false }
        if (!current()) return Result(Outcome.CANCELLED)
        var readFailure: String? = null
        val prior = try { gateway.readAdbEnabled() } catch (e: Exception) {
            readFailure = e.javaClass.simpleName
            null
        } ?: return Result(Outcome.READ_FAILED, error = readFailure)
        if (!current()) return Result(Outcome.CANCELLED, before = prior)
        // Match the reference's early return: an enabled flag needs neither a write nor
        // a Settings permission. The caller performs transport verification separately.
        if (prior == 1) return Result(Outcome.ALREADY_ENABLED, settingEnabled = true, before = 1)
        val permitted = try { gateway.hasWriteSecureSettings() } catch (_: Exception) { false }
        if (!permitted) return Result(Outcome.MISSING_PERMISSION, before = prior)
        if (!current()) return Result(Outcome.CANCELLED, before = prior)
        var writeFailure: String? = null
        val accepted = try { gateway.writeAdbEnabled() } catch (e: Exception) {
            writeFailure = e.javaClass.simpleName
            false
        }
        var readbackFailure: String? = null
        val observed = try { gateway.readAdbEnabled() } catch (e: Exception) {
            readbackFailure = e.javaClass.simpleName
            null
        }
        if (!current()) {
            return Result(Outcome.CANCELLED, settingEnabled = observed == 1, writeAttempted = true,
                before = prior, after = observed, error = writeFailure ?: readbackFailure)
        }
        return when {
            !accepted -> Result(Outcome.WRITE_REJECTED, observed == 1, writeAttempted = true,
                before = prior, after = observed, error = writeFailure)
            observed != 1 -> Result(Outcome.READBACK_FAILED, writeAttempted = true,
                before = prior, after = observed, error = readbackFailure)
            else -> Result(Outcome.ENABLED, settingEnabled = true, writeAttempted = true,
                before = prior, after = 1)
        }
    }
}
