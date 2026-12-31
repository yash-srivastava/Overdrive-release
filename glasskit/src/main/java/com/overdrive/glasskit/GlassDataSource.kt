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
import com.overdrive.glasskit.card.CardKeys
import com.overdrive.glasskit.card.GlassCardKey

/**
 * The live values a [GlassHost]'s widgets show, and word when they change. Main thread only: a source fed
 * from another thread (a Binder callback) posts to the main thread before it changes anything or notifies.
 *
 * Each getter is one widget's whole state, already shaped for it, or null while the source has none (that
 * widget keeps what it shows; one that never had any stays out of the way until it does). States are
 * immutable values: return the same instance while nothing changed, so the host's re-bind costs an
 * equality check. A host reads only the parts [GlassDataListener.onChanged] names.
 *
 * The app's widgets overlay shapes these from core's launcher summary (`GlassWidgetsFeed`); a launcher
 * adapts its own feed. [GlassDataBoard] is a ready-made mutable source, and [FakeGlassDataSource] a filled one.
 */
interface GlassDataSource {
    fun battery(): GlassBatteryView.State? = null
    fun charging(): GlassChargingView.State? = null
    fun trip(): GlassTripView.State? = null
    /** The live drive widget's totals; its trace comes from [GlassDataListener.onSample]. */
    fun drive(): GlassDriveView.Trip? = null
    fun power(): GlassPowerView.State? = null
    fun controls(): GlassControlsView.State? = null
    fun road(): GlassRoadSenseView.State? = null
    /** The shortcuts widget's three keys. */
    fun shortcuts(): List<GlassShortcutsView.Slot>? = null
    fun seats(): GlassSeatsView.State? = null

    /**
     * Widget Builder signals, keyed as [CustomSignals]' catalog plus "mqtt:<channel>": numbers as Doubles,
     * booleans, short text; null (or absent) where unknown. Custom widgets re-run their expressions when it changes.
     */
    fun signals(): Map<String, Any?>? = null

    /** The car is moving: drive loops run, ambient ones stop, park-only controls rest. */
    fun driving(): Boolean = false

    /**
     * The car's readings come live (core answers). While false, every widget keeps showing what it last had, at full
     * colour; what would say the car is doing something now holds still, and car commands are refused in place
     * (nothing is sent, or sent later). A source that only knows [offline] is live whenever it isn't offline.
     */
    fun live(): Boolean = !offline()

    /**
     * Core has been away past the source's grace (not only reconnecting): cards caption readings older than
     * [com.overdrive.glasskit.card.CardAge.CAPTION_AFTER_MS] with their time ([readingsAtMs]). Nothing fogs.
     */
    fun offline(): Boolean = stale()

    /** When the car's readings were taken, wall-clock ms; 0 when not known (nothing is captioned then). */
    fun readingsAtMs(): Long = 0L

    /** The name [offline] had when the widgets fogged over while core was away. */
    fun stale(): Boolean = false

    /** No longer read: the cards say when readings are from ([readingsAtMs]), not how long ago. */
    fun lastSeenMinutes(): Int = 0

    /**
     * A home grid card's state in slot [key] ([CardKeys]), or null while the source has none. Card states are
     * immutable values like the widgets' own; a change raises the key's part.
     */
    fun <T : Any> card(key: GlassCardKey<T>): T? = null

    fun addListener(listener: GlassDataListener)
    fun removeListener(listener: GlassDataListener)

    companion object {
        const val BATTERY = 1
        const val CHARGING = 1 shl 1
        const val TRIP = 1 shl 2
        const val DRIVE = 1 shl 3
        const val POWER = 1 shl 4
        const val CONTROLS = 1 shl 5
        const val ROAD = 1 shl 6
        const val SHORTCUTS = 1 shl 7
        const val SEATS = 1 shl 8
        const val SIGNALS = 1 shl 9
        /** [driving], [live], [offline] or [readingsAtMs]. */
        const val CAR = 1 shl 10
        // The home grid cards' own parts (com.overdrive.glasskit.card); their other states raise the parts above.
        const val CLIMATE = 1 shl 11
        const val MEDIA = 1 shl 12
        const val SENTRY = 1 shl 13
        const val DEPART = 1 shl 14
        const val PHONE = 1 shl 15
        const val PLACES = 1 shl 16
        const val APPS = 1 shl 17
        /** lv2-weather: the weather card's forecast. */
        const val WEATHER = 1 shl 18
        /** Car values: the Car value and Car control tiles' readings and what the car can do. */
        const val VALUES = 1 shl 19
        const val ALL = (1 shl 20) - 1
    }
}

/** Hears a [GlassDataSource]. Main thread. */
interface GlassDataListener {
    /** The parts in [parts] (a mask of [GlassDataSource] bits) have new values: read them now. */
    fun onChanged(parts: Int)

