package com.overdrive.app.telenav

import android.os.SystemClock
import android.util.Log
import com.overdrive.app.briefing.daemon.TripBriefingSettings
import com.overdrive.app.byd.BydDataCollector
import com.overdrive.app.byd.BydVehicleData
import com.overdrive.app.config.ServiceModeFeatureGate
import com.overdrive.app.config.ServiceVisit
import com.overdrive.app.config.UnifiedConfigManager
import com.overdrive.app.daemon.CameraDaemon
import com.overdrive.app.monitor.GearMonitor
import com.overdrive.app.monitor.GpsMonitor
import com.overdrive.app.navmap.NavMapConfig
import com.overdrive.app.navmap.nav.NavApps
import com.overdrive.app.navmap.nav.NavRouting
import com.overdrive.app.server.TelenavDebugApiHandler
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileReader
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Deferred "navigate here", and destinations sent by Muse. A phone / on-car "Navigate here"
 * that arrives while the car is off (ACC off) would otherwise be a silent no-op — guidance
 * only engages while Telenav is foregrounded, and the screen is off. So instead we store the
 * latest such target and, on the next ACC-on, offer it as a floating prompt.
 *
 * A Muse destination ([offerMuse]) joins the same one-slot queue (the latest wins): its card
 * shows at once when the car is on and in Park, at the next Park when it is moving, and at the
 * next start when it is off; it waits 12 h. The card leaves when the car drives off with it
 * undecided, and comes back at the next Park. Nothing navigates without the driver's Accept.
 *
 * Also stops, while parked, any Telenav process that OverDrive started (launch or bind,
 * from either process); a Telenav the driver or the car started is left running.
 *
 * Runs entirely in the daemon process (byd_cam_daemon) and receives the already
 * deduplicated ACC edge from [com.overdrive.app.daemon.CameraDaemon]. Gear comes
 * from the daemon's [GearMonitor]; the overlay itself lives in the APP process
 * (Telenav bind + SYSTEM_ALERT_WINDOW), reached over 127.0.0.1:19882.
 */
object DeferredNavManager {

    private const val TAG = "DeferredNav"
    private const val TELENAV_PACKAGE = "com.telenav.app.arp"
    private const val SECTION = "deferred_nav"
    private const val SHOW_DELAY_MS = 5_000L        // let the launcher/Telenav settle after power-on
    private const val REVERSE_WAIT_MAX_MS = 30_000L // hold the prompt while reversing (rear cam)
    private const val REVERSE_POLL_MS = 1_000L
    private const val USE_WINDOW_MS = 30_000L       // outlasts one Telenav bind (20 s timeout)
    private const val OWNED_KEY = "telenavOwned"
    private const val PARK_POLL_MS = 2_000L         // a Muse destination waiting for Park
    private const val CARD_SHOWN_MS = 21_000L       // the card's 20 s on screen, and a margin
    private const val DRIVE_OFF_POLL_MS = 1_000L
    private const val GEAR_HOLD_MS = 3_000L         // a stale reading keeps the last gear this long
    private const val ARRIVED_KM = 0.3              // a put-back destination the car reached is dropped
    private const val CANCELLED_KEPT = 8

    // Offer results.
    private const val SHOWN = 0
    private const val BUSY = 1
    private const val GONE = 2
    private const val FAILED = 3

    private val promptInFlight = AtomicBoolean(false)
    private val parkWatch = AtomicBoolean(false)
    private val accCycle = AtomicLong(0L)
    private val queueLock = Any()
    private val offerLock = Any()
    @Volatile private var shownMuse: DeferredNavEntry? = null
    @Volatile private var shownMuseAt = 0L
    // Muse destinations cancelled lately: a card already on its way for one is taken down again.
    private val cancelled = RecentIds(CANCELLED_KEPT)
    // Muse destinations whose card was shown but that stayed queued (the clear failed): not shown again.
    private val shownIds = RecentIds(CANCELLED_KEPT)
    // The Muse card the drive-off watch took down undecided: a cancel then still reports it cancelled.
    // Its take-down and a cancel's run under one lock, so a cancel never misses one in progress.
    @Volatile private var takenDownId = ""
    private val dismissLock = Any()
    @Volatile private var lastGear = BydVehicleData.UNAVAILABLE
    @Volatile private var lastGearAt = 0L

