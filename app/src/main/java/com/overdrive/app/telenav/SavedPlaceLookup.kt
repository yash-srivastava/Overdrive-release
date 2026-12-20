package com.overdrive.app.telenav

import com.overdrive.app.briefing.daemon.TripBriefingService
import com.overdrive.app.surveillance.SafeLocationManager

/**
 * The owner's saved places with their points, for a destination sent by name: the car's saved
 * places (the ones voice navigation goes to), then the OverDrive map's Home, Work and favourites
 * and the places named in Trip Briefing, as the daemon has them. Daemon side; never throws.
 * Their points never leave the car.
 */
object SavedPlaceLookup {

    class Place(@JvmField val name: String, @JvmField val lat: Double, @JvmField val lng: Double)

    /** Every named place, in that order (a name found first wins). */
    @JvmStatic
    fun all(): List<Place> {
        val out = ArrayList<Place>()
        try {
            for (z in SafeLocationManager.getInstance().zones) {
                add(out, z.name, z.latitude, z.longitude)
            }
        } catch (t: Throwable) {
            // no zones yet
        }
        try {
            val state = TripBriefingService.get().store.state
            for (s in state.saved) {
                val name = when (s.kind) {
                    "home" -> s.label.ifBlank { "Home" }
                    "work" -> s.label.ifBlank { "Work" }
                    else -> s.label
                }
                add(out, name, s.lat, s.lng)
            }
            for (u in state.userPlaces) add(out, u.name, u.lat, u.lng)
        } catch (t: Throwable) {
            // Trip Briefing state unreadable
        }
        return out
    }

    private fun add(out: MutableList<Place>, name: String?, lat: Double, lng: Double) {
        val n = name?.trim() ?: return
        if (n.isEmpty() || !DeferredNavEntry.validPoint(lat, lng) || (lat == 0.0 && lng == 0.0)) return
        out.add(Place(n, lat, lng))
    }
}
