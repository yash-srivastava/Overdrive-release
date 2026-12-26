package com.overdrive.app.navmap.cluster

import android.content.Context
import android.os.Bundle
import android.os.ResultReceiver
import android.provider.Settings
import com.overdrive.app.config.UnifiedConfigManager
import com.overdrive.app.launcher.dilink5.cluster.CarPlayClusterArbiter
import com.overdrive.app.launcher.dilink5.cluster.Di5HdmiExperimentDiagnostics
import com.overdrive.app.launcher.dilink5.cluster.InstrumentPicture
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
import com.overdrive.app.rails.bar.BarSystem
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
    /** [presentation]: a map is up in full. */
    private const val OPEN_FULL = 6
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
         * The running session [generation] lost its size: its open goes out again. [isSelectionCurrent] let go of the
         * journal entry when it read the other size, so that is a new start; an open the app did not confirm kept its
         * entry, and the same open goes out under it.
         */
        fun take(generation: Long, bootId: String, current: () -> Boolean): Boolean =
            if (io.readOwner()?.generation == generation) current() && reassert(generation) else start(generation, bootId, current)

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

        /** [Reclaim.OPEN] is [reassert], [Reclaim.MAP_OPEN] is [reassertMapFocus]; [Reclaim.NONE] sends nothing. */
        fun reclaim(kind: Reclaim, generation: Long, openGeneration: Long): Boolean = when (kind) {
            Reclaim.OPEN -> reassert(generation)
            Reclaim.MAP_OPEN -> reassertMapFocus(generation, openGeneration)
            Reclaim.NONE -> false
        }

        /**
         * The CarPlay reclaim where BYD's size request raised the instrument ([NaviSize]): only what the open says of its map
         * ([MAP_OPENED]), for the session [generation] whose open is live ([openGeneration]), on [reassert]'s
         * rules. Such an open records no owner, so one in the journal is an older direct open still to be restored.
         */
        fun reassertMapFocus(generation: Long, openGeneration: Long): Boolean {
            val skipped = when {
                generation <= 0 || openGeneration != generation -> "no_open"
                io.readOwner() != null -> "restore_pending"
                !io.accOn() -> "acc_off"
                else -> null
            }
            val reply = if (skipped == null) io.dispatch(MAP_OPENED) else null
            val sent = reply != null && reply.ok() && reply.sent == MAP_OPENED.size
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

    /** Outside the measured builds: Full asked for through BYD's request ([NaviSize.raise]), in any gear; no lock held. */
    fun raiseSize(context: Context, current: () -> Boolean): Boolean = !NaviSize.applies() || NaviSize.raise(context, current)

    /** The panel watchdog's read: true current, false a definite other reading, null when unreadable (no evidence). */
    fun selectionEvidence(context: Context, generation: Long, active: Boolean, observeMode: (Int?) -> Unit): Boolean? {
        val byd = NaviSize.applies()
        if (!byd && !active && !Sealion7HdmiProjection.mayOpenInstrumentMode()) return false
        var mode: Int? = null
        val current = if (active && !byd) {
            isSelectionCurrent(context, generation) { mode = it }
        } else {
            sizeDoes(byd, active, (sizeNow() ?: readDaemonSavedMode()).also { mode = it })
        }
        observeMode(mode)
        return evidence(current, active, mode)
    }

    /** A live session needs Full; before that any size will do, since it is about to be raised (a direct open refuses Small). */
    internal fun sizeDoes(byd: Boolean, active: Boolean, mode: Int): Boolean = when {
        active -> mode == FULL
        byd -> mode in OFF..FULL
        else -> mode == OFF || mode == SIMPLE || mode == FULL
    }

    internal fun evidence(current: Boolean, active: Boolean, mode: Int?): Boolean? = when {
        current -> true
        // Unreadable, or a Full the driver picked (its journal entry was just let go of): nothing to ask back.
        mode == null || mode !in OFF..FULL || active && mode == FULL -> null
        else -> false
    }

    fun isSelectionCurrent(context: Context, generation: Long, observeMode: (Int?) -> Unit): Boolean {
        var mode: Int? = null
        val current = synchronized(lock) {
            attempt { Lifecycle(RuntimeIo(context)).isSelectionCurrent(generation) { mode = it } }
        }
        observeMode(mode)
        return current
    }

    /**
     * The instrument also has to hear that the session's map is open, which the raised size alone does not say ([opensMap]):
     * here with [opens], else (a phone's map has the cluster) from the running session ([openOwed]).
     */
    fun start(
        context: Context, generation: Long, bootId: String, opens: Boolean = false, current: () -> Boolean = { true },
    ): Boolean {
        // BYD's request opened the instrument for this session, or goes on asking ([take]); its close forgets it.
        if (NaviSize.applies()) return current().also {
            if (!it) return@also
            NaviSize.openGeneration = generation
            if (!opensMap()) return@also
            val told = NaviSize.open(context, now = opens)
            logger.info(if (opens) "Instrument told that a map is open (${NaviSize.words()}): sent=$told"
                else "Instrument not told yet that a map is open: a phone's map has the cluster")
        }
        if (!Sealion7HdmiProjection.mayOpenInstrumentMode()) return false
        return synchronized(lock) {
            attempt { Lifecycle(RuntimeIo(context)).start(generation, bootId, current) }
        }.also { Di5HdmiExperimentDiagnostics.step(context, "instrument open generation=$generation started=$it") }
    }

    /**
     * The dash left Full under the running session [generation]: one request for it, in any gear ([Lifecycle.take]). With
     * [opens] ([opensMap]) the instrument also hears again that a map is open, as in a measured build's open.
     */
    fun take(context: Context, generation: Long, bootId: String, opens: Boolean, current: () -> Boolean): Boolean = when {
        NaviSize.applies() -> current() && NaviSize.take(context, opens)
        !Sealion7HdmiProjection.mayOpenInstrumentMode() -> false
        else -> synchronized(lock) { attempt { Lifecycle(RuntimeIo(context)).take(generation, bootId, current) } }
    }

    /** What goes to the instrument outside the measured builds, in this order ([InstrumentNaviSize.Io.send]). */
    internal enum class Message { SIZE, SIZE_STRAIGHT, MAP_UP, MAP_FOCUS }

    /** How an unmeasured build's instrument hears that our map is open. */
    internal enum class Words {
        /** Not at all: another HDMI car, whose size alone is asked for. */
        NONE,
        /**
         * A Sealion 7 older than June 2026: as BYD's own navigation says it there, and nothing past that. On the April build other
         * messages around this one left the cluster stuck (#1426); this one is what two owners' cars log for BYD's own map.
         * The size is asked for first; the word follows once it is there ([InstrumentNaviSize.Io.opensAfterSize]).
         */
        OWN,
        /** Together with the size, which goes past BYD's setting as well, and with the map focus, as a measured build's open. */
        STRAIGHT,
    }

    /**
     * [Message.SIZE] is BYD's own request: it changes the saved setting, which reaches the instrument only when it changes. Sent
     * straight as well, a size asked back right behind the car's own change is never taken for no change. With [opens] the
     * instrument also hears that a map is up in full. The car's navigation app says so for its own map, with this one message;
     * where none runs, nobody does, and the instrument keeps its own picture whatever the setting reads (#1381). The route's
     * state stays the car's to tell: its own map comes up without it.
     */
    internal fun messages(words: Words, opens: Boolean): List<Message> = when {
        words == Words.STRAIGHT && opens -> listOf(Message.SIZE, Message.SIZE_STRAIGHT, Message.MAP_UP, Message.MAP_FOCUS)
        words == Words.STRAIGHT -> listOf(Message.SIZE, Message.SIZE_STRAIGHT)
        words == Words.OWN && opens -> listOf(Message.MAP_UP)
        else -> listOf(Message.SIZE)
    }

    private fun bundle(message: Message, mode: Int): Bundle = when (message) {
        Message.SIZE -> ClusterCommContract.displayMode(mode)
        Message.SIZE_STRAIGHT -> displayModeDirect(mode)
        Message.MAP_UP -> mapUp()
        Message.MAP_FOCUS -> mapFocus()
    }

    /** Outside the measured builds a Sealion 7's [start] and [take] can say that a map is open ([messages]). */
    fun opensMap(): Boolean = NaviSize.applies() && NaviSize.words() != Words.NONE

    /** The instrument hears a size at once, not only by way of BYD's setting. */
    fun sizeGoesStraight(): Boolean = NaviSize.applies() && NaviSize.words() == Words.STRAIGHT

    /** The running session's size once more by way of Off, now that its window is up ([InstrumentSizeHold.steps]). */
    fun stepSize(context: Context, current: () -> Boolean) {
        if (opensMap()) NaviSize.step(context, current)
    }

    /** The instrument has not heard from [start] that the map of the running session [generation] is open, nor from a [take]. */
    fun openOwed(generation: Long): Boolean = NaviSize.openGeneration == generation && NaviSize.openOwed()

    /** [lost]: what the dash last read when that was not Full; outside the measured builds the put-back needs it. */
    fun release(
        context: Context, generation: Long, bootId: String, carPlayHoldsCluster: Boolean = false, lost: Int? = null,
    ): Boolean = restore(context, generation, bootId, carPlayHoldsCluster).also {
        if (NaviSize.applies()) NaviSize.close(context, lost, phoneMap = carPlayHoldsCluster)
    }

    /** Outside the measured builds: a size an earlier projection still owes goes back, unless another was picked since. */
    fun putBackSize(context: Context) {
        if (NaviSize.applies()) NaviSize.close(context, phoneMap = !CarPlayClusterArbiter.mayOpenMap(keeps = false))
    }

    /** What the CarPlay reclaim (#1687) sends on this head unit. */
    internal enum class Reclaim { NONE, OPEN, MAP_OPEN }

    /**
     * The measured builds re-send the direct open ([mayOpen]). Where BYD's size request raises the instrument
     * ([naviSize]) there is no open to re-send: an unmeasured Android 11 Sealion 7 says again that its map is up and has
     * the focus ([MAP_OPENED]), any other head unit nothing.
     */
    internal fun reclaimKind(naviSize: Boolean, unmeasuredSealion7: () -> Boolean, mayOpen: () -> Boolean): Reclaim =
        when {
            naviSize -> if (unmeasuredSealion7()) Reclaim.MAP_OPEN else Reclaim.NONE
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

    /**
     * The size between two panel looks, read in process: no shell, so it can be looked at often. Null where it says nothing
     * (a measured build's open leaves the setting as it was) or could not be read.
     */
    internal fun sizeNow(applies: Boolean = NaviSize.applies(), read: () -> String? = sizeReader::read): Int? =
        if (!applies) null else try {
            read()?.trim()?.toIntOrNull()
        } catch (_: Exception) {
            null
        }

    /** A running projection makes sure now and then that it still hears the instrument; waits for nothing. */
    fun listen(context: Context) {
        if (opensMap()) NaviSize.listen(context)
    }

    /** What the size [mode] means to a running projection ([InstrumentPicture.shown]); as read where nobody listens to the instrument. */
    fun shown(mode: Int): Int? = if (NaviSize.applies()) NaviSize.picture.shown(mode, NaviSize.now()) else mode

    private val sizeReader = BarSystem.GlobalReader(ClusterCommContract.INSTRUMENT_MODE_SETTING)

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

    // What the open says of its map; alone, the whole reclaim where BYD's size request raised the instrument.
    private val mapUp: () -> Bundle = { presentation(OPEN_FULL) }
    private val mapFocus: () -> Bundle = { mapFocusDirect(1) }
    internal val MAP_OPENED: List<() -> Bundle> = listOf(mapUp, mapFocus)

    // The close sends nothing on the car navigation's behalf; finishSavedOff / finishSavedFull restore the mode.
    internal fun commandBuilders(owner: Owner): List<() -> Bundle> = if (owner.closing) {
        listOfNotNull(if (owner.legacyMapFocus) ::abandonMapFocus else null)
    } else {
        listOf({ displayModeDirect(FULL) }, mapUp, { naviState(0) }, mapFocus)
    }

    /**
     * Builds outside the measured list: [InstrumentNaviSize] on the car. One worker, so a put-back and the next raise
     * never overlap; a newer open or close stops the job in flight.
     */
    private object NaviSize : InstrumentNaviSize.Io {
        private const val SAVED_SETTING = "di5InstrumentNaviSaved"
        /** A put-back in flight stops at its next look; the raise then has its own 40 s at most. */
        private const val RAISE_WAIT_MS = 45_000L
        private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "InstrumentNaviSize").apply { isDaemon = true }
        }
        private val size = InstrumentNaviSize(this) { logger.info(it) }
        @Volatile private var app: Context? = null
        @Volatile private var wanted = false
        /** The session the size was raised for ([start]); 0 once closed. */
        @Volatile var openGeneration = 0L

        /** As read at the last start: a request for a lost size does not wait for the config. */
        @Volatile private var words: Words? = null

        fun applies(): Boolean = Sealion7HdmiProjection.isExperimentHeadUnit()

        fun words(): Words = words ?: wordsFor().also { words = it }

        private fun wordsFor(): Words = when {
            !Sealion7HdmiProjection.isUnmeasuredSealion7() -> Words.NONE
            Sealion7HdmiProjection.takesStraightMessages() -> Words.STRAIGHT
            else -> Words.OWN
        }

        override val opensAfterSize: Boolean get() = words() == Words.OWN

        /** False only when nothing could be asked: a car that does not follow yet is asked again by the running session. */
        fun raise(context: Context, current: () -> Boolean): Boolean {
            app = context
            wanted = true
            words = wordsFor()
            // What it said of an earlier projection says nothing about this one.
            picture.forget()
            return raiseNow(current)
        }

        /** For a session that runs: one that was closed meanwhile stays closed, and [close] puts the owner's size back. */
        fun step(context: Context, current: () -> Boolean) {
            if (!wanted) return
            app = context
            raiseNow(current)
        }

        private fun raiseNow(current: () -> Boolean): Boolean {
            // Behind any put-back still running, so the job's own read decides.
            val job = worker.submit<InstrumentNaviSize.Raised> { size.raise { wanted && current() } }
            return try {
                job.get(RAISE_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS) != InstrumentNaviSize.Raised.FAILED
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                job.cancel(true)
                false
            } catch (_: Exception) {
                job.cancel(true)
                false
            }
        }

        fun take(context: Context, opens: Boolean): Boolean {
            app = context
            return size.take(opens)
        }

        fun open(context: Context, now: Boolean): Boolean {
            app = context
            return size.open(now)
        }

        fun openOwed(): Boolean = size.openOwed

        fun listen(context: Context) = ClusterCommDispatcher.listen(context, events)

        fun close(context: Context, lost: Int? = null, phoneMap: Boolean = false) {
            app = context
            wanted = false
            openGeneration = 0L
            // ACC-off does no shell work; the next ACC-on puts the size back while idle.
            worker.execute { size.putBack(lost, phoneMap) { !wanted } }
        }

        override fun readMode(): Int = readDaemonSavedMode()

        /** What the instrument says of our picture, by way of the app that holds the link to BYD's cluster service. */
        val picture = InstrumentPicture()
        private val events by lazy {
            object : ResultReceiver(null) {
                override fun onReceiveResult(code: Int, data: Bundle?) {
                    if (data != null) when (code) {
                        ClusterCommContract.RESULT_SUBSCRIBED -> {
                            // A new subscription: whatever the instrument did since the last one went unheard.
                            picture.forget()
                            size.oweAgain()
                            logger.info("Instrument reports subscribed=${data.getBoolean(ClusterCommContract.KEY_SUBSCRIBED)}")
                        }
                        ClusterCommContract.RESULT_EVENT ->
                            picture.reported(data.getInt(ClusterCommContract.KEY_UI_STATE))?.let { logger.info(it) }
                    }
                }
            }
        }

        override fun send(mode: Int, opens: Boolean, waitMs: Long): Boolean = ClusterCommDispatcher.dispatch(
            app, messages(words(), opens).map { bundle(it, mode) }, waitMs, null, if (words() == Words.NONE) null else events,
        ).ok().also { if (it && opens) picture.asked(now()) }

        override fun readSaved(): InstrumentNaviSize.Kept? = try {
            InstrumentNaviSize.Kept.decode(
                UnifiedConfigManager.readDurableConfigStrict().optJSONObject("projection")?.optString(SAVED_SETTING),
            )
        } catch (_: Exception) {
            null
        }

        override fun writeSaved(kept: InstrumentNaviSize.Kept?): Boolean =
            UnifiedConfigManager.updateValues("projection", mapOf(SAVED_SETTING to kept?.encode().orEmpty()))

        override fun accOff(): Boolean = AccMonitor.isAccStateAuthoritative() && !AccMonitor.isAccOn()

        override fun now(): Long = android.os.SystemClock.elapsedRealtime()

        override fun sleep(ms: Long): Boolean = try {
            Thread.sleep(ms)
            true
        } catch (_: InterruptedException) {
            false
        }
    }
}
