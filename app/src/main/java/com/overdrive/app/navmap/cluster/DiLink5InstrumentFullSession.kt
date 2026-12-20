package com.overdrive.app.navmap.cluster

import android.content.Context
import android.os.Bundle
import android.provider.Settings
import com.overdrive.app.config.UnifiedConfigManager
import com.overdrive.app.launcher.dilink5.cluster.Di5HdmiExperimentDiagnostics
import com.overdrive.app.launcher.dilink5.cluster.Sealion7HdmiProjection
import com.overdrive.app.logging.DaemonLogger
import com.overdrive.app.monitor.AccMonitor
import com.overdrive.app.monitor.BoundedShell
import com.overdrive.app.navmap.cluster.ClusterCommContract.RESULT_BAD_REQUEST
import com.overdrive.app.navmap.cluster.ClusterCommContract.RESULT_BIND_TIMEOUT
import com.overdrive.app.navmap.cluster.ClusterCommContract.RESULT_EXPIRED
import com.overdrive.app.navmap.cluster.ClusterCommContract.RESULT_INSTRUMENT_ALREADY_FULL
import com.overdrive.app.navmap.cluster.ClusterCommContract.RESULT_INSTRUMENT_GUARD_FAILED
import com.overdrive.app.navmap.cluster.ClusterCommContract.RESULT_INSTRUMENT_MODE_CHANGED
import com.overdrive.app.navmap.cluster.ClusterCommContract.abandonMapFocus
import com.overdrive.app.navmap.cluster.ClusterCommContract.displayModeDirect
import com.overdrive.app.navmap.cluster.ClusterCommContract.mapFocusDirect
import com.overdrive.app.navmap.cluster.ClusterCommContract.naviState
import com.overdrive.app.navmap.cluster.ClusterCommContract.presentation
import com.overdrive.app.navmap.cluster.ClusterCommDispatcher.Reply
import org.json.JSONObject

/** Temporary Instrument Full for the verified Sealion 7 hosted HDMI path. */
internal object DiLink5InstrumentFullSession {
    internal const val MARKER = "di5InstrumentFullOwner"
    // Separate key keeps saved-Full wakes invisible to older builds that only understand saved-Off owners.
    internal const val WAKE_MARKER = "di5InstrumentFullWakeOwner"
    // Same for saved Simple: an older build would take it for saved Off and drop it without restoring.
    internal const val SIMPLE_MARKER = "di5InstrumentFullSimpleOwner"
    private const val REQUEST_MS = 4_000L
    private const val UNKNOWN = -1
    private const val OFF = 1
    private const val SIMPLE = 2
    internal const val FULL = 4
    private val lock = Any()
    private val logger by lazy { DaemonLogger.getInstance("DiLink5InstrumentFull") }

    internal data class Owner(
        val generation: Long,
        val bootId: String,
        val closing: Boolean = false,
        val legacyMapFocus: Boolean = false,
        val rebootRestore: Boolean = false,
        // Only set after a close is known not to have reached the OEM service.
        val closeNotSent: Boolean = false,
        val savedOffPending: Boolean = false,
        // Woke QNX presentation while Instrument Navigation was already saved as Full; restores Full.
        val savedFullWake: Boolean = false,
        val savedFullPending: Boolean = false,
        // Opened while Instrument Navigation was saved as Simple; restored like a saved Off.
        val savedSimple: Boolean = false,
    ) {
        val expectedCommandCount: Int get() = commandBuilders(this).size

        /** The Instrument Navigation selection this owner puts back. */
        val savedMode: Int get() = when {
            savedFullWake -> FULL
            savedSimple -> SIMPLE
            else -> OFF
        }

        fun encode(): String = JSONObject()
            .put("generation", generation)
            .put("bootId", bootId)
            .put("closing", closing)
            .put("legacyMapFocus", legacyMapFocus)
            .put("rebootRestore", rebootRestore)
            .put("closeNotSent", closeNotSent)
            .put("savedOffPending", savedOffPending)
            .put("savedFullWake", savedFullWake)
            .put("savedFullPending", savedFullPending)
            .put("savedSimple", savedSimple)
            .toString()

        companion object {
            fun decode(raw: String): Owner? = try {
                val json = JSONObject(raw)
                val generation = json.getLong("generation")
                val bootId = json.getString("bootId")
                val closing = json.getBoolean("closing")
                // Owners persisted before this field could have acquired OEM map focus.
                val legacyMapFocus = !json.has("legacyMapFocus") || json.getBoolean("legacyMapFocus")
                val rebootRestore = json.has("rebootRestore") && json.getBoolean("rebootRestore")
                val closeNotSent = json.has("closeNotSent") && json.getBoolean("closeNotSent")
                val savedOffPending = json.has("savedOffPending") && json.getBoolean("savedOffPending")
                val savedFullWake = json.has("savedFullWake") && json.getBoolean("savedFullWake")
                val savedFullPending = json.has("savedFullPending") && json.getBoolean("savedFullPending")
                val savedSimple = json.has("savedSimple") && json.getBoolean("savedSimple")
                if (generation > 0 && bootId.isNotBlank() && (closing || !rebootRestore && !closeNotSent) &&
                    (!savedOffPending || closing && !closeNotSent && !savedFullWake) &&
                    (!savedFullPending || closing && !closeNotSent && savedFullWake) &&
                    (!savedFullWake || !legacyMapFocus && !rebootRestore && !closeNotSent) &&
                    (!savedSimple || !savedFullWake && !legacyMapFocus)
                ) {
                    Owner(
                        generation, bootId, closing, legacyMapFocus, rebootRestore,
                        closeNotSent, savedOffPending, savedFullWake, savedFullPending, savedSimple,
                    )
                } else null
            } catch (_: Exception) {
                null
            }
        }
    }

