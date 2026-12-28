package com.overdrive.glasskit.card

import android.graphics.Bitmap
import com.overdrive.glasskit.GlassDataSource

/**
 * The home grid cards' data, as typed slots on a [GlassDataSource] ([GlassDataSource.card]) that a host fills
 * through [com.overdrive.glasskit.GlassDataBoard.setCard]. Each state is an immutable value: a host builds a new one
 * only when something it shows changed, so binding costs an equality check. The fast-moving figures (speed, power)
 * never travel in states; they come with [com.overdrive.glasskit.GlassDataListener.onSample].
 *
 * Unknown values: ints are [NONE], yes/no fields [NO], [YES] or [NONE], strings null.
 */
const val NONE = Int.MIN_VALUE
const val NO = 0
const val YES = 1

/** A slot for one kind of card state; [part] is the [GlassDataSource] change bit it raises. */
class GlassCardKey<T : Any> internal constructor(val slot: Int, val part: Int, private val name: String) {
    override fun toString() = name
}

object CardKeys {
    val BATTERY = GlassCardKey<CardBattery>(0, GlassDataSource.BATTERY, "battery")
    val CHARGE = GlassCardKey<CardCharge>(1, GlassDataSource.CHARGING, "charge")
    val CHARGE_CURVE = GlassCardKey<CardSeries>(2, GlassDataSource.CHARGING, "charge-curve")
    val TRIP = GlassCardKey<CardTrip>(3, GlassDataSource.TRIP, "trip")
    val MOTION = GlassCardKey<CardMotion>(4, GlassDataSource.POWER, "motion")
    val CLIMATE = GlassCardKey<CardClimate>(5, GlassDataSource.CLIMATE, "climate")
    val MEDIA = GlassCardKey<CardMedia>(6, GlassDataSource.MEDIA, "media")
    val SENTRY = GlassCardKey<CardSentry>(7, GlassDataSource.SENTRY, "sentry")
    val DEPART = GlassCardKey<CardDepart>(8, GlassDataSource.DEPART, "depart")
    val BODY = GlassCardKey<CardBody>(9, GlassDataSource.CONTROLS, "body")
    val PHONE = GlassCardKey<CardPhone>(10, GlassDataSource.PHONE, "phone")
    val PLACES = GlassCardKey<CardPlaces>(11, GlassDataSource.PLACES, "places")
    val APPS = GlassCardKey<CardApps>(12, GlassDataSource.APPS, "apps")
    val NAV = GlassCardKey<CardNav>(13, GlassDataSource.PLACES, "nav")
    /** lv2-fixmisc: the four tyres. */
    val TYRES = GlassCardKey<CardTyres>(14, GlassDataSource.CONTROLS, "tyres")
    /** lv2-weather: the forecast where the car is. */
    val WEATHER = GlassCardKey<CardWeather>(15, GlassDataSource.WEATHER, "weather")
    /** Car values: the readings the Home's Car value and Car control tiles show, by catalog key. */
    val VALUES = GlassCardKey<CardValues>(16, GlassDataSource.VALUES, "values")
    /** Car controls: what this car's core can do. */
    val CONTROLS = GlassCardKey<CardControls>(17, GlassDataSource.VALUES, "controls")

    const val COUNT = 18
}

/**
 * Car values: the readings of the catalog keys (com.overdrive.glasskit.car.CarSignals) the Home's tiles show, each a
 * Double in the catalog's unit, a Boolean, an option's word or text; a key with no reading maps to null or is absent.
 * [currency] is a cost's symbol. Immutable: the host makes a new one when a shown reading changed (equal by content).
 */
class CardValues(private val values: Map<String, Any?>, val currency: String = "") {
    operator fun get(key: String): Any? = values[key]

    /** Whether [key] has a reading now. */
    fun has(key: String): Boolean = values[key] != null

    val size: Int get() = values.size

    override fun equals(other: Any?): Boolean = other is CardValues && other.values == values && other.currency == currency
    override fun hashCode(): Int = values.hashCode() * 31 + currency.hashCode()
    override fun toString(): String = "CardValues(${values.size})"

    companion object {
        @JvmField val EMPTY = CardValues(emptyMap())
    }
}

