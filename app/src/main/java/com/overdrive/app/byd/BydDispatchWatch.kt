package com.overdrive.app.byd

import android.os.Handler
import android.os.SystemClock
import com.overdrive.app.logging.DaemonLogger
import java.lang.reflect.Modifier
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.function.LongSupplier

/**
 * How late the BYD SDK delivers its events in this process, and a bound on it.
 *
 * The SDK's device manager posts every device event (each CAN report frame, speed, gear, blind spot, lamps...) to one
 * Handler, and the listeners run on its Looper: the main thread until BydEventThread bound it to its own. A
 * MessageQueue is a list that every post walks to its end under the queue's lock, so once that thread falls behind,
 * each event costs more to queue and the thread waits longer for the lock, and the queue never drains while the
 * reports run. On the Seal on 2026-12-05 the daemon's main thread fell behind at 11:16:40, a minute into the drive, and
 * every report then arrived at about half its rate and later and later, 2.4 minutes late at 11:21 and over 8 minutes at
 * 11:35, until the ignition went off: the radar traffic, the blind spot, the sign and the lanes were all minutes old,
 * and nothing was ever dropped.
 *
 * Every second the watch posts a probe behind the SDK's queued events, on whichever thread its Handler is (looked up
 * again every minute, so a moved Handler is followed). The probe's delay is how late an event queued now is
 * delivered. When a probe still waits after [DROP_MS], every event the SDK has queued is removed (only the SDK
 * handler's messages: other work on that thread stays) and the listeners are told, so that readings that only arrive on
 * change can be asked for again. Late minutes and every drop are logged. `setprop debug.od.byddrop 0` keeps the
 * measuring and the log but never drops. A second watch measures the daemon's main thread and never drops.
 */
