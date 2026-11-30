package com.overdrive.app.byd.can

import android.content.Context
import android.os.SystemClock
import com.overdrive.app.config.UnifiedConfigManager
import com.overdrive.app.logging.DaemonLogger
import org.json.JSONObject
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.function.BooleanSupplier
import java.util.function.LongSupplier

/**
 * Subscribes the ADAS CAN reports on legacy (bydauto) units while the ignition is on, and serves [snapshot].
 * The blind-spot report is on whenever active; other groups follow [demand]. `adas.canReports = false` or
 * `setprop debug.od.adascan 0` keeps it off: no table entry, listener or thread. All table and listener work
 * runs on one worker thread, never on the caller's.
 */
class AdasCanMonitor internal constructor(
    private val reports: Reports,
    tableFor: (() -> Context?) -> CanReceiveTable,
    private val enabled: BooleanSupplier,
    private val clock: LongSupplier,
    private val worker: Worker,
    private val log: (String) -> Unit,
) {
    internal fun interface Reports {
        @Throws(Exception::class)
        fun attach(context: Context?, keys: Collection<CanKey>, client: OtaFrameBus.Client): AutoCloseable
    }

    internal fun interface Worker {
        fun post(task: Runnable)
    }

    private val lock = Any()
    private val io = Any()
    @Volatile private var context: Context? = null
    private var opened = false
    private var accOn = false
    private var switchOn = true
    private val demands = HashMap<String, Set<AdasCanGroup>>()

    private val table = tableFor { context }
    internal val state = AdasCanState(log)
    @Volatile private var live = false
    @Volatile private var cleanupPending = false
    @Volatile private var reportsFailed = false
    private var attachment: AutoCloseable? = null
    // An attachment whose SDK listener could not be removed; only that removal is retried.
    private var retained: AutoCloseable? = null
    private var subscribed: Set<AdasCanGroup> = emptySet()
    private var attachRetryAtMs = 0L
    private var attachFailureLogged = false

    private val client = object : OtaFrameBus.Client {
        override fun onFrame(frame: ByteArray) {
            val now = clock.asLong
            // Another client's entries reach the shared listener too; they only count for the rate.
            if (table.onFrame(CanKey(CanKey.idOf(frame), frame[4].toInt() and 0xff), now)) state.accept(frame, now)
        }

        override fun onError() {
            reportsFailed = true
            post()
        }
    }

    /** Binds the vehicle context. Entries a previous run left are removed even while the reports stay off. */
    fun open(context: Context?) {
        if (table.needsCleanup()) cleanupPending = true
        val wake = synchronized(lock) {
            this.context = context
            opened = true
            // Not a change by itself: the switch is read with the ignition, which starts the reports.
            wakeLocked(changed = false)
        }
        if (wake) post()
    }

    /** The ignition power reading that the drive-mode report also follows. Re-reads the kill switch. */
    fun setAccOn(on: Boolean) {
        val switch = enabled.asBoolean
        val wake = synchronized(lock) {
            val changed = accOn != on || switchOn != switch
            accOn = on
            switchOn = switch
            wakeLocked(changed)
        }
        if (wake) post()
    }

    /** The ignition cycle ended: demotions and readings are cleared. */
    fun endIgnitionCycle() = state.endIgnitionCycle()

    /** Removes the entries and the listener. The monitor can be opened again. */
    fun close() {
        val wake = synchronized(lock) {
            opened = false
            wakeLocked(changed = true)
        }
        if (wake) post()
    }

    /** Asks for [groups] on behalf of [owner] until [release]; demands survive ignition cycles. */
    fun demand(owner: String, groups: Set<AdasCanGroup>) {
        val wake = synchronized(lock) { wakeLocked(demands.put(owner, groups.toSet()) != groups) }
        if (wake) post()
    }

    fun release(owner: String) {
        val wake = synchronized(lock) { wakeLocked(demands.remove(owner) != null) }
        if (wake) post()
    }

    /** The fresh fields, or [AdasCanSnapshot.EMPTY] while the reports are off. */
    fun snapshot(): AdasCanSnapshot = if (live) state.snapshot(clock.asLong) else AdasCanSnapshot.EMPTY

    /** Fresh and trusted blind-spot levels, or null. */
    fun blindSpotLevels(): BlindSpotLevels? = if (live) state.blindSpotLevels(clock.asLong) else null

    /** Feeds the blind-spot plausibility check with an SDK blind-spot state read while CAN filled a side. */
    fun noteBlindSpotAggregate(canWarns: Boolean, aggregate: Int) {
        if (live) state.noteBlindSpotAggregate(canWarns, aggregate, clock.asLong)
    }

    private fun wantedLocked() = opened && accOn && switchOn

    // Every change wakes the worker (reconcile is idempotent); with the switch off and nothing on or
    // pending, the task would do nothing, so no thread starts. The repeated poll keeps an active one fresh.
    private fun wakeLocked(changed: Boolean) = (changed && switchOn) || wantedLocked() || live || cleanupPending

    private fun post() = worker.post { guarded(::reconcile) }

    // A worker task must not let an unexpected failure escape into the executor.
    private fun guarded(task: () -> Unit) {
        try {
            task()
        } catch (unexpected: RuntimeException) {
            log("Worker task failed: ${unexpected.javaClass.simpleName}")
        }
    }

    internal fun reconcile() = synchronized(io) {
        val now = clock.asLong
        val (wanted, groups, boundContext) = synchronized(lock) {
            Triple(wantedLocked(), demands.values.flatten().toSet() + AdasCanGroup.BSD, context)
        }
        if (!wanted) return@synchronized deactivate()
        // The listener comes first so the first frames after each add are not lost. Every start attaches
        // afresh: the bus may have dropped an earlier client whose listener it could not remove.
        if (!live || attachment == null || reportsFailed) {
            if (now < attachRetryAtMs || !attach(boundContext, now)) {
                // Nothing is added without a listener, but a previous run's entries can still go.
                table.reclaim()
                return@synchronized
            }
        }
        table.own(groups.flatMapTo(LinkedHashSet()) { it.keys }, now)
        if (groups != subscribed) {
            subscribed = groups
            log("Reports on for ${groups.sorted().joinToString(",")}")
        }
        // The ignition or the switch may have changed while this ran.
        val stillWanted = synchronized(lock) { wantedLocked().also { if (it) live = true } }
        if (!stillWanted) return@synchronized deactivate()
        cleanupPending = false
    }

    private fun attach(boundContext: Context?, now: Long): Boolean {
        attachment?.let {
            try {
                it.close()
            } catch (retainedListener: Exception) {
                // The bus reuses or replaces a listener it could not remove.
            }
        }
        attachment = null
        // A new attachment reuses the bus's listener, so an older failed removal no longer matters.
        retained = null
        return try {
            attachment = reports.attach(boundContext, ALL_KEYS, client)
            reportsFailed = false
            table.restartWatch(now)
            if (attachFailureLogged) log("Report listener attached")
            attachFailureLogged = false
            true
        } catch (unavailable: Exception) {
            attachFailed(unavailable, now)
        } catch (unavailable: LinkageError) {
            attachFailed(unavailable, now)
        }
    }

    private fun attachFailed(error: Throwable, now: Long): Boolean {
        attachRetryAtMs = now + ATTACH_RETRY_MS
        if (!attachFailureLogged) log("Report listener unavailable (${error.javaClass.simpleName}); retrying every 10 s")
        attachFailureLogged = true
        return false
    }

    private fun deactivate() {
        val wasLive = synchronized(lock) { live.also { live = false } }
        // Entries go first, as the drive-mode monitor removes its entry before its listener.
        var clean = table.releaseAll()
        // The bus forgets the client even when close() throws; only the SDK listener removal is retried.
        val current = attachment ?: retained
        attachment = null
        retained = null
        if (current != null) {
            try {
                current.close()
            } catch (retainedListener: Exception) {
                retained = current
                clean = false
            }
        }
        cleanupPending = !clean
        subscribed = emptySet()
        reportsFailed = false
        attachRetryAtMs = 0L
        state.clearReadings()
        table.clearFlows()
        if (wasLive) log("Reports off")
    }

    companion object {
        const val TAG = "AdasCan"
        private const val ATTACH_RETRY_MS = 10_000L
        private val ALL_KEYS: List<CanKey> = AdasCanGroup.values().flatMap { it.keys }

        /** The daemon's monitor. */
        @JvmStatic
        fun create(): AdasCanMonitor {
            val logger = DaemonLogger.getInstance(TAG)
            val log: (String) -> Unit = { logger.info(it) }
            return AdasCanMonitor(
                reports = { context, keys, client -> OtaFrameBus.shared.attach(context, keys, client) },
                tableFor = { context -> CanReceiveTable(VehicleDataTableWriter(context), ScratchMarkers(), log) },
                enabled = AdasCanSwitch(::readConfig, ::readProperty, SystemClock::elapsedRealtime),
                clock = SystemClock::elapsedRealtime,
                worker = ThreadWorker(TAG),
                log = log,
            )
        }

        private fun readConfig(): JSONObject = UnifiedConfigManager.loadConfig()

        private fun readProperty(): String? = Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java, String::class.java)
            .invoke(null, AdasCanSwitch.PROPERTY, "") as? String
    }
}

