package com.overdrive.app.navmap

import com.overdrive.app.navmap.nav.CongestionSpan
import com.overdrive.app.navmap.nav.GeoPoint
import com.overdrive.app.navmap.nav.NavRoute

/**
 * Process-wide active-navigation state, shared between the map instances:
 *  - an INTERACTIVE map on the head unit (the full-screen map on display 0, OverDrive Map in a launcher pane)
 *    PUBLISHES here when the user starts/changes/stops guidance (it's the control surface). When two of them guide
 *    one trip, only its lead publishes ([Guide], [TripLead]);
 *  - the VIEW-ONLY cluster mirrors (the cluster map, Custom Layouts' map) OBSERVE and re-render the same route in
 *    real time.
 *
 * All instances live in the SAME app process, so this is a plain in-memory
 * singleton + listener set — no IPC. The cluster is non-touch, so it never
 * writes here; it only listens. Publishing is idempotent and cheap.
 *
 * Threading: all publish() / addListener() / removeListener() calls are expected
 * on the main thread (both Activities drive their map there). The listener set is
 * a CopyOnWriteArrayList so a late add/remove during dispatch is safe.
 */
object NavSession {

    /** Immutable snapshot of the active trip. route == null ⇒ no active nav. */
    data class State(
        val route: NavRoute?,
        val destLabel: String
    ) {
        val navigating: Boolean get() = route != null
    }

    @Volatile
    var state: State = State(null, "")
        private set

    /** The last route went because its trip ended, not only because its map closed ([release]). */
    @Volatile
    var tripEnded = false
        private set

    /** elapsedRealtime of the last guidance step on either screen: guidance left running behind a closed map goes quiet. */
    @Volatile
    var guidanceTickAt = 0L
        private set

    /** The same for the head unit's map alone (it owns arrival). */
    @Volatile
    var headUnitTickAt = 0L
        private set

    fun guidanceTick(headUnit: Boolean) {
        val now = android.os.SystemClock.elapsedRealtime()
        guidanceTickAt = now
        if (headUnit) headUnitTickAt = now
    }

    fun interface Listener {
        fun onNavStateChanged(state: State)
    }

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<Listener>()

    /**
     * Add a listener and immediately replay the current state to it (so a cluster
     * instance launched AFTER a route was set still picks it up — edge-only
     * dispatch would otherwise miss the existing trip; cf. the lock-gate replay
     * lesson). Returns the listener for symmetric removal.
     */
    fun addListener(l: Listener): Listener {
        listeners.add(l)
        try { l.onNavStateChanged(state) } catch (_: Throwable) {}
        return l
    }

    fun removeListener(l: Listener?) { if (l != null) listeners.remove(l) }

    /**
     * A head-unit map that guides trips. Another map guiding the same trip tells it what became of it here: OverDrive
     * Map in a pane and the full-screen map are separate activities, and the trip (like the cluster) is one.
     */
    interface Guide {
        /** The trip this map guides ended on another map, or another map started a new one: it stops guiding it. */
        fun onTripEnded()

        /** The map that led this map's trip went without ending it: this one leads it now (it publishes); false if not. */
        fun onLeadOffered(): Boolean
    }

    private val trip = TripLead<Guide>()

    /** The cluster's own-routing turn goes: ClusterGuidanceClient, replaced in tests. */
    @Volatile
    internal var clearTurn: () -> Unit = { com.overdrive.app.navmap.cluster.ClusterGuidanceClient.clear("roadsense") }

    /** Automations hear that a route runs or has ended: [RouteSignal], replaced in tests. */
    @Volatile
    internal var routeRuns: (Boolean) -> Unit = { runs ->
        if (runs) RouteSignal.running(RouteSignal.OVERDRIVE_MAP)
        else RouteSignal.ended(RouteSignal.OVERDRIVE_MAP, RouteSignal.SETTLE_MS)
    }

    /**
     * [by] guides a trip to [dest] on [route]. Published (navigating=true) when [by] leads it: nobody else does, or
     * [takes] (the driver started or changed the trip on that map; a new destination replaces the old trip on every
     * map). A map guiding the trip another one leads publishes nothing. True when [by] leads.
     */
    fun publishRoute(route: NavRoute, destLabel: String, by: Guide, dest: GeoPoint?, takes: Boolean): Boolean {
        val p = trip.publish(by, dest, takes)
        if (!p.publishes) return false
        tripEnded = false
        update(State(route, destLabel))
        for (g in p.ended) try { g.onTripEnded() } catch (_: Throwable) {}
        return true
    }

    /** Whether [by] leads the trip the cluster shows: only the lead sends the turns. Main thread. */
    fun leads(by: Guide): Boolean = trip.leads(by)

    /** [by]'s trip ended there (End, arrival, a stale trip): the trip ends on every map guiding it, the cluster's with it. */
    fun endTrip(by: Guide) {
        val e = trip.end(by)
        if (!e.clears) return
        tripEnded = true
        clearShown()
        for (g in e.ended) try { g.onTripEnded() } catch (_: Throwable) {}
    }

    /** [by] goes (its activity ends) and leaves its trip be: a map still guiding it leads now, else the cluster clears. */
    fun release(by: Guide) {
        val heirs = trip.release(by) ?: return
        for (g in heirs) {
            if (try { g.onLeadOffered() } catch (_: Throwable) { false }) return
            trip.forget(g)
        }
        clearShown()
    }

    // The route goes, and the turn with it even when the route went before (a turn left behind stays up to 30 s).
    private fun clearShown() {
        if (state.route != null) update(State(null, "")) else clearTurn()
    }

    private fun update(next: State) {
        if (next.route == null) clearTurn()
        if (next.route == null || traffic?.route !== next.route) traffic = null
        state = next
        routeRuns(next.route != null)
        for (l in listeners) {
            try { l.onNavStateChanged(next) } catch (_: Throwable) {}
        }
    }

    /** Latest live-traffic refresh for the active route; separate from [State] so a refresh never re-arms guidance. */
    data class Traffic(
        val route: NavRoute,
        val spans: List<CongestionSpan>,
        val remainingEtaSeconds: Double,
        /** SystemClock.elapsedRealtime() of the refresh, so a late subscriber can age the ETA. */
        val atMs: Long
    )

    fun interface TrafficListener {
        fun onTrafficChanged(traffic: Traffic)
    }

    @Volatile
    var traffic: Traffic? = null
        private set

    private val trafficListeners = java.util.concurrent.CopyOnWriteArrayList<TrafficListener>()

    fun addTrafficListener(l: TrafficListener): TrafficListener {
        trafficListeners.add(l)
        traffic?.let { t -> try { l.onTrafficChanged(t) } catch (_: Throwable) {} }
        return l
    }

    fun removeTrafficListener(l: TrafficListener?) { if (l != null) trafficListeners.remove(l) }

    fun publishTraffic(route: NavRoute, spans: List<CongestionSpan>, remainingEtaSeconds: Double) {
        val next = Traffic(route, spans, remainingEtaSeconds, android.os.SystemClock.elapsedRealtime())
        traffic = next
        for (l in trafficListeners) {
            try { l.onTrafficChanged(next) } catch (_: Throwable) {}
        }
    }
}