class BydDispatchWatch internal constructor(
    private val resolve: () -> Queue?,
    private val clock: LongSupplier,
    private val log: (String) -> Unit,
    private val dropAllowed: () -> Boolean = { true },
    /** What the log lines are about, and the queue's name in them. */
    private val subject: String = "BYD SDK events",
    private val queueName: String = "the BYD SDK's event queue",
) {
    /** The SDK's event queue. */
    internal interface Queue {
        /** Queues [probe] behind every event the SDK has queued; false when it cannot. */
        fun post(probe: Runnable): Boolean

        /** Removes every event the SDK has queued and not delivered yet (a pending probe goes with them). */
        fun dropAll()

        /** What is watched: an SDK Handler that moved to another thread is another queue. */
        val key: Any get() = this

        /** The thread the queue runs on, for the log. */
        fun describe(): String = "its thread"
    }

    /** Told on the watch thread after queued SDK events were dropped, [lateMs] behind. Must not block. */
    fun interface Listener {
        fun onSdkEventsDropped(lateMs: Long)
    }

    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<Listener>()
    private var queue: Queue? = null
    private var resolveTries = 0
    private var nextResolveMs = 0L
    private var missingLogged = false
    private var followAtMs = 0L
    // The probe in flight, guarded by lock: its number, and when it was posted (-1 while none is).
    private var probeSeq = 0L
    private var probePostedMs = -1L
    // The current minute's statistics, guarded by lock.
    private var windowStartMs = -1L
    private var windowProbes = 0
    private var windowLate = 0
    private var windowMaxMs = 0L
    private var windowDrops = 0

    /** Queue drops since the watch began. */
    @Volatile var drops = 0
        private set

    /** The latest probe's delay, or the pending probe's wait so far. */
    @Volatile var delayMs = 0L
        private set

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    /** One check, every [TICK_MS] on the watch thread. */
    internal fun tick() {
        val now = clock.asLong
        val q = (queue ?: resolveQueue(now) ?: return).let { follow(it, now) }
        var droppedLateMs = -1L
        var postNow = false
        synchronized(lock) {
            if (windowStartMs < 0) windowStartMs = now
            val posted = probePostedMs
            if (posted < 0) {
                postNow = true
            } else {
                val waiting = now - posted
                delayMs = waiting
                if (waiting > windowMaxMs) windowMaxMs = waiting
                if (waiting >= DROP_MS && dropAllowed()) {
                    droppedLateMs = waiting
                    probePostedMs = -1L
                    windowDrops++
                }
            }
        }
        if (droppedLateMs >= 0) {
            try {
                q.dropAll()
            } catch (failed: RuntimeException) {
                log("Could not drop the SDK's queued events: ${failed.javaClass.simpleName}")
            }
            drops++
            log(String.format(Locale.ROOT, "%s were %.1f s behind: dropped every queued SDK event (drop %d); " +
                "on-change readings are asked for again", subject, droppedLateMs / 1000.0, drops))
            for (listener in listeners) {
                try {
                    listener.onSdkEventsDropped(droppedLateMs)
                } catch (ignored: RuntimeException) {
                    // One faulty listener must not keep the others from re-asking.
                }
            }
            postNow = true
        }
        if (postNow) post(q, now)
        logWindow(now)
    }

    private fun post(q: Queue, now: Long) {
        val seq = synchronized(lock) {
            probePostedMs = now
            ++probeSeq
        }
        val posted = try {
            q.post(Probe(seq))
        } catch (failed: RuntimeException) {
            false
        }
        if (!posted) synchronized(lock) { if (probeSeq == seq) probePostedMs = -1L }
    }

    private inner class Probe(private val seq: Long) : Runnable {
        override fun run() {
            val now = clock.asLong
            synchronized(lock) {
                val posted = probePostedMs
                if (seq != probeSeq || posted < 0) return
                val delay = now - posted
                delayMs = delay
                windowProbes++
                if (delay >= LATE_MS) windowLate++
                if (delay > windowMaxMs) windowMaxMs = delay
                probePostedMs = -1L
            }
        }
    }

    // A minute that had a late probe or a drop is logged; a quiet one is not.
    private fun logWindow(now: Long) {
        val line = synchronized(lock) {
            if (windowStartMs < 0 || now - windowStartMs < WINDOW_MS) return
            val text = if (windowMaxMs >= LATE_MS || windowDrops > 0) {
                String.format(Locale.ROOT, "%s up to %d ms late in the last %d s: %d of %d probes over %d ms, " +
                    "%d queue drops (%d so far)", subject, windowMaxMs, (now - windowStartMs) / 1000, windowLate, windowProbes,
                    LATE_MS, windowDrops, drops)
            } else null
            com.overdrive.app.diagnostics.VehicleTrace.dispatch(this === main, windowMaxMs, windowProbes, windowLate, windowDrops)
            windowStartMs = now
            windowProbes = 0
            windowLate = 0
            windowMaxMs = 0L
            windowDrops = 0
            text
        }
        line?.let(log)
    }

    // The SDK's manager exists once the first device is made; until then every tick asks, later once a minute.
    private fun resolveQueue(now: Long): Queue? {
        if (now < nextResolveMs) return null
        val found = try {
            resolve()
        } catch (unavailable: Exception) {
            null
        } catch (unavailable: LinkageError) {
            null
        }
        if (found != null) {
            queue = found
            followAtMs = now + FOLLOW_MS
            log("Watching $queueName on ${found.describe()}: " +
                if (dropAllowed()) "events later than ${DROP_MS / 1000} s are dropped" else "measured only")
            return found
        }
        resolveTries++
        if (resolveTries >= EAGER_TRIES) {
            nextResolveMs = now + RETRY_MS
            if (!missingLogged) {
                missingLogged = true
                log("BYD SDK event queue not found yet; looking again every minute")
            }
        }
        return null
    }

    // Once a minute the queue is looked up again: the SDK's Handler moves to BydEvents if the manager was made first.
    private fun follow(current: Queue, now: Long): Queue {
        if (now < followAtMs) return current
        followAtMs = now + FOLLOW_MS
        val found = try {
            resolve()
        } catch (unavailable: Exception) {
            null
        } catch (unavailable: LinkageError) {
            null
        } ?: return current
        if (found.key === current.key) return current
        synchronized(lock) {
            probePostedMs = -1L
            probeSeq++
        }
        queue = found
        log("Watching $queueName on ${found.describe()} now (it was on ${current.describe()})")
        return found
    }

    /** The SDK's own dispatch handler: its messages are only the SDK's events. */
    internal class SdkHandlerQueue(private val handler: Handler) : Queue {
        override fun post(probe: Runnable) = handler.post(probe)
        override fun dropAll() = handler.removeCallbacksAndMessages(null)
        override val key: Any get() = handler
        override fun describe(): String = handler.looper.thread.name
    }

    companion object {
        const val TAG = "BydDispatch"
        /** A probe waiting this long drops the queue: those events are stale, and the queue would only grow. */
        const val DROP_MS = 3_000L
        /** A probe at least this late counts as late in the minute's line. */
        const val LATE_MS = 500L
        const val TICK_MS = 1_000L
        /**
         * The first probe waits this long: the collector starts the watch while the daemon is still starting up on its
         * main thread, which only begins delivering events once its loop runs (2 s later on 2026-12-05).
         */
        private const val START_DELAY_MS = 15_000L
        private const val WINDOW_MS = 60_000L
        private const val FOLLOW_MS = 60_000L
        private const val EAGER_TRIES = 120
        private const val RETRY_MS = 60_000L
        private const val DROP_PROPERTY = "debug.od.byddrop"
        private const val MANAGER = "android.hardware.bydauto.BYDAutoDeviceManager"

        @Volatile private var shared: BydDispatchWatch? = null
        @Volatile private var main: BydDispatchWatch? = null
        // Listeners added before the daemon's watch exists, guarded by this.
        private val pendingDropListeners = ArrayList<Listener>()

        /** How late the SDK's event queue delivers now (the latest probe, or the pending one's wait); 0 before the watch. */
        @JvmStatic
        fun sdkDelayMs(): Long = shared?.delayMs ?: 0L

        /**
         * Adds [listener] to the daemon's watch, now or when [startInDaemon] makes it, for a reading that only
         * arrives on change. Never starts the watch.
         */
        @JvmStatic
        fun addDropListener(listener: Listener) {
            synchronized(this) {
                val watch = shared
                if (watch != null) {
                    watch.addListener(listener)
                } else if (listener !in pendingDropListeners) {
                    pendingDropListeners += listener
                }
            }
        }

        /**
         * Starts the daemon's watch once and returns it; later calls return the same one. Legacy (bydauto) units only:
         * the caller checks.
         */
        @JvmStatic
        fun startInDaemon(): BydDispatchWatch = shared ?: synchronized(this) {
            shared ?: run {
                val logger = DaemonLogger.getInstance(TAG)
                val watch = BydDispatchWatch(
                    resolve = { sdkHandler()?.let(::SdkHandlerQueue) },
                    clock = LongSupplier { SystemClock.uptimeMillis() },
                    log = { logger.info(it) },
                    dropAllowed = { readProperty(DROP_PROPERTY) != "0" },
                )
                for (listener in pendingDropListeners) watch.addListener(listener)
                pendingDropListeners.clear()
                schedule(watch, logger)
                shared = watch
                watch
            }
        }

        /**
         * The daemon's main thread, measured the same way and never dropped: once the SDK's events run on BydEvents
         * it keeps the daemon's other work (broadcasts, lifecycle tasks), and a late main thread then shows here alone.
         */
        @JvmStatic
        fun startMainInDaemon(): BydDispatchWatch = main ?: synchronized(this) {
            main ?: run {
                val logger = DaemonLogger.getInstance(TAG)
                val handler = Handler(android.os.Looper.getMainLooper())
                val watch = BydDispatchWatch(
                    resolve = { SdkHandlerQueue(handler) },
                    clock = LongSupplier { SystemClock.uptimeMillis() },
                    log = { logger.info(it) },
                    dropAllowed = { false },
                    subject = "Main-thread tasks",
                    queueName = "the main thread's queue",
                )
                schedule(watch, logger)
                main = watch
                watch
            }
        }

        private fun schedule(watch: BydDispatchWatch, logger: DaemonLogger) {
            val executor = ScheduledThreadPoolExecutor(1) { task -> Thread(task, "BydDispatchWatch").apply { isDaemon = true } }
            executor.scheduleWithFixedDelay({
                try {
                    watch.tick()
                } catch (unexpected: RuntimeException) {
                    // A periodic task that throws is cancelled for good.
                    logger.warn("Dispatch watch tick failed: ${unexpected.javaClass.simpleName}")
                }
            }, START_DELAY_MS, TICK_MS, TimeUnit.MILLISECONDS)
        }

        /**
         * The SDK device manager's Handler (its `mMainHandler`, else its one instance Handler field), or null while the
         * manager does not exist yet. The manager is its class's static singleton (`mInstance`).
         */
        internal fun sdkHandler(): Handler? {
            val manager = Class.forName(MANAGER, false, BydDispatchWatch::class.java.classLoader)
            val instanceField = manager.declaredFields.firstOrNull {
                Modifier.isStatic(it.modifiers) && manager.isAssignableFrom(it.type)
            } ?: return null
            instanceField.isAccessible = true
            val instance = instanceField.get(null) ?: return null
            var named: Handler? = null
            val others = ArrayList<Handler>()
            var type: Class<*>? = instance.javaClass
            while (type != null && type != Any::class.java) {
                for (field in type.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || !Handler::class.java.isAssignableFrom(field.type)) continue
                    field.isAccessible = true
                    val handler = field.get(instance) as? Handler ?: continue
                    if (field.name == "mMainHandler") named = handler else others += handler
                }
                type = type.superclass
            }
            return named ?: others.singleOrNull()
        }

        private fun readProperty(name: String): String? = try {
            Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java, String::class.java)
                .invoke(null, name, "") as? String
        } catch (unavailable: Exception) {
            null
        }
    }
}
