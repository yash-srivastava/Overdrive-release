package com.overdrive.glasskit.card

/**
 * Something a card asks its host to do: a car command, a media key, a call, a destination, an app. The host maps
 * it onto its own paths (the launcher onto core's rails commands and the apps it can start) and reports the
 * outcome. [arg] and [arg2] are small numbers, [value] a measurement, [text] a number to dial, a destination or a
 * package. One is allocated per tap.
 */
class CardAction(val type: Int, val arg: Int = 0, val arg2: Int = 0, val value: Float = Float.NaN, val text: String? = null) {
    override fun toString() = "CardAction(${name(type)} $arg/$arg2 $value ${text ?: ""})"

    /**
     * Car values: the car's own words for how it ended, as the host heard them before its outcome ("Climate is off"),
     * for a Car control tile to say instead of its own; null when there are none.
     */
    var reply: String? = null

    /**
     * It changes the car (or what OverDrive does with it), so it goes through core: the body, the climate, charging and
     * Sentry, a shortcut's automation, a saved seat position. While the car's readings aren't live such an action is
     * refused in place and never sent, nor sent later ([CardOutcome.WAITING]). Opening an app or a page, media keys, a
     * call and the cards' own settings go as usual.
     */
    val toCar: Boolean get() = toCar(type)