    // Telenav is also the car's own navigation on some markets: only processes that appeared
    // while an OverDrive Telenav call was in progress are OverDrive's (pid -> start time).
    private val lock = Any()
    private val stopLock = Any()
    private val persistLock = Any()
    private var owned: MutableMap<Int, Long>? = null
    private var useBaseline: Map<Int, Proc>? = null // Telenav processes alive when the window opened
    private var useForeign = false                  // the driver's or the car's Telenav was already open
    private var useDeadline = 0L
    @Volatile private var parked: Boolean? = null

    private val bootId: String by lazy {
        try {
            BufferedReader(FileReader("/proc/sys/kernel/random/boot_id")).use { it.readLine() }?.trim() ?: ""
        } catch (t: Throwable) {
            ""
        }
    }

    /** OverDrive is about to launch or bind Telenav. Must be called before that call. */
    @JvmStatic
    fun noteTelenavUse() {
        synchronized(lock) {
            useDeadline = SystemClock.elapsedRealtime() + USE_WINDOW_MS
            if (useBaseline != null) return
            val baseline = telenavProcesses() ?: run {
                Log.w(TAG, "cannot list processes - Telenav use not tracked")
                return
            }
            val o = ownedLocked()
            useForeign = baseline.any { (pid, p) -> p.main && o[pid] != p.start }
            useBaseline = baseline
        }
        Thread({ runUseWindow() }, "telenav-use").apply { isDaemon = true }.start()
    }

    /** ACC-on offers a deferred target; ACC-off stops a Telenav that OverDrive started. */
    @JvmStatic
    fun onAccStateChanged(accIsOff: Boolean) {
        parked = accIsOff
        accCycle.incrementAndGet()
        if (!accIsOff) {
            onAccOn()
        } else {
            Thread({ stopOwnedTelenav("ACC-off") }, "telenav-acc-off").apply { isDaemon = true }.start()
        }
    }

    /** Store the latest target received while the car is off. Called by the endpoint. */
    @JvmStatic
    fun storePending(name: String?, lat: Double, lng: Double): Boolean {
        return try {
            TelenavActions.validateCoordinates(lat, lng)
            val stored = store(DeferredNavEntry.phone(newId(), name ?: "", lat, lng, System.currentTimeMillis()))
            if (stored) Log.i(TAG, "queued pending navigate")
            else Log.w(TAG, "failed to persist pending navigate")
            stored
        } catch (t: Throwable) {
            Log.w(TAG, "storePending failed: ${t.message}")
            false
        }
    }

    /** True while a target is queued and unexpired, i.e. the next ACC-on prompt will offer it. Read-only. */
    @JvmStatic
    fun hasPendingTarget(): Boolean = try {
        val e = current()
        e != null && !e.expired(System.currentTimeMillis(), UnifiedConfigManager.getDeferredNavExpiryHours())
    } catch (t: Throwable) {
        false
    }

    /**
     * Queues a Muse destination (replacing any waiting target) and shows its card now when the car
     * is on and in Park; otherwise it waits for the next Park, or the next start. Never navigates.
     * [label] and [place] are untrusted plain text, cleaned and capped here. Null when it could not
     * be stored. Blocks up to about 10 s (the card request); request thread.
     */
    @JvmStatic
    fun offerMuse(label: String?, place: String?, lat: Double, lng: Double): DeferredNavEntry.Offer? {
        TelenavActions.validateCoordinates(lat, lng)
        return synchronized(offerLock) {
            val entry = DeferredNavEntry.muse(newId(), label, place, lat, lng, System.currentTimeMillis())
            if (!store(entry)) return null
            Log.i(TAG, "queued a Muse destination") // never the place
            val apps = plan()
            val decision = DeferredNavEntry.decide(
                carOff(), ServiceVisit.isHidden() || ServiceModeFeatureGate.isPaused("navigation"), parkState())
            val shown = decision == DeferredNavEntry.SHOW_NOW && offerLatest(entry.id, apps) == SHOWN
            if (!shown && decision != DeferredNavEntry.QUEUE_FOR_START) watchForPark()
            DeferredNavEntry.Offer(shown, NavApps.labelOf(apps[0]))
        }
    }