    internal interface Io {
        /** A null owner means absent. An unreadable store must throw. */
        fun readOwner(): Owner?
        fun writeOwner(owner: Owner?): Boolean
        fun readMode(): Int
        /** Steps the saved Off or Simple [saved] to Full, only while the setting still reads [saved]. */
        fun raiseSavedToFull(saved: Int): Boolean
        /** Puts [saved] back, only while the setting still reads Full. */
        fun restoreSavedIfFull(saved: Int): Boolean
        fun lowerSavedFullToOff(): Boolean
        fun restoreSavedFullIfOff(): Boolean
        fun accOn(): Boolean
        fun dispatch(owner: Owner): Reply
        /** Sends [commands] with no owner, as BYD's size request goes: the app checks no journal for them. */
        fun dispatch(commands: List<() -> Bundle>): Reply
    }

    internal class Lifecycle(private val io: Io, private val log: (String) -> Unit = {}) {
        fun start(generation: Long, bootId: String, current: () -> Boolean): Boolean {
            if (!current() || io.readOwner() != null) return false
            val mode = io.readMode()
            if (mode != OFF && mode != SIMPLE && mode != FULL) return false
            if (!io.accOn() || generation <= 0 || bootId.isBlank()) return mode == FULL && current()
            val owner = Owner(generation, bootId, savedFullWake = mode == FULL, savedSimple = mode == SIMPLE)
            if (!io.writeOwner(owner)) return false
            if (!current() || !io.accOn() || Thread.currentThread().isInterrupted) {
                io.writeOwner(null)
                return false
            }
            val reply = io.dispatch(owner)
            if (reply.ok() && reply.sent == owner.expectedCommandCount) return current()
            if (definitelyNotSent(reply)) {
                val cleared = io.writeOwner(null)
                return cleared && !owner.savedFullWake && reply.code == RESULT_INSTRUMENT_ALREADY_FULL && current()
            }
            return false
        }

        /**
         * Re-sends this session's open (Full, presentation, navi state, map focus 1) for the live,
         * non-closing owner [generation] — the CarPlay reclaim (#1687). Never starts a new session.
         */
        fun reassert(generation: Long): Boolean {
            val owner = io.readOwner() ?: return false
            if (owner.generation != generation || owner.closing || owner.closeNotSent ||
                owner.savedOffPending || owner.savedFullPending || !io.accOn()
            ) return false
            val reply = io.dispatch(owner)
            return reply.ok() && reply.sent == owner.expectedCommandCount
        }

        /** [Reclaim.OPEN] is [reassert], [Reclaim.MAP_FOCUS] is [reassertMapFocus]; [Reclaim.NONE] sends nothing. */
        fun reclaim(kind: Reclaim, generation: Long, openGeneration: Long): Boolean = when (kind) {
            Reclaim.OPEN -> reassert(generation)
            Reclaim.MAP_FOCUS -> reassertMapFocus(generation, openGeneration)
            Reclaim.NONE -> false
        }

        /**
         * The CarPlay reclaim where BYD's size request opened the instrument ([NaviSize]): only the open's map focus
         * ([MAP_FOCUS_ONLY]), for the session [generation] whose open is live ([openGeneration]), on [reassert]'s
         * rules. Such an open records no owner, so one in the journal is an older direct open still to be restored.
         */
        fun reassertMapFocus(generation: Long, openGeneration: Long): Boolean {
            val skipped = when {
                generation <= 0 || openGeneration != generation -> "no_open"
                io.readOwner() != null -> "restore_pending"
                !io.accOn() -> "acc_off"
                else -> null
            }
            val reply = if (skipped == null) io.dispatch(MAP_FOCUS_ONLY) else null
            val sent = reply != null && reply.ok() && reply.sent == MAP_FOCUS_ONLY.size
            log("Instrument map focus request on an unmeasured build generation=$generation sent=$sent " +
                "result=${reply?.name() ?: skipped}")
            return sent
        }