/**
 * Car controls: what the car's core can do: [available] false while it can't run any (an older core, core away;
 * [older] says it is the first); [unsupported] the controls it can't do on this car (com.overdrive.glasskit.car.CarControls
 * ids); [locked] the ones a Launcher Mode locks now; seat-levels: [more] the cycles whose choices past their usual ones
 * this car has (CarControls.Control.usual: a seat with a third level). Immutable, equal by content.
 */
data class CardControls(
    val available: Boolean = false,
    val unsupported: Set<String> = emptySet(),
    val locked: Set<String> = emptySet(),
    val older: Boolean = false,
    val more: Set<String> = emptySet(),
) {
    /** seat-levels: how many of [c]'s choices this car takes: all of them where it has [more], else its usual ones. */
    fun choices(c: com.overdrive.glasskit.car.CarControls.Control): Int = if (c.id in more) c.options.size else c.usual
}

/**
 * lv2-weather: the weather where the car is, as core last fetched it (Open-Meteo, through the widgets extension).
 * Temperatures in tenths of °C, wind in tenths of km/h, rain in tenths of mm, the UV index in tenths; times are
 * wall-clock ms (0: none). [status] is [READY] with a forecast, else why there is none, or [NONE] from a core without
 * weather. The days start today and the hours at the one holding now, as core sent them; the card itself moves on
 * through them as time passes. Equal by [version] (the host bumps it on every change) and [clock24].
 */
class CardWeather(
    val version: Int,
    val status: Int = NONE,
    val fetchedAtMs: Long = 0L,
    val tempDeci: Int = NONE,
    val feelsDeci: Int = NONE,
    /** WMO weather code 0..99. */
    val code: Int = NONE,
    /** YES by day, NO by night. */
    val isDay: Int = NONE,
    val windKmhDeci: Int = NONE,
    /** Where the wind blows from, 0..359. */
    val windDeg: Int = NONE,
    val humidityPct: Int = NONE,
    val uvDeci: Int = NONE,
    val visibilityM: Int = NONE,
    val precipMmDeci: Int = NONE,
    val dayAtMs: LongArray = LongArray(0),
    val highDeci: IntArray = IntArray(0),
    val lowDeci: IntArray = IntArray(0),
    val uvMaxDeci: IntArray = IntArray(0),
    /** 0 on a day the sun doesn't rise or set (polar night or day). */
    val sunriseMs: LongArray = LongArray(0),
    val sunsetMs: LongArray = LongArray(0),
    val dayPrecipPct: IntArray = IntArray(0),
    val hourAtMs: LongArray = LongArray(0),
    val hourTempDeci: IntArray = IntArray(0),
    val hourCode: IntArray = IntArray(0),
    val hourPrecipPct: IntArray = IntArray(0),
    val hourDay: IntArray = IntArray(0),
    /** The US AQI and PM2.5 in tenths of µg/m³. */
    val aqi: Int = NONE,
    val pm25Deci: Int = NONE,
    /** Where: the owner's zone or the town, when OverDrive's geocoder knows it. */
    val place: String? = null,
    /** Hours on a 24-hour clock (the launcher's Units & clock setting). */
    val clock24: Boolean = true,
) {
    val days: Int get() = dayAtMs.size
    val hours: Int get() = hourAtMs.size

    override fun equals(other: Any?) = other is CardWeather && other.version == version && other.clock24 == clock24
    override fun hashCode() = version * 2 + if (clock24) 1 else 0

    companion object {
        const val READY = 1
        const val NO_LOCATION = 2
        const val LOADING = 3
        const val UNAVAILABLE = 4
    }
}

/**
 * lv2-fixmisc: the four tyres, front left, front right, rear left, rear right: pressure in kPa and temperature in °C
 * ([NONE] unknown), each one's [CardTyres.OK], [CardTyres.WARN] (out of band) or [CardTyres.ALERT] (critically low),
 * and the unit to show them in.
 */
class CardTyres(val kpa: IntArray, val tempC: IntArray, val state: IntArray, val unit: Int) {
    override fun equals(other: Any?) = other is CardTyres && other.unit == unit && other.kpa.contentEquals(kpa) &&
        other.tempC.contentEquals(tempC) && other.state.contentEquals(state)
    override fun hashCode() = kpa.contentHashCode() * 31 + unit

    companion object {
        const val OK = 0
        const val WARN = 1
        const val ALERT = 2
        const val UNIT_BAR = 0
        const val UNIT_KPA = 1
        const val UNIT_PSI = 2
    }
}