    /**
     * Drops the queued Muse destination and takes a Muse card off the screen. The dropped one,
     * or null when there was none. Throws when the queue could not be written.
     */
    @JvmStatic
    fun cancelMuse(): DeferredNavEntry? {
        var dropped: DeferredNavEntry? = null
        var onScreen: DeferredNavEntry? = null
        // Every mark is made under the queue lock before the queue is read: a drive-off put-back
        // (requeue, same lock) either lands first and is dropped here, or sees the mark and stays out.
        // A card that comes up meanwhile is for a cancelled id (afterShown).
        synchronized(queueLock) {
            val shown = shownMuse
            if (shown != null && SystemClock.elapsedRealtime() - shownMuseAt < CARD_SHOWN_MS) {
                cancelled.add(shown.id)
                onScreen = shown
            }
            val e = current()
            if (e != null && e.isMuse) {
                cancelled.add(e.id)
                dropped = e
                check(UnifiedConfigManager.updateValues(SECTION, DeferredNavEntry.clearedValues())) {
                    "deferred navigation not written"
                }
            }
        }
        val card = onScreen
        if (card != null) {
            // Just taken down by the drive-off watch (no second dismiss then), or still up and undecided:
            // it was cancelled now. A card id is never reused, so the order doesn't change the answer.
            val wasUp = synchronized(dismissLock) { takenDownId == card.id || sendDismiss(card.id) }
            if (wasUp && dropped == null) dropped = card
            if (shownMuse?.id == card.id) shownMuse = null
        }
        if (dropped != null) Log.i(TAG, "Muse destination cancelled")
        return dropped
    }

    private fun wasCancelled(id: String): Boolean = cancelled.has(id)

    // Cancelled, or shown already: such an entry is only cleared, never shown (again).
    private fun spent(id: String): Boolean = cancelled.has(id) || shownIds.has(id)

    /** A few recent ids, the oldest dropped first. */
    private class RecentIds(private val max: Int) {
        private val ids = java.util.ArrayDeque<String>()

        fun add(id: String) {
            if (id.isEmpty()) return
            synchronized(ids) {
                if (!ids.contains(id)) ids.addLast(id)
                while (ids.size > max) ids.pollFirst()
            }
        }

        fun has(id: String): Boolean = id.isNotEmpty() && synchronized(ids) { ids.contains(id) }
    }