        /**
         * @param carPlayHoldsCluster CarPlay's map has cluster focus and this session yielded to it (#1687). A saved-Full
         *        wake then leaves Full alone: stepping Full -> Off -> Full would briefly take the cluster from CarPlay.
         */
        fun release(generation: Long?, bootId: String, carPlayHoldsCluster: Boolean = false): Boolean {
            val owner = io.readOwner() ?: return true
            if (generation != null && generation != owner.generation) return true
            if (bootId.isBlank()) return false
            val previousBoot = owner.bootId != bootId
            val event = "Instrument Full close generation=${owner.generation}"
            if (previousBoot && owner.savedFullWake && !owner.savedFullPending) {
                log("$event previous boot saved-Full wake cleared")
                return io.writeOwner(null)
            }
            val retryAcrossBoot = !owner.closing || owner.closeNotSent
            // This session's own saved-mode restore survives a reboot: Android may stop us
            // mid-restore while the setting is temporarily flipped.
            val interruptedRestore = owner.savedOffPending && !owner.rebootRestore || owner.savedFullPending
            if (previousBoot && !retryAcrossBoot && !interruptedRestore) {
                log("$event previous boot close unconfirmed, clearing owner")
                return io.writeOwner(null)
            }
            if (!io.accOn()) {
                if (previousBoot) log("$event waiting for authoritative ACC on after reboot")
                return false
            }
            if (owner.savedOffPending) return finishSavedOff(owner, previousBoot)
            if (owner.savedFullPending) return finishSavedFull(owner, previousBoot, carPlayHoldsCluster)
            val mode = io.readMode()
            if (previousBoot) {
                log("$event recovering previous boot owner closeNotSent=${owner.closeNotSent} mode=$mode")
                if (mode !in OFF..FULL) return false
                if (mode != FULL) return io.writeOwner(null)
            }
            // Invalidate any late open and consume retry permission before dispatch. A lost
            // acknowledgement or a failed clear must never replay a possibly successful Off.
            val closing = owner.copy(
                bootId = bootId, closing = true, rebootRestore = previousBoot || owner.rebootRestore,
                closeNotSent = false,
            )
            if (closing != owner && !io.writeOwner(closing)) return false
            val reply = io.dispatch(closing)
            val expected = closing.expectedCommandCount
            val complete = reply.ok() && reply.sent == expected
            val superseded = reply.answered && reply.code == RESULT_INSTRUMENT_MODE_CHANGED
            // Only an Off or Simple start owns a temporary Full. A failed shutdown read doesn't
            // supersede that ownership when the close is known to have sent nothing.
            val selectionAllowsRetry = mode == UNKNOWN || savedModeDisposition(mode, closing) == null
            val knownUnsent = !reply.dispatched || reply.answered && reply.sent == 0 &&
                (reply.definitive() || reply.code == RESULT_BIND_TIMEOUT || reply.code == RESULT_EXPIRED)
            log("$event previousBoot=$previousBoot mode=$mode " +
                "result=${reply.name()} sent=${reply.sent}/$expected")
            if (complete) {
                val pending = if (closing.savedFullWake) {
                    closing.copy(savedFullPending = true)
                } else {
                    closing.copy(savedOffPending = true)
                }
                return io.writeOwner(pending) && if (pending.savedFullPending) {
                    finishSavedFull(pending, previousBoot = false, carPlayHoldsCluster = carPlayHoldsCluster)
                } else {
                    finishSavedOff(pending, previousBoot = false)
                }
            }
            if (superseded) return io.writeOwner(null)
            if (!closing.savedFullWake && retryAcrossBoot && selectionAllowsRetry && knownUnsent &&
                io.writeOwner(closing.copy(closeNotSent = true))
            ) {
                log("$event confirmed unsent, retained for reboot recovery")
            }
            return false
        }

        // The mode goes back through the Android setting, whose observer updates QNX and
        // the car's navigation. Verified separately, so a retry need not resend the batch.
        // A saved Simple takes the same steps as a saved Off.
        private fun finishSavedOff(owner: Owner, previousBoot: Boolean): Boolean {
            if (io.readOwner() != owner || !io.accOn()) return false
            val saved = owner.savedMode
            val label = if (saved == SIMPLE) "Simple" else "Off"
            var before = io.readMode()
            // After a reboot the cluster service reloads the setting from QNX, so the saved mode is final.
            if (!owner.rebootRestore && !previousBoot && before == saved) {
                // This boot's open left the setting as it was. The observer only acts on a
                // change, so step it to Full first and then back.
                val raised = io.raiseSavedToFull(saved)
                val after = io.readMode()
                log("Instrument Full saved $label raise generation=${owner.generation} " +
                    "write=$raised readback=$after")
                if (after != FULL) return after in OFF until FULL && after != saved && io.writeOwner(null)
                before = after
            }
            if (before in OFF until FULL) return io.writeOwner(null)
            if (before != FULL) return false
            val written = io.restoreSavedIfFull(saved)
            val after = io.readMode()
            log("Instrument Full saved $label recovery generation=${owner.generation} " +
                "before=$before write=$written readback=$after")
            return after in OFF until FULL && io.writeOwner(null)
        }

