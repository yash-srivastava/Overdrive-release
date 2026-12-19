package com.overdrive.app.launcher.dilink5.cluster

import com.overdrive.app.logging.DaemonLogger
import com.overdrive.app.monitor.BoundedShell
import com.overdrive.app.navmap.cluster.DiLink5InstrumentFullSession
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Sealion 7 HDMI cluster: arbitration with CarPlay's cluster map (#1687).
 *
 * When CarPlay navigation starts, the car sets `moet_extension_navi_focus_map` to 2 (CARPLAY_MAP)
 * and CarPlay's own surface takes the HDMI cluster (`local:3`) above OverDrive's hosted window.
 * OverDrive then **yields**: it stops re-asserting its own map focus, so it never fights CarPlay
 * (or Android Auto, focus 3). It **reclaims** (re-sends its Instrument Full open, which asks QNX for
 * map focus 1; where BYD's size request opened the instrument, that map focus alone) when the setting
 * leaves 2, in Park only. The user can also request reclaim if the setting gets stuck at 2. In saved
 * Full mode a CarPlay window can sit above OverDrive's overlay even after a reclaim is sent.
 */
internal object CarPlayClusterArbiter {
    const val FOCUS_SETTING = "moet_extension_navi_focus_map"
    const val CARPLAY_MAP = 2
    /** Android Auto's cluster map; stepped aside for like CarPlay's. */
    const val ANDROID_AUTO_MAP = 3
    internal const val POLL_MS = 2_000L

    private val logger by lazy { DaemonLogger.getInstance("CarPlayClusterArbiter") }

    enum class Action { NONE, YIELD, RECLAIM }
    data class Observation(val focus: Int?, val savedMode: Int?) {
        val savedFull: Boolean get() = savedMode == DiLink5InstrumentFullSession.FULL
    }

    data class Status(val observation: Observation, val yielded: Boolean)
    data class ReclaimResult(val observation: Observation, val sent: Boolean)

    /**
     * Pure state machine. A focus value must be seen on two consecutive polls before it counts, so
     * a transient read can't flap the cluster. After a manual reclaim it ignores the stuck 2 until
     * the setting is seen leaving 2, then re-arms.
     */
    class Decider {
        var yielded = false
            private set
        private var armed = true
        private var candidate: Int? = null
        private var streak = 0

        /** A failed read breaks the streak and leaves arbitration unchanged; [parked] gates only the automatic reclaim. */
        fun onFocus(focus: Int?, parked: () -> Boolean = { true }): Action {
            streak = if (focus == null) 0 else if (focus == candidate) minOf(streak + 1, 2) else 1
            candidate = focus
            if (focus == null || streak < 2) return Action.NONE
            val carPlay = isPhoneMap(focus)
            if (!carPlay) armed = true
            return when {
                carPlay && armed && !yielded -> { yielded = true; Action.YIELD }
                // Out of Park it stays yielded: a later poll in Park reclaims.
                !carPlay && yielded && parked() -> { yielded = false; Action.RECLAIM }
                else -> Action.NONE
            }
        }

        /** A successful manual dispatch suppresses a stuck 2 until the setting leaves it. */
        fun onManualReclaim(focus: Int?) {
            armed = when (focus) {
                CARPLAY_MAP, ANDROID_AUTO_MAP -> false
                null -> armed && !yielded
                else -> true
            }
            yielded = false
            candidate = null
            streak = 0
        }

        /**
         * The phone map stayed on top after a manual reclaim (or one that could not be sent): yielded again, so the
         * automatic reclaim follows once the setting leaves 2/3 (in Park). The value it stayed at raises no second yield.
         */
        fun onKept() {
            yielded = true
        }
    }

    private class Watch(
        val generation: Long,
        val isLive: () -> Boolean,
        val reclaim: () -> Boolean,
    ) {
        // A poll can't act on an observation sampled before a concurrent manual reclaim.
        val commandLock = Any()
        val decider = Decider()
        var focus: Int? = null
        var savedMode: Int? = null
        var future: ScheduledFuture<*>? = null
    }

    private val lock = Any()
    private var scheduler: ScheduledExecutorService? = null
    private var watch: Watch? = null

    /**
     * Starts watching for the active Sealion 7 hosted session [generation]. [isLive] ends the watch
     * when the session is gone; [reclaim] re-presents OverDrive (Instrument Full open).
     */
    fun start(generation: Long, isLive: () -> Boolean, reclaim: () -> Boolean) {
        synchronized(lock) {
            if (!isLive()) return
            stopLocked()
            val exec = scheduler ?: Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "CarPlayClusterArbiter").apply { isDaemon = true }
            }.also { scheduler = it }
            val current = Watch(generation, isLive, reclaim)
            watch = current
            current.future = exec.scheduleWithFixedDelay({
                try {
                    poll(current)
                } catch (t: Throwable) {
                    logger.warn("CarPlay cluster watch failed: ${t.javaClass.simpleName}")
                }
            }, POLL_MS, POLL_MS, TimeUnit.MILLISECONDS)
            logger.info("CarPlay cluster watch started generation=$generation")
        }
    }

    fun stop(generation: Long) {
        synchronized(lock) { if (watch?.generation == generation) stopLocked() }
    }

    /** Returns null when this Sealion 7 hosted session is no longer live. */
    fun reclaimNow(generation: Long): ReclaimResult? {
        val current = synchronized(lock) { watch?.takeIf { it.generation == generation } } ?: return null
        return synchronized(current.commandLock) {
            if (!isCurrent(current)) return null
            val observation = Observation(readFocus(), DiLink5InstrumentFullSession.readDaemonSavedMode())
            if (!isCurrent(current)) return null
            val sent = dispatchReclaim(current, manual = true)
            synchronized(lock) {
                if (isCurrentLocked(current) && sent) current.decider.onManualReclaim(observation.focus)
            }
            ReclaimResult(observation, sent)
        }
    }

    /**
     * Custom Layouts' own window stayed under the phone map after the owner asked for the cluster ([Decider.onKept]).
     * Under the command lock, like [reclaimNow]: a poll never acts on a sample taken before this.
     */
    fun phoneMapKept(generation: Long) {
        val current = synchronized(lock) { watch?.takeIf { it.generation == generation } } ?: return
        synchronized(current.commandLock) {
            synchronized(lock) {
                if (!isCurrentLocked(current) || current.decider.yielded) return
                current.decider.onKept()
            }
        }
        logger.info("Phone map kept the cluster after the reclaim; yielding generation=$generation")
    }

    fun status(generation: Long): Status? = synchronized(lock) {
        val current = watch?.takeIf { it.generation == generation && it.isLive() } ?: return null
        Status(Observation(current.focus, current.savedMode), current.decider.yielded)
    }

    /** Reuse the HDMI panel guardian's saved-mode sample for status. */
    fun observeSavedMode(generation: Long, mode: Int?) {
        synchronized(lock) { watch?.takeIf { it.generation == generation }?.savedMode = mode }
    }

    private fun poll(current: Watch) {
        synchronized(current.commandLock) {
            synchronized(lock) {
                if (watch !== current) return
                if (!current.isLive()) {
                    stopLocked()
                    return
                }
            }
            val focus = readFocus()
            // Read only when a reclaim may follow (a phone map left while yielded), and outside the lock.
            val parked = if (focus != null && !isPhoneMap(focus) && current.decider.yielded) {
                DiLink5InstrumentFullSession.parked()
            } else true
            val action = synchronized(lock) {
                if (!isCurrentLocked(current)) return
                current.focus = focus
                current.decider.onFocus(focus) { parked }
            }
            when (action) {
                Action.YIELD -> logger.info("CarPlay cluster focus observed; yielding generation=${current.generation}")
                Action.RECLAIM -> dispatchReclaim(current, manual = false)
                Action.NONE -> Unit
            }
        }
    }

    /** CarPlay's (2) or Android Auto's (3) map holds the cluster. */
    internal fun isPhoneMap(focus: Int): Boolean = focus == CARPLAY_MAP || focus == ANDROID_AUTO_MAP

    private fun isCurrent(current: Watch): Boolean = synchronized(lock) { isCurrentLocked(current) }

    private fun isCurrentLocked(current: Watch): Boolean = watch === current && current.isLive()

    private fun dispatchReclaim(current: Watch, manual: Boolean): Boolean {
        val sent = isCurrent(current) && current.reclaim()
        logger.info("Cluster reclaim request generation=${current.generation} manual=$manual sent=$sent")
        return sent
    }

    private fun stopLocked() {
        watch?.let {
            it.future?.cancel(false)
            logger.info("CarPlay cluster watch stopped generation=${it.generation}")
        }
        watch = null
    }

    // The daemon's app_process identity cannot read this setting via Settings.Global.
    internal fun readFocus(
        run: (String, Long) -> String? = { command, deadlineMs ->
            BoundedShell.run(command, deadlineMs).takeIf { it.ok() }?.output
        },
    ): Int? = run(
        "exec /system/bin/settings get global $FOCUS_SETTING",
        BoundedShell.DEFAULT_DEADLINE_MS,
    )?.trim()?.toIntOrNull()
}