/** A short series of samples, oldest first; equal when [version] is, so a host bumps it on every change. */
class CardSeries(val values: FloatArray, val count: Int, val version: Int) {
    override fun equals(other: Any?) = other is CardSeries && other.version == version && other.count == count
    override fun hashCode() = version * 31 + count
}

/** Battery and range. Percentages and km are whole numbers; cell voltages in mV, the 12 V battery in tenths. */
data class CardBattery(
    val socPct: Int = NONE,
    val rangeKm: Int = NONE,
    /** The owner's recent consumption applied to the charge left ("at your driving"). */
    val rangeAtDrivingKm: Int = NONE,
    /** YES healthy, NO low, NONE unknown. */
    val aux12v: Int = NONE,
    val aux12vDeci: Int = NONE,
    val cellMinMv: Int = NONE,
    val cellMaxMv: Int = NONE,
    val packTempC: Int = NONE,
    val sohPct: Int = NONE,
    val phev: Boolean = false,
    val fuelPct: Int = NONE,
    val fuelRangeKm: Int = NONE,
    val charging: Boolean = false,
    val plugged: Boolean = false,
    /** A scheduled departure (minutes after midnight) the charge left should last until; NONE without one. */
    val departMin: Int = NONE,
    /**
     * lv2-fixmisc: the electric part of the range. [rangeKm] is the car's whole range: for a plug-in hybrid electric
     * plus fuel, which the battery card no longer shows as the battery's (it uses [rangeKm] less [fuelRangeKm] when
     * both are known, as the launcher's strip does, and this otherwise).
     */
    val elecRangeKm: Int = NONE,
)

/** The running (or last) charge. kW and kWh in tenths, money in hundredths, times in minutes after midnight. */
data class CardCharge(
    val active: Boolean = false,
    val plugged: Boolean = false,
    /** YES on a DC fast charger, NO on AC, NONE unknown. */
    val dc: Int = NONE,
    val socPct: Int = NONE,
    val targetPct: Int = NONE,
    /** The targets the car offers (the charge-target card's segments), ascending. */
    val targets: IntArray? = null,
    val kwDeci: Int = NONE,
    val peakKwDeci: Int = NONE,
    val minutesLeft: Int = NONE,
    val addedKwhDeci: Int = NONE,
    val addedKm: Int = NONE,
    val costCents: Int = NONE,
    val currency: String? = null,
    val pricePerKwhCents: Int = NONE,
    val startedMin: Int = NONE,
    val doneMin: Int = NONE,
    val batteryTempC: Int = NONE,
    /** Where: the charger or the place, as core knows it. */
    val site: String? = null,
    /** After the target: keep the cabin at this (tenths of °C), or NONE. */
    val keepCabinDeci: Int = NONE,
    /** "While you wait": climate running, the battery pre-heating, sentry armed. */
    val climateOn: Int = NONE,
    val batteryWarming: Int = NONE,
    val sentryArmed: Int = NONE,
) {
    override fun equals(other: Any?): Boolean {
        if (other !is CardCharge) return false
        return active == other.active && plugged == other.plugged && dc == other.dc && socPct == other.socPct &&
            targetPct == other.targetPct && targets.contentEquals(other.targets) &&
            kwDeci == other.kwDeci && peakKwDeci == other.peakKwDeci && minutesLeft == other.minutesLeft &&
            addedKwhDeci == other.addedKwhDeci && addedKm == other.addedKm && costCents == other.costCents &&
            currency == other.currency && pricePerKwhCents == other.pricePerKwhCents && startedMin == other.startedMin &&
            doneMin == other.doneMin && batteryTempC == other.batteryTempC && site == other.site &&
            keepCabinDeci == other.keepCabinDeci && climateOn == other.climateOn && batteryWarming == other.batteryWarming &&
            sentryArmed == other.sentryArmed
    }

    override fun hashCode(): Int = ((socPct * 31 + kwDeci) * 31 + minutesLeft) * 31 + addedKwhDeci
}

