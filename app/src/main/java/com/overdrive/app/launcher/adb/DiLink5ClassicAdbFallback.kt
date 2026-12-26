package com.overdrive.app.launcher.adb

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.overdrive.app.camera.dilink5.DiLink5Platform
import com.overdrive.app.launcher.AdbShellExecutor
import com.overdrive.app.launcher.DiLink5OemAdbEnableClient
import com.overdrive.app.logging.LogManager
import com.overdrive.app.power.AdbRecoveryLease
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * DiLink 5's automatic route to ADB without Wi-Fi, behind the automatic restore switch. When port
 * 5555 has stayed closed for [SETTLE_MS] despite the normal restore, and there is no validated
 * Wi-Fi (or TLS recovery is unavailable, already failed, or held back by the default-on limits in
 * this process), it runs [DiLink5ClassicAdbRestart] at most once per boot, in the volatile scope
 * only: nothing it writes survives a reboot. A refusal (recording or unknown camera status,
 * another recovery, ADB usable) changes nothing and is checked again after [RECHECK_MS].
 *
 * The port watch feeds it cheap observations; every read and the restart run on its own thread.
 */
internal object DiLink5ClassicAdbFallback {
    private const val TAG = "Di5AdbRecovery"

    /**
     * Longer than BYD's second ADB switch-off (~18 s after boot) plus the watch's re-apply
     * spacing, so firmware where the normal restore reopens 5555 never gets an adbd restart; and
     * time for Wi-Fi to join and validate, so a known network tries the TLS route first.
     */
    internal const val SETTLE_MS = 90_000L
    internal const val RECHECK_MS = 60_000L
    private const val UNKNOWN_BOOT = "unknown-boot"
    /** Attempts that wrote nothing may retry this many times per process before the claim stays. */
    private const val MAX_UNWRITTEN_RETRIES = 3

    /** [DiLink5ClassicAdbRestart.run] outcomes that changed nothing. */
    private val NOT_STARTED = setOf(
        DiLink5ClassicAdbRestart.Outcome.MODE_UNAVAILABLE,
        DiLink5ClassicAdbRestart.Outcome.NOT_NEEDED,
        DiLink5ClassicAdbRestart.Outcome.BUSY,
        DiLink5ClassicAdbRestart.Outcome.RECORDING,
    )

