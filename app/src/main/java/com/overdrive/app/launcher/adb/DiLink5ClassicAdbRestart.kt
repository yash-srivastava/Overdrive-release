package com.overdrive.app.launcher.adb

import android.content.Context
import android.os.SystemClock
import com.overdrive.app.launcher.AdbShellExecutor
import com.overdrive.app.launcher.DiLink5AdbRecoveryEscalator
import com.overdrive.app.launcher.DiLink5ClassicAdbProperties
import com.overdrive.app.launcher.DiLink5OemAdbEnableClient
import com.overdrive.app.launcher.dilink5.enable.BydManualAdbModeAuthority
import com.overdrive.app.logging.LogManager
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * DiLink 5 "restart ADB in classic mode". It switches on BYD's classic wireless
 * ADB through the head unit's settings property service (no ADB connection needed for that).
 * It then waits for port 5555 and reconnects and restarts OverDrive's helpers the same way TLS
 * recovery does.
 *
 * The owner starts it from Settings → ADB; that run also sets the two properties that survive a
 * reboot. It also runs automatically, at most once per boot, as [DiLink5ClassicAdbFallback] when
 * automatic ADB restore is on and Wi-Fi recovery can't help; that run sets only properties that
 * reset at reboot.
 * It refuses when ADB already works, while a recording is running (restarting adbd stops
 * shell-started helpers), or while another ADB recovery or classic restart is active. Call it
 * on a worker thread: it blocks for up to about a minute and a half.
 */
internal class DiLink5ClassicAdbRestart(private val gateway: Gateway) {

    enum class Outcome {
        RESTORED,
        PORT_OPEN_NOT_CONNECTED,
        PORT_STILL_CLOSED,
        NOT_VERIFIED,
        NOT_RESTARTED,
        SERVICE_UNAVAILABLE,
        DENIED,
        FAILED,
        NOT_NEEDED,
        RECORDING,
        BUSY,
        MODE_UNAVAILABLE,
    }

    /** [nothingWritten]: the property service changed nothing (a bind, lock-wait or early failure). */
    data class Result(val outcome: Outcome, val detail: String = "", val nothingWritten: Boolean = false)

    interface Gateway {
        fun diLink5Committed(): Boolean
        /** A shared connection exists or port 5555 accepts. */
        fun adbUsable(): Boolean
        fun otherRecoveryActive(): Boolean
        /**
         * True when the camera daemon reports a recording. The owner's run counts an unknown state
         * as not recording; the automatic run counts a daemon that doesn't answer as recording.
         */
        fun recording(): Boolean
        /** [stillNeeded] is re-checked once the property sequence lock is held. */
        fun requestClassic(stillNeeded: () -> Boolean): DiLink5OemAdbEnableClient.StageResult
        fun waitForPort(timeoutMs: Long): Boolean
        fun connect(): Boolean
        fun startHelpers()
        fun log(message: String) {}
    }

    fun run(): Result {
        // The Settings button and the automatic fallback use separate instances.
        val result = if (!RUNNING.compareAndSet(false, true)) {
            Result(Outcome.BUSY, "another classic restart is running")
        } else try {
            attempt()
        } catch (t: Throwable) {
            if (t is InterruptedException) Thread.currentThread().interrupt()
            Result(Outcome.FAILED, t.javaClass.simpleName)
        } finally {
            RUNNING.set(false)
        }
        gateway.log("classic ADB restart: ${result.outcome} ${result.detail}".trim())
        return result
    }

    /** The refusal [run] gives before touching anything, or null when it would go ahead. */
    fun refusal(): Outcome? = when {
        !gateway.diLink5Committed() -> Outcome.MODE_UNAVAILABLE
        gateway.adbUsable() -> Outcome.NOT_NEEDED
        gateway.otherRecoveryActive() -> Outcome.BUSY
        gateway.recording() -> Outcome.RECORDING
        else -> null
    }

    private fun attempt(): Result {
        refusal()?.let { return Result(it) }
        val stage = gateway.requestClassic { !gateway.adbUsable() }
        val portWaitMs = when (stage.outcome) {
            DiLink5OemAdbEnableClient.Outcome.VERIFIED -> PORT_WAIT_MS
            // The read-back can miss settings the firmware applies late; a short look at the port
            // keeps a working restart from being reported as a failure.
            DiLink5OemAdbEnableClient.Outcome.NOT_VERIFIED,
            DiLink5OemAdbEnableClient.Outcome.TRIGGER_STUCK -> UNVERIFIED_PORT_WAIT_MS
            DiLink5OemAdbEnableClient.Outcome.SKIPPED -> return Result(Outcome.NOT_NEEDED)
            DiLink5OemAdbEnableClient.Outcome.UNAVAILABLE,
            DiLink5OemAdbEnableClient.Outcome.TIMEOUT ->
                return Result(Outcome.SERVICE_UNAVAILABLE, stage.detail, nothingWritten = !stage.wroteAny)
            DiLink5OemAdbEnableClient.Outcome.DENIED ->
                return Result(Outcome.DENIED, stage.detail, nothingWritten = !stage.wroteAny)
            else -> return Result(
                Outcome.FAILED, stage.detail.ifEmpty { stage.outcome.name }, nothingWritten = !stage.wroteAny,
            )
        }
        if (!gateway.waitForPort(portWaitMs)) {
            return Result(
                when (stage.outcome) {
                    DiLink5OemAdbEnableClient.Outcome.VERIFIED -> Outcome.PORT_STILL_CLOSED
                    DiLink5OemAdbEnableClient.Outcome.TRIGGER_STUCK -> Outcome.NOT_RESTARTED
                    else -> Outcome.NOT_VERIFIED
                },
                stage.detail,
            )
        }
        if (!gateway.connect()) return Result(Outcome.PORT_OPEN_NOT_CONNECTED, stage.detail)
        gateway.startHelpers()
        return Result(Outcome.RESTORED, stage.detail)
    }

