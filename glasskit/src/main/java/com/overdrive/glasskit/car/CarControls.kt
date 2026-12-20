package com.overdrive.glasskit.car

import androidx.annotation.StringRes
import com.overdrive.glasskit.R
import com.overdrive.glasskit.car.CarSignals.Option

/**
 * The vehicle controls a Home "Car control" tile can carry, each one of the automation actions that makes sense as a
 * tap (core runs it through that action's own path, so every safety check an automation meets applies). Ids are a
 * layout's wire (`control:<id>`) and never change once shipped.
 *
 * - [Kind.TAP] does one thing ([Control.state] says when it is done, e.g. Locked).
 * - [Kind.TOGGLE] turns its [Control.state] (a [CarSignals] yes/no reading) on (arg 1) or off (0); without a state the
 *   tile flips from what it last asked.
 * - [Kind.CYCLE] picks one of its [Control.options] (arg: the option's index), the next one per tap.
 * - [Kind.STEP] moves a number: by notches ([Control.relative], arg ±1) or to a target (arg the value).
 *
 * Risky directions need a hold ([Control.holdOn], [Control.holdOff]): unlocking, opening or venting windows, anything
 * that moves (the boot, the sunroof and sunshade, the mirrors) and the horn. [Control.lock] is the Launcher Modes lock
 * that covers it. Pure data: it also runs in the daemon.
 */
object CarControls {
    enum class Kind { TAP, TOGGLE, CYCLE, STEP }

    /** Which Launcher Modes lock covers a control: the car's controls, the climate, OverDrive's own, or none (safety). */
    enum class Lock { CAR, CLIMATE, OVERDRIVE, NEVER }

    /** A tile's glyph ([com.overdrive.glasskit.card.ControlFace] draws them). */
    enum class Icon {
        LOCK, UNLOCK, WINDOW, SUNROOF, BOOT, MIRROR, CHILD_LOCK, FLASH, FIND, HAZARD, LIGHT, AMBIENT, POWER, TEMP, FAN,
        AUTO, SYNC, RECIRC, DEFROST_FRONT, DEFROST_REAR, PURIFY, SNOW, STEERING, SEAT_HEAT, SEAT_VENT, DRIVE, REGEN,
        PLUG, BOLT, CLOCK, PHONE, SENTRY,
    }

    enum class Group(@StringRes val labelRes: Int) {
        BODY(R.string.cc_group_body),
        LIGHTS(R.string.cc_group_lights),
        CLIMATE(R.string.cc_group_climate),
        SEATS(R.string.cc_group_seats),
        DRIVING(R.string.cc_group_driving),
        CHARGING(R.string.cc_group_charging),
        SECURITY(R.string.cc_group_security),
    }

    class Control internal constructor(
        val id: String,
        val group: Group,
        @StringRes val labelRes: Int,
        val icon: Icon,
        val kind: Kind,
        /** The [CarSignals] key that shows its live state, or null when the car can't say. */
        val state: String?,
        /** A [Kind.CYCLE]'s choices: the action's own words, and their labels. */
        val options: List<Option>,
        /** A [Kind.STEP]'s range and step; [relative]: arg is ±notches, else the target. */
        val min: Int,
        val max: Int,
        val step: Int,
        val relative: Boolean,
        /** Turning it on (a TAP's press, a TOGGLE's on, any CYCLE or STEP change) needs a hold. */
        val holdOn: Boolean,
        /** A TOGGLE's off needs a hold. */
        val holdOff: Boolean,
        val lock: Lock,
        /** It moves a part of the car or sounds the horn: core refuses it while driving (motion safety). */
        val parkedOnly: Boolean,
        /** Only a plug-in hybrid has it. */
        val hybrid: Boolean,
        /**
         * seat-levels: how many of a [Kind.CYCLE]'s [options] every car takes, the first ones; the rest only a car that
         * has them ([com.overdrive.glasskit.card.CardControls.more]: a seat with a third level).
         */
        val usual: Int = options.size,
    ) {
        /** Whether sending [arg] needs a hold. */
        fun needsHold(arg: Int): Boolean = if (kind == Kind.TOGGLE && arg == 0) holdOff else holdOn

        override fun toString() = id
    }

    private fun tap(id: String, group: Group, label: Int, icon: Icon, state: String? = null, hold: Boolean = false,
                    lock: Lock = Lock.CAR, parked: Boolean = false) =
        Control(id, group, label, icon, Kind.TAP, state, emptyList(), 0, 0, 0, false, hold, false, lock, parked, false)

