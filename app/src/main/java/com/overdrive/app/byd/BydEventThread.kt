package com.overdrive.app.byd

import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.overdrive.app.logging.DaemonLogger
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The camera daemon's one thread for BYD SDK vehicle events, "BydEvents".
 *
 * How the SDK picks the thread its listeners run on (the Seal's framework.jar, decompiled):
 * - BYDAutoManager.dispatchNativeEvent (BYDAutoManager.java:360-412) hands every event from the SDK's native observer
 *   thread (BYDAutoManagerT) to each OnBYDAutoListener, the device manager among them.
 * - BYDAutoDeviceManager is a process singleton (mInstance, BYDAutoDeviceManager.java:15), made by the first
 *   getInstance(Context) (:29-37), which every device's constructor calls with its own context
 *   (AbsBYDAutoDevice.java:30-35).
 * - That constructor binds the manager's one Handler to that first context's main Looper,
 *   `mMainHandler = new Handler(con.getMainLooper())` (BYDAutoDeviceManager.java:166-172), and each event is posted to
 *   it under `synchronized (mDevices)` (:177-235). The listeners then run on that Looper (AbsBYDAutoDevice.onPostEvent,
 *   :67-76), every device's and every listener's alike.
 *
 * So the thread is neither the registering thread nor a Looper passed in: it is the getMainLooper() of the context that
 * made the first device, fixed for the life of the process. In the daemon that was the main thread, which on 2026-12-05
 * fell minutes behind on a drive (BydDispatchWatch).
 *
 * [bind] makes it this thread's Looper. Before the first device exists it makes the manager with a context whose main
 * Looper is this thread's: the SDK's own input, and no private field is touched. If the manager exists already, its
 * Handler is moved here under the SDK's own lock, and this thread holds its events back until those already queued on
 * the old Looper have run there, so their order is kept. Either way the binding lasts as long as the process: every
 * device and every listener, through ACC cycles, re-inits and re-registrations, delivers here.
 *
 * The thread runs at THREAD_PRIORITY_DISPLAY (-4), the tier of the daemon's camera GL and encoder threads: above the
 * rest of its work (garbage collection, the rails, Custom Layouts, the models at 9 and 10), still under SurfaceFlinger
 * and far under audio (-16). Its work is the event rate's, a few per cent of a core, so the camera cannot be starved by
 * it. A listener that throws does not end the loop, as on the daemon's main thread.
 */
object BydEventThread {
    const val NAME = "BydEvents"
    private const val TAG = "BydEvents"
    private const val MANAGER = "android.hardware.bydauto.BYDAutoDeviceManager"
    private const val START_MS = 2_000L

    private val logger: DaemonLogger by lazy { DaemonLogger.getInstance(TAG) }
    @Volatile private var loop: LoopThread? = null
    @Volatile private var sdk: ReflectiveSdk? = null
    @Volatile private var binding: SdkBinding<Looper>? = null

    /** This thread's Looper, or null before [startAndBind] or after [stop]. */
    @JvmStatic
    fun looper(): Looper? = loop?.looper

    /**
     * Starts the thread once and binds the SDK's event delivery to it. Call before the first BYD device is made, with
     * the context the daemon's devices use; later calls only check the binding. Daemon on legacy (bydauto) units only:
     * the caller checks. Never throws.
     */
    @JvmStatic
    @Synchronized
    fun startAndBind(context: Context?): Boolean = try {
        val thread = loop ?: LoopThread { logger.warn(it) }.also {
            it.start()
            if (it.awaitLooper(START_MS) == null) {
                logger.warn("$NAME did not start; BYD SDK events stay where the SDK puts them")
                return false
            }
            logger.info("$NAME started at nice ${it.niceApplied} (asked ${Process.THREAD_PRIORITY_DISPLAY})")
            loop = it
        }
        val looper = thread.looper ?: return false
        val reflective = sdk ?: ReflectiveSdk(context).also { sdk = it }
        if (context != null) reflective.context = context
        val b = binding ?: SdkBinding(reflective, { logger.info(it) }) { target, task ->
            Handler(target).post(task)
        }.also { binding = it }
        b.bind(looper) != SdkBinding.Outcome.FAILED
    } catch (unexpected: Throwable) {
        logger.warn("Could not bind BYD SDK events to $NAME: ${unexpected.javaClass.simpleName}")
        false
    }

    /**
     * Daemon shutdown: whatever the SDK still sends goes back to the main thread, and this thread's loop ends once
     * the events queued on it have run.
     */
    @JvmStatic
    @Synchronized
    fun stop(why: String) {
        val thread = loop ?: return
        loop = null
        try {
            binding?.release(Looper.getMainLooper())
        } catch (ignored: Throwable) {
            // The process is ending; the loop goes regardless.
        }
        thread.quit()
        logger.info("$NAME ended ($why); BYD SDK events back on the main thread")
    }

    /** The resilient loop: a listener that throws costs its event, never the thread. */
    private class LoopThread(private val warn: (String) -> Unit) : Thread(NAME) {
        @Volatile var looper: Looper? = null
            private set
        @Volatile var niceApplied = 0
            private set
        @Volatile private var quitting = false
        private val ready = CountDownLatch(1)
        // Listener failures since the last line, logged at most once a minute after the first.
        private var failures = 0
        private var loggedAtMs = Long.MIN_VALUE

        init {
            isDaemon = true
        }

        override fun run() {
            niceApplied = applyPriority()
            Looper.prepare()
            looper = Looper.myLooper()
            ready.countDown()
            while (!quitting) {
                try {
                    Looper.loop()
                    break
                } catch (failure: Throwable) {
                    failures++
                    val now = android.os.SystemClock.uptimeMillis()
                    if (loggedAtMs == Long.MIN_VALUE || now - loggedAtMs >= 60_000L) {
                        warn("A BYD listener threw on $NAME ($failures since the last line, recovered): " +
                            "${failure.javaClass.simpleName}: ${failure.message}")
                        failures = 0
                        loggedAtMs = now
                    }
                }
            }
        }

        fun awaitLooper(ms: Long): Looper? {
            ready.await(ms, TimeUnit.MILLISECONDS)
            return looper
        }

        fun quit() {
            quitting = true
            looper?.quitSafely()
        }

        // DISPLAY, else FOREGROUND, else as started; the result is logged.
        private fun applyPriority(): Int {
            for (nice in intArrayOf(Process.THREAD_PRIORITY_DISPLAY, Process.THREAD_PRIORITY_FOREGROUND)) {
                try {
                    Process.setThreadPriority(nice)
                    return Process.getThreadPriority(Process.myTid())
                } catch (refused: SecurityException) {
                    // Try the next tier.
                } catch (refused: IllegalArgumentException) {
                    // Try the next tier.
                }
            }
            return try {
                Process.getThreadPriority(Process.myTid())
            } catch (unknown: Throwable) {
                0
            }
        }
    }

    /** A context whose main Looper is this thread's, given to the SDK when it makes its device manager. */
    private class EventsContext(base: Context, private val events: Looper) : ContextWrapper(base) {
        override fun getMainLooper(): Looper = events
    }

    /** The SDK reached by reflection: BYDAutoDeviceManager's singleton, its Handler and its lock (see the class doc). */
    private class ReflectiveSdk(@Volatile var context: Context?) : SdkBinding.Sdk<Looper> {
        private val type: Class<*> by lazy { Class.forName(MANAGER, false, BydEventThread::class.java.classLoader) }

        override fun manager(): Any? = staticManagerField()?.get(null)

        override fun create(on: Looper): Any? {
            val base = context ?: return null
            // The SDK keeps the first manager for good; one made over a context without the vehicle service would be
            // useless for the life of the process, so that waits for a context that has it.
            if (base.getSystemService("auto") == null) return null
            return type.getMethod("getInstance", Context::class.java).invoke(null, EventsContext(base, on))
        }

        override fun looperOf(manager: Any): Looper? = (handlerField(manager)?.get(manager) as? Handler)?.looper

        override fun moveTo(manager: Any, on: Looper): Looper? {
            val field = handlerField(manager) ?: return null
            val lock = lockOf(manager)
            val previous: Handler?
            if (lock != null) {
                // Every post reads the Handler inside this lock, so no event straddles the move.
                synchronized(lock) {
                    previous = field.get(manager) as? Handler
                    field.set(manager, Handler(on))
                }
            } else {
                previous = field.get(manager) as? Handler
                field.set(manager, Handler(on))
            }
            return previous?.looper
        }

        override fun awaitQueued(previous: Looper, timeoutMs: Long): Boolean {
            val done = CountDownLatch(1)
            if (!Handler(previous).post { done.countDown() }) return false
            return done.await(timeoutMs, TimeUnit.MILLISECONDS)
        }

        override fun describe(looper: Looper): String = looper.thread.name

        private fun staticManagerField(): Field? = type.declaredFields.firstOrNull {
            Modifier.isStatic(it.modifiers) && type.isAssignableFrom(it.type)
        }?.apply { isAccessible = true }

        // `mMainHandler`, else the instance's one Handler field.
        private fun handlerField(manager: Any): Field? {
            var named: Field? = null
            val others = ArrayList<Field>()
            var c: Class<*>? = manager.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (Modifier.isStatic(f.modifiers) || !Handler::class.java.isAssignableFrom(f.type)) continue
                    f.isAccessible = true
                    if (f.name == "mMainHandler") named = f else others += f
                }
                c = c.superclass
            }
            return named ?: others.singleOrNull()
        }

        // The device map every post synchronises on (BYDAutoDeviceManagerImpl.mDevices).
        private fun lockOf(manager: Any): Any? {
            var c: Class<*>? = manager.javaClass
            while (c != null && c != Any::class.java) {
                c.declaredFields.firstOrNull { it.name == "mDevices" && !Modifier.isStatic(it.modifiers) }?.let {
                    it.isAccessible = true
                    return it.get(manager)
                }
                c = c.superclass
            }
            return null
        }
    }
}

