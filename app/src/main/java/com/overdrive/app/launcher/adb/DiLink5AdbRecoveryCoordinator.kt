package com.overdrive.app.launcher.adb

import android.Manifest
import android.content.Context
import android.os.Build
import android.provider.Settings
import com.overdrive.app.camera.dilink5.DiLink5Platform
import com.overdrive.app.launcher.AdbShellExecutor
import com.overdrive.app.logging.LogManager
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-wide owner for manual and automatic TLS recovery. Automatic recovery is on by default
 * on DiLink 5; until the owner chooses, its setting write runs once per network per boot, parked.
 */
class DiLink5AdbRecoveryCoordinator internal constructor(
    private val gateway: Gateway,
    private val store: AdbRecoveryStateStore,
    private val clock: Clock = SystemClock,
    private val quiesceTimeoutMs: Long = TRANSPORT_QUIESCE_TIMEOUT_MS,
    private val dispatchExecutor: java.util.concurrent.Executor = executor,
    private val beforeWaitingTransfer: () -> Unit = {},
) {
    enum class Owner { MANUAL, AUTOMATIC }
    enum class Outcome {
        CLASSIC_USABLE,
        UNSUPPORTED_API,
        MODE_UNAVAILABLE,
        MISSING_PERMISSION,
        NO_VALIDATED_WIFI,
        NEEDS_DIALOG,
        NO_LISTENER,
        TLS_FAILURE,
        AUTHORIZATION_REJECTED,
        TRANSPORT_FAILURE,
        RESTORED,
        CANCELLED,
        BUSY,
        TRUST_LOST,
    }

    data class Result(
        val outcome: Outcome,
        val transportRestored: Boolean = false,
        val authenticated: Boolean = false,
        val helperStartRequested: Boolean = false,
        val helperHealthy: Boolean = false,
        val settingOwned: Boolean = false,
        val rollbackPartial: Boolean = false,
        val retryVerdict: String? = null,
        /** For the log: what a failure came from. */
        val detail: String? = null,
    )

    data class ActiveSession(val owner: Owner, val generation: Long, val networkId: String?)

    fun interface SessionInvalidationListener {
        fun onSessionInvalidated(generation: Long)
    }

    interface Gateway {
        fun apiLevel(): Int
        fun automaticRecoveryAllowed(): Boolean
        fun modeGeneration(): String?
        fun classicUsable(): Boolean
        fun identityPreviouslyAuthenticated(): Boolean
        fun hasWriteSecureSettings(): Boolean
        fun seedWriteSecureSettings(): Boolean
        fun networkIdentity(): String?
        fun readWirelessSetting(): Int?
        fun writeWirelessSetting(value: Int): WriteResult
        fun discover(cancelled: AtomicBoolean, includeProperty: Boolean): DiLink5AdbRecoveryDiscovery.Result
        fun openTls(endpoint: DiLink5AdbRecoveryDiscovery.Endpoint, cancelled: AtomicBoolean): AdbTlsTransport.Result
        fun proveFreshClassic(
            timeoutMs: Int,
            publishIfCurrent: ((() -> Unit) -> Boolean),
        ): Boolean
        fun startHelpers(): Boolean
        fun helpersHealthy(): Boolean
        fun enableAccessibilityHelper(isCurrent: () -> Boolean): Boolean
        /** The helper that answers Android's wireless-debugging question is running. */
        fun dialogHelperReady(): Boolean = true
        /** That question is probably open: the helper may have missed it opening. */
        fun checkForOpenDialog() {}
        /** DiLink 5 Park + stationary, for a write that can raise Android's dialog. Unknown is false. */
        fun parkedForWirelessPrompt(): Boolean = false
        /** Port 5555 stays closed after a dispatched restore: true when shell commands switch to wireless debugging. */
        fun useTlsShellAfterRefusal(): Boolean = false
        /** Shell commands already use wireless debugging on this boot. */
        fun tlsShellInUse(): Boolean = false
        /** One of them gets an answer right now. Blocks for a moment. */
        fun tlsShellAnswers(): Boolean = false
        /** How long Android remembers an allowed ADB key without a connection over port 5555: ms, null for its own week. */
        fun keyLifetime(): String? = null
        fun writeKeyLifetime(value: String?): Boolean = false
        /** One line for the log an owner can send. */
        fun log(line: String) {}
    }

    enum class WriteResult {
        CONFIRMED, REJECTED, UNCERTAIN;

        companion object {
            /** On a network it has to ask about, Android puts 0 back at once: written all the same, and read again later. */
            fun of(stored: Boolean, value: Int, readBack: Int?): WriteResult = when {
                !stored -> REJECTED
                readBack == value || (value == 1 && readBack == 0) -> CONFIRMED
                else -> UNCERTAIN
            }
        }
    }

    interface Clock {
        fun wallTimeMs(): Long
        fun elapsedTimeMs(): Long
        fun sleep(ms: Long, cancelled: AtomicBoolean): Boolean
    }

    private data class Session(
        val owner: Owner,
        val generation: Long,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        val isCallerCurrent: () -> Boolean = { true },
        val finished: CountDownLatch = CountDownLatch(1),
        val invalidationNotified: AtomicBoolean = AtomicBoolean(false),
        val mutationLock: Any = Any(),
        @Volatile var networkId: String? = null,
        @Volatile var admittedModeGeneration: String? = null,
        @Volatile var wroteSetting: Boolean = false,
        @Volatile var waitingForDialog: Boolean = false,
        /** This run's write was skipped (cooldown or default-on limits): no new TLS result. */
        @Volatile var writeSuppressed: Boolean = false,
        /** Suppressed because the owner first has to let Android's question through, not by a pause. */
        @Volatile var waitsForOwner: Boolean = false,
    )

    private data class HelperBootstrap(
        val requested: Boolean,
        val healthy: Boolean,
    )

    private data class PendingManualRequest(
        val requestId: Long,
        val callbacks: MutableList<(Result) -> Unit>,
        val isCallerCurrent: () -> Boolean,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        var dispatched: Boolean = false,
    )

    private data class WaitingReplacement(
        val session: Session? = null,
        val settingOwned: Boolean = false,
        val rollbackPartial: Boolean = false,
    )

    private val ownerLock = Any()
    // UI enqueue/coalescing must not share the mutation lock held during durable admission.
    private val manualPendingLock = Any()
    private val generation = AtomicLong(SecureRandom().nextLong() and Long.MAX_VALUE)
    private val automaticPendingLock = Any()
    private val keysLock = Any()
    private val automaticPendingScopes = LinkedHashSet<String>()
    private val automaticDrainScheduled = AtomicBoolean(false)
    private val invalidationListeners =
        java.util.concurrent.CopyOnWriteArrayList<SessionInvalidationListener>()
    @Volatile private var active: Session? = null
    @Volatile private var pendingManual: PendingManualRequest? = null
    // UI observation only. Unknown state keeps explicit cleanup available; admission always
    // reads the durable journal independently. Never wait for storage or ownerLock on the UI.
    @Volatile private var observedJournalMayBeOwned = true
    // Why automatic TLS could not restore ADB in this process; read by the classic-mode fallback.
    @Volatile private var automaticTlsFailure: Outcome? = null
    // What the last automatic attempt came to, for Settings → ADB; a skipped write is no attempt.
    @Volatile private var lastAutomaticResult: Result? = null
    @Volatile private var loggedOutcome: String? = null
    // The network where the app's end cut an attempt off.
    @Volatile private var interruptedOn: String? = null
    // The network whose automatic write the default-on limits held back; also a fallback input.
    @Volatile private var automaticTlsHeldBackOn: String? = null
    private val defaultOnWrittenNetworks = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var notParkedUntilMs = 0L
    private val manualRequestIds = AtomicLong(0L)
    private val unscopedManualCaller: () -> Boolean = { true }

    fun addSessionInvalidationListener(listener: SessionInvalidationListener) {
        invalidationListeners.addIfAbsent(listener)
    }

    fun removeSessionInvalidationListener(listener: SessionInvalidationListener) {
        invalidationListeners.remove(listener)
    }

    private fun notifyInvalidated(session: Session) {
        if (!session.invalidationNotified.compareAndSet(false, true)) return
        invalidationListeners.forEach { listener ->
            try { listener.onSessionInvalidated(session.generation) } catch (_: Exception) {}
        }
    }

    fun snapshot(): ActiveSession? = active?.let { ActiveSession(it.owner, it.generation, it.networkId) }

    /** The latest automatic attempt's result in this process, or null before one. */
    fun lastAutomaticResult(): Result? = lastAutomaticResult

    /** The latest automatic TLS result in this process when it was a failure; a later result clears it. */
    internal fun automaticTlsFailure(): Outcome? = automaticTlsFailure

    /** The default-on limits held back the automatic write on [networkId] (driving, or its one write used). */
    internal fun automaticTlsHeldBack(networkId: String): Boolean = automaticTlsHeldBackOn == networkId

    /**
     * Live TLS work, for the automatic classic fallback (which never touches the TLS setting): a
     * manual request or owner, or a session still running. A cancelled owner kept as a fence (once
     * it has finished unwinding), a waiting session, or a saved journal alone is not.
     */
    internal fun liveRecoveryActive(): Boolean {
        if (pendingManual != null) return true
        val current = active ?: return false
        if (current.cancelled.get()) return current.finished.count > 0L
        return current.owner == Owner.MANUAL || !current.waitingForDialog
    }

    internal fun pendingAutomaticScopes(): Set<String> =
        synchronized(automaticPendingLock) { automaticPendingScopes.toSet() }

    internal fun automaticDrainIdle(): Boolean = !automaticDrainScheduled.get()

    fun isEligible(generation: Long, networkId: String): Boolean {
        val current = active ?: return false
        if (!dialogScopeCurrent(current, generation, networkId)) return false
        val state = try { loadState() } catch (_: Exception) { return false }
        return state.dialogAutoConfirm &&
            state.dialogAutoConfirmNetwork == networkId &&
            (current.owner == Owner.MANUAL ||
                (state.automaticRestore && gateway.automaticRecoveryAllowed())) &&
            dialogScopeCurrent(current, generation, networkId)
    }

    private fun dialogScopeCurrent(session: Session, generation: Long, networkId: String): Boolean = try {
        active === session && session.generation == generation && !session.cancelled.get() &&
            callerCurrent(session.isCallerCurrent) && session.networkId == networkId &&
            session.admittedModeGeneration != null &&
            gateway.modeGeneration() == session.admittedModeGeneration &&
            gateway.networkIdentity() == networkId
    } catch (_: Exception) { false }

    fun recoverManual(): Result = recoverManual(null)

    private fun recoverManual(request: PendingManualRequest?): Result = try {
        recoverManualAttempt(request)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        admissionBlockedResult().copy(outcome = Outcome.CANCELLED)
    } catch (_: Exception) {
        admissionBlockedResult().copy(outcome = Outcome.TRANSPORT_FAILURE)
    }

    private fun recoverManualAttempt(request: PendingManualRequest?): Result {
        if (!manualRequestCurrent(request)) {
            return admissionBlockedResult().copy(outcome = Outcome.CANCELLED)
        }
        if (active == null && persistedOwnershipPending()) return admissionBlockedResult()
        // An explicit Settings retry starts a fresh T8/handoff attempt. Passive failures retain
        // exhaustion, but the user action must not remain suppressed by an earlier automatic wave.
        store.clearExhaustion()
        val automatic = active?.takeIf { it.owner == Owner.AUTOMATIC }
        if (automatic != null && !cancelSession(automatic, awaitQuiescence = true)) {
            return Result(
                Outcome.BUSY,
                settingOwned = automatic.wroteSetting,
                rollbackPartial = automatic.wroteSetting,
            )
        }
        if (!manualRequestCurrent(request)) {
            return admissionBlockedResult().copy(outcome = Outcome.CANCELLED)
        }
        var waiting = active?.takeIf { it.owner == Owner.MANUAL && it.waitingForDialog }
        if (waiting != null && !sessionFresh(waiting)) {
            val reconciled = cancelSession(waiting, awaitQuiescence = true)
            if (!reconciled) {
                return Result(
                    Outcome.BUSY,
                    settingOwned = waiting.wroteSetting,
                    rollbackPartial = waiting.wroteSetting,
                )
            }
            waiting = null
        }
        val session = if (waiting != null) {
            beforeWaitingTransfer()
            val replacement = replaceWaitingSession(
                waiting, request?.cancelled, request?.isCallerCurrent,
            )
            replacement.session ?: return Result(
                if (!manualRequestCurrent(request)) Outcome.CANCELLED else Outcome.BUSY,
                settingOwned = replacement.settingOwned,
                rollbackPartial = replacement.rollbackPartial,
            )
        } else {
            beginManual(request) ?: return if (!manualRequestCurrent(request)) {
                admissionBlockedResult().copy(outcome = Outcome.CANCELLED)
            } else {
                admissionBlockedResult()
            }
        }
        return executeSession(session, allowRetryWave = false)
    }

    fun recoverManualAsync(onComplete: (Result) -> Unit): Boolean =
        recoverManualAsync(unscopedManualCaller, onComplete)

    /** Carry the parent's cancellation and full mode authority through the asynchronous handoff. */
    fun recoverManualAsync(isCallerCurrent: () -> Boolean, onComplete: (Result) -> Unit): Boolean {
        val request = synchronized(manualPendingLock) {
            pendingManual?.let {
                if (it.isCallerCurrent !== isCallerCurrent || !manualRequestCurrent(it)) return false
                it.callbacks += onComplete
                return true
            }
            PendingManualRequest(
                nextManualRequestId(),
                mutableListOf(onComplete),
                isCallerCurrent,
            ).also { pendingManual = it }
        }
        return try {
            dispatchExecutor.execute {
                synchronized(manualPendingLock) {
                    if (pendingManual === request) request.dispatched = true
                }
                val result = if (!manualRequestCurrent(request)) {
                    admissionBlockedResult().copy(outcome = Outcome.CANCELLED)
                } else {
                    recoverManual(request)
                }
                val callbacks = synchronized(manualPendingLock) {
                    if (pendingManual === request) pendingManual = null
                    request.callbacks.toList().also { request.callbacks.clear() }
                }
                callbacks.forEach { callback ->
                    try { callback(result) } catch (_: Throwable) {}
                }
            }
            true
        } catch (_: Throwable) {
            synchronized(manualPendingLock) {
                if (pendingManual === request) pendingManual = null
            }
            false
        }
    }

    fun triggerAutomatic() {
        if (!gateway.automaticRecoveryAllowed()) return
        enqueueAutomaticScope(gateway.networkIdentity() ?: AUTOMATIC_SCOPE_ANY)
        scheduleAutomaticDrain()
    }

    /** Cancels lifecycle-owned automatic work without blocking the service main thread. */
    fun cancelAutomatic() {
        synchronized(automaticPendingLock) { automaticPendingScopes.clear() }
        val target = active?.takeIf { it.owner == Owner.AUTOMATIC } ?: return
        if (target.cancelled.compareAndSet(false, true)) notifyInvalidated(target)
        // Target the captured generation. An owner created later must not be cancelled by
        // this queued lifecycle cleanup.
        executor.execute { cancelSession(target, awaitQuiescence = true) }
    }

    private fun scheduleAutomaticDrain() {
        if (!automaticDrainScheduled.compareAndSet(false, true)) return
        executor.execute {
            try {
                while (true) {
                    val requestedScope = takeAutomaticScope() ?: break
                    if (!gateway.automaticRecoveryAllowed()) continue
                    val automaticEnabled = loadState().automaticRestore
                    if (automaticEnabled && !automaticScopeMatchesCurrent(requestedScope)) {
                        enqueueAutomaticScope(requestedScope)
                        return@execute
                    }
                    val currentAutomatic = active?.takeIf { it.owner == Owner.AUTOMATIC }
                    val session = when {
                        currentAutomatic == null -> null
                        automaticEnabled && automaticScopeMatchesCurrent(requestedScope) &&
                            currentAutomatic.waitingForDialog && sessionFresh(currentAutomatic) -> {
                            // A routine trigger may be the first event after the user approves the
                            // system dialog. Transfer the exact setting owner into the continuation;
                            // cancelling here would restore the approved setting to its prior value.
                            replaceWaitingSession(currentAutomatic).session
                        }
                        else -> {
                            if (!cancelSession(currentAutomatic, awaitQuiescence = true)) {
                                enqueueAutomaticScope(requestedScope)
                                return@execute
                            }
                            null
                        }
                    }
                    if (!automaticEnabled) continue
                    if (!automaticScopeMatchesCurrent(requestedScope)) {
                        enqueueAutomaticScope(requestedScope)
                        if (session != null) {
                            // A network edge raced replacement publication. Always execute/finalize
                            // the published continuation; never leave its completion latch orphaned.
                            executeSession(session, allowRetryWave = true)
                            continue
                        }
                        return@execute
                    }
                    if (session == null) putBackInterruptedAttempt()
                    val next = session ?: begin(Owner.AUTOMATIC)
                    if (next == null) {
                        enqueueAutomaticScope(requestedScope)
                        return@execute
                    }
                    executeSession(next, allowRetryWave = true)
                }
            } finally {
                automaticDrainScheduled.set(false)
                if (canDrainAutomaticNow()) scheduleAutomaticDrain()
            }
        }
    }

    /**
     * An attempt the app's end cut off (DiLink 5 ends the app at every switch-off) would block every later one. On its
     * own network it is put back first, the way Cancel recovery does it.
     */
    private fun putBackInterruptedAttempt() {
        val interrupted = try {
            synchronized(ownerLock) {
                if (active != null || loadState().settingOwnerNetwork != gateway.networkIdentity()) null
                else recoverOrphanedOwnerForCancellation()
            }
        } catch (_: Exception) {
            null
        } ?: return
        if (cancelSession(interrupted, awaitQuiescence = true)) interruptedOn = interrupted.networkId
    }

    private fun enqueueAutomaticScope(scope: String) {
        synchronized(automaticPendingLock) { automaticPendingScopes.add(scope) }
    }

    private fun takeAutomaticScope(): String? {
        val current = gateway.networkIdentity()
        return synchronized(automaticPendingLock) {
            val selected = when {
                current != null && current in automaticPendingScopes -> current
                AUTOMATIC_SCOPE_ANY in automaticPendingScopes -> AUTOMATIC_SCOPE_ANY
                else -> automaticPendingScopes.firstOrNull()
            } ?: return@synchronized null
            automaticPendingScopes.remove(selected)
            selected
        }
    }

    private fun automaticScopeMatchesCurrent(scope: String): Boolean =
        scope == AUTOMATIC_SCOPE_ANY || gateway.networkIdentity() == scope

    private fun automaticScopeCanRunNow(): Boolean {
        val current = gateway.networkIdentity()
        return synchronized(automaticPendingLock) {
            AUTOMATIC_SCOPE_ANY in automaticPendingScopes ||
                (current != null && current in automaticPendingScopes)
        }
    }

    fun cancelManual(): Boolean {
        val pending = synchronized(manualPendingLock) {
            pendingManual?.also { it.cancelled.set(true) }
        }
        val target = synchronized(ownerLock) {
            active?.takeIf {
                it.owner == Owner.MANUAL || (it.cancelled.get() && it.wroteSetting)
            }
                ?: if (active == null) recoverOrphanedOwnerForCancellation() else null
        }
        val restored = when {
            target != null -> cancelSession(target, awaitQuiescence = true)
            pending != null -> !persistedOwnershipPending()
            else -> false
        }
        if (restored && canDrainAutomaticNow()) scheduleAutomaticDrain()
        return restored
    }

    /** Advisory, memory-only observation for UI controls; it never authorizes a mutation. */
    fun hasManualRecoveryOwner(): Boolean {
        val current = active
        return pendingManual != null || current?.owner == Owner.MANUAL ||
            (current?.cancelled?.get() == true && current.wroteSetting) ||
            (current == null && observedJournalMayBeOwned)
    }

    /** Refresh on a worker thread because the strict durable reader may wait for a file lock. */
    fun recoverySettingsSnapshot(): DiLink5AdbRecoveryStateStore.Snapshot? =
        try { loadState() } catch (_: Exception) { null }

    private fun loadState(): DiLink5AdbRecoveryStateStore.Snapshot = try {
        store.load().also { observedJournalMayBeOwned = it.hasSettingOwnershipJournal }
    } catch (failure: Exception) {
        observedJournalMayBeOwned = true
        throw failure
    }

    private fun persistedOwnershipPending(): Boolean = try {
        val state = loadState()
        state.hasSettingOwnershipJournal && !endedByRestart(state)
    } catch (_: Exception) {
        // An unreadable journal is not evidence that a new settings owner may replace it.
        true
    }

    /**
     * An attempt that the head unit's restart cut short, say with Android's question still open. Android read wireless
     * debugging anew since, so nothing of it is left to undo, and it must not keep every later attempt out.
     */
    private fun endedByRestart(state: DiLink5AdbRecoveryStateStore.Snapshot): Boolean {
        val generation = state.settingOwnerGeneration ?: return false
        val writtenAtMs = state.networkWriteTimes[state.settingOwnerNetwork ?: return false] ?: return false
        if (state.ownershipJournalInvalid || writtenThisBoot(writtenAtMs)) return false
        return store.clearOwnership(generation).also { observedJournalMayBeOwned = !it }
    }

    private fun canDrainAutomaticNow(): Boolean =
        active == null && automaticScopeCanRunNow() && !persistedOwnershipPending()

    private fun admissionBlockedResult(): Result {
        val journal = try { loadState() } catch (_: Exception) { null }
        val owned = active?.wroteSetting == true || journal?.hasSettingOwnershipJournal == true
        return Result(
            Outcome.BUSY,
            settingOwned = owned,
            rollbackPartial = journal == null ||
                (owned && (active == null || active?.cancelled?.get() == true)),
        )
    }

    /** A process-dead journal authorizes only explicit cleanup, never a new transport attempt. */
    private fun recoverOrphanedOwnerForCancellation(): Session? {
        val journal = try { loadState() } catch (_: Exception) { return null }
        if (!journal.hasSettingOwnershipJournal || journal.ownershipJournalInvalid) return null
        val ownerGeneration = journal.settingOwnerGeneration ?: return null
        val ownerNetwork = journal.settingOwnerNetwork ?: return null
        if (journal.priorSettingValue == null) return null
        return Session(Owner.MANUAL, ownerGeneration).apply {
            networkId = ownerNetwork
            wroteSetting = true
            cancelled.set(true)
            finished.countDown()
        }.also { active = it }
    }

    fun setAutomaticRestore(enabled: Boolean): Boolean {
        val saved = try { store.setAutomaticRestore(enabled) } catch (_: Exception) { false }
        // An owner choice ends the default-on limits.
        if (saved) automaticTlsHeldBackOn = null
        if (enabled && saved) {
            try { store.clearExhaustion() } catch (_: Exception) {}
        }
        if (!enabled) {
            synchronized(automaticPendingLock) { automaticPendingScopes.clear() }
            cancel(Owner.AUTOMATIC)
            if (saved) letKeysExpireAgain()
        }
        return saved
    }

    /** With automatic restore off, Android forgets keys as it did before [keepKeys]: this app's perhaps at once. */
    fun keepsKeys(): Boolean = try {
        loadState().keyLifetimeBefore != null && gateway.keyLifetime() == KEYS_FOR_GOOD
    } catch (_: Exception) {
        false
    }

    /**
     * Android forgets an allowed key that made no connection over port 5555 for a week; wireless ones don't count. Where that
     * port stays closed, automatic restore would lose its key for good, so it switches that off, for every allowed key.
     */
    private fun keepKeys() {
        try {
            synchronized(keysLock) {
                val before = gateway.keyLifetime()
                if (before == KEYS_FOR_GOOD || !loadState().automaticRestore) return
                // Noted first, so that a change cut off half-way can still be undone.
                if (store.noteKeysKept(before ?: DiLink5AdbRecoveryStateStore.UNSET) && !gateway.writeKeyLifetime(KEYS_FOR_GOOD)) {
                    store.noteKeysKept(null)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun letKeysExpireAgain() {
        try {
            synchronized(keysLock) {
                val before = loadState().keyLifetimeBefore ?: return
                // Not when somebody has set another time since.
                if (gateway.keyLifetime() != KEYS_FOR_GOOD ||
                    gateway.writeKeyLifetime(before.takeUnless { it == DiLink5AdbRecoveryStateStore.UNSET })
                ) store.noteKeysKept(null)
            }
        } catch (_: Exception) {
        }
    }

    fun setDialogAutoConfirm(enabled: Boolean): Boolean {
        val networkId = if (enabled) gateway.networkIdentity() else null
        if (enabled && (networkId == null || networkId.startsWith(EPHEMERAL_NETWORK_PREFIX))) {
            return false
        }
        // DiLink 5: list the dialog helper now, without ADB. The app drops it while nothing uses it,
        // and the next boot's dialog opens before ADB (and the startup listing) works. Its own thread:
        // the settings page's executor is shut down with the page, and an interrupt undoes the listing.
        if (enabled && WirelessAdbHeadUnit.isCurrent()) {
            val saved = try { store.setDialogAutoConfirm(true, networkId) } catch (_: Exception) { false }
            if (saved) {
                try {
                    // Without the permission the write fails and would only spend the one attempt.
                    if (gateway.hasWriteSecureSettings()) {
                        Thread({
                            try {
                                gateway.enableAccessibilityHelper { isDialogAutoConfirmEnabledForCurrentNetwork() }
                            } catch (_: Exception) {
                            }
                        }, "AdbDialogHelperListing").apply { isDaemon = true }.start()
                    }
                } catch (_: Throwable) {
                }
            }
            return saved
        }
        return try { store.setDialogAutoConfirm(enabled, networkId) } catch (_: Exception) { false }
    }

    fun isDialogAutoConfirmEnabledForCurrentNetwork(): Boolean {
        val networkId = gateway.networkIdentity() ?: return false
        val state = try { loadState() } catch (_: Exception) { return false }
        return state.dialogAutoConfirm && state.dialogAutoConfirmNetwork == networkId
    }

    fun onDialogActionAttempted(ownerGeneration: Long) {
        executor.execute {
            val current = active ?: return@execute
            val network = current.networkId ?: return@execute
            if (current.generation != ownerGeneration || !current.waitingForDialog ||
                !isEligible(current.generation, network)
            ) return@execute
            val replacement = replaceWaitingSession(current).session ?: return@execute
            // Replacement publication and execution share this one executor turn, so an older
            // automatic drain cannot cancel a continuation queued behind itself.
            executeSession(replacement, allowRetryWave = replacement.owner == Owner.AUTOMATIC)
        }
    }

    private fun replaceWaitingSession(
        current: Session,
        replacementCancellation: AtomicBoolean? = null,
        replacementCallerCurrent: (() -> Boolean)? = null,
    ): WaitingReplacement {
        var invalidated: Session? = null
        val replacement = synchronized(current.mutationLock) {
            synchronized(ownerLock) {
                if (active !== current || current.cancelled.get() || !current.waitingForDialog) {
                    return@synchronized WaitingReplacement()
                }
                if (replacementCancellation?.get() == true ||
                    !callerCurrent(replacementCallerCurrent ?: current.isCallerCurrent)) {
                    return@synchronized WaitingReplacement(
                        settingOwned = current.wroteSetting,
                        rollbackPartial = current.wroteSetting,
                    )
                }
                // Re-read both admission dimensions while holding the ownership mutation locks.
                // The earlier caller check is advisory; Wi-Fi or mode can change before transfer.
                if (!sessionFresh(current)) {
                    current.cancelled.set(true)
                    val restored = !current.wroteSetting || rollbackOwnedSetting(current)
                    if (restored) {
                        active = null
                    } else {
                        current.waitingForDialog = false
                    }
                    invalidated = current
                    return@synchronized WaitingReplacement(
                        settingOwned = current.wroteSetting && !restored,
                        rollbackPartial = current.wroteSetting && !restored,
                    )
                }
                val next = Session(
                    current.owner,
                    generation.incrementAndGet(),
                    cancelled = replacementCancellation ?: AtomicBoolean(false),
                    isCallerCurrent = replacementCallerCurrent ?: current.isCallerCurrent,
                ).apply {
                    networkId = current.networkId
                    admittedModeGeneration = current.admittedModeGeneration
                    wroteSetting = current.wroteSetting
                }
                if (current.wroteSetting &&
                    !store.transferOwnership(current.generation, next.generation)
                ) {
                    current.cancelled.set(true)
                    val restored = rollbackOwnedSetting(current)
                    if (restored) {
                        active = null
                    } else {
                        current.waitingForDialog = false
                    }
                    invalidated = current
                    return@synchronized WaitingReplacement(
                        settingOwned = current.wroteSetting && !restored,
                        rollbackPartial = current.wroteSetting && !restored,
                    )
                }
                current.waitingForDialog = false
                current.cancelled.set(true)
                active = next
                invalidated = current
                WaitingReplacement(session = next)
            }
        }
        invalidated?.let(::notifyInvalidated)
        return replacement
    }

    private fun cancel(owner: Owner, awaitQuiescence: Boolean = true): Boolean {
        val target = active?.takeIf { it.owner == owner } ?: return true
        return cancelSession(target, awaitQuiescence)
    }

    private fun cancelSession(target: Session, awaitQuiescence: Boolean): Boolean {
        target.cancelled.set(true)
        notifyInvalidated(target)
        if (!awaitQuiescence) return true
        val quiesced = try {
            target.finished.await(quiesceTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!quiesced) return false

        // A NEEDS_DIALOG owner has completed execution but is deliberately retained. Retire that
        // exact generation here. Running sessions retire themselves in finalizeSession().
        val stillActive = synchronized(ownerLock) { active === target }
        if (!stillActive) return !target.wroteSetting
        return synchronized(target.mutationLock) {
            val restored = rollbackOwnedSetting(target)
            if (restored) {
                synchronized(ownerLock) {
                    if (active === target) active = null
                }
            } else {
                // Keep the exact cancelled owner as an admission fence. A request on another
                // network must not overwrite unresolved durable ownership from this one.
                target.waitingForDialog = false
            }
            restored
        }
    }

    private fun begin(owner: Owner): Session? = synchronized(ownerLock) {
        if (active != null || persistedOwnershipPending()) return null
        Session(owner, generation.incrementAndGet()).also { active = it }
    }

    private fun beginManual(request: PendingManualRequest?): Session? = synchronized(ownerLock) {
        if (!manualRequestCurrent(request) || active != null || persistedOwnershipPending()) return null
        // Cancel can mark the independently locked ticket while the durable read waits.
        if (!manualRequestCurrent(request)) return null
        Session(
            Owner.MANUAL,
            generation.incrementAndGet(),
            cancelled = request?.cancelled ?: AtomicBoolean(false),
            isCallerCurrent = request?.isCallerCurrent ?: unscopedManualCaller,
        ).also { active = it }
    }

    private fun callerCurrent(check: () -> Boolean): Boolean =
        try { check() } catch (_: Exception) { false }

    private fun manualRequestCurrent(request: PendingManualRequest?): Boolean =
        request == null || (!request.cancelled.get() && callerCurrent(request.isCallerCurrent))

    private fun nextManualRequestId(): Long {
        while (true) {
            val value = manualRequestIds.incrementAndGet()
            if (value > 0L) return value
            manualRequestIds.compareAndSet(value, 0L)
        }
    }

    private fun executeSession(session: Session, allowRetryWave: Boolean): Result {
        return try {
            val result = try {
                run(session, allowRetryWave)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                session.cancelled.set(true)
                Result(Outcome.CANCELLED)
            } catch (failure: Exception) {
                if (session.cancelled.get()) Result(Outcome.CANCELLED)
                else Result(Outcome.TRANSPORT_FAILURE, detail = failure.javaClass.simpleName)
            }
            val final = finalizeSession(session, result)
            if (!session.writeSuppressed) noteWhetherAndroidAsks(session.networkId, final.outcome)
            // One held back says nothing new after a real attempt, but more than "no Wi-Fi yet".
            val saysMore = !session.writeSuppressed || (session.waitsForOwner &&
                lastAutomaticResult?.outcome.let { it == null || it == Outcome.NO_VALIDATED_WIFI })
            if (final.outcome != Outcome.CANCELLED && saysMore) {
                if (session.owner == Owner.AUTOMATIC) lastAutomaticResult = final
                logOutcome(session.owner, final)
            }
            if (session.owner == Owner.AUTOMATIC) {
                // Only the latest real result counts. A skipped write (cooldown, limits) is no result,
                // otherwise every failure would be cleared again a trigger later.
                if (final.outcome in AUTOMATIC_TLS_FAILURES) {
                    automaticTlsFailure = final.outcome
                } else if (!(final.outcome == Outcome.NEEDS_DIALOG && session.writeSuppressed)) {
                    automaticTlsFailure = null
                }
                if (final.outcome == Outcome.RESTORED) automaticTlsHeldBackOn = null
            }
            final
        } finally {
            session.finished.countDown()
            if (canDrainAutomaticNow()) scheduleAutomaticDrain()
        }
    }

    /** ADB restored: Android knows the network. Android asking again: it doesn't any more. */
    private fun noteWhetherAndroidAsks(network: String?, outcome: Outcome) {
        if (network == null) return
        try {
            val known = loadState().restoredNetwork
            if (outcome == Outcome.RESTORED && known != network) store.noteRestoredOn(network)
            if (outcome == Outcome.NEEDS_DIALOG && known == network) store.noteRestoredOn(null)
        } catch (_: Exception) {
        }
    }

    /** Each change once: a closed port asks again every few seconds. */
    private fun logOutcome(owner: Owner, result: Result) {
        val overTls = result.outcome == Outcome.RESTORED && gateway.tlsShellInUse()
        val detail = if (overTls) "port 5555 stays closed; commands use wireless debugging" else result.detail
        val line = "wireless restore ${owner.name.lowercase()}: ${result.outcome}" + (detail?.let { " ($it)" } ?: "")
        // ADB that simply works is news only after an attempt that didn't.
        if (line == loggedOutcome || (result.outcome == Outcome.CLASSIC_USABLE && loggedOutcome == null)) return
        loggedOutcome = line
        try { gateway.log(line) } catch (_: Exception) {}
    }

    private fun finalizeSession(session: Session, proposed: Result): Result =
        synchronized(session.mutationLock) {
            val stillActive = synchronized(ownerLock) { active === session }
            val dialogRetryVerdict = if (proposed.outcome == Outcome.NEEDS_DIALOG) {
                try { loadState().retryVerdict } catch (_: Exception) { null }
            } else null
            val canRetainForDialog = proposed.outcome == Outcome.NEEDS_DIALOG &&
                stillActive && sessionFresh(session)
            if (canRetainForDialog) {
                session.waitingForDialog = true
                return@synchronized proposed.copy(
                    settingOwned = session.wroteSetting,
                    retryVerdict = dialogRetryVerdict,
                )
            }

            val staleOrCancelled = proposed.outcome == Outcome.CANCELLED ||
                session.cancelled.get() || !callerCurrent(session.isCallerCurrent) || !stillActive ||
                (session.admittedModeGeneration != null && !ownerCurrent(session))
            val shouldRollback = session.wroteSetting &&
                (staleOrCancelled ||
                    (proposed.outcome != Outcome.RESTORED &&
                        proposed.outcome != Outcome.CLASSIC_USABLE))
            val ownershipReleased = when {
                !session.wroteSetting -> true
                shouldRollback -> rollbackOwnedSetting(session)
                clearSessionOwnership(session) -> {
                    session.wroteSetting = false
                    true
                }
                else -> false
            }
            if (!staleOrCancelled && proposed.outcome in setOf(
                    Outcome.RESTORED,
                    Outcome.CLASSIC_USABLE,
                )
            ) {
                // Retry bookkeeping cannot prevent owner retirement or hide a failed journal
                // clear after transport succeeded. Preserve the actual transport/cleanup result.
                try { store.clearExhaustion() } catch (_: Exception) {}
            }
            val retryVerdict = if (proposed.outcome == Outcome.NEEDS_DIALOG) dialogRetryVerdict
                else try { loadState().retryVerdict } catch (_: Exception) { null }
            // Journal cleanup and retry bookkeeping can wait for storage. Sample
            // authority after those reads before publishing any success or retiring.
            val cancelledAtCompletion = staleOrCancelled || session.cancelled.get() ||
                !callerCurrent(session.isCallerCurrent) ||
                (session.admittedModeGeneration != null && !ownerCurrent(session))
            val retainFailedOwnership = !ownershipReleased && stillActive
            if (retainFailedOwnership) {
                session.cancelled.set(true)
                session.waitingForDialog = false
            } else {
                synchronized(ownerLock) {
                    if (active === session) active = null
                }
            }
            if (stillActive) notifyInvalidated(session)
            val outcome = if (cancelledAtCompletion) Outcome.CANCELLED else proposed.outcome
            proposed.copy(
                outcome = outcome,
                transportRestored = proposed.transportRestored && !cancelledAtCompletion,
                authenticated = proposed.authenticated && !cancelledAtCompletion,
                helperHealthy = proposed.helperHealthy && !cancelledAtCompletion,
                settingOwned = session.wroteSetting && !ownershipReleased,
                rollbackPartial = proposed.rollbackPartial || !ownershipReleased,
                retryVerdict = retryVerdict,
            )
        }

    private fun run(session: Session, allowRetryWave: Boolean): Result {
        if (session.cancelled.get() || !callerCurrent(session.isCallerCurrent)) return Result(Outcome.CANCELLED)
        if (gateway.apiLevel() < Build.VERSION_CODES.R) return Result(Outcome.UNSUPPORTED_API)
        val currentGeneration = gateway.modeGeneration() ?: return Result(Outcome.MODE_UNAVAILABLE)
        // A dialog continuation inherits the scope of its setting journal. Transferring the
        // generation does not authorize that write on a replacement network or runtime mode.
        // Keep the inherited scope so cancellation can still restore it when its network returns.
        val admittedGeneration = session.admittedModeGeneration ?: currentGeneration.also {
            session.admittedModeGeneration = it
            session.networkId = gateway.networkIdentity()
        }
        val inheritedNetwork = session.networkId
        if (!modeAndNetworkFresh(session, admittedGeneration, inheritedNetwork)) {
            return Result(Outcome.CANCELLED)
        }
        if (gateway.classicUsable()) {
            if (!modeAndNetworkFresh(session, admittedGeneration, inheritedNetwork)) {
                return Result(Outcome.CANCELLED)
            }
            if (!gateway.hasWriteSecureSettings()) {
                if (!modeAndNetworkFresh(session, admittedGeneration, inheritedNetwork)) {
                    return Result(Outcome.CANCELLED)
                }
                if (!gateway.seedWriteSecureSettings()) {
                    return Result(Outcome.MISSING_PERMISSION, authenticated = true)
                }
            }
            val helper = bootstrapHelpersForCurrentNetwork(session)
            if (!modeAndNetworkFresh(session, admittedGeneration, inheritedNetwork)) {
                return Result(Outcome.CANCELLED)
            }
            return Result(
                Outcome.CLASSIC_USABLE,
                transportRestored = true,
                authenticated = true,
                helperStartRequested = helper.requested,
                helperHealthy = helper.healthy,
            )
        }
        if (!gateway.hasWriteSecureSettings()) return Result(Outcome.MISSING_PERMISSION)
        if (!gateway.identityPreviouslyAuthenticated()) return Result(Outcome.TRUST_LOST)
        val network = inheritedNetwork ?: return Result(Outcome.NO_VALIDATED_WIFI)
        if (!fresh(session, admittedGeneration, network)) return Result(Outcome.CANCELLED)

        val state = loadState()
        val setting = gateway.readWirelessSetting() ?: return Result(Outcome.TRANSPORT_FAILURE)
        if (setting != 1) {
            val lastWrite = state.networkWriteTimes[network]
            // Each write can raise Android's dialog, so the next one waits. Not for one of an earlier boot, and
            // only briefly after an attempt that was cut off, or where ADB was restored before: Android doesn't
            // ask there, and firmware that switches wireless debugging off again must not leave ADB closed for
            // long (#2715).
            val asks = network != state.restoredNetwork
            val cooldownMs = if (asks && network != interruptedOn) COOLDOWN_MS else SHORT_COOLDOWN_MS
            val cooldownSuppressed = session.owner == Owner.AUTOMATIC && lastWrite != null &&
                writtenThisBoot(lastWrite) && clock.wallTimeMs() - lastWrite in 0 until cooldownMs
            // On only by default: this write can raise Android's dialog, so once per network per
            // boot (while Android still asks there), parked, and no retry wave. The owner sees no
            // dialog where Android doesn't ask, or where OverDrive may answer it: there it need not
            // be parked, which this process can't find out while OverDrive's services are down. An
            // owner who turned the switch on keeps the cooldown.
            val onByDefault = session.owner == Owner.AUTOMATIC && state.automaticRestoreByDefault
            val answersItself = state.dialogAutoConfirm && state.dialogAutoConfirmNetwork == network
            if (cooldownSuppressed || (onByDefault && !defaultOnWriteAllowed(network, lastWrite, asks, answersItself))) {
                session.writeSuppressed = true
                session.waitsForOwner = !cooldownSuppressed
                if (onByDefault) automaticTlsHeldBackOn = network
                return Result(Outcome.NEEDS_DIALOG, retryVerdict = state.retryVerdict)
            }
            // The helper sees a question open only while it runs. Android starts it a few seconds after
            // the head unit, and drops it when the app is force-stopped, which DiLink 5 does at every
            // switch-off: list it again, and let it come up first.
            if (answersItself) {
                gateway.enableAccessibilityHelper {
                    fresh(session, admittedGeneration, network) && isDialogAutoConfirmEnabledForCurrentNetwork()
                }
                var waitedMs = 0L
                while (!gateway.dialogHelperReady() && waitedMs < DIALOG_HELPER_WAIT_MS) {
                    if (!clock.sleep(DIALOG_HELPER_POLL_MS, session.cancelled)) return Result(Outcome.CANCELLED)
                    waitedMs += DIALOG_HELPER_POLL_MS
                }
            }
            // The one default-on write is going ahead: TLS isn't held back while it runs.
            if (onByDefault) automaticTlsHeldBackOn = null
            synchronized(session.mutationLock) {
                if (!fresh(session, admittedGeneration, network)) return Result(Outcome.CANCELLED)
                if (!store.recordWrite(network, clock.wallTimeMs(), session.generation, setting)) {
                    return Result(Outcome.TRANSPORT_FAILURE, rollbackPartial = true)
                }
                session.wroteSetting = true
                if (onByDefault) defaultOnWrittenNetworks.add(network)
                if (!fresh(session, admittedGeneration, network)) return Result(Outcome.CANCELLED)
                when (gateway.writeWirelessSetting(1)) {
                    WriteResult.REJECTED -> {
                        if (clearSessionOwnership(session)) session.wroteSetting = false
                        return Result(Outcome.TRANSPORT_FAILURE, rollbackPartial = session.wroteSetting)
                    }
                    WriteResult.UNCERTAIN -> {
                        reconcileOwnedSetting(session)
                        return Result(Outcome.TRANSPORT_FAILURE, rollbackPartial = session.wroteSetting)
                    }
                    WriteResult.CONFIRMED -> Unit
                }
            }
            if (!clock.sleep(SETTING_SETTLE_MS, session.cancelled)) {
                return Result(Outcome.CANCELLED)
            }
            if (!fresh(session, admittedGeneration, network)) return Result(Outcome.CANCELLED)
            val settled = gateway.readWirelessSetting()
                ?: return Result(Outcome.TRANSPORT_FAILURE, rollbackPartial = session.wroteSetting)
            if (settled != 1) {
                gateway.checkForOpenDialog()
                val needsDialog = Result(
                    Outcome.NEEDS_DIALOG,
                    settingOwned = session.wroteSetting,
                    retryVerdict = state.retryVerdict,
                )
                val result = if (allowRetryWave && !onByDefault && state.exhaustedNetwork != network) {
                    retryWave(session, admittedGeneration, network, needsDialog)
                } else {
                    if (onByDefault) automaticTlsHeldBackOn = network
                    needsDialog
                }
                return result.copy(
                    settingOwned = session.wroteSetting,
                    retryVerdict = loadState().retryVerdict,
                )
            }
        }

        val result = attemptTransport(session)
        return result.copy(
            settingOwned = session.wroteSetting,
            retryVerdict = loadState().retryVerdict,
        )
    }

    private fun writtenThisBoot(writeWallMs: Long): Boolean =
        writeWallMs >= clock.wallTimeMs() - clock.elapsedTimeMs()

    /** Default-on limits where Android [asks]: no earlier write this boot, and parked if the owner would see the question. */
    private fun defaultOnWriteAllowed(network: String, lastWrite: Long?, asks: Boolean, answersItself: Boolean): Boolean {
        if (!asks) return true
        if (network in defaultOnWrittenNetworks || (lastWrite != null && writtenThisBoot(lastWrite))) return false
        if (answersItself) return true
        // A "not parked" answer holds briefly, so a drive doesn't probe the car on every trigger.
        val now = clock.elapsedTimeMs()
        if (now < notParkedUntilMs) return false
        val parked = try { gateway.parkedForWirelessPrompt() } catch (_: Exception) { false }
        if (!parked) notParkedUntilMs = now + PARKED_RECHECK_MS
        return parked
    }

    private fun attemptTransport(session: Session): Result {
        val wireless = attemptWireless(session)
        // BYD's firmware from before mid-2026 answers this setting by opening port 5555 itself, without any
        // wireless debugging: switching it back then could close the port again.
        return if (wireless.outcome in NOT_REACHED && sessionFresh(session) && gateway.classicUsable()) {
            restoredClassic(session)
        } else {
            wireless
        }
    }

    private fun attemptWireless(session: Session): Result {
        if (!sessionFresh(session)) return Result(Outcome.CANCELLED)
        // Commands already run over wireless debugging, which stays on: another tcpip:5555 would
        // only restart adbd and stop the helpers started over it. An owner's request still tries when
        // nothing answers there.
        if (gateway.tlsShellInUse() && (session.owner == Owner.AUTOMATIC || gateway.tlsShellAnswers())) {
            return restoredOverTls()
        }
        val first = gateway.discover(session.cancelled, includeProperty = true)
        if (first is DiLink5AdbRecoveryDiscovery.Result.Cancelled) return Result(Outcome.CANCELLED)
        if (first is DiLink5AdbRecoveryDiscovery.Result.NoValidatedWifi) return Result(Outcome.NO_VALIDATED_WIFI)
        var tlsResult: AdbTlsTransport.Result? = null
        if (first is DiLink5AdbRecoveryDiscovery.Result.Found &&
            first.endpoint.networkId == session.networkId && sessionFresh(session)) {
            tlsResult = gateway.openTls(first.endpoint, session.cancelled)
            val mapped = mapTls(session, tlsResult)
            if (mapped.outcome == Outcome.RESTORED || mapped.outcome == Outcome.AUTHORIZATION_REJECTED ||
                mapped.outcome == Outcome.CANCELLED || tlsResult.openDispatched) return mapped
        }
        val fallback = gateway.discover(session.cancelled, includeProperty = false)
        if (fallback !is DiLink5AdbRecoveryDiscovery.Result.Found ||
            fallback.endpoint.networkId != session.networkId || !sessionFresh(session)) {
            return if (tlsResult == null) Result(Outcome.NO_LISTENER) else mapTls(session, tlsResult)
        }
        return mapTls(session, gateway.openTls(fallback.endpoint, session.cancelled))
    }

    private fun mapTls(session: Session, tls: AdbTlsTransport.Result): Result {
        if (tls is AdbTlsTransport.Result.Cancelled) return Result(Outcome.CANCELLED)
        if (tls === AdbTlsTransport.Result.AuthorizationRejected) {
            return Result(Outcome.AUTHORIZATION_REJECTED)
        }
        if (tls.openDispatched) return completePostOpen(session)
        return when (tls) {
            is AdbTlsTransport.Result.TlsFailure -> Result(Outcome.TLS_FAILURE)
            is AdbTlsTransport.Result.Timeout -> Result(Outcome.TRANSPORT_FAILURE, detail = "timed out")
            is AdbTlsTransport.Result.TransportFailure -> Result(Outcome.TRANSPORT_FAILURE, detail = tls.reason)
            else -> Result(Outcome.TRANSPORT_FAILURE)
        }
    }

    /** adbd accepted this app's key, on its wireless port instead of 5555. */
    private fun restoredOverTls(): Result {
        keepKeys()
        return Result(Outcome.RESTORED, authenticated = true)
    }

    private fun completePostOpen(session: Session): Result {
        if (!sessionFresh(session)) return Result(Outcome.CANCELLED)
        if (!proveFreshClassicAfterRestart(session)) {
            // Firmware that blocks 5555: keep wireless debugging on, shell commands run over it.
            return if (sessionFresh(session) && gateway.useTlsShellAfterRefusal()) restoredOverTls()
            else Result(Outcome.TRANSPORT_FAILURE, detail = "neither port 5555 nor wireless debugging answers")
        }
        return restoredClassic(session)
    }

    private fun restoredClassic(session: Session): Result {
        if (!sessionFresh(session)) return Result(Outcome.CANCELLED)
        val helper = bootstrapHelpersForCurrentNetwork(session)
        if (!sessionFresh(session)) return Result(Outcome.CANCELLED)
        return Result(
            Outcome.RESTORED,
            transportRestored = true,
            authenticated = true,
            helperStartRequested = helper.requested,
            helperHealthy = helper.healthy,
        )
    }

    private fun proveFreshClassicAfterRestart(session: Session): Boolean {
        val started = clock.elapsedTimeMs()
        repeat(CLASSIC_POLL_ATTEMPTS) {
            if (!sessionFresh(session)) return false
            if (!clock.sleep(CLASSIC_POLL_INTERVAL_MS, session.cancelled)) return false
            val remaining = CLASSIC_POLL_BUDGET_MS - (clock.elapsedTimeMs() - started)
            if (remaining <= 0L) return false
            val proved = gateway.proveFreshClassic(
                minOf(CLASSIC_PROBE_TIMEOUT_MS, remaining).coerceAtLeast(1L).toInt(),
            ) { publish ->
                synchronized(session.mutationLock) {
                    if (!sessionFresh(session)) false
                    else {
                        publish()
                        true
                    }
                }
            }
            if (proved) return true
        }
        return false
    }

    private fun ownerCurrent(session: Session): Boolean {
        val admitted = session.admittedModeGeneration ?: return false
        return try {
            val allowed = session.owner == Owner.MANUAL ||
                (loadState().automaticRestore && gateway.automaticRecoveryAllowed())
            allowed && modeAndNetworkFresh(session, admitted, session.networkId)
        } catch (_: Exception) {
            false
        }
    }

    private fun modeAndNetworkFresh(
        session: Session,
        admittedGeneration: String,
        admittedNetwork: String?,
    ): Boolean = !session.cancelled.get() && callerCurrent(session.isCallerCurrent) && active === session &&
        gateway.modeGeneration() == admittedGeneration &&
        gateway.networkIdentity() == admittedNetwork

    private fun bootstrapHelpersForCurrentNetwork(session: Session): HelperBootstrap {
        if (!ownerCurrent(session)) return HelperBootstrap(false, false)
        val requested = gateway.startHelpers()
        if (!requested || !ownerCurrent(session)) return HelperBootstrap(requested, false)
        val network = session.networkId
        val state = loadState()
        if (network != null && gateway.networkIdentity() == network && state.dialogAutoConfirm &&
            state.dialogAutoConfirmNetwork == network && ownerCurrent(session)
        ) {
            gateway.enableAccessibilityHelper {
                loadState().let {
                        it.dialogAutoConfirm && it.dialogAutoConfirmNetwork == network
                    } && ownerCurrent(session) && gateway.networkIdentity() == network
            }
        }
        var healthy = ownerCurrent(session) && gateway.helpersHealthy()
        repeat(HELPER_HEALTH_ATTEMPTS - 1) {
            if (healthy || !ownerCurrent(session) ||
                !clock.sleep(HELPER_HEALTH_POLL_MS, session.cancelled)
            ) return@repeat
            healthy = ownerCurrent(session) && gateway.helpersHealthy()
        }
        return HelperBootstrap(requested, healthy)
    }

    private fun retryWave(
        session: Session,
        admittedGeneration: String,
        network: String,
        initial: Result,
    ): Result {
        val started = clock.elapsedTimeMs()
        var lastResult = initial
        var lastWriteElapsed = started
        var delayIndex = 0
        while (true) {
            val delay = if (delayIndex < RETRY_INITIAL_DELAYS_MS.size) {
                RETRY_INITIAL_DELAYS_MS[delayIndex]
            } else {
                RETRY_WRITE_SPACING_MS
            }
            delayIndex++
            if (!fresh(session, admittedGeneration, network)) return Result(Outcome.CANCELLED)
            val elapsed = (clock.elapsedTimeMs() - started).coerceAtLeast(0L)
            val remainingBudget = (RETRY_BUDGET_MS - elapsed).coerceAtLeast(0L)
            if (delay > remainingBudget ||
                !clock.sleep(delay.coerceAtLeast(0L), session.cancelled)
            ) {
                break
            }
            val currentSetting = gateway.readWirelessSetting()
                ?: return Result(Outcome.TRANSPORT_FAILURE)
            if (currentSetting == 1) {
                val transport = attemptTransport(session)
                if (transport.outcome != Outcome.NEEDS_DIALOG) {
                    store.recordRetry(network, transport.outcome.name, false)
                    return transport
                }
                lastResult = transport
                continue
            }
            gateway.checkForOpenDialog()
            // Poll on the documented 2/5/10/15-second cadence, but never write the
            // setting more often than once every 15 seconds.
            if (clock.elapsedTimeMs() - lastWriteElapsed < RETRY_WRITE_SPACING_MS) continue
            synchronized(session.mutationLock) {
                if (!fresh(session, admittedGeneration, network)) return Result(Outcome.CANCELLED)
                if (!store.recordWrite(network, clock.wallTimeMs(), session.generation, currentSetting)) {
                    return Result(Outcome.TRANSPORT_FAILURE, rollbackPartial = true)
                }
                session.wroteSetting = true
                if (!fresh(session, admittedGeneration, network)) return Result(Outcome.CANCELLED)
                when (gateway.writeWirelessSetting(1)) {
                    WriteResult.CONFIRMED -> {
                        lastWriteElapsed = clock.elapsedTimeMs()
                    }
                    WriteResult.UNCERTAIN -> {
                        reconcileOwnedSetting(session)
                        return Result(Outcome.TRANSPORT_FAILURE, rollbackPartial = session.wroteSetting)
                    }
                    WriteResult.REJECTED -> {
                        if (clearSessionOwnership(session)) session.wroteSetting = false
                        val rejected = Result(
                            Outcome.TRANSPORT_FAILURE,
                            rollbackPartial = session.wroteSetting,
                        )
                        store.recordRetry(network, rejected.outcome.name, false)
                        return rejected
                    }
                }
            }
            if (!clock.sleep(SETTING_SETTLE_MS, session.cancelled)) return Result(Outcome.CANCELLED)
            if (!fresh(session, admittedGeneration, network)) return Result(Outcome.CANCELLED)
            val settledSetting = gateway.readWirelessSetting()
                ?: return Result(Outcome.TRANSPORT_FAILURE, rollbackPartial = session.wroteSetting)
            if (settledSetting != 1) {
                lastResult = Result(Outcome.NEEDS_DIALOG, settingOwned = session.wroteSetting)
                continue
            }
            val transport = attemptTransport(session)
            if (transport.outcome != Outcome.NEEDS_DIALOG) {
                store.recordRetry(network, transport.outcome.name, false)
                return transport
            }
            lastResult = transport
        }
        store.recordRetry(network, lastResult.outcome.name, true)
        return lastResult
    }

    private fun sessionFresh(session: Session): Boolean {
        val admitted = session.admittedModeGeneration ?: return false
        val network = session.networkId ?: return false
        return fresh(session, admitted, network)
    }

    private fun fresh(session: Session, admittedGeneration: String, network: String): Boolean = try {
        val allowed = session.owner == Owner.MANUAL ||
            (loadState().automaticRestore && gateway.automaticRecoveryAllowed())
        allowed && modeAndNetworkFresh(session, admittedGeneration, network)
    } catch (_: Exception) {
        false
    }

    private fun reconcileOwnedSetting(session: Session): Boolean {
        if (!session.wroteSetting) return true
        val state = loadState()
        if (state.ownershipJournalInvalid || state.settingOwnerGeneration != session.generation ||
            state.settingOwnerNetwork != session.networkId ||
            gateway.networkIdentity() != session.networkId) return false
        val observed = gateway.readWirelessSetting() ?: return false
        val prior = state.priorSettingValue ?: return false
        if (gateway.networkIdentity() != session.networkId) return false
        if (observed == prior && clearSessionOwnership(session)) {
            session.wroteSetting = false
            return true
        }
        return observed == 1
    }

    private fun rollbackOwnedSetting(session: Session): Boolean {
        if (!session.wroteSetting) return true
        return try {
            val state = loadState()
            if (state.ownershipJournalInvalid || session.networkId.isNullOrBlank() ||
                state.settingOwnerGeneration != session.generation ||
                state.settingOwnerNetwork != session.networkId ||
                gateway.networkIdentity() != session.networkId) return false
            val prior = state.priorSettingValue ?: return false
            val current = gateway.readWirelessSetting() ?: return false
            if (gateway.networkIdentity() != session.networkId) return false
            if (current == prior) {
                if (!clearSessionOwnership(session)) return false
                session.wroteSetting = false
                return true
            }
            if (current != 1) return false
            val restored = gateway.writeWirelessSetting(prior) == WriteResult.CONFIRMED
            if (!restored || gateway.networkIdentity() != session.networkId ||
                gateway.readWirelessSetting() != prior ||
                gateway.networkIdentity() != session.networkId
            ) return false
            if (!clearSessionOwnership(session)) return false
            session.wroteSetting = false
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun clearSessionOwnership(session: Session): Boolean = try {
        store.clearOwnership(session.generation).also { cleared ->
            observedJournalMayBeOwned = !cleared
        }
    } catch (_: Exception) {
        observedJournalMayBeOwned = true
        false
    }

    private class AndroidGateway(private val context: Context) : Gateway {
        private val discovery = DiLink5AdbRecoveryDiscovery(context)
        // Coordinator probes must never recursively enqueue another recovery attempt.
        private val executor = AdbShellExecutor(context, automaticRecoveryRequestsAllowed = false)
        private val identityResult by lazy { AdbIdentityProvider.forFilesDirectory(context.filesDir).load() }
        private val certificate by lazy {
            AdbCertificateStore(context.filesDir).loadOrCreate(identityResult.identity).certificate
        }

        override fun apiLevel() = Build.VERSION.SDK_INT
        override fun automaticRecoveryAllowed(): Boolean =
            DiLink5AdbAutomaticRecoveryGate.allowed()
        override fun modeGeneration(): String? {
            DiLink5Platform.refreshActiveModeFromCommittedMarker()
            return WirelessAdbHeadUnit.generation()
        }
        override fun classicUsable(): Boolean = try {
            val marker = "OD_ADB_RECOVERY_PROBE"
            val result = executor.executeSync("printf '$marker'", 3_000)
            result.exitCode == 0 && result.output.contains(marker)
        } catch (_: Exception) {
            false
        }
        override fun identityPreviouslyAuthenticated() =
            AdbIdentityProvider.forFilesDirectory(context.filesDir).load().previouslyAuthenticated
        override fun hasWriteSecureSettings() = context.checkSelfPermission(
            Manifest.permission.WRITE_SECURE_SETTINGS,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        override fun seedWriteSecureSettings(): Boolean = try {
            executor.executeSync("pm grant ${com.overdrive.app.util.ShellUser.flag()} ${context.packageName} android.permission.WRITE_SECURE_SETTINGS", 5_000)
            hasWriteSecureSettings()
        } catch (_: Exception) {
            false
        }
        override fun networkIdentity() = discovery.currentNetwork()?.id
        override fun readWirelessSetting(): Int? = try {
            Settings.Global.getInt(context.contentResolver, WIRELESS_SETTING, 0)
        } catch (_: Exception) { null }
        override fun writeWirelessSetting(value: Int): WriteResult = try {
            val stored = Settings.Global.putInt(context.contentResolver, WIRELESS_SETTING, value)
            WriteResult.of(stored, value, if (stored) readWirelessSetting() else null)
        } catch (_: SecurityException) { WriteResult.REJECTED }
        catch (_: Exception) { WriteResult.UNCERTAIN }
        override fun discover(cancelled: AtomicBoolean, includeProperty: Boolean) =
            discovery.discover(DISCOVERY_TIMEOUT_MS, cancelled, includeProperty)
        override fun openTls(
            endpoint: DiLink5AdbRecoveryDiscovery.Endpoint,
            cancelled: AtomicBoolean,
        ): AdbTlsTransport.Result {
            if (!identityResult.previouslyAuthenticated) {
                return AdbTlsTransport.Result.AuthorizationRejected
            }
            val transport = AdbTlsTransport(identityResult.identity, certificate)
            val complete = AtomicBoolean(false)
            val cancellationWatcher = Thread({
                while (!complete.get() && !cancelled.get()) {
                    try { Thread.sleep(25) } catch (_: InterruptedException) { return@Thread }
                }
                if (cancelled.get()) transport.close()
            }, "AdbTlsCancel").apply { isDaemon = true }
            cancellationWatcher.start()
            return try {
                transport.use { it.openClassicListener(endpoint.address, endpoint.port) }
            } finally {
                complete.set(true)
                cancellationWatcher.interrupt()
            }
        }
        override fun proveFreshClassic(
            timeoutMs: Int,
            publishIfCurrent: ((() -> Unit) -> Boolean),
        ) = executor.installFreshAuthenticatedConnection(
            timeoutMs = timeoutMs,
            publishIfCurrent = publishIfCurrent,
        )

        override fun startHelpers(): Boolean = try {
            com.overdrive.app.ui.daemon.DaemonStartupManager.startOnBoot(context)
            true
        } catch (_: Exception) {
            false
        }

        // The DiLink 5 producer runs in this process, so this needs no ADB; unknown reads false.
        override fun parkedForWirelessPrompt(): Boolean = try {
            com.overdrive.app.byd.routing.DrivingSafetyGuard.isDiLink5AccOnAndParked()
        } catch (_: Throwable) {
            false
        }

        // A port that only times out may be a wedged adbd, unless its wireless port answers.
        override fun useTlsShellAfterRefusal(): Boolean =
            (DiLink5ClassicAdbRestart.adbPortRefusedNow() ||
                (AdbShellExecutor.isAdbPortClosedNow() && tlsShellAnswers())) &&
                AdbTlsShell.noteClassicRefused(context)

        override fun tlsShellInUse(): Boolean = AdbTlsShell.classicRefusedThisBoot(context)

        override fun tlsShellAnswers(): Boolean = try {
            AdbTlsShell.get(context).run("true", 8_000L, sensitive = false).exitCode == 0
        } catch (_: Exception) {
            false
        }

        override fun keyLifetime(): String? = Settings.Global.getString(context.contentResolver, KEY_LIFETIME_SETTING)
        override fun writeKeyLifetime(value: String?): Boolean =
            Settings.Global.putString(context.contentResolver, KEY_LIFETIME_SETTING, value)

        override fun log(line: String) {
            LogManager.getInstance().info("AdbRecovery", line)
            AdbRecoveryManager.restoreLog.add(line)
        }

        override fun helpersHealthy(): Boolean = try {
            val result = executor.executeSync("pidof byd_cam_daemon", 3_000)
            result.exitCode == 0 && result.output.trim().split(Regex("\\s+"))
                .any { it.toIntOrNull()?.let { pid -> pid > 0 } == true }
        } catch (_: Exception) {
            false
        }

        override fun dialogHelperReady() = com.overdrive.app.services.KeepAliveAccessibilityService.isRunning()

        override fun checkForOpenDialog() {
            com.overdrive.app.services.KeepAliveAccessibilityService.getInstance()?.checkWirelessDebuggingDialog()
        }

        override fun enableAccessibilityHelper(isCurrent: () -> Boolean): Boolean {
            if (com.overdrive.app.services.KeepAliveAccessibilityService.isRunning()) return true
            if (!isCurrent() || !accessibilityAttempted.compareAndSet(false, true)) return false

            val resolver = context.contentResolver
            val full = "${context.packageName}/${context.packageName}.services.KeepAliveAccessibilityService"
            val short = "${context.packageName}/.services.KeepAliveAccessibilityService"
            val priorRaw: String?
            val priorEnabled: Int
            try {
                priorRaw = Settings.Secure.getString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                )
                priorEnabled = Settings.Secure.getInt(
                    resolver,
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    0,
                )
            } catch (_: Throwable) {
                return false
            }

            val plan = AccessibilityServiceList.plan(priorRaw, full, short)
            val keptRaw = plan.withoutTarget
            val nextRaw = plan.withTarget

            fun restoreIfOwned(expected: String) {
                try {
                    val current = Settings.Secure.getString(
                        resolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    ).orEmpty()
                    if (current == expected) {
                        Settings.Secure.putString(
                            resolver,
                            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                            priorRaw,
                        )
                        Settings.Secure.putInt(
                            resolver,
                            Settings.Secure.ACCESSIBILITY_ENABLED,
                            priorEnabled,
                        )
                    }
                } catch (_: Throwable) {
                }
            }

            if (!isCurrent()) return false
            val removed = try {
                Settings.Secure.putString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    keptRaw,
                )
            } catch (_: Throwable) {
                false
            }
            if (!removed) return false

            val settleDeadline = android.os.SystemClock.elapsedRealtime() + 200L
            while (android.os.SystemClock.elapsedRealtime() < settleDeadline) {
                if (!isCurrent()) {
                    restoreIfOwned(keptRaw)
                    return false
                }
                try {
                    Thread.sleep(20L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    restoreIfOwned(keptRaw)
                    return false
                }
            }
            if (!isCurrent()) {
                restoreIfOwned(keptRaw)
                return false
            }

            val added = try {
                Settings.Secure.putString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    nextRaw,
                ) && Settings.Secure.putInt(
                    resolver,
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    1,
                )
            } catch (_: Throwable) {
                false
            }
            if (!added || !isCurrent()) {
                restoreIfOwned(nextRaw)
                return false
            }
            val confirmed = try {
                val readback = Settings.Secure.getString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                )
                val globallyEnabled = Settings.Secure.getInt(
                    resolver,
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    0,
                ) == 1
                AccessibilityServiceList.isEnabled(
                    readback,
                    globallyEnabled,
                    full,
                    short,
                ) && isCurrent()
            } catch (_: Throwable) {
                false
            }
            if (!confirmed) restoreIfOwned(nextRaw)
            return confirmed
        }
    }

    private object SystemClock : Clock {
        override fun wallTimeMs() = java.lang.System.currentTimeMillis()
        override fun elapsedTimeMs() = android.os.SystemClock.elapsedRealtime()
        override fun sleep(ms: Long, cancelled: AtomicBoolean): Boolean {
            if (ms <= 0L) return !cancelled.get()
            val started = elapsedTimeMs()
            while (!cancelled.get()) {
                val elapsed = (elapsedTimeMs() - started).coerceAtLeast(0L)
                val remaining = (ms - elapsed).coerceAtLeast(0L)
                if (remaining == 0L) break
                try { Thread.sleep(minOf(100L, remaining)) }
                catch (_: InterruptedException) { Thread.currentThread().interrupt(); return false }
            }
            return !cancelled.get()
        }
    }

    companion object {
        private const val WIRELESS_SETTING = "adb_wifi_enabled"
        private const val KEY_LIFETIME_SETTING = "adb_allowed_connection_time"
        /** What Developer options write for "Disable adb authorization timeout". */
        private const val KEYS_FOR_GOOD = "0"
        private const val AUTOMATIC_SCOPE_ANY = "<current-network>"
        private const val EPHEMERAL_NETWORK_PREFIX = "ephemeral:"
        private const val SETTING_SETTLE_MS = 1_500L
        private const val DISCOVERY_TIMEOUT_MS = 15_000L
        private const val CLASSIC_POLL_ATTEMPTS = 15
        private const val CLASSIC_POLL_INTERVAL_MS = 1_000L
        private const val CLASSIC_POLL_BUDGET_MS = 30_000L
        private const val CLASSIC_PROBE_TIMEOUT_MS = 2_000L
        private const val DIALOG_HELPER_WAIT_MS = 20_000L
        private const val DIALOG_HELPER_POLL_MS = 500L
        private const val HELPER_HEALTH_ATTEMPTS = 4
        private const val HELPER_HEALTH_POLL_MS = 250L
        private const val COOLDOWN_MS = 10L * 60 * 1000
        private const val SHORT_COOLDOWN_MS = 60_000L
        private const val PARKED_RECHECK_MS = 15_000L
        private const val RETRY_WRITE_SPACING_MS = 15_000L
        private const val RETRY_BUDGET_MS = 5L * 60 * 1000
        private const val TRANSPORT_QUIESCE_TIMEOUT_MS = 35_000L
        private val RETRY_INITIAL_DELAYS_MS = longArrayOf(2_000, 5_000, 10_000, 15_000)
        /** adbd's wireless port wasn't reached, or didn't work out. */
        private val NOT_REACHED = setOf(Outcome.NO_LISTENER, Outcome.TLS_FAILURE, Outcome.TRANSPORT_FAILURE)
        // Not NO_VALIDATED_WIFI (the fallback checks Wi-Fi live), NEEDS_DIALOG, CANCELLED or BUSY.
        private val AUTOMATIC_TLS_FAILURES = setOf(
            Outcome.UNSUPPORTED_API, Outcome.MISSING_PERMISSION, Outcome.TRUST_LOST,
            Outcome.NO_LISTENER, Outcome.TLS_FAILURE, Outcome.AUTHORIZATION_REJECTED,
            Outcome.TRANSPORT_FAILURE,
        )
        private val accessibilityAttempted = AtomicBoolean(false)
        private val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "AdbRecovery").apply { isDaemon = true }
        }
        @Volatile private var instance: DiLink5AdbRecoveryCoordinator? = null

        @JvmStatic
        fun get(context: Context): DiLink5AdbRecoveryCoordinator = instance
            ?: synchronized(this) {
                instance ?: DiLink5AdbRecoveryCoordinator(
                    AndroidGateway(context.applicationContext),
                    DiLink5AdbRecoveryStateStore(context.applicationContext),
                ).also { instance = it }
            }
    }
}

internal object AccessibilityServiceList {
    data class Plan(val withoutTarget: String, val withTarget: String)

    fun plan(raw: String?, fullComponent: String, shortComponent: String): Plan {
        val preserved = LinkedHashSet(
            raw.orEmpty().split(':').map(String::trim).filter(String::isNotEmpty)
                .filterNot { it == fullComponent || it == shortComponent },
        )
        return Plan(
            preserved.joinToString(":"),
            (preserved + fullComponent).joinToString(":"),
        )
    }

    fun containsTarget(raw: String?, fullComponent: String, shortComponent: String): Boolean =
        raw.orEmpty().split(':').map(String::trim).any {
            it == fullComponent || it == shortComponent
        }

    fun isEnabled(
        raw: String?,
        globallyEnabled: Boolean,
        fullComponent: String,
        shortComponent: String,
    ): Boolean = globallyEnabled && containsTarget(raw, fullComponent, shortComponent)
}

internal object DiLink5AdbAutomaticRecoveryGate {
    private const val PREFS = "adb_recovery_gate"
    private const val UNKNOWN_BOOT = "unknown-boot"

    /** Boot id and mtime of the park marker present when this boot started (BootReceiver's record). */
    @Volatile private var bootMarker: Pair<String, Long>? = null

    fun allowed(): Boolean = try {
        val marker = java.io.File(com.overdrive.app.ui.model.ParkedShutdown.MARKER_PATH)
        !marker.exists() ||
            com.overdrive.app.ui.daemon.DaemonStartupManager.recoveryInProgress ||
            // The marker this boot started with is a boot recovery (as BootReceiver treats it). Its
            // erase needs ADB, so the gate stays open after that erase times out.
            (WirelessAdbHeadUnit.isCurrent() && isBootMarker(marker.lastModified()))
    } catch (_: Throwable) {
        false
    }

    /**
     * BootReceiver, on a boot broadcast: records the park marker present as this boot (or quick
     * boot, which BootReceiver also treats as a recovery) starts. A later park writes a new marker.
     */
    fun noteBootMarker(context: Context) {
        if (!WirelessAdbHeadUnit.isCurrent()) return
        try {
            val bootId = com.overdrive.app.power.AdbRecoveryLease.currentBootId()
            val mtime = java.io.File(com.overdrive.app.ui.model.ParkedShutdown.MARKER_PATH).lastModified()
            if (bootId == UNKNOWN_BOOT || mtime <= 0L) return
            bootMarker = bootId to mtime
            prefs(context).edit().putString("bootId", bootId).putLong("markerMtime", mtime).commit()
        } catch (_: Throwable) {
        }
    }

    /** Main-process start: an app restart later in the boot keeps BootReceiver's record. */
    fun load(context: Context) {
        if (!WirelessAdbHeadUnit.isCurrent()) return
        try {
            val prefs = prefs(context)
            val bootId = prefs.getString("bootId", null) ?: return
            if (bootMarker == null) bootMarker = bootId to prefs.getLong("markerMtime", 0L)
        } catch (_: Throwable) {
        }
    }

    /** Compared by equality, so a clock step can't make a marker from this boot look older. */
    private fun isBootMarker(mtime: Long): Boolean {
        val bootId = com.overdrive.app.power.AdbRecoveryLease.currentBootId()
        if (bootId == UNKNOWN_BOOT) return markerPredatesBoot(mtime)
        val recorded = bootMarker ?: return false
        return mtime > 0L && recorded.first == bootId && recorded.second == mtime
    }

    private fun prefs(context: Context) = context.createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun markerPredatesBoot(
        lastModifiedMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        elapsedMs: Long = android.os.SystemClock.elapsedRealtime(),
    ): Boolean = lastModifiedMs > 0L && lastModifiedMs < nowMs - elapsedMs
}