/** The kill switch: `adas.canReports` (default true) and `debug.od.adascan` (`0` is off), re-read every 5 s. */
internal class AdasCanSwitch(
    private val config: () -> JSONObject?,
    private val property: () -> String?,
    private val clock: LongSupplier,
) : BooleanSupplier {
    private var configOn = true
    private var value = true
    private var readAtMs = 0L
    private var read = false

    @Synchronized
    override fun getAsBoolean(): Boolean {
        val now = clock.asLong
        if (read && now - readAtMs in 0 until CACHE_MS) return value
        read = true
        readAtMs = now
        // An unreadable config keeps the last answer; an unreadable property is unset.
        configOn = try {
            config()?.optJSONObject(SECTION)?.optBoolean(KEY, true) != false
        } catch (unreadable: Exception) {
            configOn
        }
        val propertyOn = try {
            property()?.trim() != "0"
        } catch (unreadable: Exception) {
            true
        } catch (unreadable: LinkageError) {
            true
        }
        value = configOn && propertyOn
        return value
    }

    companion object {
        const val SECTION = "adas"
        const val KEY = "canReports"
        const val PROPERTY = "debug.od.adascan"
        private const val CACHE_MS = 5_000L
    }
}

/** One daemon thread that exits after 10 idle seconds and is recreated on demand. */
internal class ThreadWorker(name: String) : AdasCanMonitor.Worker {
    private val executor = ScheduledThreadPoolExecutor(1) { task -> Thread(task, name).apply { isDaemon = true } }.apply {
        setKeepAliveTime(10, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
        removeOnCancelPolicy = true
    }

    override fun post(task: Runnable) = executor.execute(task)
}