    companion object {
        // car: lock and body
        const val LOCK = 1
        const val UNLOCK = 2
        const val TRUNK_OPEN = 3
        const val TRUNK_CLOSE = 4
        const val WINDOWS_CLOSE = 5
        const val WINDOWS_VENT = 6
        const val FIND_CAR = 7
        const val FLASH_LIGHTS = 8

        // climate: [arg] 1 on / 0 off unless said otherwise
        const val CLIMATE_POWER = 20
        /** [arg] the signed fan step. */
        const val FAN_STEP = 21
        /** [arg] zone (0 both, 1 driver, 2 passenger), [value] the signed step in °C. */
        const val TEMP_STEP = 22
        /** [arg] seat (0 driver, 1 passenger), [arg2] level 0..2. */
        const val SEAT_HEAT = 23
        const val STEERING_HEAT = 24
        /** [arg] 0 front / 1 rear, [arg2] 1 on / 0 off. */
        const val DEFROST = 25
        const val RECIRC = 26
        const val AUTO = 27
        /** [arg] the fan level, 1..7: absolute, so the latest of rapid taps can go out alone. */
        const val FAN_SET = 28
        /** seatcaps: [arg] seat (0 driver, 1 passenger), [arg2] ventilation level 0..2. */
        const val SEAT_VENT = 29

        // charging and sentry
        /** [arg] the charge limit in percent. */
        const val CHARGE_TARGET = 40
        const val BATTERY_WARM = 41
        const val SENTRY = 42

        // media
        const val MEDIA_PLAY_PAUSE = 60
        const val MEDIA_NEXT = 61
        const val MEDIA_PREV = 62
        /** Opens the player ([text] its package, or null for the default one). */
        const val MEDIA_OPEN = 63
        /** audiosrc: opens the host's audio source picker (the Music card's source chip). */
        const val MEDIA_SOURCE = 64
        /** The Music card's second chip ([CardMedia.sound]). */
        const val MEDIA_SOUND = 65

        // phone, places, apps
        /** Calls [text]. */
        const val DIAL = 80
        const val OPEN_PHONE = 81
        /** Navigates to [text] (an address or "lat,lng"). */
        const val NAVIGATE = 82
        const val OPEN_NAV = 83
        /** Launches package [text]. */
        const val LAUNCH = 84
        /**
         * Opens one of the core app's pages, named by [text] ("sentry", "trips", "battery", "charging", "climate");
         * lv2-sentry: "sentry:<event id>" opens that Sentry event's clip.
         */
        const val OPEN_CORE = 85
        /** Asks the owner to allow something the card needs ([text] names it: "calls", "media"). */
        const val GRANT = 86

        // shortcuts and seats
        /** Runs automation [text] in shortcut slot [arg]. */
        const val RUN_SHORTCUT = 100
        /** Moves the seat to saved position [text]. */
        const val APPLY_SEAT = 101
        /** lv2-fixmisc: lets the owner pick (or remove) the automation of shortcut slot [arg]. */
        const val EDIT_SHORTCUT = 102
        /** lv2-fixmisc: the owner taps the Tyres card's unit: show pressures in the next unit. */
        const val TYRE_UNIT = 103

        /**
         * Car controls: runs control [text] (com.overdrive.glasskit.car.CarControls' id) with [arg] (a toggle's 1 or 0, a
         * cycle's option index, a step's notches or target), through core.
         */
        const val CONTROL = 110

        /** See [CardAction.toCar]. */
        fun toCar(type: Int): Boolean = when (type) {
            LOCK, UNLOCK, TRUNK_OPEN, TRUNK_CLOSE, WINDOWS_CLOSE, WINDOWS_VENT, FIND_CAR, FLASH_LIGHTS,
            CLIMATE_POWER, FAN_STEP, TEMP_STEP, SEAT_HEAT, SEAT_VENT, STEERING_HEAT, DEFROST, RECIRC, AUTO, FAN_SET,
            CHARGE_TARGET, BATTERY_WARM, SENTRY, RUN_SHORTCUT, APPLY_SEAT, CONTROL -> true
            else -> false
        }

        fun name(type: Int): String = when (type) {
            LOCK -> "lock"; UNLOCK -> "unlock"; TRUNK_OPEN -> "trunk-open"; TRUNK_CLOSE -> "trunk-close"
            WINDOWS_CLOSE -> "windows-close"; WINDOWS_VENT -> "windows-vent"; FIND_CAR -> "find-car"; FLASH_LIGHTS -> "flash"
            CLIMATE_POWER -> "climate-power"; FAN_STEP -> "fan-step"; FAN_SET -> "fan-set"; TEMP_STEP -> "temp-step"; SEAT_HEAT -> "seat-heat"; SEAT_VENT -> "seat-vent"
            STEERING_HEAT -> "steering-heat"; DEFROST -> "defrost"; RECIRC -> "recirc"; AUTO -> "auto"
            CHARGE_TARGET -> "charge-target"; BATTERY_WARM -> "battery-warm"; SENTRY -> "sentry"
            MEDIA_PLAY_PAUSE -> "play-pause"; MEDIA_NEXT -> "next"; MEDIA_PREV -> "prev"; MEDIA_OPEN -> "open-player"; MEDIA_SOURCE -> "audio-source"; MEDIA_SOUND -> "sound"
            DIAL -> "dial"; OPEN_PHONE -> "open-phone"; NAVIGATE -> "navigate"; OPEN_NAV -> "open-nav"; LAUNCH -> "launch"
            OPEN_CORE -> "open-core"; GRANT -> "grant"; RUN_SHORTCUT -> "shortcut"; APPLY_SEAT -> "seat-position"; EDIT_SHORTCUT -> "edit-shortcut"; TYRE_UNIT -> "tyre-unit"
            CONTROL -> "control"
            else -> "action-$type"
        }
    }
}

/** How an action went, as the host reports it. */
enum class CardOutcome {
    /** Core took it; the outcome follows. */
    REQUESTED,
    /** The car's state read back as asked, or it accepted an action with nothing to read. */
    CONFIRMED,
    /** It did not happen: refused, failed, or the state did not change in time. */
    REVERTED,
    /** Nothing can carry it out here (no route, no app). */
    UNSUPPORTED,
    /** No connection to the car right now. */
    UNAVAILABLE,
    /** Car controls: the car's driving gate refused it (it waits for P). */
    BLOCKED,
    /** Car controls: a Launcher Mode locks it (the host said which). */
    LOCKED,
    /**
     * Not sent: the car's readings aren't live (the host waits for core). Nothing goes out now or later; the card says
     * so in place, gently.
     */
    WAITING,
}

/** A host's side of the cards' controls. Main thread; [done] is called on the main thread, REQUESTED first when it applies. */
fun interface GlassCardActions {
    fun act(action: CardAction, done: (CardOutcome) -> Unit)
}
