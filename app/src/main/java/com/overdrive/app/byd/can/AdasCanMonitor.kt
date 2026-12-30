package com.overdrive.app.byd.can

import android.content.Context
import android.os.SystemClock
import com.overdrive.app.BuildConfig
import com.overdrive.app.config.UnifiedConfigManager
import com.overdrive.app.logging.DaemonLogger
import com.overdrive.app.util.ScratchRoot
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.BooleanSupplier
import java.util.function.IntSupplier
import java.util.function.LongSupplier

/**
 * Subscribes the ADAS CAN reports on legacy (bydauto) units while the ignition is on, and serves [snapshot].
 * The blind-spot report is on whenever active; other groups follow [demand]. `adas.canReports = false` or
 * `setprop debug.od.adascan 0` keeps it off: no table entry, listener or thread. All table and listener work
 * runs on one worker thread, never on the caller's. While on, a 1 s tick re-adds stalled entries, checks the
 * cruise report against the cruise lamps and logs a diagnostics line every 60 s. A raw capture
 * ([AdasCanCaptureControl]) costs the frame path one volatile read while it is off.
 */
class AdasCanMonitor internal constructor(
    private val reports: Reports,
    tableFor: (() -> Context?) -> CanReceiveTable,
    private val enabled: BooleanSupplier,
    private val accLamp: IntSupplier,
    private val clock: LongSupplier,
    private val worker: Worker,
    private val log: (String) -> Unit,
    captureFor: ((AdasCanCaptureControl.Host) -> AdasCanCaptureControl)? = null,
    lampProof: CruiseLampProof = CruiseLampProof.inMemory(),
) {
    internal fun interface Reports {
        @Throws(Exception::class)
        fun attach(context: Context?, keys: Collection<CanKey>, client: OtaFrameBus.Client): AutoCloseable
    }

    internal interface Worker {
        fun post(task: Runnable)
        fun startTicks(periodMs: Long, task: Runnable)
        fun stopTicks()
    }

    private val lock = Any()
    private val io = Any()
    @Volatile private var context: Context? = null
    private var opened = false
    private var accOn = false
    private var switchOn = true
    private val demands = HashMap<String, Set<AdasCanGroup>>()
    // When the demands made with demandFor end, by owner.
    private val demandEndsAtMs = HashMap<String, Long>()

    private val table = tableFor { context }
    internal val state = AdasCanState(lampProof, log)
    @Volatile private var live = false
    @Volatile private var cleanupPending = false
    @Volatile private var reportsFailed = false
    private var attachment: AutoCloseable? = null
    // An attachment whose SDK listener could not be removed; only that removal is retried.
    private var retained: AutoCloseable? = null
    private var ticking = false
    private var subscribed: Set<AdasCanGroup> = emptySet()
    private var attachRetryAtMs = 0L
    private var attachFailureLogged = false
    private var diagnosticsAtMs = 0L
    // Blind-spot event check for an on-change 0x418, guarded by lock: the last SDK state, when it turned 2,
    // and the last read before that which was not 2.
    private var bsdStateWas = Int.MIN_VALUE
    private var bsdOccupiedAtMs = -1L
    private var bsdNotOccupiedAtMs = -1L
    private var bsdEpisodeFromMs = -1L
    private var bsdEventReAddAtMs = Long.MIN_VALUE
    // The sign hold check (checkSignHold), worker thread only: whether a stall was on at the last tick; the open check's
    // first and latest add, and whether no answer to it drops the held sign; the latest add of any kind, and the one
    // still to be counted; adds, and adds a sign frame answered within 1.5 s, for the diagnostics line.
    private var stallWas = false
    private var signCheckFromMs = -1L
    private var signCheckAddMs = -1L
    private var signCheckDrops = false
    private var signAddAtMs = Long.MIN_VALUE
    private var signAddUncountedMs = -1L
    private var signAdds = 0
    private var signAnswers = 0
    // Listener errors since the monitor was made; the first of each period with the reports on is logged.
    private val listenerErrors = AtomicInteger()
    private var listenerErrorLogged = false
    // Set when the SDK's queued events were dropped (onSdkEventsDropped); the next sign check treats it as a stall edge.
    private val eventsDropped = java.util.concurrent.atomic.AtomicBoolean()

    // The running capture, read once per frame.
    @Volatile private var recorder: CaptureSession? = null

    private val client = object : OtaFrameBus.Client {
        override fun onFrame(frame: ByteArray) {
            val now = clock.asLong
            val id = CanKey.idOf(frame)
            val sel = frame[4].toInt() and 0xff
            // Another client's entries reach the shared listener too; they only count for the rate.
            val owned = table.onFrame(CanKey(id, sel), now)
            if (owned) state.accept(frame, now)
            recorder?.offer(frame, id, sel, owned)
        }

        override fun onError() {
            listenerErrors.incrementAndGet()
            reportsFailed = true
            // Frames may be lost until the listener is back, and a sign report does not repeat its change.
            state.clearSigns()
            post()
        }
    }

    private val captureHost = object : AdasCanCaptureControl.Host {
        override fun record(session: CaptureSession?) {
            recorder = session
        }

        override fun demand(groups: Set<AdasCanGroup>?) =
            if (groups == null) release(CAPTURE_OWNER) else demand(CAPTURE_OWNER, groups)

        override fun route(keys: Collection<CanKey>): AutoCloseable = reports.attach(context, keys, client)

        override fun heard(key: CanKey) = table.heard(key)

        override fun reconcile() {
            this@AdasCanMonitor.reconcile()
        }
    }

    /** The raw capture's switch and status, or null when this monitor was built without one. */
    internal val captureControl: AdasCanCaptureControl? = captureFor?.invoke(captureHost)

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

    /**
     * The SDK's queued events were dropped, [lateMs] behind (BydDispatchWatch): a sign change frame may have gone with
     * them, and the frames resume an unknown number of counter steps on. The lag estimate starts over, and the next
     * tick asks for the signs again and drops a held one that no frame confirms within 1.5 s. Any thread.
     */
    fun onSdkEventsDropped(lateMs: Long) {
        if (!live) return
        state.restartLag()
        eventsDropped.set(true)
    }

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

    /** [demand] that ends by itself [forMs] after the latest call, for a reader that polls and may just stop. */
    fun demandFor(owner: String, groups: Set<AdasCanGroup>, forMs: Long) {
        synchronized(lock) { demandEndsAtMs[owner] = clock.asLong + forMs }
        demand(owner, groups)
    }

    fun release(owner: String) {
        val wake = synchronized(lock) { wakeLocked(demands.remove(owner) != null) }
        if (wake) post()
    }

    /**
     * The fresh fields, or [AdasCanSnapshot.EMPTY] while the reports are off. A sign report that arrives only on change
     * keeps its last frame as its reading until the next one (AdasCanState.snapshot).
     */
    fun snapshot(): AdasCanSnapshot = if (live) snapshotAt(clock.asLong) else AdasCanSnapshot.EMPTY

    private fun snapshotAt(now: Long) = state.snapshot(now, holdsSign(TSR_KEY), holdsSign(LIMIT_KEY))

    // Only an entry this monitor owns, so its frames are decoded. One not classified yet holds too: a report that stays
    // silent for 3 s after its first frame is on-change from the next tick, and a periodic one is fresh until then. A
    // periodic report the table takes for on-change (CanReceiveTable.Delivery) is held as one; none is on these cars.
    private fun holdsSign(key: CanKey) = table.isOwned(key) && table.delivery(key) != CanReceiveTable.Delivery.PERIODIC

    /**
     * Whether this car's cruise lamps have proven themselves (CruiseLampProof), in this daemon life or an earlier one on
     * the same firmware. Until they have, a 0 from them says nothing about cruise.
     */
    fun cruiseLampsProven(): Boolean = state.cruiseLampsProven()

    /** Fresh and trusted blind-spot levels, or null. */
    fun blindSpotLevels(): BlindSpotLevels? = if (live) state.blindSpotLevels(clock.asLong) else null

    /** Trusted blind-spot levels, held up to 10 s when 0x418 arrives only on change, or null. */
    fun blindSpotReading(): BlindSpotReading? {
        if (!live) return null
        return state.blindSpotReading(clock.asLong, table.delivery(BSD_KEY) == CanReceiveTable.Delivery.ON_CHANGE)
    }

    /** This monitor's clock (SystemClock.elapsedRealtime), to stamp a blind-spot state read when it starts. */
    fun clockMs(): Long = clock.asLong

    /**
     * How [key]'s frames arrive this ignition, decided 3 s after its first owned frame: [CanReceiveTable.Delivery.UNKNOWN]
     * until then or for an entry this monitor does not own. Readers size their freshness windows by it.
     */
    fun delivery(key: CanKey): CanReceiveTable.Delivery = table.delivery(key)

    /**
     * Every SDK blind-spot state read (0 off, 1 idle, 2 occupied, else unknown), stamped with [startedAtMs] when it
     * started. A 0 or 1 ends the episode a held warning belongs to, and an occupied state should bring a 0x418
     * frame. An unknown read says nothing about either.
     */
    @JvmOverloads
    fun observeBlindSpotState(aggregate: Int, startedAtMs: Long = clock.asLong) {
        if (!live) return
        state.noteBlindSpotState(aggregate, startedAtMs)
        if (aggregate !in 0..2) return
        synchronized(lock) {
            if (aggregate != 2) {
                bsdOccupiedAtMs = -1L
                bsdNotOccupiedAtMs = startedAtMs
            } else if (bsdStateWas != 2) {
                bsdOccupiedAtMs = startedAtMs
                bsdEpisodeFromMs = bsdNotOccupiedAtMs
            }
            bsdStateWas = aggregate
        }
    }

    /** Feeds the blind-spot plausibility check with an SDK blind-spot state read while CAN filled a side. */
    fun noteBlindSpotAggregate(canWarns: Boolean, aggregate: Int) {
        if (live) state.noteBlindSpotAggregate(canWarns, aggregate, clock.asLong)
    }

    private fun wantedLocked() = opened && accOn && switchOn

    // Every change wakes the worker (reconcile is idempotent); with the switch off and nothing on or
    // pending, the task would do nothing, so no thread starts. The repeated poll keeps an active one fresh.
    private fun wakeLocked(changed: Boolean) = (changed && switchOn) || wantedLocked() || live || cleanupPending

    private fun post() = worker.post { guarded(::reconcile) }

    // A periodic task that throws is cancelled for good, so no worker task may let a failure escape.
    private fun guarded(task: () -> Unit) {
        try {
            task()
        } catch (unexpected: RuntimeException) {
            log("Worker task failed: ${unexpected.javaClass.simpleName}")
        }
    }

    internal fun reconcile(): Unit = synchronized(io) {
        val now = clock.asLong
        val (wanted, groups, boundContext) = synchronized(lock) {
            val ended = demandEndsAtMs.filterValues { it <= now }.keys
            demands -= ended
            demandEndsAtMs -= ended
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
        val keys = groups.flatMapTo(LinkedHashSet()) { it.keys }
        captureControl?.let { keys += it.ownedExtras }
        // Sign readings from before the sign reports were last subscribed missed every change since. Cleared before
        // the add, so no frame of the new subscription is lost.
        if (AdasCanGroup.SIGN in groups && AdasCanGroup.SIGN !in subscribed) state.clearSigns()
        table.own(keys, now)
        if (groups != subscribed) {
            subscribed = groups
            log("Reports on for ${groups.sorted().joinToString(",")}")
        }
        // The ignition or the switch may have changed while this ran.
        val stillWanted = synchronized(lock) { wantedLocked().also { if (it) live = true } }
        if (!stillWanted) return@synchronized deactivate()
        cleanupPending = false
        if (!ticking) {
            ticking = true
            diagnosticsAtMs = now
            worker.startTicks(TICK_MS) { guarded(::tick) }
        }
    }

    internal fun tick(): Unit = synchronized(io) {
        if (!live) return@synchronized
        val now = clock.asLong
        if (reportsFailed && now >= attachRetryAtMs) attach(context, now)
        // Silence without a listener says nothing about the table.
        if (attachment != null && !reportsFailed) {
            table.watchdog(now)
            checkBlindSpotEvent(now)
            checkSignHold(now)
        }
        crossCheckCruise(now)
        if (now - diagnosticsAtMs >= DIAGNOSTICS_MS) {
            diagnosticsAtMs = now
            // A fresh time: frames that arrived while this tick ran would otherwise read as from the future.
            logDiagnostics(clock.asLong)
        }
        captureControl?.tick(now)
        if (synchronized(lock) { demandEndsAtMs.values.any { it <= now } }) reconcile()
    }

    // An on-change 0x418 has no timer watchdog. An occupied state that brings no frame
    // within 1.5 s re-adds the entry, at most once a minute.
    private fun checkBlindSpotEvent(now: Long) {
        val (since, episodeFrom) = synchronized(lock) { bsdOccupiedAtMs to bsdEpisodeFromMs }
        if (since < 0 || now - since <= EVENT_WAIT_MS) return
        synchronized(lock) { if (bsdOccupiedAtMs == since) bsdOccupiedAtMs = -1L }
        if (table.delivery(BSD_KEY) != CanReceiveTable.Delivery.ON_CHANGE) return
        // The change frame often lands before the poll sees the state turn 2, so any frame since
        // the last read that was not 2 answers it.
        val lastFrame = table.lastFrameMs(BSD_KEY)
        if (lastFrame >= 0 && lastFrame >= episodeFrom) return
        if (bsdEventReAddAtMs != Long.MIN_VALUE && now - bsdEventReAddAtMs < EVENT_READD_MS) return
        bsdEventReAddAtMs = now
        val sent = table.reAdd(BSD_KEY)
        log("Blind-spot state occupied with no $BSD_KEY frame for 1.5 s; " + if (sent) "re-added" else "re-add refused")
    }

    /**
     * Keeps a held on-change sign (AdasCanState.snapshot) true to its report. Both field logs of 2026-12-02 show every
     * periodic entry silent at once for 3-7 s with no listener error (the Seal at 10:43:26, the DiLink 3 at 18:29:30), and
     * a sign's change frame lost in such a stall is never sent again; the watchdog re-adds only periodic entries. So when
     * a stall starts or ends, or the SDK's queued events were dropped (onSdkEventsDropped), the owned on-change sign
     * entries are asked for again, and a sign frame by the first tick 1.5 s after the latest ask confirms the reading;
     * with none since a stall started or events were dropped, the held sign goes. One stalled entry is enough, which
     * fails safe: the sign goes missing rather than stale. A pause shorter than the watchdog's 2 s goes unseen.
     *
     * A sign report silent for a minute is asked for again too, and that ask only ever renews the hold. An ask removes
     * the entry and adds it again (CanReceiveTable.requery): on the Seal a second add of an entry that was still there
     * was never answered (0 of 59 on 2026-12-05, 0 of 36 on 12-04), while each first add after a removal brought the
     * camera's current sign, so silence after a plain add was no evidence. The diagnostics line counts the asks and
     * those a sign frame answered within 1.5 s.
     */
    private fun checkSignHold(now: Long) {
        val stalled = table.stalled()
        // Dropped SDK events may have held a change frame, as a stall may: an edge that drops, like a stall's start.
        val dropped = eventsDropped.getAndSet(false)
        val edge = stalled != stallWas || dropped
        stallWas = stalled
        // The entries whose readings are held (holdsSign), once they have delivered.
        val keys = SIGN_KEYS.filter { holdsSign(it) && table.lastFrameMs(it) >= 0 }
        if (keys.isEmpty()) {
            signCheckFromMs = -1L
            signAddUncountedMs = -1L
            return
        }
        if (signAddUncountedMs >= 0 && now - signAddUncountedMs > EVENT_WAIT_MS) countSignAdd(keys)
        if (signCheckFromMs >= 0 && now - signCheckAddMs > EVENT_WAIT_MS) {
            // Only readings from before the check's first add go: a frame stored meanwhile answered it.
            if (signCheckDrops && state.clearSignsBefore(signCheckFromMs)) {
                log("No ${keys.joinToString(",")} frame after a report stall and a re-add: the held sign is dropped")
            }
            signCheckFromMs = -1L
        }
        val quiet = (signAddAtMs == Long.MIN_VALUE || now - signAddAtMs >= SIGN_REFRESH_MS) &&
            keys.all { now - table.lastFrameMs(it) >= SIGN_REFRESH_MS }
        if (!edge && !(quiet && signCheckFromMs < 0)) return
        if (signCheckFromMs < 0) {
            signCheckFromMs = now
            signCheckDrops = false
        }
        // A stall that starts, or dropped events, make the open check one that drops; a stall's end or a refresh leaves
        // it as it is.
        if ((edge && stalled) || dropped) signCheckDrops = true
        // An add before the last one was counted cuts that one's window short.
        if (signAddUncountedMs >= 0) countSignAdd(keys)
        signCheckAddMs = now
        signAddAtMs = now
        signAddUncountedMs = now
        signAdds++
        for (key in keys) table.requery(key)
    }

    // Answered: a sign frame came within 1.5 s of the add, and before any later add.
    private fun countSignAdd(keys: List<CanKey>) {
        val from = signAddUncountedMs
        signAddUncountedMs = -1L
        if (keys.any { table.lastFrameMs(it) in from..from + EVENT_WAIT_MS }) signAnswers++
    }

    private fun attach(boundContext: Context?, now: Long): Boolean {
        val afterError = reportsFailed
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
            state.restartLag()
            if (attachFailureLogged) log("Report listener attached")
            // The first error of each period with the reports on; the diagnostics line counts them all.
            if (afterError && !listenerErrorLogged) {
                listenerErrorLogged = true
                log("Report listener error (${listenerErrors.get()} so far): a fresh listener is attached and held signs are dropped")
            }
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
        worker.stopTicks()
        ticking = false
        val wasLive = synchronized(lock) { live.also { live = false } }
        // Entries go first, as the drive-mode monitor removes its entry before its listener.
        var clean = table.releaseAll()
        // Then the capture, whose extra entries went with the rest, closes its routes and its session.
        captureControl?.end(clock.asLong)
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
        bsdEventReAddAtMs = Long.MIN_VALUE
        stallWas = false
        signCheckFromMs = -1L
        signAddAtMs = Long.MIN_VALUE
        signAddUncountedMs = -1L
        listenerErrorLogged = false
        synchronized(lock) {
            bsdStateWas = Int.MIN_VALUE
            bsdOccupiedAtMs = -1L
            bsdNotOccupiedAtMs = -1L
            bsdEpisodeFromMs = -1L
        }
        state.clearReadings()
        table.clearFlows()
        if (wasLive) log("Reports off")
    }

    // The SDK lamps are read only while ACC is demanded and its report says cruise is active, distrusted or not: a
    // demoted report can still show the lamps no longer work (AdasCanState.noteAccLamp).
    private fun crossCheckCruise(now: Long) {
        val acc = if (AdasCanGroup.ACC in subscribed) state.reportedAccState(now) else null
        if (acc == null || !acc.active) {
            state.noteAccLamp(false, 0, now)
            return
        }
        val lamp = try {
            accLamp.asInt
        } catch (unavailable: RuntimeException) {
            Int.MIN_VALUE
        }
        state.noteAccLamp(true, lamp, now)
    }

    private fun logDiagnostics(now: Long) {
        val rates = table.drainRates(now).entries.joinToString(" ") { (key, hz) -> String.format(Locale.ROOT, "%s=%.1f", key, hz) }
        val snapshot = snapshotAt(now)
        val fresh = listOfNotNull(
            "bsd".takeIf { snapshot.bsd != null }, "sign".takeIf { snapshot.sign != null }, "acc".takeIf { snapshot.acc != null },
            "ldw".takeIf { snapshot.ldw != null }, "lanes".takeIf { snapshot.laneLeft != null || snapshot.laneRight != null },
            "targets=${snapshot.targets.size}".takeIf { snapshot.targets.isNotEmpty() },
        )
        val unknown = state.drainUnknownClasses()
        val errors = listenerErrors.get()
        val lagMs = state.lagMs()
        log("Diagnostics: Hz [$rates]; groups ${subscribed.sorted().joinToString(",")}; owned ${table.ownedKeys().size}; " +
            "fresh ${fresh.joinToString(",").ifEmpty { "none" }}; stalls ${table.stalls}; re-adds ${table.reAdds}; " +
            "demoted ${state.demotions().keys.joinToString(",").ifEmpty { "none" }}; " +
            "lag $lagMs ms" + (if (state.lagging()) " (readings withheld)" else "") +
            (if (unknown != 0) "; unknown classes 0x${Integer.toHexString(unknown)}" else "") +
            (if (signAdds > 0) "; sign adds $signAdds, $signAnswers answered within 1.5 s" else "") +
            (if (errors > 0) "; listener errors $errors" else ""))
    }

    companion object {
        const val TAG = "AdasCan"
        private const val TICK_MS = 1_000L
        private const val DIAGNOSTICS_MS = 60_000L
        private const val ATTACH_RETRY_MS = 10_000L
        private const val EVENT_WAIT_MS = 1_500L
        private const val EVENT_READD_MS = 60_000L
        private val BSD_KEY = CanKey(0x418, 0)
        private val TSR_KEY = CanKey(0x2B4, 0)
        private val LIMIT_KEY = CanKey(0x237, 0)
        private val SIGN_KEYS = listOf(LIMIT_KEY, TSR_KEY)
        private const val SIGN_REFRESH_MS = 60_000L
        private val ALL_KEYS: List<CanKey> = AdasCanGroup.values().flatMap { it.keys }
        /** The demand owner of a raw capture. */
        const val CAPTURE_OWNER = "adas.canCapture"

        /**
         * The daemon's monitor. [accLamp] reads the cluster's cruise lamps: 1 while the ACC or the cruise-control lamp is
         * lit, 0 while neither is, anything else unknown. [ego] feeds a raw capture's speed, gear and steering; the
         * capture's flag and folder, and the lamps' proof (CruiseLampProof), live in the scratch root.
         */
        @JvmStatic
        @JvmOverloads
        fun create(accLamp: IntSupplier, ego: CaptureEgo? = null): AdasCanMonitor {
            val logger = DaemonLogger.getInstance(TAG)
            val log: (String) -> Unit = { logger.info(it) }
            return AdasCanMonitor(
                reports = { context, keys, client -> OtaFrameBus.shared.attach(context, keys, client) },
                tableFor = { context -> CanReceiveTable(VehicleDataTableWriter(context), ScratchMarkers(), log) },
                enabled = AdasCanSwitch(::readConfig, ::readProperty, SystemClock::elapsedRealtime),
                accLamp = accLamp,
                clock = SystemClock::elapsedRealtime,
                worker = ThreadWorker(TAG),
                log = log,
                captureFor = { host ->
                    AdasCanCaptureControl(
                        flag = File(ScratchRoot.path(AdasCanCaptureControl.FLAG_NAME)),
                        dir = File(ScratchRoot.path(AdasCanCaptureControl.DIR_NAME)),
                        debugBuild = BuildConfig.DEBUG,
                        ego = ego,
                        nanos = SystemClock::elapsedRealtimeNanos,
                        wallMs = System::currentTimeMillis,
                        pump = ThreadPump(),
                        log = log,
                        host = host,
                    )
                },
                lampProof = CruiseLampProof(File(ScratchRoot.path(CruiseLampProof.FILE_NAME))) { android.os.Build.FINGERPRINT },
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

    private var ticks: ScheduledFuture<*>? = null

    override fun post(task: Runnable) = executor.execute(task)

    @Synchronized
    override fun startTicks(periodMs: Long, task: Runnable) {
        if (ticks == null) ticks = executor.scheduleWithFixedDelay(task, periodMs, periodMs, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    override fun stopTicks() {
        ticks?.cancel(false)
        ticks = null
    }
}
