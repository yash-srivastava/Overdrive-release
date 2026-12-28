package com.overdrive.app.byd.dilink5

import android.app.Application
import android.content.Context
import android.os.SystemClock
import com.overdrive.app.camera.dilink5.DiLink5Platform
import com.overdrive.app.logging.DaemonLogger
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.function.BooleanSupplier

/**
 * App-process feeder for [DiLink5AdapterDynamics] (#1869): polls BYD's `CarAdapterService`
 * (`com.ts.appservice.caradapter`, reachable through the `ts.framework` library) for speed
 * (`CarSensorAdapterManager.getCurrentSpeed`, which matches the factory cluster), gear
 * (`CarCabinAdapterManager.getGear`) and pedals, and relays each complete sample to the daemon
 * through [Dilink5TelemetryBridge]. A changed sample is sent at once, an unchanged one every
 * [HEARTBEAT_MS] so the daemon can tell a steady value from a dead feed.
 *
 * Runs only on DiLink 5 in the main app process while [enabled] (the producer is active with ACC
 * on). Missing classes, a SecurityException or a LinkageError stop it for the process lifetime.
 */
object DiLink5CarAdapterDynamicsFeed {
    private const val TAG = "OverDriveDi5DynamicsFeed"
    private const val ADAPTER = "com.ts.lib.caradapter."
    private const val APP_PROCESS = "com.overdrive.app"
    private const val POLL_MS = 250L
    private const val HEARTBEAT_MS = 500L

    private val logger = DaemonLogger.getInstance("DiLink5AdapterFeed")

    private class Binding(
        val manager: Any,
        val listener: Any,
        val removeListener: Method,
        val getAdapter: Method,
        val sensorKey: String,
        val cabinKey: String,
    )

    private class Readers(
        val sensor: Any,
        val cabin: Any,
        val speed: Method,
        val accel: Method,
        val brake: Method,
        val gear: Method,
    )

    private val lock = Any()
    // One worker for the process lifetime, so open/release/poll stay ordered across restarts.
    private var executor: ScheduledExecutorService? = null
    private var pollTask: ScheduledFuture<*>? = null
    @Volatile private var running = false
    @Volatile private var permanentStop: String? = null
    @Volatile private var enabled: BooleanSupplier? = null
    // Executor-confined state.
    private var binding: Binding? = null
    @Volatile private var bound = false
    private var readers: Readers? = null
    private var speedProven = false
    private var lastSent: DiLink5AdapterDynamics.Sample? = null
    private var lastSentAtMs = 0L
    private var feeding = false