    /**
     * One live sample at [uptimeMs] ([android.os.SystemClock.uptimeMillis]) for the drive trace, drive
     * dynamics and Widget Builder sparklines: km/h, pack kW (negative on regen), pedals 0–100 and the busier
     * motor's rpm; NaN where the car gave none. A host thins them to the rate each widget is built for.
     */
    fun onSample(uptimeMs: Long, kmh: Float, kw: Float, accelPct: Float, brakePct: Float, motorRpm: Float) {}
}

/**
 * A mutable [GlassDataSource]: set what changed, then [publish] once. Setting a value equal to the one held
 * marks nothing. Notifying allocates nothing. Main thread only.
 */
open class GlassDataBoard : GlassDataSource {
    private val listeners = ArrayList<GlassDataListener>(2)
    private var pending = 0

    var battery: GlassBatteryView.State? = null
        set(v) { if (v != field) { field = v; pending = pending or GlassDataSource.BATTERY } }
    var charging: GlassChargingView.State? = null
        set(v) { if (v != field) { field = v; pending = pending or GlassDataSource.CHARGING } }
    var trip: GlassTripView.State? = null
        set(v) { if (v != field) { field = v; pending = pending or GlassDataSource.TRIP } }
    var drive: GlassDriveView.Trip? = null
        set(v) { if (v != field) { field = v; pending = pending or GlassDataSource.DRIVE } }
    var power: GlassPowerView.State? = null
        set(v) { if (v != field) { field = v; pending = pending or GlassDataSource.POWER } }
    var controls: GlassControlsView.State? = null
        set(v) { if (v != field) { field = v; pending = pending or GlassDataSource.CONTROLS } }
    var road: GlassRoadSenseView.State? = null
        set(v) { if (v != field) { field = v; pending = pending or GlassDataSource.ROAD } }
    var shortcuts: List<GlassShortcutsView.Slot>? = null
        set(v) { if (v != field) { field = v; pending = pending or GlassDataSource.SHORTCUTS } }
    var seats: GlassSeatsView.State? = null
        set(v) { if (v != field) { field = v; pending = pending or GlassDataSource.SEATS } }
    var signals: Map<String, Any?>? = null
        set(v) { if (v != field) { field = v; pending = pending or GlassDataSource.SIGNALS } }
    var driving = false
        set(v) { if (v != field) { field = v; pending = pending or GlassDataSource.CAR } }
    /** See [GlassDataSource.live]; a board that only sets [offline] (or [stale]) reads as live whenever it isn't offline. */
    var live = true
        set(v) { if (v != field) { field = v; pending = pending or GlassDataSource.CAR } }
    /** See [GlassDataSource.offline]. */
    var offline = false
        set(v) { if (v != field) { field = v; pending = pending or GlassDataSource.CAR } }
    /** See [GlassDataSource.readingsAtMs]. */
    var readingsAtMs = 0L
        set(v) { if (v != field) { field = v; pending = pending or GlassDataSource.CAR } }
    /** [offline]'s old name. */
    var stale: Boolean
        get() = offline
        set(v) { offline = v }
    /** No longer read (see [GlassDataSource.lastSeenMinutes]). */
    var lastSeenMinutes = 0

    private val cards = arrayOfNulls<Any>(CardKeys.COUNT)

    /** Sets a card's state; an equal one marks nothing. */
    fun <T : Any> setCard(key: GlassCardKey<T>, state: T?) {
        if (cards[key.slot] == state) return
        cards[key.slot] = state
        pending = pending or key.part
    }

    override fun battery() = battery
    override fun charging() = charging
    override fun trip() = trip
    override fun drive() = drive
    override fun power() = power
    override fun controls() = controls
    override fun road() = road
    override fun shortcuts() = shortcuts
    override fun seats() = seats
    override fun signals() = signals
    override fun driving() = driving
    override fun live() = live && !offline
    override fun offline() = offline
    override fun readingsAtMs() = readingsAtMs
    override fun stale() = offline
    override fun lastSeenMinutes() = lastSeenMinutes
    @Suppress("UNCHECKED_CAST")
    override fun <T : Any> card(key: GlassCardKey<T>): T? = cards[key.slot] as T?

    /** Tells the listeners what changed since the last publish; nothing when nothing did. */
    fun publish() {
        val parts = pending
        if (parts == 0) return
        pending = 0
        var i = listeners.size - 1
        while (i >= 0) { listeners[i].onChanged(parts); i-- }
    }

    /** Hands one live sample to the listeners at once (see [GlassDataListener.onSample]). */
    fun sample(uptimeMs: Long, kmh: Float, kw: Float, accelPct: Float = Float.NaN, brakePct: Float = Float.NaN, motorRpm: Float = Float.NaN) {
        var i = listeners.size - 1
        while (i >= 0) { listeners[i].onSample(uptimeMs, kmh, kw, accelPct, brakePct, motorRpm); i-- }
    }

    override fun addListener(listener: GlassDataListener) { if (listener !in listeners) listeners.add(listener) }

    override fun removeListener(listener: GlassDataListener) { listeners.remove(listener) }

    /** Listeners right now; a host unsubscribes while it isn't visible. */
    val listenerCount: Int get() = listeners.size
}
