package com.overdrive.app.byd

import kotlin.math.abs

/**
 * The distance unit a DiLink 5 car is set to (true = miles). The car reports it only while it is on, so after a
 * restart while parked (#2598) the unit it reported last counts; that one is stored. Until it has reported one at
 * all, its electric range tells: car_service always gives that in km. Pure; the caller stores, and [read] and
 * [write] run without a lock held.
 */
internal class CarUnitMemory(
    private val read: () -> Boolean?,
    private val write: (Boolean) -> Unit,
    private val log: (String) -> Unit = {}
) {
    @Volatile private var loaded = false
    @Volatile private var saved: Boolean? = null
    @Volatile private var byRange: Boolean? = null

    /**
     * [reported] is what the car says now. [rawRange] is the electric range in the car's unit and [carRangeKm]
     * the one car_service gives, read at about the same time; -1 when unknown. Null when nothing tells.
     */
    fun unit(reported: Boolean?, rawRange: Int = -1, carRangeKm: () -> Int = { -1 }): Boolean? {
        if (!loaded) {
            val stored = try { read() } catch (_: Throwable) { null }
            synchronized(this) {
                if (!loaded) {
                    saved = stored
                    loaded = true
                }
            }
        }
        if (reported != null) {
            val changed = synchronized(this) { (reported != saved).also { saved = reported } }
            if (changed) try { write(reported) } catch (_: Throwable) { /* in memory until the next change */ }
            return reported
        }
        saved?.let { return it }
        if (rawRange < MIN_RANGE) return byRange
        val km = carRangeKm()
        val seen = unitByRange(rawRange, km)
        if (seen != null && seen != byRange) {
            byRange = seen
            log("${if (seen) "miles" else "km"}, by its range ($rawRange = $km km)")
        }
        return byRange
    }

    companion object {
        private const val KM_PER_MILE = 1.60934
        /** Below this, a rounded range could fit both units. */
        private const val MIN_RANGE = 20

        /** The unit [rawRange] counts in, or null unless one unit fits [carRangeKm] and the other can't. */
        fun unitByRange(rawRange: Int, carRangeKm: Int): Boolean? = when {
            rawRange < MIN_RANGE || carRangeKm < MIN_RANGE -> null
            abs(rawRange - carRangeKm) <= 1 -> false
            abs(rawRange * KM_PER_MILE - carRangeKm) <= 1.5 -> true
            else -> null
        }
    }
}