    private fun onAccOn() {
        // A Service Mode navigation pause offers nothing: the target stays pending for a later ACC-on.
        if (ServiceVisit.isHidden() || ServiceModeFeatureGate.isPaused("navigation")) return
        if (!promptInFlight.compareAndSet(false, true)) return
        // Off the ACC transition thread; this waits and does IPC.
        Thread({
            var waitForPark = false
            try {
                val first = current() ?: return@Thread
                val now = System.currentTimeMillis()
                if (first.expired(now, UnifiedConfigManager.getDeferredNavExpiryHours())) {
                    Log.i(TAG, "pending expired (age ${(now - first.receivedAt) / 60_000}m) — clearing")
                    clearIfCurrent(first.id)
                    return@Thread
                }

                Thread.sleep(SHOW_DELAY_MS)

                // Don't pop over the reversing camera — wait until out of R (brief cap).
                var waited = 0L
                while (GearMonitor.getInstance().currentGear == GearMonitor.GEAR_R &&
                    waited < REVERSE_WAIT_MAX_MS
                ) {
                    Thread.sleep(REVERSE_POLL_MS)
                    waited += REVERSE_POLL_MS
                }
                if (GearMonitor.getInstance().currentGear == GearMonitor.GEAR_R) {
                    Log.i(TAG, "still in reverse after ${REVERSE_WAIT_MAX_MS / 1000}s — keeping pending")
                    waitForPark = current()?.isMuse == true
                    return@Thread
                }

                // A navigation pause can start during the waits above; the target stays pending then too.
                if (ServiceVisit.isHidden() || ServiceModeFeatureGate.isPaused("navigation")) {
                    Log.i(TAG, "ACC-on: navigation is paused by Service Mode; keeping pending")
                    return@Thread
                }
                // The latest target: one sent during the waits replaced the first.
                val d = current() ?: return@Thread
                if (!d.hasValidPoint() || d.expired(System.currentTimeMillis(),
                        UnifiedConfigManager.getDeferredNavExpiryHours())) {
                    clearIfCurrent(d.id)
                    return@Thread
                }
                // The car can be switched off again during the waits: the target stays for the next start.
                if (parked == true) {
                    Log.i(TAG, "ACC-on: the car is off again; keeping pending")
                    return@Thread
                }
                if (d.isMuse) {
                    if (spent(d.id)) {
                        clearIfCurrent(d.id)
                        return@Thread
                    }
                    // No card while the car moves: a Muse destination waits for Park.
                    if (parkState() != DeferredNavEntry.PARKED) {
                        Log.i(TAG, "ACC-on: not in Park; the destination waits for Park")
                        waitForPark = true
                        return@Thread
                    }
                    if (arrived(d)) {
                        clearIfCurrent(d.id)
                        return@Thread
                    }
                }
                val shown = sendShowPrompt(d)
                if (shown) {
                    if (d.isMuse) afterShown(d) else clearIfCurrent(d.id)
                    Log.i(TAG, "ACC-on: prompt shown; pending cleared")
                } else {
                    Log.w(TAG, "ACC-on: prompt unavailable; keeping pending")
                    // A Muse destination is tried again in Park this drive (a phone one at the next start).
                    waitForPark = d.isMuse
                }
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (t: Throwable) {
                Log.w(TAG, "onAccOn failed: ${t.message}")
            } finally {
                promptInFlight.set(false)
                if (waitForPark) watchForPark()
            }
        }, "deferrednav-accon").apply { isDaemon = true }.start()
    }

    // ---- The queue (the deferred_nav section; daemon writes only) ----

    private fun current(): DeferredNavEntry? = DeferredNavEntry.fromSection(UnifiedConfigManager.getDeferredNav())

    private fun store(e: DeferredNavEntry): Boolean = synchronized(queueLock) {
        UnifiedConfigManager.updateValues(SECTION, e.toValues())
    }

    /** Clears the queue if [id] is still the target in it (a newer one stays). */
    private fun clearIfCurrent(id: String): Boolean = synchronized(queueLock) {
        val cur = current()
        if (cur == null || cur.id != id) true
        else UnifiedConfigManager.updateValues(SECTION, DeferredNavEntry.clearedValues())
    }

    private fun newId(): String = UUID.randomUUID().toString().replace("-", "").substring(0, 16)

    // ---- Muse: show at Park, take down at drive-off ----

    /** Shows the queued Muse destination ([expectId] null: whichever is queued). Request or watcher thread. */
    private fun offerLatest(expectId: String?, apps: List<String>?): Int {
        if (!promptInFlight.compareAndSet(false, true)) return BUSY
        try {
            val e = current() ?: return GONE
            if (!e.isMuse || (expectId != null && e.id != expectId)) return GONE
            if (spent(e.id) || e.expired(System.currentTimeMillis(), 1)) {
                clearIfCurrent(e.id)
                return GONE
            }
            if (!sendShowPrompt(e, apps)) return FAILED
            return if (afterShown(e)) SHOWN else GONE
        } finally {
            promptInFlight.set(false)
        }
    }

    /**
     * A Muse card is on screen. It is noted before the cancel check, so a cancel either sees it or is
     * seen here; a cancelled one is taken down at once. Otherwise it leaves the queue. True when it stays.
     */
    private fun afterShown(e: DeferredNavEntry): Boolean {
        shownMuse = e
        shownMuseAt = SystemClock.elapsedRealtime()
        if (wasCancelled(e.id)) {
            sendDismiss(e.id)
            if (shownMuse?.id == e.id) shownMuse = null
            Log.i(TAG, "Muse destination cancelled as its card came up; taken down")
            return false
        }
        // Shown once: should it stay queued (the clear failed), it is only cleared from now on, never shown again.
        if (!clearIfCurrent(e.id)) shownIds.add(e.id)
        Log.i(TAG, "Muse destination card shown")
        watchDriveOff(e)
        return true
    }

    /** One watcher at a time: the queued Muse destination shows once the car holds Park. */
    private fun watchForPark() {
        if (!parkWatch.compareAndSet(false, true)) return
        val cycle = accCycle.get()
        Thread({
            try {
                // Park held 3 s; a stale reading (DiLink 5 between probes) neither starts nor ends it.
                val hold = DeferredNavEntry.ParkHold()
                while (true) {
                    Thread.sleep(PARK_POLL_MS)
                    if (parked == true || accCycle.get() != cycle) return@Thread
                    val e = current()
                    if (e == null || !e.isMuse) return@Thread
                    if (spent(e.id) || e.expired(System.currentTimeMillis(), 1)) {
                        clearIfCurrent(e.id)
                        return@Thread
                    }
                    if (ServiceVisit.isHidden() || ServiceModeFeatureGate.isPaused("navigation")) {
                        hold.reset()
                        continue
                    }
                    if (!hold.due(parkState(), SystemClock.elapsedRealtime())) continue
                    if (arrived(e)) {
                        clearIfCurrent(e.id)
                        return@Thread
                    }
                    when (offerLatest(null, null)) {
                        BUSY -> continue
                        FAILED -> {
                            hold.failed()
                            Log.w(TAG, "Park: prompt unavailable; tried again at the next Park")
                            continue
                        }
                    }
                    return@Thread
                }
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (t: Throwable) {
                Log.w(TAG, "Park watch failed: ${t.message}")
            } finally {
                parkWatch.set(false)
                if (needsParkWatch()) watchForPark()
            }
        }, "deferrednav-park").apply { isDaemon = true }.start()
    }

    // A Muse destination still to show, queued while the car is on.
    private fun needsParkWatch(): Boolean = try {
        val e = current()
        parked != true && e != null && e.isMuse && !spent(e.id)
    } catch (t: Throwable) {
        false
    }

    /** While the card is up: the car leaving Park takes it down, and an undecided one waits for the next Park. */
    private fun watchDriveOff(e: DeferredNavEntry) {
        Thread({
            try {
                val until = SystemClock.elapsedRealtime() + CARD_SHOWN_MS
                while (SystemClock.elapsedRealtime() < until) {
                    Thread.sleep(DRIVE_OFF_POLL_MS)
                    if (shownMuse?.id != e.id) return@Thread
                    if (parkState() != DeferredNavEntry.MOVING) continue
                    val tookDown = synchronized(dismissLock) {
                        val down = sendDismiss(e.id)
                        if (down) takenDownId = e.id
                        down
                    }
                    if (tookDown) requeue(e)
                    return@Thread
                }
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (t: Throwable) {
                Log.w(TAG, "drive-off watch failed: ${t.message}")
            }
        }, "deferrednav-driveoff").apply { isDaemon = true }.start()
    }

    private fun requeue(e: DeferredNavEntry) {
        val again = e.again(newId())
        synchronized(queueLock) {
            if (wasCancelled(e.id)) return
            if (!DeferredNavEntry.mayRequeue(e, current(), System.currentTimeMillis())) return
            if (!UnifiedConfigManager.updateValues(SECTION, again.toValues())) return
        }
        Log.i(TAG, "the car moved with the destination card up; it waits for the next Park")
        watchForPark()
    }

    // A put-back destination the car has reached is not offered again.
    private fun arrived(e: DeferredNavEntry): Boolean = e.offers > 0 && kmFromCar(e) < ARRIVED_KM

    /** Off per the last ACC edge; before the first edge, the getprop check the endpoint uses. */
    private fun carOff(): Boolean = parked ?: TelenavDebugApiHandler.isAccOff()

    /** [gearState], except that a car going faster than walking pace is MOVING whatever the gear reads. */
    private fun parkState(): Int = DeferredNavEntry.withSpeed(gearState(), speedKmh())

    // NaN when unknown (no unit, no SDK), which never counts as moving.
    private fun speedKmh(): Double = try {
        BydDataCollector.getInstance().readCurrentSpeedKmh()
    } catch (t: Throwable) {
        Double.NaN
    }

    /** PARKED in P, MOVING in another gear, GEAR_UNKNOWN without a fresh reading. */
    private fun gearState(): Int {
        val now = SystemClock.elapsedRealtime()
        val raw = try {
            val g = GearMonitor.getInstance()
            if (g.isRunning) g.currentGearIfFresh else BydVehicleData.UNAVAILABLE
        } catch (t: Throwable) {
            BydVehicleData.UNAVAILABLE
        }
        val gear = when {
            raw != BydVehicleData.UNAVAILABLE -> {
                lastGear = raw
                lastGearAt = now
                raw
            }
            now - lastGearAt <= GEAR_HOLD_MS -> lastGear
            else -> BydVehicleData.UNAVAILABLE
        }
        return when (gear) {
            GearMonitor.GEAR_P -> DeferredNavEntry.PARKED
            BydVehicleData.UNAVAILABLE -> DeferredNavEntry.GEAR_UNKNOWN
            else -> DeferredNavEntry.MOVING
        }
    }

    private fun kmFromCar(e: DeferredNavEntry): Double = try {
        val f = GpsMonitor.getInstance().fixSnapshot
        if (f != null && f.hasLocation()) NavApps.distanceKm(f.latitude, f.longitude, e.lat, e.lng) else Double.NaN
    } catch (t: Throwable) {
        Double.NaN
    }

    /** The apps Accept tries, in order: the default navigation app first, as voice navigation does. */
    private fun plan(): List<String> = try {
        val preferred = TripBriefingSettings.load().defaultApp
        val routing = routingReady()
        NavApps.plan(preferred) { app -> if (app == NavApps.APP_OVERDRIVE) routing else installed(NavApps.packageOf(app)) }
    } catch (t: Throwable) {
        listOf(NavApps.APP_GEO)
    }

    // OverDrive's own map routes when Google routing is active or a Valhalla key is set.
    private fun routingReady(): Boolean = try {
        NavRouting.googleActive() || NavMapConfig.fromUnifiedConfig().isRoutingConfigured
    } catch (t: Throwable) {
        false
    }

    private fun installed(pkg: String?): Boolean {
        if (pkg == null) return false
        return try {
            val ctx = CameraDaemon.getAppContext() ?: return false
            ctx.packageManager.getPackageInfo(pkg, 0)
            true
        } catch (t: Throwable) {
            false
        }
    }

    /** Closes the use window after the last OverDrive call; a parked use is cleaned up here. */
    private fun runUseWindow() {
        var changed = false
        var stop = false
        while (true) {
            val remaining = synchronized(lock) {
                val left = useDeadline - SystemClock.elapsedRealtime()
                if (left <= 0) {
                    telenavProcesses()?.let { changed = claimStartedLocked(it) }
                    useBaseline = null
                    stop = parked == true && ownedLocked().isNotEmpty()
                }
                left
            }
            if (remaining <= 0) break
            try {
                Thread.sleep(remaining)
            } catch (ignore: InterruptedException) {
            }
        }
        if (changed) persistOwned()
        if (stop) stopOwnedTelenav("parked Telenav use finished")
    }

    private fun stopOwnedTelenav(reason: String) {
        synchronized(stopLock) {
            val procs = telenavProcesses()
            if (procs == null) {
                Log.w(TAG, "$reason: cannot list processes - leaving Telenav")
                return
            }
            var changed = false
            val ours = synchronized(lock) {
                if (parked != true) return
                changed = claimStartedLocked(procs)
                val o = ownedLocked()
                if (o.entries.removeIf { procs[it.key]?.start != it.value }) changed = true
                o.isNotEmpty()
            }
            if (!ours) {
                Log.i(TAG, if (procs.isEmpty()) "$reason: Telenav not running"
                    else "$reason: Telenav was not started by OverDrive - leaving it running")
            } else if (forceStopTelenav(reason)) {
                synchronized(lock) { ownedLocked().clear() }
                changed = true
            }
            if (changed) persistOwned()
        }
    }

    private fun forceStopTelenav(reason: String): Boolean {
        return try {
            val process = ProcessBuilder("am", "force-stop", TELENAV_PACKAGE)
                .redirectErrorStream(true)
                .start()
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroy()
                Log.w(TAG, "$reason: Telenav force-stop timed out")
                false
            } else if (process.exitValue() == 0) {
                Log.i(TAG, "$reason: Telenav stopped")
                true
            } else {
                Log.w(TAG, "$reason: Telenav force-stop exited ${process.exitValue()}")
                false
            }
        } catch (t: Throwable) {
            Log.w(TAG, "$reason: Telenav force-stop failed: ${t.message}")
            false
        }
    }

    /** Adopts Telenav processes that were not alive when the open use window started. */
    private fun claimStartedLocked(procs: Map<Int, Proc>): Boolean {
        val baseline = useBaseline ?: return false
        if (useForeign) return false
        val o = ownedLocked()
        var changed = false
        for ((pid, p) in procs) {
            if (baseline[pid]?.start != p.start && o[pid] != p.start) {
                o[pid] = p.start
                changed = true
            }
        }
        if (changed) Log.i(TAG, "Telenav started by OverDrive: pids ${o.keys}")
        return changed
    }

    private fun ownedLocked(): MutableMap<Int, Long> {
        owned?.let { return it }
        val loaded = HashMap<Int, Long>()
        try {
            val saved = UnifiedConfigManager.getDeferredNav().optString(OWNED_KEY, "")
            val sep = saved.indexOf('|')
            if (sep >= 0 && saved.substring(0, sep) == bootId) {
                for (entry in saved.substring(sep + 1).split(',')) {
                    val colon = entry.indexOf(':')
                    if (colon <= 0) continue
                    val pid = entry.substring(0, colon).toIntOrNull() ?: continue
                    loaded[pid] = entry.substring(colon + 1).toLongOrNull() ?: continue
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "loading Telenav ownership failed: ${t.message}")
        }
        owned = loaded
        return loaded
    }

    // Survives a daemon restart mid-drive; the boot id rejects pids from an earlier boot.
    private fun persistOwned() {
        synchronized(persistLock) {
            val encoded = synchronized(lock) {
                bootId + "|" + ownedLocked().entries.joinToString(",") { "${it.key}:${it.value}" }
            }
            if (!UnifiedConfigManager.updateValues(SECTION, mapOf(OWNED_KEY to encoded))) {
                Log.w(TAG, "failed to persist Telenav ownership")
            }
        }
    }

    private class Proc(val start: Long, val main: Boolean)

    /** Live Telenav processes (main and ":sub") by pid; null if /proc is unreadable. */
    private fun telenavProcesses(): Map<Int, Proc>? {
        val entries = File("/proc").list() ?: return null
        val found = HashMap<Int, Proc>()
        val buf = ByteArray(128)
        for (entry in entries) {
            val pid = entry.toIntOrNull() ?: continue
            try {
                val n = FileInputStream("/proc/$pid/cmdline").use { it.read(buf) }
                if (n <= 0) continue
                var end = 0
                while (end < n && buf[end] != 0.toByte()) end++
                val name = String(buf, 0, end, Charsets.UTF_8)
                if (name != TELENAV_PACKAGE && !name.startsWith("$TELENAV_PACKAGE:")) continue
                val stat = BufferedReader(FileReader("/proc/$pid/stat")).use { it.readLine() } ?: continue
                // Field 22 (start time) is the 20th field after "pid (comm) ".
                val start = stat.substring(stat.lastIndexOf(')') + 2).split(' ')[19].toLong()
                found[pid] = Proc(start, name == TELENAV_PACKAGE)
            } catch (ignore: Exception) {
                // Exited during the scan.
            }
        }
        return found
    }

    /**
     * Ask the APP process to draw the prompt overlay. Mirrors TelenavDebugApiHandler.forwardToApp.
     * A phone target sends what it always did; a Muse one adds its card, its distance from the
     * car now and the apps Accept tries.
     */
    private fun sendShowPrompt(e: DeferredNavEntry, apps: List<String>? = null): Boolean {
        val req = if (e.isMuse) e.promptRequest(kmFromCar(e), apps ?: plan())
            else e.promptRequest(Double.NaN, null)
        // the app may first fetch its copy of the access code (2 s), then draw (5 s, 2 s more once started)
        val resp = ipc(req, 10_000) ?: return false
        return resp.optBoolean("success", false)
    }

    /** Takes Muse destination [id]'s card down; true when it was still up, undecided. */
    private fun sendDismiss(id: String): Boolean {
        val req = JSONObject().put("op", "dismissNavPrompt").put("id", id)
        return ipc(req, 8000)?.optBoolean("dismissed", false) == true
    }

    // To OverDrive's own listener only, signed (NavIpcClient).
    private fun ipc(req: JSONObject, readTimeoutMs: Int): JSONObject? = try {
        NavIpcClient.exchange(req.toString(), readTimeoutMs)?.let { JSONObject(it) }
    } catch (e: Exception) {
        Log.w(TAG, "card request failed: ${e.message}")
        null
    }
}