        // Mirror of finishSavedOff for a saved-Full wake: step Full -> Off -> Full through the
        // Android setting so the OEM observer updates QNX without sending close messages on the
        // car navigation's behalf.
        private fun finishSavedFull(owner: Owner, previousBoot: Boolean, carPlayHoldsCluster: Boolean = false): Boolean {
            if (io.readOwner() != owner || !io.accOn()) return false
            var before = io.readMode()
            if (!previousBoot && before == FULL && carPlayHoldsCluster) {
                log("Instrument Full saved Full kept generation=${owner.generation}: CarPlay holds the cluster")
                return io.writeOwner(null)
            }
            // After a reboot QNX has already reset, so Full is final and only an interrupted Off needs restoring.
            if (!previousBoot && before == FULL) {
                val lowered = io.lowerSavedFullToOff()
                val after = io.readMode()
                log("Instrument Full saved Full lower generation=${owner.generation} " +
                    "write=$lowered readback=$after")
                if (after != OFF) return after in SIMPLE until FULL && io.writeOwner(null)
                before = after
            }
            if (before in SIMPLE..FULL) return io.writeOwner(null)
            if (before != OFF) return false
            val written = io.restoreSavedFullIfOff()
            val after = io.readMode()
            log("Instrument Full saved Full recovery generation=${owner.generation} " +
                "before=$before write=$written readback=$after")
            return after in SIMPLE..FULL && io.writeOwner(null)
        }

        fun isSelectionCurrent(generation: Long, onModeRead: (Int) -> Unit = {}): Boolean {
            val owner = io.readOwner()
            val mode = io.readMode().also(onModeRead)
            if (owner == null) return mode == FULL
            if (owner.generation != generation || owner.closing) return false
            if (owner.savedFullWake) {
                if (mode in OFF until FULL) {
                    io.writeOwner(null)
                    return false
                }
                return mode == FULL
            }
            if (mode in OFF..FULL && mode != owner.savedMode) {
                // Remember an observed driver override before a subsequent shutdown
                // makes the setting unreadable.
                io.writeOwner(null)
                return false
            }
            return mode == owner.savedMode
        }

        private fun definitelyNotSent(reply: Reply): Boolean {
            if (!reply.dispatched) return true
            if (!reply.answered || reply.sent != 0) return false
            return reply.definitive() || when (reply.code) {
                RESULT_BAD_REQUEST, RESULT_BIND_TIMEOUT, RESULT_EXPIRED,
                RESULT_INSTRUMENT_ALREADY_FULL, RESULT_INSTRUMENT_MODE_CHANGED,
                RESULT_INSTRUMENT_GUARD_FAILED -> true
                else -> false
            }
        }
    }

    fun isSupportedSelection(startGeneration: Long? = null): Boolean {
        // Outside the measured builds BYD's own request raises any size, Small included.
        if (NaviSize.applies()) return readDaemonSavedMode(startGeneration) in OFF..FULL
        if (!Sealion7HdmiProjection.mayOpenInstrumentMode()) return false
        val mode = readDaemonSavedMode(startGeneration)
        return mode == OFF || mode == SIMPLE || mode == FULL
    }

    /** False only outside the measured builds, when the size still has to change and the car is not in Park. */
    fun mayOpenNow(): Boolean = !NaviSize.applies() || inParkOrFull()

    /** A new open changes nothing the driver sees (the dash already reads Full), or the car is in Park. */
    fun inParkOrFull(): Boolean = readDaemonSavedMode() == FULL || parked()

    /** A retried open: the measured builds re-send the direct open and map focus, so Park only. */
    fun retryMayOpen(): Boolean = if (NaviSize.applies()) inParkOrFull() else parked()

    /** [retryMayOpen] for the direct open itself (under the task lock); BYD's request already went out in Park. */
    fun retryOpenAllowed(): Boolean = NaviSize.applies() || parked()

    /** Outside the measured builds: Full through BYD's request, read back (at most [NaviSize.RAISE_WAIT_MS]); no lock held. */
    fun raiseSize(context: Context, current: () -> Boolean): Boolean = !NaviSize.applies() || NaviSize.raise(context, current)