    private val logger = LogManager.getInstance()
    private val evaluating = AtomicBoolean(false)
    // The streak fields are written by the port-watch thread only.
    @Volatile private var closedSinceMs = -1L
    @Volatile private var nextCheckMs = 0L
    @Volatile private var finished = false
    @Volatile private var unwrittenRetries = 0
    @Volatile private var lastNote: String? = null
    private val executor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "Di5ClassicAdbFallback").apply { isDaemon = true }
        }
    }

    /** A new port watch starts a new closed streak. */
    fun onPortWatchStarted() {
        closedSinceMs = -1L
    }

    fun onPortOpenObservation() {
        closedSinceMs = -1L
    }

    /** Port seen closed after the watch's normal restore request. Never blocks. DiLink 5 mode only. */
    fun onPortClosedObservation(context: Context) {
        if (finished || !DiLink5Platform.isSelected()) return
        val now = SystemClock.elapsedRealtime()
        val since = closedSinceMs.takeIf { it >= 0L } ?: now.also { closedSinceMs = it }
        if (now - since < SETTLE_MS || now < nextCheckMs) return
        if (!evaluating.compareAndSet(false, true)) return
        nextCheckMs = now + RECHECK_MS
        val app = context.applicationContext ?: context
        try {
            executor.execute {
                try {
                    evaluate(app)
                } catch (t: Throwable) {
                    note("waiting: ${t.javaClass.simpleName}")
                } finally {
                    evaluating.set(false)
                }
            }
        } catch (t: Throwable) {
            evaluating.set(false)
        }
    }

    private fun evaluate(context: Context) {
        val reason = eligibleReason(context) ?: return
        val restart = DiLink5ClassicAdbRestart.forAutomaticFallback(context) { stillAllowed(context) }
        restart.refusal()?.let { note("waiting: ${refusalText(it)}"); return }
        val store = DiLink5AdbRecoveryStateStore(context)
        val boot = AdbRecoveryLease.currentBootId().takeIf { it != UNKNOWN_BOOT }
        val prior = boot?.let { store.classicFallbackBoot() }
        if (boot != null && prior == boot) {
            finish("skipped: already ran on this boot")
            return
        }
        // Claimed first, so a process that dies during the restart can't repeat it on this boot.
        if (boot != null && !store.setClassicFallbackBoot(boot)) {
            note("waiting: boot claim not saved")
            return
        }
        val result = restart.run()
        if (result.outcome in NOT_STARTED) {
            if (boot != null) try { store.setClassicFallbackBoot(prior) } catch (_: Exception) {}
            note("waiting: ${refusalText(result.outcome)}")
            return
        }
        // Nothing written (bind, lock wait, early failure): give the claim back so a passing fault can
        // retry later this boot, a few times. DENIED keeps it: a refusal is likely permanent.
        if (result.nothingWritten && result.outcome != DiLink5ClassicAdbRestart.Outcome.DENIED &&
            unwrittenRetries < MAX_UNWRITTEN_RETRIES
        ) {
            unwrittenRetries++
            if (boot != null) try { store.setClassicFallbackBoot(prior) } catch (_: Exception) {}
            logger.warn(TAG, "DI5: classic ADB fallback ($reason, volatile): ${result.outcome} " +
                "(nothing written, retrying later) ${result.detail}".trim())
            return
        }
        finished = true
        logger.warn(TAG, "DI5: classic ADB fallback ($reason, volatile): ${result.outcome} ${result.detail}".trim())
    }

    /** Why the restart may run now, or null after noting why it waits. Every wait is checked again. */
    private fun eligibleReason(context: Context): String? {
        if (Application.getProcessName() != context.packageName) return finish("skipped: not the main process")
        if (!stillAllowed(context)) return note("waiting: automatic restore off or parked")
        val authority = AdbRecoveryAuthority.current()
        if (authority == null || AdbRecoveryAuthority.isLocalOnly(authority)) {
            return note("waiting: no DiLink 5 mode authority")
        }
        if (!DiLink5OemAdbEnableClient.isClassicAdbServiceAvailable(context)) {
            return note("waiting: BYD settings service unavailable")
        }
        if (AdbShellExecutor.isConnected() || AdbShellExecutor.isAuthPending() ||
            !DiLink5ClassicAdbRestart.adbPortRefusedNow()
        ) return note("waiting: ADB reachable or port 5555 not refusing")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return "TLS unavailable before Android 11"
        val network = DiLink5AdbRecoveryDiscovery(context).currentNetwork() ?: return "no Wi-Fi"
        val coordinator = DiLink5AdbRecoveryCoordinator.get(context)
        coordinator.automaticTlsFailure()?.let { return "TLS failed: $it" }
        if (coordinator.automaticTlsHeldBack(network.id)) return "TLS write held back"
        return note("waiting: validated Wi-Fi, TLS not failed")
    }

    private fun refusalText(outcome: DiLink5ClassicAdbRestart.Outcome): String =
        if (outcome == DiLink5ClassicAdbRestart.Outcome.RECORDING) "recording or camera status unknown"
        else outcome.name

    /** The switch's effective value (on by default on DiLink 5) and the parked gate. */
    private fun stillAllowed(context: Context): Boolean = try {
        DiLink5AdbAutomaticRecoveryGate.allowed() &&
            DiLink5AdbRecoveryCoordinator.get(context).recoverySettingsSnapshot()?.automaticRestore == true
    } catch (_: Exception) {
        false
    }

    private fun finish(message: String): String? {
        finished = true
        return note(message)
    }

    /** Each distinct reason once, so a refusal that repeats every [RECHECK_MS] stays one line. */
    private fun note(message: String): String? {
        if (lastNote != message) {
            lastNote = message
            logger.info(TAG, "DI5: classic ADB fallback $message")
        }
        return null
    }
}