    private fun toggle(id: String, group: Group, label: Int, icon: Icon, state: String?, holdOn: Boolean = false,
                       holdOff: Boolean = false, lock: Lock = Lock.CAR, parked: Boolean = false, hybrid: Boolean = false) =
        Control(id, group, label, icon, Kind.TOGGLE, state, emptyList(), 0, 1, 1, false, holdOn, holdOff, lock, parked, hybrid)

    private fun cycle(id: String, group: Group, label: Int, icon: Icon, state: String?, vararg options: Option,
                      lock: Lock = Lock.CAR, hybrid: Boolean = false, usual: Int = options.size) =
        Control(id, group, label, icon, Kind.CYCLE, state, options.toList(), 0, options.size - 1, 1, false, false, false,
            lock, false, hybrid, usual)

    private fun step(id: String, group: Group, label: Int, icon: Icon, state: String?, min: Int, max: Int, step: Int,
                     relative: Boolean, lock: Lock) =
        Control(id, group, label, icon, Kind.STEP, state, emptyList(), min, max, step, relative, false, false, lock, false, false)

    private fun o(value: String, label: Int) = Option(value, label)

    private val OFF_LOW_HIGH = arrayOf(o("off", R.string.cv_w_off), o("low", R.string.cv_w_low), o("high", R.string.cv_w_high))
    /** seat-levels: max is a seat's third level, offered only where the seat has one ([Control.usual] 3). */
    private val SEAT_LEVELS = arrayOf(*OFF_LOW_HIGH, o("max", R.string.cv_w_max))