    /** DiLink 5's ACC-on, Park and stationary gate; without the DiLink 5 mode, a fresh P from the gear poller. */
    fun parked(): Boolean = try {
        if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
            com.overdrive.app.byd.routing.DrivingSafetyGuard.isDiLink5AccOnAndParked()
        } else {
            com.overdrive.app.monitor.GearMonitor.getInstance().getFreshSample()?.gear == com.overdrive.app.monitor.GearMonitor.GEAR_P
        }
    } catch (_: Throwable) {
        false
    }

    /** The panel watchdog's read: true current, false a definite other reading, null when unreadable (no evidence). */
    fun selectionEvidence(context: Context, generation: Long, active: Boolean, observeMode: (Int?) -> Unit): Boolean? {
        val byd = NaviSize.applies()
        if (!byd && !active && !Sealion7HdmiProjection.mayOpenInstrumentMode()) return false
        var mode: Int? = null
        val current = if (active && !byd) {
            isSelectionCurrent(context, generation) { mode = it }
        } else {
            val read = readDaemonSavedMode().also { mode = it }
            // Once the raise read Full back, any other size is the driver's.
            if (byd) (if (NaviSize.raised) read == FULL else read in OFF..FULL) else read == OFF || read == SIMPLE || read == FULL
        }
        val observed = mode
        observeMode(observed)
        return when {
            current -> true
            observed == null || observed !in OFF..FULL -> null
            else -> false
        }
    }

    fun isSelectionCurrent(context: Context, generation: Long, observeMode: (Int?) -> Unit): Boolean {
        var mode: Int? = null
        val current = synchronized(lock) {
            attempt { Lifecycle(RuntimeIo(context)).isSelectionCurrent(generation) { mode = it } }
        }
        observeMode(mode)
        return current
    }

    fun start(context: Context, generation: Long, bootId: String, current: () -> Boolean = { true }): Boolean {
        // BYD's request opened the instrument for this session; its close forgets it.
        if (NaviSize.applies()) {
            return (NaviSize.raised && current()).also { if (it) NaviSize.openGeneration = generation }
        }
        if (!Sealion7HdmiProjection.mayOpenInstrumentMode()) return false
        return synchronized(lock) {
            attempt { Lifecycle(RuntimeIo(context)).start(generation, bootId, current) }
        }.also { Di5HdmiExperimentDiagnostics.step(context, "instrument open generation=$generation started=$it") }
    }

    fun release(context: Context, generation: Long, bootId: String, carPlayHoldsCluster: Boolean = false): Boolean =
        restore(context, generation, bootId, carPlayHoldsCluster).also { putBackSize(context) }

    /** Outside the measured builds: the owner's size goes back (in Park, while the dash still reads Full). */
    fun putBackSize(context: Context) {
        if (NaviSize.applies()) NaviSize.close(context)
    }

    /** What the CarPlay reclaim (#1687) sends on this head unit. */
    internal enum class Reclaim { NONE, OPEN, MAP_FOCUS }

    /**
     * The measured builds re-send the direct open ([mayOpen]). Where BYD's size request opens the instrument
     * ([naviSize]) there is no open to re-send: an unmeasured Android 11 Sealion 7 asks for its map focus alone, any
     * other head unit for nothing.
     */
    internal fun reclaimKind(naviSize: Boolean, unmeasuredSealion7: () -> Boolean, mayOpen: () -> Boolean): Reclaim =
        when {
            naviSize -> if (unmeasuredSealion7()) Reclaim.MAP_FOCUS else Reclaim.NONE
            mayOpen() -> Reclaim.OPEN
            else -> Reclaim.NONE
        }

    /** CarPlay reclaim (#1687): re-send the live session's open or its map focus ([reclaimKind]); false without one. */
    fun reassert(context: Context, generation: Long): Boolean {
        // BYD's own request has no map focus to re-send; the rest of the direct open stays on the measured builds.
        val kind = reclaimKind(NaviSize.applies(), { Sealion7HdmiProjection.isUnmeasuredSealion7() }) {
            Sealion7HdmiProjection.mayOpenInstrumentMode()
        }
        if (kind == Reclaim.NONE) return false
        return synchronized(lock) {
            attempt { Lifecycle(RuntimeIo(context), logger::info).reclaim(kind, generation, NaviSize.openGeneration) }
        }
    }

    fun recover(context: Context, bootId: String): Boolean = restore(context, null, bootId)

    fun hasPendingRestore(): Boolean {
        if (!Sealion7HdmiProjection.mayRestoreInstrumentMode()) return false
        return try {
            loadOwner() != null
        } catch (_: Exception) {
            true
        }
    }

    private fun restore(context: Context, generation: Long?, bootId: String, carPlayHoldsCluster: Boolean = false): Boolean {
        // Never tied to a switch: turning the #1827 test mode off must still put the mode back.
        if (!Sealion7HdmiProjection.mayRestoreInstrumentMode()) return true
        // #1827 diagnostics: only a restore that had an owner to act on is worth a log line.
        val logged = Sealion7HdmiProjection.isExperimentHeadUnit() && hasPendingRestore()
        return synchronized(lock) {
            // A superseded start may immediately clean up on its interrupted worker.
            val interrupted = Thread.interrupted()
            try {
                attempt { Lifecycle(RuntimeIo(context), logger::info).release(generation, bootId, carPlayHoldsCluster) }
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
        }.also { if (logged) Di5HdmiExperimentDiagnostics.step(context, "instrument restore generation=$generation done=$it") }
    }

    private inline fun attempt(action: () -> Boolean): Boolean = try {
        action()
    } catch (failure: Exception) {
        logger.warn("Instrument Full session state unavailable: ${failure.javaClass.simpleName}")
        false
    }

    private class RuntimeIo(private val context: Context) : Io {
        override fun readOwner(): Owner? = loadOwner()

        override fun writeOwner(owner: Owner?): Boolean = UnifiedConfigManager.updateValues(
            "projection", ownerJournalValues(owner),
        ).also { saved ->
            if (!saved) logger.warn("Instrument Full journal write failed: owner=${owner?.encode() ?: "clear"}")
        }

        override fun readMode(): Int = readDaemonSavedMode()

        override fun raiseSavedToFull(saved: Int): Boolean {
            val key = ClusterCommContract.INSTRUMENT_MODE_SETTING
            val settings = "/system/bin/settings"
            // The pause lets the cluster service pass Full on before the saved-mode write.
            return BoundedShell.run(
                """[ "$($settings get global $key)" = "$saved" ] && $settings put global $key $FULL && sleep 1""",
                BoundedShell.DEFAULT_DEADLINE_MS + 1_000L,
            ).ok()
        }

        override fun restoreSavedIfFull(saved: Int): Boolean {
            val key = ClusterCommContract.INSTRUMENT_MODE_SETTING
            // Recheck in the writing shell to narrow the race with the vehicle settings UI.
            val settings = "/system/bin/settings"
            return BoundedShell.run(
                """[ "$($settings get global $key)" = "$FULL" ] && exec $settings put global $key $saved""",
                BoundedShell.DEFAULT_DEADLINE_MS,
            ).ok()
        }

        override fun lowerSavedFullToOff(): Boolean {
            val key = ClusterCommContract.INSTRUMENT_MODE_SETTING
            val settings = "/system/bin/settings"
            // The pause lets the cluster service pass Off on before the Full write.
            return BoundedShell.run(
                """[ "$($settings get global $key)" = "$FULL" ] && $settings put global $key $OFF && sleep 1""",
                BoundedShell.DEFAULT_DEADLINE_MS + 1_000L,
            ).ok()
        }

        override fun restoreSavedFullIfOff(): Boolean {
            val key = ClusterCommContract.INSTRUMENT_MODE_SETTING
            // Recheck in the writing shell to narrow the race with the vehicle settings UI.
            val settings = "/system/bin/settings"
            return BoundedShell.run(
                """[ "$($settings get global $key)" = "$OFF" ] && exec $settings put global $key $FULL""",
                BoundedShell.DEFAULT_DEADLINE_MS,
            ).ok()
        }

        override fun accOn(): Boolean = AccMonitor.isAccStateAuthoritative() && AccMonitor.isAccOn()

        override fun dispatch(owner: Owner): Reply =
            ClusterCommDispatcher.dispatch(context, null, REQUEST_MS, owner.encode()).also {
                Di5HdmiExperimentDiagnostics.step(context, "instrument ${if (owner.closing) "close" else "open"} " +
                    "commands=${owner.expectedCommandCount} reply=${it.name()} sent=${it.sent}", withSettings = false)
                if (!it.ok() && it.code != RESULT_INSTRUMENT_ALREADY_FULL &&
                    it.code != RESULT_INSTRUMENT_MODE_CHANGED
                ) logger.warn("Instrument Full ${if (owner.closing) "restore" else "open"}: ${it.name()}")
            }

        override fun dispatch(commands: List<() -> Bundle>): Reply =
            ClusterCommDispatcher.dispatch(context, commands.map { it() }, REQUEST_MS, null)
    }

    private val JOURNAL_KEYS = listOf(MARKER, WAKE_MARKER, SIMPLE_MARKER)

    private fun journalKey(owner: Owner): String = when {
        owner.savedFullWake -> WAKE_MARKER
        owner.savedSimple -> SIMPLE_MARKER
        else -> MARKER
    }

    internal fun ownerJournalValues(owner: Owner?): Map<String, String> {
        val key = owner?.let(::journalKey)
        val encoded = owner?.encode().orEmpty()
        return JOURNAL_KEYS.associateWith { if (it == key) encoded else "" }
    }

    internal fun loadOwner(projection: JSONObject?): Owner? {
        val owners = JOURNAL_KEYS.mapNotNull { key -> decodeJournalEntry(projection, key)?.let { key to it } }.toMap()
        // This build blanks all three keys in one write; only an older build sets another key beside a saved Simple.
        // That owner is the newer one: the driver left Simple meanwhile, so the stale restore no longer applies.
        val live = if (owners.size > 1) owners - SIMPLE_MARKER else owners
        check(live.size <= 1) { "Multiple Instrument Full owners" }
        return live.values.firstOrNull()
    }

    private fun decodeJournalEntry(projection: JSONObject?, key: String): Owner? {
        val value = projection?.opt(key) ?: return null
        check(value is String) { "Invalid Instrument Full owner" }
        if (value.isEmpty()) return null
        val owner = checkNotNull(Owner.decode(value)) { "Invalid Instrument Full owner" }
        check(journalKey(owner) == key) { "Mismatched Instrument Full owner key" }
        return owner
    }

    private fun loadOwner(): Owner? =
        loadOwner(UnifiedConfigManager.readDurableConfigStrict().optJSONObject("projection"))

    /** The shell tool can read this setting from the daemon's app_process identity. */
    internal fun readDaemonSavedMode(
        startGeneration: Long? = null,
        run: (String, Long) -> String? = { command, deadlineMs ->
            val result = BoundedShell.run(command, deadlineMs)
            if (startGeneration != null) {
                val raw = result.output.takeIf { it == "null" || it.toIntOrNull() != null } ?: "<unavailable>"
                logger.info("Sealion 7 instrument mode at start generation=$startGeneration raw=$raw " +
                    "exit=${result.exitCode} timeout=${result.timedOut}")
            }
            result.takeIf { it.ok() }?.output
        },
    ): Int = run(
        "exec /system/bin/settings get global ${ClusterCommContract.INSTRUMENT_MODE_SETTING}",
        BoundedShell.DEFAULT_DEADLINE_MS,
    )?.toIntOrNull() ?: UNKNOWN

    private fun readAppSavedMode(context: Context): Int = try {
        Settings.Global.getInt(context.contentResolver, ClusterCommContract.INSTRUMENT_MODE_SETTING, UNKNOWN)
    } catch (_: RuntimeException) {
        UNKNOWN
    }

    /** Validate the journal and driver selection in the app process just before dispatch. */
    @JvmStatic
    fun beforeWire(context: Context, owner: Owner): Int? = try {
        if (!Sealion7HdmiProjection.mayRestoreInstrumentMode() || owner.closeNotSent || owner.savedOffPending ||
            owner.savedFullPending || loadOwner() != owner ||
            !owner.closing && (owner.legacyMapFocus || !Sealion7HdmiProjection.isEnabled(context))
        ) {
            RESULT_INSTRUMENT_GUARD_FAILED
        } else {
            savedModeDisposition(readAppSavedMode(context), owner)
        }
    } catch (_: Exception) {
        RESULT_INSTRUMENT_GUARD_FAILED
    }

    internal fun savedModeDisposition(mode: Int, owner: Owner): Int? = when {
        mode <= 0 -> RESULT_INSTRUMENT_GUARD_FAILED
        owner.savedFullWake -> if (mode == FULL) null else RESULT_INSTRUMENT_MODE_CHANGED
        owner.rebootRestore -> if (mode == FULL) null else RESULT_INSTRUMENT_MODE_CHANGED
        mode == owner.savedMode -> null
        !owner.closing && mode == FULL -> RESULT_INSTRUMENT_ALREADY_FULL
        else -> RESULT_INSTRUMENT_MODE_CHANGED
    }

    @JvmStatic
    fun parseOwner(raw: String): Owner? = Owner.decode(raw)

    /** The open goes straight to QNX and leaves the saved Android setting untouched. */
    @JvmStatic
    fun commands(owner: Owner): List<Bundle> = commandBuilders(owner).map { it() }

    // The open's map focus; alone, the whole reclaim where BYD's size request opened the instrument.
    private val mapFocus: () -> Bundle = { mapFocusDirect(1) }
    internal val MAP_FOCUS_ONLY: List<() -> Bundle> = listOf(mapFocus)

    // The close sends nothing on the car navigation's behalf; finishSavedOff / finishSavedFull restore the mode.
    internal fun commandBuilders(owner: Owner): List<() -> Bundle> = if (owner.closing) {
        listOfNotNull(if (owner.legacyMapFocus) ::abandonMapFocus else null)
    } else {
        listOf({ displayModeDirect(FULL) }, { presentation(6) }, { naviState(0) }, mapFocus)
    }

    /**
     * Builds outside the measured list: the size through BYD's own request, as the car's Instrument settings send it
     * (sendCommand(16, msgType 3, subtype 3, DataType 30, mode 1 Off / 2 Simple / 3 Small / 4 Full), one way and read
     * back from the setting. Park only; the owner's size goes back only while the dash still reads Full.
     */
    private object NaviSize {
        private const val SMALL = 3
        private const val SAVED_SETTING = "di5InstrumentNaviSaved"
        private const val LOOK_MS = 1_500L
        private const val GIVE_UP_MS = 30_000L
        private const val SENDS = 3
        /** A put-back in flight stops at its next look; the raise then has its own 30 s. */
        const val RAISE_WAIT_MS = 45_000L
        // One worker: a put-back and the next raise never overlap. A newer open or close stops the job in flight.
        private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "InstrumentNaviSize").apply { isDaemon = true }
        }
        @Volatile private var wanted = false
        /** The last raise read Full back. */
        @Volatile var raised = false
            private set
        /** The session that raise opened the instrument for ([start]); 0 once closed. */
        @Volatile var openGeneration = 0L

        fun applies(): Boolean = Sealion7HdmiProjection.isExperimentHeadUnit()

        fun raise(context: Context, current: () -> Boolean): Boolean {
            val mode = readDaemonSavedMode()
            if (mode != FULL && (mode !in OFF..SMALL || !parked())) return false
            wanted = true
            raised = false
            // Behind any put-back still running, so the job's own read decides.
            val job = worker.submit<Boolean> { raiseNow(context, current) }
            raised = try {
                job.get(RAISE_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                job.cancel(true)
                false
            } catch (_: Exception) {
                job.cancel(true)
                false
            }
            return raised
        }

        fun close(context: Context) {
            wanted = false
            raised = false
            openGeneration = 0L
            // ACC-off does no shell work; the next ACC-on puts the size back while idle.
            if (accOn()) worker.execute { putBack(context) }
        }

        private fun accOn(): Boolean = AccMonitor.isAccStateAuthoritative() && AccMonitor.isAccOn()

        private fun raiseNow(context: Context, current: () -> Boolean): Boolean {
            if (!wanted) return false
            val mode = readDaemonSavedMode()
            if (mode == FULL) return true
            // The size the dash shows now is the owner's, kept before anything is sent.
            if (mode !in OFF..SMALL || !UnifiedConfigManager.updateValues("projection", mapOf(SAVED_SETTING to "$mode"))) return false
            return settle(context, mode, FULL) { wanted && current() } == FULL
        }

        private fun putBack(context: Context) {
            if (wanted) return
            val saved = saved() ?: return
            val mode = readDaemonSavedMode()
            if (mode !in OFF..FULL) return
            // A size other than Full is the driver's, or already back.
            if (mode != FULL || settle(context, FULL, saved) { !wanted } != null) {
                UnifiedConfigManager.updateValues("projection", mapOf(SAVED_SETTING to ""))
            }
        }

        /**
         * Asks for [target] in Park, at most [SENDS] times, reading back every [LOOK_MS]; the reading once it shows
         * [target] or a size the driver picked (neither [from] nor [target]), null after [GIVE_UP_MS] or once stopped.
         */
        private fun settle(context: Context, from: Int, target: Int, active: () -> Boolean): Int? {
            val giveUpAt = android.os.SystemClock.elapsedRealtime() + GIVE_UP_MS
            var sends = 0
            var mode = readDaemonSavedMode()
            while (mode != target && (mode !in OFF..FULL || mode == from)) {
                if (!active() || !accOn()) return null
                if (android.os.SystemClock.elapsedRealtime() >= giveUpAt) {
                    logger.warn("Instrument navigation size: asked for $target $sends time(s) in 30 s, it reads $mode")
                    return null
                }
                if (sends < SENDS && parked() && ClusterCommDispatcher.dispatch(
                        context, listOf(ClusterCommContract.displayMode(target)), REQUEST_MS, null,
                    ).ok()
                ) sends++
                try {
                    Thread.sleep(LOOK_MS)
                } catch (_: InterruptedException) {
                    return null
                }
                mode = readDaemonSavedMode()
            }
            logger.info("Instrument navigation size reads $mode after $sends request(s) for $target")
            return mode
        }

        private fun saved(): Int? = try {
            UnifiedConfigManager.readDurableConfigStrict().optJSONObject("projection")
                ?.optString(SAVED_SETTING)?.toIntOrNull()?.takeIf { it in OFF..SMALL }
        } catch (_: Exception) {
            null
        }
    }
}
