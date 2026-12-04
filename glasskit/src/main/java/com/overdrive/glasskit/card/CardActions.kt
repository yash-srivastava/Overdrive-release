package com.overdrive.glasskit.card

/**
 * Something a card asks its host to do: a car command, a media key, a call, a destination, an app. The host maps
 * it onto its own paths (the launcher onto core's rails commands and the apps it can start) and reports the
 * outcome. [arg] and [arg2] are small numbers, [value] a measurement, [text] a number to dial, a destination or a
 * package. One is allocated per tap.
 */
class CardAction(val type: Int, val arg: Int = 0, val arg2: Int = 0, val value: Float = Float.NaN, val text: String? = null) {
    override fun toString() = "CardAction(${name(type)} $arg/$arg2 $value ${text ?: ""})"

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

        fun name(type: Int): String = when (type) {
            LOCK -> "lock"; UNLOCK -> "unlock"; TRUNK_OPEN -> "trunk-open"; TRUNK_CLOSE -> "trunk-close"
            WINDOWS_CLOSE -> "windows-close"; WINDOWS_VENT -> "windows-vent"; FIND_CAR -> "find-car"; FLASH_LIGHTS -> "flash"
            CLIMATE_POWER -> "climate-power"; FAN_STEP -> "fan-step"; FAN_SET -> "fan-set"; TEMP_STEP -> "temp-step"; SEAT_HEAT -> "seat-heat"
            STEERING_HEAT -> "steering-heat"; DEFROST -> "defrost"; RECIRC -> "recirc"; AUTO -> "auto"
            CHARGE_TARGET -> "charge-target"; BATTERY_WARM -> "battery-warm"; SENTRY -> "sentry"
            MEDIA_PLAY_PAUSE -> "play-pause"; MEDIA_NEXT -> "next"; MEDIA_PREV -> "prev"; MEDIA_OPEN -> "open-player"
            DIAL -> "dial"; OPEN_PHONE -> "open-phone"; NAVIGATE -> "navigate"; OPEN_NAV -> "open-nav"; LAUNCH -> "launch"
            OPEN_CORE -> "open-core"; GRANT -> "grant"; RUN_SHORTCUT -> "shortcut"; APPLY_SEAT -> "seat-position"; EDIT_SHORTCUT -> "edit-shortcut"; TYRE_UNIT -> "tyre-unit"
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
}

/** A host's side of the cards' controls. Main thread; [done] is called on the main thread, REQUESTED first when it applies. */
fun interface GlassCardActions {
    fun act(action: CardAction, done: (CardOutcome) -> Unit)
}