/** The last (or live) trip. Distances and energy in tenths; consumption in tenths of kWh/100 km. */
data class CardTrip(
    val live: Boolean = false,
    val kmDeci: Int = NONE,
    val minutes: Int = NONE,
    val kwh100Deci: Int = NONE,
    val kwhDeci: Int = NONE,
    val regenKwhDeci: Int = NONE,
    /** Wall-clock end of a finished trip; 0 while live or unknown. */
    val endedAtMs: Long = 0L,
    val endedMin: Int = NONE,
    /** 0 today, 1 yesterday, more for older; NONE unknown. */
    val endedDaysAgo: Int = NONE,
    val avgKmh: Int = NONE,
    val topKmh: Int = NONE,
    val costCents: Int = NONE,
    val currency: String? = null,
    val score: Int = NONE,
    val socStart: Int = NONE,
    val socEnd: Int = NONE,
    /** Consumption (or speed) along the trip, for the sparkline. */
    val spark: CardSeries? = null,
    /** The car's usual consumption, which the trip's own is judged by; NONE with too few trips yet. */
    val usualWhPerKm: Int = NONE,
    /** [YES]: a hybrid's engine ran, so the electric figures cover only part of the way; NONE unknown. */
    val engine: Int = NONE,
)

/** The drive figures that change slowly; speed and power arrive as samples. */
data class CardMotion(
    /** 1 P, 2 R, 3 N, 4 D (as the rails number them), NONE unknown. */
    val gear: Int = NONE,
    val ready: Int = NONE,
    val accSetKmh: Int = NONE,
    val accActive: Int = NONE,
    val speedLimitKmh: Int = NONE,
    val consumptionDeci: Int = NONE,
    val miles: Boolean = false,
)

/** Climate. Temperatures in tenths of °C; levels 0 off .. 3 (fan 0 .. 7); NONE where the car doesn't say. */
data class CardClimate(
    val on: Int = NONE,
    val auto: Int = NONE,
    val driverDeci: Int = NONE,
    val passengerDeci: Int = NONE,
    val cabinDeci: Int = NONE,
    val outsideDeci: Int = NONE,
    val fan: Int = NONE,
    val seatHeatDriver: Int = NONE,
    val seatHeatPassenger: Int = NONE,
    val seatVentDriver: Int = NONE,
    val seatVentPassenger: Int = NONE,
    val steering: Int = NONE,
    val defrostFront: Int = NONE,
    val defrostRear: Int = NONE,
    val recirc: Int = NONE,
    val sync: Int = NONE,
    /** The car is powered: settings other than switching off need it. */
    val powered: Int = NONE,
    /**
     * seatcaps: what the card's seat key works, the driver's seat: [SEAT_KEY_HEAT] (as before), [SEAT_KEY_VENT] (a car
     * whose seats ventilate but don't heat, or the owner's choice) or [SEAT_KEY_NONE] (no seat key).
     */
    val seatKey: Int = SEAT_KEY_HEAT,
    /**
     * seat-levels: the seat key's top level: 2 (off, low, high), or 3 where the driver's seat has a third level of the
     * key's function, as the car proved it.
     */
    val seatKeyTop: Int = 2,
) {
    companion object {
        const val SEAT_KEY_NONE = 0
        const val SEAT_KEY_HEAT = 1
        const val SEAT_KEY_VENT = 2
    }
}

/** What is playing. [positionMs] was the position at uptime [positionAtMs], moving at [speed] while [playing]. */
data class CardMedia(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    /** The player's name ("Spotify"), or the route ("Bluetooth"). */
    val source: String? = null,
    val bluetooth: Boolean = false,
    val playing: Boolean = false,
    val positionMs: Long = -1L,
    val positionAtMs: Long = 0L,
    val speed: Float = 1f,
    val durationMs: Long = -1L,
    /** Album art decoded near the size the cards draw it; null: the cards draw their own artwork. */
    val art: Bitmap? = null,
    val canPrev: Boolean = true,
    val canNext: Boolean = true,
    /** The player's package, for opening it. */
    val pkg: String? = null,
    /**
     * audiosrc: what kind of source plays (AudioSources' wire words: "radio", "dab", "bluetooth", "usb", "local",
     * "carplay", "androidauto", "app", "media"), for the source chip's glyph; null when the host doesn't say.
     */
    val sourceKind: String? = null,
    /** audiosrc: what the source tunes ("FM 101.3", a DAB station), shown when there is no track title (the radio). */
    val detail: String? = null,
    /** audiosrc: the host has an audio source picker: the source chip opens it ([CardAction.MEDIA_SOURCE]). */
    val sources: Boolean = false,
    /** The label of a second chip beside the source's ([CardAction.MEDIA_SOUND]); null: none. */
    val sound: String? = null,
)

