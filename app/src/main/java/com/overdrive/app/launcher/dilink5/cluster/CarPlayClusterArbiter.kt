package com.overdrive.app.launcher.dilink5.cluster

import android.os.SystemClock
import com.overdrive.app.logging.DaemonLogger
import com.overdrive.app.monitor.BoundedShell
import com.overdrive.app.navmap.cluster.DiLink5InstrumentFullSession
import com.overdrive.app.rails.bar.BarSystem
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Sealion 7 HDMI cluster: arbitration with CarPlay's cluster map (#1687).
 *
 * When CarPlay navigation starts, the car sets `moet_extension_navi_focus_map` to 2 (CARPLAY_MAP)
 * and CarPlay's own surface takes the HDMI cluster (`local:3`) above OverDrive's hosted window.
 * While Custom Layouts holds the cluster (the session's `keep` at [start]), OverDrive **keeps** it: a
 * phone map seen is reclaimed at once, in any gear, and again at the [Backoff]'s pace while the phone
 * keeps taking it. Every other session (the Navigator, OverDrive's map), and Custom Layouts with
 * [YIELD_PROPERTY] set, **yields**: it stops re-asserting its own map focus, so it never fights CarPlay
 * (or Android Auto, focus 3). It **reclaims** (re-sends its Instrument Full open, which asks QNX for
 * map focus 1; where BYD's size request opened the instrument, that map focus alone) when the setting
 * leaves 2, in any gear. The user can also request reclaim if the setting gets stuck at 2. In saved
 * Full mode a CarPlay window can sit above OverDrive's overlay even after a reclaim is sent.
 */
internal object CarPlayClusterArbiter {
    const val FOCUS_SETTING = "moet_extension_navi_focus_map"
    const val CARPLAY_MAP = 2
    /** Android Auto's cluster map; stepped aside for like CarPlay's. */
    const val ANDROID_AUTO_MAP = 3
    internal const val POLL_MS = 2_000L
    /** Hidden debug property for car triage: `1` brings back the yield to a phone map while Custom Layouts runs. */
    const val YIELD_PROPERTY = "persist.overdrive.cl.yield_phone_map"

    /** Why a reclaim went out, as its log line says it. */
    const val REASON_PHONE_MAP = "phone_map"
    const val REASON_OWNER = "owner"
    const val REASON_START = "start"
    const val REASON_MAP_LEFT = "map_left"

    private val logger by lazy { DaemonLogger.getInstance("CarPlayClusterArbiter") }

    enum class Action { NONE, YIELD, RECLAIM }
    data class Observation(val focus: Int?, val savedMode: Int?) {
        val savedFull: Boolean get() = savedMode == DiLink5InstrumentFullSession.FULL
    }

    /**
     * [keeps]: this session keeps the cluster from a phone map; then [takes] since the pace last started over,
     * [persistent] once the phone kept taking it past the longest wait, whether the last reclaim was [sent] (null
     * before one), and how many reclaims this watch has made in all ([reclaims], each one a new number).
     */
    data class Status(
        val observation: Observation,
        val yielded: Boolean,
        val keeps: Boolean = false,
        val takes: Int = 0,
        val persistent: Boolean = false,
        val sent: Boolean? = null,
        val reclaims: Int = 0,
    ) {
        /**
         * A phone map has the cluster as this session ends: the one it yielded to, or, kept, the one the setting
         * still names. Its release then leaves a saved Full alone (stepping it would take the cluster from that map).
         */
        val phoneHoldsCluster: Boolean get() = yielded || (keeps && observation.focus?.let { isPhoneMap(it) } == true)
    }

    /** [deferredMs] > 0: kept, an automatic ask waits that long for the pace and sent nothing. */
    data class ReclaimResult(val observation: Observation, val sent: Boolean, val deferredMs: Long = 0L)

    /**
     * How often a session that keeps the cluster takes it back from a phone that keeps taking it: at once, then after
     * 5, 15 and 30 s, then each minute. Once the phone map has stayed away (or the stage has stayed on screen) for
     * [QUIET_MS], the next take is at once again. Pure; the caller's thread only.
     */
    class Backoff {
        /** Takes since the pace last started over. */
        var takes = 0
            private set
        private var dueAt = 0L
        private var quietSince = -1L

        fun due(now: Long): Boolean = takes == 0 || now >= dueAt

        /** Milliseconds until the next take may go out (0 when it may now). */
        fun waitMs(now: Long): Long = if (due(now)) 0L else dueAt - now

        /** One take at [now]; returns how long the next one waits. */
        fun took(now: Long): Long {
            val wait = STEPS_MS[minOf(takes, STEPS_MS.size - 1)]
            takes++
            dueAt = now + wait
            quietSince = -1L
            return wait
        }

        /** The phone map is there again: its quiet time starts over. */
        fun busy() {
            quietSince = -1L
        }

        /** No phone map at [now]; [QUIET_MS] of that and the pace starts over. */
        fun quiet(now: Long) {
            if (takes == 0) return
            if (quietSince < 0L) quietSince = now else if (now - quietSince >= QUIET_MS) reset()
        }

        fun reset() {
            takes = 0
            dueAt = 0L
            quietSince = -1L
        }

        /** The phone kept taking the cluster past the longest wait: a take goes out each minute now. */
        val persistent: Boolean get() = takes > STEPS_MS.size

        companion object {
            /** The wait after the first, second, third and every later take. */
            val STEPS_MS = longArrayOf(5_000L, 15_000L, 30_000L, 60_000L)
            const val QUIET_MS = 120_000L
        }
    }

    /**
     * Pure state machine. A focus value must be seen on two consecutive polls before it counts, so
     * a transient read can't flap the cluster. Yielding, after a manual reclaim it ignores the stuck 2
     * until the setting is seen leaving 2, then re-arms. Keeping ([onFocus]'s keep), it never yields:
     * each phone map seen is a reclaim when the [pace] allows one.
     */
    class Decider {
        var yielded = false
            private set
        private var armed = true
        private var candidate: Int? = null
        private var streak = 0
        /** Kept: when the next reclaim may go out. */
        val pace = Backoff()

        /**
         * A failed read breaks the streak and leaves arbitration unchanged. [keep]: this session keeps the cluster, so a
         * phone map is reclaimed at [now] when [pace] allows.
         */
        fun onFocus(focus: Int?, keep: Boolean = false, now: Long = 0L): Action {
            streak = if (focus == null) 0 else if (focus == candidate) minOf(streak + 1, 2) else 1
            candidate = focus
            if (focus == null || streak < 2) return Action.NONE
            val carPlay = isPhoneMap(focus)
            if (keep) {
                // A yield from before the switch is over: the map it named is taken back like any other.
                yielded = false
                armed = true
                if (!carPlay) {
                    pace.quiet(now)
                    return Action.NONE
                }
                pace.busy()
                if (!pace.due(now)) return Action.NONE
                pace.took(now)
                return Action.RECLAIM
            }
            if (!carPlay) armed = true
            return when {
                carPlay && armed && !yielded -> { yielded = true; Action.YIELD }
                !carPlay && yielded -> { yielded = false; Action.RECLAIM }
                else -> Action.NONE
            }
        }

        /**
         * Kept, an ask for the cluster at [now]: the owner's ([manual]) goes out at once and starts the pace over; any
         * other only when the pace allows. Returns the wait after this take, or null when it must wait.
         */
        fun onAsk(manual: Boolean, now: Long): Long? {
            if (!manual && !pace.due(now)) return null
            yielded = false
            armed = true
            // The poll counts the map afresh after this take.
            candidate = null
            streak = 0
            if (manual) pace.reset()
            return pace.took(now)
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
         * automatic reclaim follows once the setting leaves 2/3. The value it stayed at raises no second yield.
         */
        fun onKept() {
            yielded = true
        }
    }

    private class Watch(
        val generation: Long,
        val isLive: () -> Boolean,
        val reclaim: () -> Boolean,
        val keep: () -> Boolean,
    ) {
        // A poll can't act on an observation sampled before a concurrent manual reclaim.
        val commandLock = Any()
        val decider = Decider()
        var focus: Int? = null
        var savedMode: Int? = null
        /** [keep]'s last answer, read at the start and each poll. */
        var keeps = false
        /** Kept: whether the last reclaim went out (null before one), and how many went out or were tried in all. */
        var sent: Boolean? = null
        var reclaims = 0
        var future: ScheduledFuture<*>? = null
    }

    private val lock = Any()
    private var scheduler: ScheduledExecutorService? = null
    private var watch: Watch? = null

    /**
     * Starts watching for the active Sealion 7 hosted session [generation]. [isLive] ends the watch
     * when the session is gone; [reclaim] re-presents OverDrive (Instrument Full open); [keep] says
     * whether the session keeps the cluster from a phone map ([keepsCluster]) rather than yielding.
     */
    fun start(generation: Long, isLive: () -> Boolean, reclaim: () -> Boolean, keep: () -> Boolean = { false }) {
        synchronized(lock) {
            if (!isLive()) return
            stopLocked()
            val exec = scheduler ?: Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "CarPlayClusterArbiter").apply { isDaemon = true }
            }.also { scheduler = it }
            val current = Watch(generation, isLive, reclaim, keep)
            current.keeps = keeps(current)
            watch = current
            current.future = exec.scheduleWithFixedDelay({
                try {
                    poll(current)
                } catch (t: Throwable) {
                    logger.warn("CarPlay cluster watch failed: ${t.javaClass.simpleName}")
                }
            }, POLL_MS, POLL_MS, TimeUnit.MILLISECONDS)
            logger.info("CarPlay cluster watch started generation=$generation keeps=${current.keeps}")
        }
    }

    fun stop(generation: Long) {
        synchronized(lock) { if (watch?.generation == generation) stopLocked() }
    }

    /**
     * Returns null when this Sealion 7 hosted session is no longer live. Yielding, every ask is the manual reclaim.
     * Kept, the owner's ([manual]) goes out at once; any other ask (an automatic start's) waits for the pace.
     */
    fun reclaimNow(generation: Long, manual: Boolean = true): ReclaimResult? {
        val current = synchronized(lock) { watch?.takeIf { it.generation == generation } } ?: return null
        return synchronized(current.commandLock) {
            if (!isCurrent(current)) return null
            val observation = Observation(readFocus(), DiLink5InstrumentFullSession.readDaemonSavedMode())
            if (!isCurrent(current)) return null
            if (current.keeps) {
                val now = SystemClock.elapsedRealtime()
                var deferred = 0L
                val wait = synchronized(lock) {
                    if (!isCurrentLocked(current)) return null
                    current.decider.onAsk(manual, now).also { if (it == null) deferred = current.decider.pace.waitMs(now) }
                } ?: return ReclaimResult(observation, sent = false, deferredMs = deferred.coerceAtLeast(1L))
                val sent = dispatchReclaim(current, if (manual) REASON_OWNER else REASON_START, observation.focus, wait)
                return ReclaimResult(observation, sent)
            }
            val sent = dispatchReclaim(current, REASON_OWNER, observation.focus, null)
            synchronized(lock) {
                if (isCurrentLocked(current) && sent) current.decider.onManualReclaim(observation.focus)
            }
            ReclaimResult(observation, sent)
        }
    }

    /**
     * Custom Layouts' own window stayed under the phone map after the owner asked for the cluster ([Decider.onKept]).
     * Under the command lock, like [reclaimNow]: a poll never acts on a sample taken before this. A session that keeps
     * the cluster never yields: its next take follows at the pace.
     */
    fun phoneMapKept(generation: Long) {
        val current = synchronized(lock) { watch?.takeIf { it.generation == generation } } ?: return
        synchronized(current.commandLock) {
            synchronized(lock) {
                if (!isCurrentLocked(current) || current.keeps || current.decider.yielded) return
                current.decider.onKept()
            }
        }
        logger.info("Phone map kept the cluster after the reclaim; yielding generation=$generation")
    }

    /**
     * The session [generation] may tell the instrument now that its map is open: not over a phone's map unless it keeps the
     * cluster. The focus is read here because the yield to a phone's map takes this watch two looks.
     */
    fun mayOpenMap(generation: Long): Boolean = mayOpenMap(status(generation)?.keeps == true)

    /** The same for a session that is about to start. */
    fun mayOpenMap(keeps: Boolean, focus: () -> Int? = ::focusNow): Boolean = keeps || focus()?.let(::isPhoneMap) != true

    /** [readFocus] in process, for a request that must not wait for a shell; the shell only when that fails. */
    private fun focusNow(): Int? = try {
        BarSystem.globalGet(FOCUS_SETTING)?.trim()?.toIntOrNull()
    } catch (_: Exception) {
        readFocus()
    }

    fun status(generation: Long): Status? = synchronized(lock) {
        val current = watch?.takeIf { it.generation == generation && it.isLive() } ?: return null
        val pace = current.decider.pace
        Status(Observation(current.focus, current.savedMode), current.decider.yielded, current.keeps,
            pace.takes, pace.persistent, current.sent, current.reclaims)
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
            val keeps = keeps(current)
            val focus = readFocus()
            val now = SystemClock.elapsedRealtime()
            var wait = 0L
            val action = synchronized(lock) {
                if (!isCurrentLocked(current)) return
                current.focus = focus
                current.keeps = keeps
                current.decider.onFocus(focus, keeps, now).also {
                    if (it == Action.RECLAIM && keeps) wait = current.decider.pace.waitMs(now)
                }
            }
            when (action) {
                Action.YIELD -> logger.info("CarPlay cluster focus observed; yielding generation=${current.generation}")
                Action.RECLAIM -> if (keeps) dispatchReclaim(current, REASON_PHONE_MAP, focus, wait)
                    else dispatchReclaim(current, REASON_MAP_LEFT, focus, null)
                Action.NONE -> Unit
            }
        }
    }

    /** CarPlay's (2) or Android Auto's (3) map holds the cluster. */
    internal fun isPhoneMap(focus: Int): Boolean = focus == CARPLAY_MAP || focus == ANDROID_AUTO_MAP

    /** A Custom Layouts session keeps the cluster from a phone map, unless [YIELD_PROPERTY] asks for the old yield. */
    fun keepsCluster(customLayouts: Boolean, yieldProperty: () -> Boolean = { yieldsToPhoneMap() }): Boolean =
        customLayouts && !yieldProperty()

    /** [YIELD_PROPERTY] reads 1 (or true); unset or unreadable keeps the cluster. */
    fun yieldsToPhoneMap(read: (String) -> String? = ::systemProperty): Boolean =
        read(YIELD_PROPERTY)?.trim()?.lowercase() in setOf("1", "true")

    private val propertyGetter by lazy {
        try {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java)
        } catch (_: Throwable) {
            null
        }
    }

    private fun systemProperty(name: String): String? = try {
        propertyGetter?.invoke(null, name, "") as? String
    } catch (_: Throwable) {
        null
    }

    private fun keeps(current: Watch): Boolean = try {
        current.keep()
    } catch (_: Throwable) {
        false
    }

    private fun isCurrent(current: Watch): Boolean = synchronized(lock) { isCurrentLocked(current) }

    private fun isCurrentLocked(current: Watch): Boolean = watch === current && current.isLive()

    /** [nextMs]: kept, the wait before the next take (null while yielding); the line has kinds and numbers only. */
    private fun dispatchReclaim(current: Watch, reason: String, focus: Int?, nextMs: Long?): Boolean {
        val sent = isCurrent(current) && current.reclaim()
        var takes = 0
        synchronized(lock) {
            if (watch === current && nextMs != null) {
                current.sent = sent
                current.reclaims++
            }
            takes = current.decider.pace.takes
        }
        logger.info("Cluster reclaim request generation=${current.generation} manual=${reason == REASON_OWNER} " +
            "sent=$sent reason=$reason focus=${focus ?: "unread"}" +
            (nextMs?.let { "; take $takes, next allowed in ${(it + 999L) / 1_000L} s" } ?: ""))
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