/**
 * Binds the BYD SDK's event delivery to one Looper ([BydEventThread]). [L] is the Looper; the SDK is behind [sdk], and
 * [post] queues a task on a Looper, so the decisions here run in plain JVM tests.
 */
internal class SdkBinding<L : Any>(
    val sdk: Sdk<L>,
    private val log: (String) -> Unit,
    private val drainMs: Long = 2_000L,
    private val post: (L, Runnable) -> Boolean,
) {
    internal interface Sdk<L> {
        /** The SDK's device manager, or null before the first device. */
        fun manager(): Any?

        /** Makes the manager with a context whose main Looper is [on]; null when that cannot be done yet. */
        fun create(on: L): Any?

        /** The Looper the manager posts its events to, or null when it cannot be read. */
        fun looperOf(manager: Any): L?

        /** Moves the manager's posts to [on] under its own lock; the previous Looper, or null when it could not. */
        fun moveTo(manager: Any, on: L): L?

        /** Whether the events queued on [previous] before now have run, waiting up to [timeoutMs]. */
        fun awaitQueued(previous: L, timeoutMs: Long): Boolean

        fun describe(looper: L): String
    }

    enum class Outcome { CREATED, ALREADY, MOVING, WAITING, FAILED }

    @Volatile private var target: L? = null
    @Volatile private var lastOutcome: Outcome? = null

    /** Makes the SDK deliver on [on]: at the manager's creation if it does not exist yet, else by moving its Handler. */
    fun bind(on: L): Outcome {
        target = on
        val outcome = decide(on)
        if (outcome != lastOutcome || outcome == Outcome.FAILED) {
            lastOutcome = outcome
            when (outcome) {
                Outcome.CREATED -> log("BYD SDK events run on ${sdk.describe(on)}: its device manager was made with that Looper")
                Outcome.ALREADY -> {}
                Outcome.MOVING -> {}
                Outcome.WAITING -> log("BYD SDK device manager not made yet: it will be made on ${sdk.describe(on)} " +
                    "once the vehicle service answers")
                Outcome.FAILED -> log("BYD SDK events stay where the SDK put them: its device manager cannot be reached")
            }
        }
        return outcome
    }

    private fun decide(on: L): Outcome {
        var manager = sdk.manager()
        if (manager == null) {
            manager = sdk.create(on) ?: return if (sdk.manager() == null) Outcome.WAITING else decide(on)
            if (sdk.looperOf(manager) == on) return Outcome.CREATED
        }
        val current = sdk.looperOf(manager) ?: return Outcome.FAILED
        if (current == on) return Outcome.ALREADY
        // Made before us: moved on the target thread itself, which then holds its own events back until those queued
        // on the old Looper have run there.
        val found = manager
        val queued = post(on, Runnable { move(found, on) })
        return if (queued) Outcome.MOVING else Outcome.FAILED
    }

    // On the target Looper's thread.
    private fun move(manager: Any, on: L) {
        val previous = try {
            sdk.moveTo(manager, on)
        } catch (failed: Exception) {
            null
        }
        if (previous == null) {
            log("BYD SDK events stay where the SDK put them: its Handler could not be moved")
            return
        }
        val drained = previous == on || try {
            sdk.awaitQueued(previous, drainMs)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        log("BYD SDK events moved from ${sdk.describe(previous)} to ${sdk.describe(on)}" +
            if (drained) ", after the events queued there" else "; the events queued there did not run within ${drainMs} ms, " +
                "so a few may run out of order")
    }

    /** Points the SDK back at [to] (daemon shutdown); nothing when it was never bound. */
    fun release(to: L) {
        val manager = sdk.manager() ?: return
        if (target == null || sdk.looperOf(manager) == to) return
        sdk.moveTo(manager, to)
    }
}