    @JvmStatic
    fun start(context: Context?, enabled: BooleanSupplier) {
        if (context == null || permanentStop != null || !DiLink5Platform.isSelected()) return
        if (APP_PROCESS != Application.getProcessName()) return
        val app = context.applicationContext ?: context
        synchronized(lock) {
            this.enabled = enabled
            if (running || permanentStop != null) return
            val worker = executor ?: Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "Di5AdapterFeed").apply { isDaemon = true }
            }.also { executor = it }
            running = true
            worker.execute { open(app) }
            if (pollTask == null) {
                pollTask = worker.scheduleWithFixedDelay(
                    { poll() }, POLL_MS, POLL_MS, TimeUnit.MILLISECONDS
                )
            }
        }
    }

    @JvmStatic
    fun stop() {
        synchronized(lock) {
            if (!running) return
            running = false
            post { release() }
        }
    }

    private fun post(task: () -> Unit) {
        try {
            synchronized(lock) { executor }?.execute(task)
        } catch (_: Exception) {
            // Never throw into the adapter's callback thread.
        }
    }

    private fun open(app: Context) {
        if (!running || binding != null || permanentStop != null) return
        try {
            val loader = app.classLoader
            val managerType = loader.loadClass(ADAPTER + "CarAdapterManager")
            val listenerType =
                loader.loadClass(ADAPTER + "interfaces.OnCarAdapterConnectListener")
            val constants = loader.loadClass(ADAPTER + "common.constant.SettingsConstants")
            val manager = checkNotNull(
                managerType.getMethod("getInstance", Context::class.java).invoke(null, app)
            )
            // CarAdapterManager keys its listeners by toString(): keep ours unique.
            val listener = Proxy.newProxyInstance(
                listenerType.classLoader, arrayOf(listenerType)
            ) { proxy, method, args ->
                when (method.name) {
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    "toString" -> TAG
                    "onBinderStateChanged" -> {
                        val nowBound = args?.firstOrNull() == true
                        post { onBinderState(nowBound) }
                        null
                    }
                    else -> null
                }
            }
            binding = Binding(
                manager,
                listener,
                managerType.getMethod("removeOnManagerConnChangedListener", listenerType),
                managerType.getMethod("getCarAdapterManager", String::class.java),
                constants.getField("SENSOR_SERVICE").get(null) as String,
                constants.getField("CABIN_SERVICE").get(null) as String,
            )
            managerType.getMethod("setOnManagerConnChangedListener", listenerType)
                .invoke(manager, listener)
            // After our listener is in, never before: the manager's list must not grow while it announces.
            DiLink5SdkLink.prepare(app)
            if (managerType.getMethod("isServiceBound").invoke(manager) == true) {
                onBinderState(true)
            } else {
                managerType.getMethod("connect").invoke(manager)
            }
        } catch (error: Exception) {
            stopPermanently(error)
        } catch (error: LinkageError) {
            stopPermanently(error)
        }
    }

    private fun onBinderState(nowBound: Boolean) {
        if (binding == null || bound == nowBound) return
        bound = nowBound
        // Sub-managers are torn down on disconnect; resolve them again on the next bind.
        readers = null
        speedProven = false
        lastSent = null
    }

    private fun poll() {
        if (!running || permanentStop != null) return
        val wanted = try {
            DiLink5Platform.isSelected() && enabled?.asBoolean == true
        } catch (_: Throwable) {
            false
        }
        if (!wanted || !bound) {
            if (feeding) {
                feeding = false
                logger.info("DI5 car adapter feed paused")
            }
            lastSent = null
            return
        }
        val source = binding ?: return
        val startedAt = SystemClock.elapsedRealtime()
        try {
            val r = readers ?: resolveReaders(source)?.also { readers = it } ?: return
            val speed = (r.speed.invoke(r.sensor) as? Number)?.toDouble() ?: Double.NaN
            val gear = (r.gear.invoke(r.cabin) as? Number)?.toInt() ?: -10
            val accel = (r.accel.invoke(r.sensor) as? Number)?.toInt() ?: -10
            val brake = (r.brake.invoke(r.sensor) as? Number)?.toInt() ?: -10
            if (speed.isFinite() && speed > 0.0 && speed <= DiLink5AdapterDynamics.MAX_SPEED_KMH) {
                speedProven = true
            }
            val sample = DiLink5AdapterDynamics.sampleFromRaw(
                speed, gear, accel, brake, speedProven, startedAt
            ) ?: return
            if (!feeding) {
                feeding = true
                logger.info("DI5 car adapter feed sending (speed=$speed gear=$gear "
                    + "accel=$accel brake=$brake)")
            }
            if (!sample.sameValues(lastSent) || startedAt - lastSentAtMs >= HEARTBEAT_MS) {
                Dilink5TelemetryBridge.publishAdapterDynamics(sample)
                lastSent = sample
                lastSentAtMs = startedAt
            }
        } catch (error: InvocationTargetException) {
            val cause = error.cause ?: error
            if (isTerminal(cause)) return stopPermanently(cause)
            readers = null
        } catch (error: LinkageError) {
            stopPermanently(error)
        } catch (error: SecurityException) {
            stopPermanently(error)
        } catch (error: Exception) {
            // "not connected" while rebinding, or a torn-down sub-manager: resolve again.
            readers = null
        }
    }

    private fun resolveReaders(source: Binding): Readers? {
        val sensor = source.getAdapter.invoke(source.manager, source.sensorKey) ?: return null
        val cabin = source.getAdapter.invoke(source.manager, source.cabinKey) ?: return null
        val sensorType = sensor.javaClass
        val cabinType = cabin.javaClass
        return Readers(
            sensor,
            cabin,
            sensorType.getMethod("getCurrentSpeed"),
            sensorType.getMethod("getAccelerateDeepness"),
            sensorType.getMethod("getBrakeDeepness"),
            cabinType.getMethod("getGear"),
        )
    }

    private fun isTerminal(cause: Throwable): Boolean =
        cause is SecurityException || cause is LinkageError ||
            cause is UnsupportedOperationException || cause is IllegalAccessException

    private fun stopPermanently(error: Throwable) {
        val cause = (error as? InvocationTargetException)?.cause ?: error
        if (permanentStop != null) return
        permanentStop = cause.javaClass.simpleName
        logger.warn("DI5 car adapter feed stopped permanently: "
            + cause.javaClass.simpleName + ": " + cause.message)
        running = false
        release()
        synchronized(lock) {
            pollTask?.cancel(false)
            pollTask = null
        }
    }

    private fun release() {
        val current = binding
        binding = null
        readers = null
        bound = false
        lastSent = null
        feeding = false
        speedProven = false
        if (current == null) return
        try {
            // The CarAdapterManager singleton also serves other features in this process.
            current.removeListener.invoke(current.manager, current.listener)
        } catch (_: Exception) {
        } catch (_: LinkageError) {
        }
    }
}