/** Sentry and its latest event. */
data class CardSentry(
    val armed: Int = NONE,
    val eventsToday: Int = NONE,
    /** One of the rails' EVENT_* kinds (0 none, 1 motion, 2 person, 3 vehicle, 4 bike, 5 animal), or NONE. */
    val lastKind: Int = NONE,
    val lastMin: Int = NONE,
    /** The camera that saw it ("rear left"), when core names one. */
    val lastCamera: String? = null,
    val recording: Int = NONE,
    val clipSaved: Boolean = false,
    /** lv2-sentry: the latest event's recording id, when core names it: a tap opens that event's clip. */
    val eventId: String? = null,
    /**
     * lv2-sentry: a still of the latest event, decoded by the host off the main thread, one per event; null while it
     * loads or when core has none (the card draws its stand-in then). The host never recycles one it handed over.
     */
    val still: Bitmap? = null,
)

/** The next scheduled departure and what will be ready for it. */
data class CardDepart(
    val scheduled: Boolean = false,
    val minute: Int = NONE,
    val tomorrow: Boolean = false,
    /** The cabin pre-conditioned to (tenths of °C), or NONE when no climate is scheduled. */
    val cabinDeci: Int = NONE,
    val batteryWarm: Boolean = false,
    /** A charge scheduled to end in time, and its target. */
    val chargeScheduled: Boolean = false,
    val chargeTargetPct: Int = NONE,
)

/** Locks, doors, windows and boot, for the car-control tiles. */
data class CardBody(
    val locked: Int = NONE,
    /** The driver's door alone, when that is all the car reports; it picks the lock key's action. */
    val driverLocked: Int = NONE,
    /** [DOOR_FL] .. [DOOR_BONNET] bits that are open, among [doorsKnown]. */
    val doorsOpen: Int = 0,
    val doorsKnown: Int = 0,
    val bootOpen: Int = NONE,
    /** 0 closed, 1 vented, 2 open, NONE unknown. */
    val windows: Int = NONE,
    val mirrorsFolded: Int = NONE,
    /** The car is moving: some controls rest. */
    val moving: Boolean = false,
    /** YES in P, NO in D, R or N: the car's own controls (locks, boot, windows, lights) wait for P. NONE unknown. */
    val parked: Int = NONE,
    /** The charge port's flap. */
    val chargePortOpen: Int = NONE,
) {
    /** The body controls rest: the car is out of P, or moving. */
    val resting: Boolean get() = moving || parked == NO

    companion object {
        // doorsOpen and doorsKnown bits, as the rails number them (by physical position)
        const val DOOR_FL = 1
        const val DOOR_FR = 1 shl 1
        const val DOOR_RL = 1 shl 2
        const val DOOR_RR = 1 shl 3
        const val DOOR_BONNET = 1 shl 4
    }
}

/** One person to call. */
data class CardContact(val name: String, val number: String, val label: String? = null)

/** One call. [kind] 1 incoming, 2 outgoing, 3 missed; [atMs] wall clock. */
data class CardCall(val name: String?, val number: String, val kind: Int, val atMs: Long)

/** Calls and favourites, and whether a phone is connected. */
data class CardPhone(
    val connected: Int = NONE,
    val device: String? = null,
    val favourites: List<CardContact> = emptyList(),
    val recents: List<CardCall> = emptyList(),
    /** False until the owner allows the launcher to read calls. */
    val permitted: Boolean = true,
)

/** One destination. [kind] 0 recent, 1 home, 2 work, 3 saved. */
data class CardPlace(val name: String, val detail: String?, val kind: Int, val query: String)

/** Where to: destinations and the navigation app. */
data class CardPlaces(
    val places: List<CardPlace> = emptyList(),
    /** The navigation app's name, or null when none is installed. */
    val navApp: String? = null,
)

/** The guidance of the navigation app, while it navigates. */
data class CardNav(
    val active: Boolean = false,
    val distanceM: Int = NONE,
    val instruction: String? = null,
    val destination: String? = null,
    val etaMin: Int = NONE,
    val remainMin: Int = NONE,
    val remainKmDeci: Int = NONE,
)

/** An app tile's app. */
data class CardApp(val label: String, val icon: Bitmap?, val running: Boolean = false, val installed: Boolean = true)

/** The apps the app tiles show, by package. */
data class CardApps(val apps: Map<String, CardApp> = emptyMap())
