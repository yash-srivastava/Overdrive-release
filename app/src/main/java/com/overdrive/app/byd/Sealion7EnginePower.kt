package com.overdrive.app.byd

import android.content.Context
import android.os.SystemClock
import com.overdrive.app.camera.dilink5.DiLink5Platform
import com.overdrive.app.config.UnifiedConfigManager
import com.overdrive.app.logging.DaemonLogger
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

internal fun isSealion7DiLink5(): Boolean = DiLink5Platform.isSelected() &&
    UnifiedConfigManager.cachedUserSelectedVehicleModelIs("sealion7")

/** Daemon side: the latest bridged getEnginePower() sample, used ahead of the gauge fallback. */
internal class Sealion7EnginePower(
    private val eligible: () -> Boolean = ::isSealion7DiLink5,
    private val elapsedMs: () -> Long = SystemClock::elapsedRealtime,
) {
    companion object {
        const val MAX_AGE_MS = 3_000L
    }

    private var kw = 0
    private var sampleAtMs = 0L
    private var boundaryMs = 0L

    /** Drops the value and any sample taken before now (ACC edges, teardown). */
    @Synchronized
    fun invalidate() {
        boundaryMs = maxOf(elapsedMs(), boundaryMs)
        sampleAtMs = 0L
    }

    @Synchronized
    fun accept(value: Int, sampleElapsedMs: Long): Boolean {
        if (!eligible() || sampleElapsedMs <= boundaryMs || sampleElapsedMs < sampleAtMs) return false
        if (value !in MIN_KW..MAX_KW) return false
        kw = value
        sampleAtMs = sampleElapsedMs
        return true
    }

    @Synchronized
    fun current(): Double {
        if (sampleAtMs <= 0L) return Double.NaN
        if (!eligible()) {
            invalidate()
            return Double.NaN
        }
        val age = elapsedMs() - sampleAtMs
        return if (age in 0..MAX_AGE_MS) kw.toDouble() else Double.NaN
    }
}

private const val MIN_KW = -500
private const val MAX_KW = 1000

/**
 * App side: on a Sealion 7, polls CarBodyManager.getEnginePower() about once a second on its own
 * thread while [active] holds, and hands each usable kW reading to [publish].
 */
internal class Sealion7EnginePowerPoller(
    private val context: Context,
    private val active: () -> Boolean,
    private val publish: (Int) -> Unit,
) {
    private companion object {
        val logger: DaemonLogger = DaemonLogger.getInstance("Sealion7EnginePower")
        const val POLL_MS = 1_000L
        const val ACQUIRE_RETRY_MS = 5_000L
        const val WRAPPER_ERROR = -10
    }

    private var executor: ScheduledExecutorService? = null
    @Volatile private var generation = 0L
    @Volatile private var neighboursStale = false

    // Poll-thread state.
    private var adapter: Any? = null
    private var service: Any? = null
    private var serviceCall: Method? = null
    private var wrapperCall: Method? = null
    private var nextAcquireMs = 0L
    private var unsupported = false
    private var loggedWrapper = false
    private var lastKw: Int? = null
    private var lastAtMs = 0L

    @Synchronized
    fun start() {
        if (executor != null) return
        val gen = ++generation
        executor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "SL7EnginePower").apply { isDaemon = true }
        }.also {
            it.scheduleWithFixedDelay({ tick(gen) }, 0L, POLL_MS, TimeUnit.MILLISECONDS)
        }
    }

    @Synchronized
    fun stop() {
        generation++
        executor?.shutdownNow()
        executor = null
    }

    /** ACC edge: the -10 neighbour check must not lean on a reading from the last cycle. */
    fun resetNeighbours() {
        neighboursStale = true
    }

    private fun tick(gen: Long) {
        try {
            if (neighboursStale) {
                neighboursStale = false
                lastKw = null
            }
            if (!isSealion7DiLink5() || !active()) {
                release()
                return
            }
            val kw = read() ?: return
            if (gen == generation && isSealion7DiLink5() && active()) publish(kw)
        } catch (t: Throwable) {
            release()
            logger.debug("getEnginePower poll error: ${t.message}")
        }
    }

    private fun release() {
        adapter = null
        service = null
        serviceCall = null
        wrapperCall = null
        lastKw = null
    }

    private fun read(): Int? {
        if (unsupported) return null
        val now = SystemClock.elapsedRealtime()
        val body = adapter?.takeIf { BydDeviceHelper.isDiLink5BinderServiceAlive(it) } ?: run {
            release()
            if (now < nextAcquireMs) return null
            nextAcquireMs = now + ACQUIRE_RETRY_MS
            bind() ?: return null
        }
        val direct = serviceCall
        if (direct != null) {
            // The AIDL proxy throws on a binder failure, so here -10 is a real regen reading.
            val value = try {
                (direct.invoke(service) as? Number)?.toInt()
            } catch (e: InvocationTargetException) {
                release()
                return null
            }
            return value?.takeIf { it in MIN_KW..MAX_KW }?.also { accepted(it, now) }
        }
        // The wrapper maps a RemoteException to -10, which is also a valid regen value: accept it
        // only next to a recent light-regen reading on a live binder.
        val value = (wrapperCall?.invoke(body) as? Number)?.toInt() ?: return null
        if (value !in MIN_KW..MAX_KW) return null
        if (value == WRAPPER_ERROR) {
            val previous = lastKw
            val neighbour = previous != null && previous < 0 &&
                kotlin.math.abs(previous - WRAPPER_ERROR) <= 15 && now - lastAtMs <= Sealion7EnginePower.MAX_AGE_MS
            if (!neighbour || !BydDeviceHelper.isDiLink5BinderServiceAlive(body)) return null
        }
        accepted(value, now)
        return value
    }

    private fun accepted(kw: Int, atMs: Long) {
        lastKw = kw
        lastAtMs = atMs
    }

    private fun bind(): Any? {
        val body = BydDeviceHelper.acquireDiLink5CarAdapter(context, null, "getCarBodyManager", "body")
            ?: return null
        val svc = runCatching { serviceField(body.javaClass)?.let { it.isAccessible = true; it.get(body) } }.getOrNull()
        val direct = svc?.let { s ->
            runCatching { s.javaClass.getMethod("getEnginePower").also { it.isAccessible = true } }.getOrNull()
        }
        val wrapper = runCatching { body.javaClass.getMethod("getEnginePower") }.getOrNull()
        if (direct == null && wrapper == null) {
            unsupported = true
            logger.info("getEnginePower unavailable on this firmware; using the gauge power")
            return null
        }
        if (direct == null && !loggedWrapper) {
            loggedWrapper = true
            logger.info("getEnginePower service unreachable; using the SDK wrapper")
        }
        adapter = body
        service = svc.takeIf { direct != null }
        serviceCall = direct
        wrapperCall = wrapper
        return body
    }

    private fun serviceField(type: Class<*>): java.lang.reflect.Field? {
        var c: Class<*>? = type
        while (c != null) {
            runCatching { return c.getDeclaredField("mService") }
            c = c.superclass
        }
        return null
    }
}