    private class AndroidGateway(
        private val context: Context,
        private val scope: DiLink5ClassicAdbProperties.Scope = DiLink5ClassicAdbProperties.Scope.PERSISTENT,
        /** Automatic fallback only: re-checked with "still needed" under the property lock. */
        private val automaticStillAllowed: (() -> Boolean)? = null,
    ) : Gateway {
        private val logger = LogManager.getInstance()
        private val automatic = automaticStillAllowed != null

        override fun diLink5Committed() = BydManualAdbModeAuthority.committedDiLink5RecoveryAvailable()

        // Automatic: only a refused connect is "closed"; a port that times out may be a wedged adbd.
        override fun adbUsable() = AdbShellExecutor.isConnected() ||
            if (automatic) !adbPortRefusedNow() else !AdbShellExecutor.isAdbPortClosedNow()

        override fun otherRecoveryActive(): Boolean = if (automatic) {
            // This path never touches the TLS setting: only live work counts, not a fence or a wait.
            DiLink5AdbRecoveryEscalator.isEscalationInFlight() ||
                AdbRecoveryManager.get(context).hasLocalManualRequest() ||
                DiLink5AdbRecoveryCoordinator.get(context).liveRecoveryActive()
        } else {
            DiLink5AdbRecoveryEscalator.isEscalationInFlight() ||
                AdbRecoveryManager.get(context).hasManualRecoveryOwner() ||
                DiLink5AdbRecoveryCoordinator.get(context).snapshot() != null
        }

        // Automatic: an unanswered camera status is unknown and blocks the restart.
        override fun recording() = if (automatic) {
            DiLink5OemAdbEnableClient.isCameraDaemonRecording(true) != false
        } else {
            DiLink5OemAdbEnableClient.isCameraDaemonRecording() == true
        }

        override fun requestClassic(stillNeeded: () -> Boolean): DiLink5OemAdbEnableClient.StageResult {
            // A vendor call that never returns must not hold the shared manual-ADB thread (every ADB
            // button waits on it), so it runs on its own thread with a deadline.
            val call = VENDOR_CALLS.submit<DiLink5OemAdbEnableClient.StageResult> {
                DiLink5OemAdbEnableClient.requestClassicAdbViaTsSettings(
                    context, BIND_TIMEOUT_MS, scope,
                ) { stillNeeded() && automaticStillAllowed?.invoke() != false }
            }
            return try {
                call.get(REQUEST_DEADLINE_MS, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // The call may still be running and writing.
                DiLink5OemAdbEnableClient.StageResult(
                    DiLink5OemAdbEnableClient.Outcome.TIMEOUT, "settings service did not answer", true,
                )
            }
        }

        override fun waitForPort(timeoutMs: Long): Boolean {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (true) {
                if (!AdbShellExecutor.isAdbPortClosedNow()) return true
                if (SystemClock.elapsedRealtime() >= deadline) return false
                Thread.sleep(PORT_POLL_MS)
            }
        }

        override fun connect(): Boolean {
            // Same rule as the TLS coordinator: this probe never enqueues another recovery attempt.
            // The installed connection is process-wide, so the instance is shut down afterwards.
            val shell = AdbShellExecutor(context, automaticRecoveryRequestsAllowed = false)
            return try {
                shell.installFreshAuthenticatedConnection(timeoutMs = CONNECT_TIMEOUT_MS)
            } finally {
                shell.shutdown()
            }
        }

        override fun startHelpers() {
            try {
                com.overdrive.app.ui.daemon.DaemonStartupManager.startOnBoot(context)
            } catch (e: Exception) {
                logger.warn(TAG, "helper start after classic ADB restart failed: ${e.message}")
            }
        }

        override fun log(message: String) = logger.warn(TAG, message)
    }

    companion object {
        private const val TAG = "Di5AdbRecovery"
        private const val BIND_TIMEOUT_MS = 10_000L
        /** Bind, wait for the property-sequence lock, then about 4 s of writes and settling. */
        private const val REQUEST_DEADLINE_MS = 45_000L
        internal const val PORT_WAIT_MS = 30_000L
        internal const val UNVERIFIED_PORT_WAIT_MS = 10_000L
        private const val PORT_POLL_MS = 1_000L
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val ADB_PORT = 5555
        private const val PORT_PROBE_TIMEOUT_MS = 1_000

        private val VENDOR_CALLS: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "Di5ClassicAdbVendor").apply { isDaemon = true }
        }
        private val RUNNING = AtomicBoolean(false)

        fun forContext(context: Context): DiLink5ClassicAdbRestart =
            DiLink5ClassicAdbRestart(AndroidGateway(context.applicationContext))

        /** True only when port 5555 refuses the connection; open, a timeout or any other error is false. */
        internal fun adbPortRefusedNow(): Boolean = try {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", ADB_PORT), PORT_PROBE_TIMEOUT_MS) }
            false
        } catch (_: ConnectException) {
            true
        } catch (_: Exception) {
            false
        }

        /**
         * Volatile scope only: nothing survives a reboot without the owner's tap. [stillAllowed]
         * (switch still on, not parked) is re-checked just before the first write.
         */
        fun forAutomaticFallback(context: Context, stillAllowed: () -> Boolean): DiLink5ClassicAdbRestart =
            DiLink5ClassicAdbRestart(AndroidGateway(
                context.applicationContext, DiLink5ClassicAdbProperties.Scope.VOLATILE, stillAllowed,
            ))
    }
}
