package com.overdrive.app.launcher.dilink5.cluster

import android.content.Context
import android.provider.Settings
import com.overdrive.app.logging.DaemonLogger
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Sealion 7 HDMI cluster: arbitration with CarPlay's cluster map (#1687).
 *
 * When CarPlay navigation starts, the car sets `moet_extension_navi_focus_map` to 2 (CARPLAY_MAP)
 * and CarPlay's own surface takes the HDMI cluster (`local:3`) above OverDrive's hosted window.
 * OverDrive then **yields**: it stops re-asserting its own map focus, so it never fights CarPlay.
 * It **reclaims** (re-sends its Instrument Full open, which asks QNX for map focus 1) when the
 * setting leaves 2. CarPlay often leaves the setting stuck at 2 after a route is cancelled, so the
 * user can also reclaim explicitly (`POST /api/cluster/reclaim`, key-mapping action).
 */
internal object CarPlayClusterArbiter {
    const val FOCUS_SETTING = "moet_extension_navi_focus_map"
    const val CARPLAY_MAP = 2
    internal const val POLL_MS = 2_000L

    private val logger by lazy { DaemonLogger.getInstance("CarPlayClusterArbiter") }

    enum class Action { NONE, YIELD, RECLAIM }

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

        /** @param focus the setting's value, or null when unreadable (ignored). */
        fun onFocus(focus: Int?): Action {
            if (focus == null) return Action.NONE
            if (focus == candidate) streak++ else { candidate = focus; streak = 1 }
            if (streak < 2) return Action.NONE
            val carPlay = focus == CARPLAY_MAP
            if (!carPlay) armed = true
            return when {
                carPlay && armed && !yielded -> { yielded = true; Action.YIELD }
                !carPlay && yielded -> { yielded = false; Action.RECLAIM }
                else -> Action.NONE
            }
        }

        /** The user asked for the cluster back; stays OverDrive's until the setting leaves 2. */
        fun onManualReclaim(): Action {
            yielded = false
            armed = candidate != CARPLAY_MAP
            return Action.RECLAIM
        }
    }

    private class Watch(
        val generation: Long,
        val decider: Decider,
        val future: ScheduledFuture<*>,
    )

    private val lock = Any()
    private var scheduler: ScheduledExecutorService? = null
    private var watch: Watch? = null

    /**
     * Starts watching for the active Sealion 7 hosted session [generation]. [isLive] ends the watch
     * when the session is gone; [reclaim] re-presents OverDrive (Instrument Full open).
     */
    fun start(context: Context, generation: Long, isLive: () -> Boolean, reclaim: () -> Boolean) {
        synchronized(lock) {
            stopLocked()
            val exec = scheduler ?: Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "CarPlayClusterArbiter").apply { isDaemon = true }
            }.also { scheduler = it }
            val decider = Decider()
            lateinit var future: ScheduledFuture<*>
            future = exec.scheduleWithFixedDelay({
                try {
                    if (!isLive()) {
                        synchronized(lock) { if (watch?.generation == generation) stopLocked() }
                        return@scheduleWithFixedDelay
                    }
                    val action = synchronized(lock) {
                        if (watch?.generation != generation) return@scheduleWithFixedDelay
                        decider.onFocus(readFocus(context))
                    }
                    apply(action, generation, reclaim, manual = false)
                } catch (t: Throwable) {
                    logger.warn("CarPlay cluster watch failed: ${t.javaClass.simpleName}")
                }
            }, POLL_MS, POLL_MS, TimeUnit.MILLISECONDS)
            watch = Watch(generation, decider, future)
            logger.info("CarPlay cluster watch started generation=$generation")
        }
    }

    fun stop(generation: Long) {
        synchronized(lock) { if (watch?.generation == generation) stopLocked() }
    }

    /** Explicit reclaim; false when no Sealion 7 hosted session is being watched. */
    fun reclaimNow(reclaim: (Long) -> Boolean): Boolean {
        val (generation, action) = synchronized(lock) {
            val w = watch ?: return false
            w.generation to w.decider.onManualReclaim()
        }
        return apply(action, generation, { reclaim(generation) }, manual = true)
    }

    fun isYielded(): Boolean = synchronized(lock) { watch?.decider?.yielded == true }

    private fun apply(action: Action, generation: Long, reclaim: () -> Boolean, manual: Boolean): Boolean =
        when (action) {
            Action.YIELD -> {
                logger.info("CarPlay took the cluster (focus_map=2) — yielding generation=$generation")
                true
            }
            Action.RECLAIM -> {
                val ok = reclaim()
                logger.info("Cluster ${if (manual) "reclaimed by the user" else "reclaimed (focus_map left 2)"}" +
                    " generation=$generation sent=$ok")
                ok
            }
            Action.NONE -> true
        }

    private fun stopLocked() {
        watch?.let {
            it.future.cancel(false)
            logger.info("CarPlay cluster watch stopped generation=${it.generation}")
        }
        watch = null
    }

    private fun readFocus(context: Context): Int? = try {
        Settings.Global.getString(context.contentResolver, FOCUS_SETTING)?.trim()?.toIntOrNull()
    } catch (_: Throwable) {
        null
    }
}
