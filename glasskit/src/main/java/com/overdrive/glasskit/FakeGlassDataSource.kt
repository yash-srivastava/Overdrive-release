package com.overdrive.glasskit

import com.overdrive.app.overlay.glass.CustomSignals
import com.overdrive.app.overlay.glass.GlassBatteryView
import com.overdrive.app.overlay.glass.GlassChargingView
import com.overdrive.app.overlay.glass.GlassControlsView
import com.overdrive.app.overlay.glass.GlassDriveView
import com.overdrive.app.overlay.glass.GlassPowerView
import com.overdrive.app.overlay.glass.GlassRoadSenseView
import com.overdrive.app.overlay.glass.GlassSeatsView
import com.overdrive.app.overlay.glass.GlassShortcutsView
import com.overdrive.app.overlay.glass.GlassTripView
import kotlin.math.sin

/**
 * A [GlassDataBoard] filled with plausible made-up values, for previews (an editor's tray), screenshots and
 * trying a host without a car. [scene] picks parked, charging or driving; [sampleAt] makes up a live sample.
 */
class FakeGlassDataSource(scene: Scene = Scene.PARKED) : GlassDataBoard() {

    enum class Scene { PARKED, CHARGING, DRIVING }

    var scene: Scene = scene
        private set

    init { show(scene) }

    /** Switches to [next] and publishes. */
    fun show(next: Scene) {
        scene = next
        val charging = next == Scene.CHARGING
        val driving = next == Scene.DRIVING
        this.driving = driving
        offline = false
        live = true
        readingsAtMs = System.currentTimeMillis()
        battery = GlassBatteryView.State(socPct = if (charging) 64 else 72, rangeKm = if (charging) 281 else 318, phev = false, fuelPct = null, calibratedKm = if (charging) 270 else 305)
        this.charging = GlassChargingView.State(active = charging, socPct = if (charging) 64 else 72, targetPct = 80, etaMin = if (charging) 42 else null,
            kw = if (charging) 7.2f else 0f, kwEstimated = false, dc = if (charging) false else null)
        trip = GlassTripView.State(km = 23.4f, minutes = 31f, whPerKm = 152, live = driving, avgKmh = 45.3f, topKmh = 96, kwh = 3.6f,
            socStart = 80, socEnd = 72, cost = 1.85f, currency = "EUR", score = if (driving) null else 82, engine = false, baselineWhPerKm = 160)
        drive = GlassDriveView.Trip(live = driving, km = 23.4f, minutes = 31, whPerKm = 152, topKmh = 96, regenPct = if (driving) 18 else null)
        power = GlassPowerView.State(
            phase = when (next) { Scene.CHARGING -> GlassPowerView.Phase.CHARGING; Scene.DRIVING -> GlassPowerView.Phase.DRIVING; else -> GlassPowerView.Phase.PARKED },
            kw = when (next) { Scene.CHARGING -> 7.2f; Scene.DRIVING -> 18.5f; else -> null },
            drive = GlassPowerView.Drive.AWD, soc = if (charging) 64f else 72f, showBs = true, bsRight = if (driving) 1 else 0,
            fl = 2.48f, fr = 2.5f, rl = 2.46f, rr = 2.5f)
        controls = GlassControlsView.State(locked = !driving, climate = driving, cabinC = 21, windows = GlassControlsView.Windows.CLOSED)
        road = if (driving) GlassRoadSenseView.State(active = true, feed = true, clear = false, kind = GlassRoadSenseView.Kind.POTHOLE,
            severity = 2, distanceM = 320f, cluster = 1, keepLeft = false, region = "eu")
        else GlassRoadSenseView.State(active = true, feed = true, clear = true, kind = GlassRoadSenseView.Kind.BREAKER,
            severity = 1, distanceM = 0f, cluster = 1, keepLeft = false, region = "eu")
        shortcuts = SHORTCUTS
        seats = SEATS
        signals = signalsFor(next)
        publish()
    }

    /** Marks core away ([offline]: not live), its readings taken [minutes] ago, or back. */
    fun setOffline(offline: Boolean, minutes: Int = 3) {
        this.offline = offline
        live = !offline
        readingsAtMs = System.currentTimeMillis() - minutes * 60_000L
        publish()
    }

    /** [setOffline]'s old name. */
    fun setStale(stale: Boolean, minutes: Int = 3) = setOffline(stale, minutes)

    /** A made-up live sample at [uptimeMs]: a gentle cruise around 50 km/h. */
    fun sampleAt(uptimeMs: Long) {
        val t = uptimeMs / 1000.0
        val kmh = (50.0 + 8.0 * sin(t / 7.0)).toFloat()
        val kw = (14.0 + 12.0 * sin(t / 3.0)).toFloat()
        sample(uptimeMs, kmh, kw, accelPct = (kw.coerceAtLeast(0f) * 1.6f).coerceAtMost(100f), brakePct = 0f, motorRpm = kmh * 95f)
    }

    private companion object {
        val SHORTCUTS = listOf(
            GlassShortcutsView.Slot("a1", "Pre-heat cabin", "fan"),
            GlassShortcutsView.Slot(null, "", "plus"),
            GlassShortcutsView.Slot("a3", "Sentry at night", "shield", off = true),
        )
        val SEATS = GlassSeatsView.State(
            listOf(GlassSeatsView.Entry("1", "Driver"), GlassSeatsView.Entry("2", "Valet parking"), GlassSeatsView.Entry("3", "Long trip")),
            blocked = false, blockReason = null, busyId = null, doneId = null, failText = null)

        // the catalog's own sample values, as the Widget Builder previews them, with the scene on top
        fun signalsFor(scene: Scene): Map<String, Any?> {
            val m = HashMap<String, Any?>(64)
            val cat = CustomSignals.catalogJson()
            for (i in 0 until cat.length()) {
                val o = cat.getJSONObject(i)
                m[o.getString("key")] = if (o.isNull("def")) null else o.get("def")
            }
            m["currency"] = "EUR"
            m["driving"] = scene == Scene.DRIVING
            m["is_charging"] = scene == Scene.CHARGING
            if (scene == Scene.CHARGING) { m["soc"] = 64.0; m["charge_power"] = 7.2; m["charging_eta_minutes"] = 42.0; m["charge_added_kwh"] = 9.4 }
            if (scene == Scene.DRIVING) { m["speed"] = 52.0; m["power"] = 18.5; m["hazard_ahead"] = true; m["hazard_type"] = 1.0 }
            return m
        }
    }
}