    val ALL: List<Control> = listOf(
        // ── Doors & windows ──────────────────────────────────────────────────────────────────────────────────────
        toggle("locks", Group.BODY, R.string.cc_locks, Icon.LOCK, "locked", holdOff = true, parked = true),
        tap("lock", Group.BODY, R.string.cc_lock, Icon.LOCK, "locked", parked = true),
        tap("unlock", Group.BODY, R.string.cc_unlock, Icon.UNLOCK, hold = true, parked = true),
        tap("windows_close", Group.BODY, R.string.cc_windows_close, Icon.WINDOW),
        tap("windows_vent", Group.BODY, R.string.cc_windows_vent, Icon.WINDOW, hold = true),
        tap("windows_open", Group.BODY, R.string.cc_windows_open, Icon.WINDOW, hold = true),
        toggle("sunroof", Group.BODY, R.string.cc_sunroof, Icon.SUNROOF, "sunroof_open", holdOn = true, holdOff = true),
        toggle("sunshade", Group.BODY, R.string.cc_sunshade, Icon.SUNROOF, "sunshade_open", holdOn = true, holdOff = true),
        toggle("boot", Group.BODY, R.string.cc_boot, Icon.BOOT, "boot", holdOn = true, holdOff = true, parked = true),
        toggle("mirrors", Group.BODY, R.string.cc_mirrors, Icon.MIRROR, "mirrors_folded", holdOn = true, holdOff = true, parked = true),
        toggle("child_lock", Group.BODY, R.string.cc_child_lock, Icon.CHILD_LOCK, null),

        // ── Lights ───────────────────────────────────────────────────────────────────────────────────────────────
        tap("flash", Group.LIGHTS, R.string.cc_flash, Icon.FLASH, parked = true),
        tap("find_car", Group.LIGHTS, R.string.cc_find_car, Icon.FIND, hold = true, parked = true),
        toggle("hazard", Group.LIGHTS, R.string.cc_hazard, Icon.HAZARD, "hazard_lights", lock = Lock.NEVER),
        toggle("drl", Group.LIGHTS, R.string.cc_drl, Icon.LIGHT, "drl"),
        cycle("headlights", Group.LIGHTS, R.string.cc_headlights, Icon.LIGHT, null,
            o("auto", R.string.cv_w_auto), o("low_beam", R.string.cc_w_low_beam), o("parking", R.string.cc_w_parking),
            o("off", R.string.cv_w_off)),
        toggle("ambient_light", Group.LIGHTS, R.string.cc_ambient_light, Icon.AMBIENT, "ambient_light"),

        // ── Climate ──────────────────────────────────────────────────────────────────────────────────────────────
        toggle("climate", Group.CLIMATE, R.string.cc_climate, Icon.POWER, "climate_on", lock = Lock.CLIMATE),
        step("temperature", Group.CLIMATE, R.string.cc_temperature, Icon.TEMP, "ac_setpoint", -1, 1, 1, true, Lock.CLIMATE),
        step("fan", Group.CLIMATE, R.string.cc_fan, Icon.FAN, "fan_level", -1, 1, 1, true, Lock.CLIMATE),
        toggle("climate_auto", Group.CLIMATE, R.string.cc_climate_auto, Icon.AUTO, "climate_auto", lock = Lock.CLIMATE),
        toggle("sync", Group.CLIMATE, R.string.cc_sync, Icon.SYNC, "sync", lock = Lock.CLIMATE),
        toggle("recirculation", Group.CLIMATE, R.string.cc_recirculation, Icon.RECIRC, "recirculation", lock = Lock.CLIMATE),
        toggle("defrost_front", Group.CLIMATE, R.string.cc_defrost_front, Icon.DEFROST_FRONT, "defrost_front", lock = Lock.NEVER),
        toggle("defrost_rear", Group.CLIMATE, R.string.cc_defrost_rear, Icon.DEFROST_REAR, "defrost_rear", lock = Lock.NEVER),
        toggle("steering_heat", Group.CLIMATE, R.string.cc_steering_heat, Icon.STEERING, "steering_heat", lock = Lock.CLIMATE),
        toggle("air_purifier", Group.CLIMATE, R.string.cc_air_purifier, Icon.PURIFY, null, lock = Lock.CLIMATE),
        toggle("max_cooling", Group.CLIMATE, R.string.cc_max_cooling, Icon.SNOW, null, lock = Lock.CLIMATE),
        toggle("fan_only", Group.CLIMATE, R.string.cc_fan_only, Icon.FAN, null, lock = Lock.CLIMATE),

        // ── Seats ────────────────────────────────────────────────────────────────────────────────────────────────
        cycle("seat_heat_driver", Group.SEATS, R.string.cc_seat_heat_driver, Icon.SEAT_HEAT, "seat_heat_driver", *SEAT_LEVELS, lock = Lock.CLIMATE,
            usual = 3),
        cycle("seat_heat_passenger", Group.SEATS, R.string.cc_seat_heat_passenger, Icon.SEAT_HEAT, "seat_heat_passenger", *SEAT_LEVELS, lock = Lock.CLIMATE,
            usual = 3),
        cycle("seat_vent_driver", Group.SEATS, R.string.cc_seat_vent_driver, Icon.SEAT_VENT, "seat_vent_driver", *SEAT_LEVELS, lock = Lock.CLIMATE,
            usual = 3),
        cycle("seat_vent_passenger", Group.SEATS, R.string.cc_seat_vent_passenger, Icon.SEAT_VENT, "seat_vent_passenger", *SEAT_LEVELS, lock = Lock.CLIMATE,
            usual = 3),

        // ── Driving ──────────────────────────────────────────────────────────────────────────────────────────────
        cycle("drive_mode", Group.DRIVING, R.string.cc_drive_mode, Icon.DRIVE, "drive_mode",
            o("normal", R.string.cv_w_normal), o("eco", R.string.cv_w_eco), o("sport", R.string.cv_w_sport), o("snow", R.string.cv_w_snow)),
        cycle("powertrain_mode", Group.DRIVING, R.string.cc_powertrain_mode, Icon.BOLT, "powertrain_mode",
            o("ev", R.string.cv_w_ev), o("hev", R.string.cv_w_hev), hybrid = true),
        cycle("regen_level", Group.DRIVING, R.string.cc_regen_level, Icon.REGEN, "regen_level",
            o("standard", R.string.cv_w_standard), o("high", R.string.cv_w_high)),
        cycle("steering_feel", Group.DRIVING, R.string.cc_steering_feel, Icon.STEERING, null,
            o("comfort", R.string.cc_w_comfort), o("sport", R.string.cv_w_sport)),

        // ── Charging ─────────────────────────────────────────────────────────────────────────────────────────────
        tap("start_charging", Group.CHARGING, R.string.cc_start_charging, Icon.PLUG, "is_charging"),
        step("charge_limit", Group.CHARGING, R.string.cc_charge_limit, Icon.BOLT, "charge_limit", 50, 100, 5, false, Lock.CAR),
        toggle("smart_charging", Group.CHARGING, R.string.cc_smart_charging, Icon.CLOCK, null),
        toggle("phone_charger", Group.CHARGING, R.string.cc_phone_charger, Icon.PHONE, null),

        // ── Security ─────────────────────────────────────────────────────────────────────────────────────────────
        toggle("sentry", Group.SECURITY, R.string.cc_sentry, Icon.SENTRY, "sentry_armed", lock = Lock.OVERDRIVE),
    )

    private val byId: Map<String, Control> = ALL.associateBy { it.id }

    /** The control [id] names, or null for one this catalog doesn't know. */
    fun of(id: String?): Control? = if (id == null) null else byId[id]

    /** The id of a control: lowercase, digits, `_` and `.`, as a layout's keys ([CarSignals.KEY]). */
    fun validId(id: String?): Boolean = id != null && CarSignals.KEY.matches(id)
}
