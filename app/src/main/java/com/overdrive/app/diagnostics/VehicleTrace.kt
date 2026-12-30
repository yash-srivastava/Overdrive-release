package com.overdrive.app.diagnostics

import java.util.WeakHashMap
import kotlin.math.abs

/** Observe decisions at the owner. Never request a vehicle reading from a trace hook. */
object VehicleTrace {
    internal class State {
        private val trips = WeakHashMap<Any, Long>()
        private var next = 0L
        @Synchronized fun tripId(trip: Any) = trips.getOrPut(trip) { ++next }
        @Volatile var pollEnd = -1L
        @Volatile var scheduler = -1L
    }

    @JvmStatic fun ignition(on: Boolean, initial: Boolean, authoritative: Boolean) {
        val capture = DebugTrace.active ?: return
        if (!initial) DebugTrace.sampler?.pipeline?.edge(capture.clock.nanos() / 1_000_000)
        capture.event("vehicle", if (initial) "acc_initial" else "acc_edge", site = "monitor.AccMonitor#notifyAccEdge") {
            put("on", on).put("authoritative", authoritative)
        }
    }

    @JvmStatic fun trip(record: Any?, decision: Int) {
        val capture = DebugTrace.active ?: return
        val name = when (decision) {
            0 -> "start"
            1 -> "park_wait"
            2 -> "park_wait_speed_unknown"
            3 -> "moving_in_park"
            4 -> "resume"
            5 -> "too_short"
            6 -> "too_close"
            7 -> "complete"
            8 -> "recover_parked"
            else -> "recover_active"
        }
        capture.event("trip", name, site = "trips.TripDetector#decision") {
            record?.let { put("trip", capture.vehicle.tripId(it)) }
        }
    }

    @JvmStatic fun parking(open: Boolean, genuine: Boolean, delta: Double, soc: Double, estimate: Double) {
        val capture = DebugTrace.active ?: return
        capture.event("parking", if (open) "open" else "close", site = "parking.ParkingController#session") {
            put("genuine", genuine)
            if (!open && genuine) {
                if (delta.isFinite()) put("directDeltaWh", Math.round(delta * 1000))
                if (soc.isFinite() && estimate.isFinite()) put("estimatedDeltaWh", Math.round(Math.copySign(estimate, soc) * 1000))
                if (delta.isFinite() && soc.isFinite() && abs(soc) >= 0.5 && (abs(delta) < 0.05 || delta * soc < 0))
                    flag("energy_disagreement")
            }
        }
    }

    @JvmStatic fun charging(phase: Int, persisted: Boolean, deferred: Boolean, taper: Boolean) {
        val capture = DebugTrace.active ?: return
        val name = when (phase) {
            0 -> "open"
            1 -> "measured"
            2 -> "estimated"
            3 -> "missing_or_invalid"
            else -> "close"
        }
        capture.event("charging", name, if (persisted) 2 else 3, "charging.ChargingSessionManager#session") {
            put("persisted", persisted).put("deferred", deferred).put("taper", taper)
            if (!persisted) flag("charging_write_pending")
        }
    }

    @JvmStatic fun startPoll() = DebugTrace.active?.clock?.nanos() ?: 0L

    @JvmStatic fun poll(start: Long, generation: Long, targetMs: Long, on: Boolean, voltageAt: Long, ok: Boolean) {
        val capture = DebugTrace.active ?: return
        val previous = capture.vehicle
        val idle = if (generation == previous.scheduler && previous.pollEnd > 0) (start - previous.pollEnd) / 1_000_000 else -1
        val end = capture.clock.nanos()
        previous.scheduler = generation
        previous.pollEnd = end
        capture.event("vehicle", "poll", if (ok) 2 else 3, "byd.BydDataCollector#pollTick") {
            put("startedNs", start).put("durationNs", end - start).put("generation", generation)
            put("expectedIdleMs", targetMs).put("on", on).put("success", ok)
            if (idle >= 0) put("idleMs", idle)
            val age = System.currentTimeMillis() - voltageAt
            if (voltageAt > 0 && age >= 0) put("voltageAgeMs", age)
            if (!on && idle >= 0 && idle < targetMs / 2) flag("parked_poll")
            if (voltageAt > 0 && age > 2 * targetMs + 5000) flag("stale_voltage")
        }
    }

    @JvmStatic fun dispatch(main: Boolean, maxMs: Long, probes: Int, late: Int, drops: Int) {
        DebugTrace.active?.event("vehicle", "dispatch", site = "byd.BydDispatchWatch#logWindow") {
            put("main", main).put("probes", probes).put("late", late).put("queueDrops", drops)
            if (probes > 0) put("delayMs", maxMs)
            if (drops > 0) flag("dispatch_drops")
        }
    }

    @JvmStatic fun signals(seconds: Long, pushes: Long, reads: Long, served: Long) {
        DebugTrace.active?.event("vehicle", "signals", site = "byd.VehicleSignalHub#drain") {
            put("windowMs", seconds * 1000).put("pushes", pushes).put("reads", reads).put("served", served)
        }
    }
}
