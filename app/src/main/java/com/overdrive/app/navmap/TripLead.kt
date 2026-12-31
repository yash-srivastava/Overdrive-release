package com.overdrive.app.navmap

import com.overdrive.app.navmap.nav.GeoPoint
import com.overdrive.app.navmap.nav.NavGeometry

/**
 * Which head-unit map leads the trip the cluster shows, when more than one guides it: OverDrive Map in a launcher pane
 * and the full-screen map are two activities of this process, each with its own guidance. The lead alone publishes the
 * route and the turns, so the cluster has one publisher. A map guiding the same trip behind it (one that restored the
 * saved trip, or rerouted on its own) follows; one the driver uses (Start, a stop, another route) takes the lead, and a
 * different destination taken there replaces the old trip on every map. The trip ends on every map guiding it at once;
 * a lead that goes without ending it is handed on to a map still guiding it. Pure; NavSession calls it on the main
 * thread.
 */
internal class TripLead<G : Any> {
    /** [publishes]: the route goes to the cluster, [by] leads; [ended]: the maps whose trip a new one replaced. */
    class Publish<G>(val publishes: Boolean, val ended: List<G>)

    /** [clears]: the trip the cluster shows ended (route and turn go); [ended]: the other maps still guiding it. */
    class End<G>(val clears: Boolean, val ended: List<G>)

    var lead: G? = null
        private set
    private var leadDest: GeoPoint? = null
    // the maps guiding a trip, by its destination, oldest first
    private val guides = LinkedHashMap<G, GeoPoint?>()

    /** [by] guides a trip to [dest] (it publishes a route for it); [takes] when the driver started or changed it there. */
    fun publish(by: G, dest: GeoPoint?, takes: Boolean): Publish<G> {
        val current = lead
        guides.remove(by)
        if (current != null && current !== by && !takes) {
            guides[by] = dest
            return Publish(false, emptyList())
        }
        // [by] leads: a trip to elsewhere it replaces ends on the maps still guiding that one
        val ended = if (current != null && !sameTrip(dest, leadDest)) drop(leadDest) else emptyList()
        guides[by] = dest
        lead = by
        leadDest = dest
        return Publish(true, ended)
    }

    fun leads(by: G): Boolean = lead === by

    /** [by]'s trip ended there (End, arrival, a stale trip): the trip the cluster shows ends if it was that one. */
    fun end(by: G): End<G> {
        val dest = guides.remove(by)
        val current = lead ?: return End(false, emptyList())
        if (current !== by && !sameTrip(dest, leadDest)) return End(false, emptyList())
        val ended = drop(leadDest)
        lead = null
        leadDest = null
        return End(true, ended)
    }

    /**
     * [by] goes (its activity ends) without ending its trip. Null when it didn't lead; else the maps still guiding that
     * trip, the latest first, to hand the lead to (nobody leads meanwhile).
     */
    fun release(by: G): List<G>? {
        guides.remove(by)
        if (lead !== by) return null
        val dest = leadDest
        lead = null
        leadDest = null
        return guides.entries.filter { sameTrip(it.value, dest) }.map { it.key }.asReversed()
    }

    /** [by] no longer guides (it turned the lead down): it is forgotten. */
    fun forget(by: G) {
        guides.remove(by)
    }

    // the maps guiding the trip to [dest], taken out
    private fun drop(dest: GeoPoint?): List<G> {
        val out = guides.entries.filter { sameTrip(it.value, dest) }.map { it.key }
        for (g in out) guides.remove(g)
        return out
    }

    companion object {
        /** Two destinations this close are one trip: the same saved place, restored. */
        const val SAME_TRIP_M = 50.0

        fun sameTrip(a: GeoPoint?, b: GeoPoint?): Boolean =
            if (a == null || b == null) false else NavGeometry.haversineMeters(a, b) <= SAME_TRIP_M
    }
}
