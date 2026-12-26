package com.overdrive.glasskit.car

import androidx.annotation.StringRes
import com.overdrive.glasskit.R

/**
 * The car readings a Home "Car value" tile can show, one entry per reading: every vehicle reading the automations know
 * (their conditions, with each area, side, seat or type), the Widget Builder's catalog ([BUILDER_KEYS], whose keys,
 * units and ranges stay as they were) and the states the "Car control" tiles show. The single source of truth: the
 * launcher's picker and tiles, core's reads ([Signal.auto]) and the Widget Builder's list
 * ([com.overdrive.app.overlay.glass.CustomSignals]) all come from it.
 *
 * Keys are a layout's wire (`value:<key>`), so they never change once shipped. Values are in the catalog's own unit
 * ([Unit]: metric, °C); a tile converts to the units the car shows. Pure data: it also runs in the daemon.
 */
object CarSignals {
    enum class Type { NUMBER, BOOL, ENUM, TEXT }

    /**
     * How core gets a reading while a tile shows it: [EVENT] core's publisher pushes it (a car callback, an edge, the
     * telemetry snapshot), with no read of its own for the tile; [LIVE] a read while shown, at most once a second;
     * [SLOW] a read while shown, at most every 30 s. A [Source.HOME] reading comes with the launcher's own car feed.
     */
    enum class Rate { EVENT, LIVE, SLOW }

    /** [HOME]: the launcher's own car feed has the reading (no work in core for it); [CORE]: only core has it. */
    enum class Source { HOME, CORE }

    /** The catalog's units; [wire] is the Widget Builder's unit string. Temperatures °C, distances km, speeds km/h. */
    enum class Unit(val wire: String) {
        NONE(""), PERCENT("%"), KM("km"), KMH("km/h"), CELSIUS("°C"), KW("kW"), KWH("kWh"), MIN("min"), RPM("rpm"),
        M("m"), CM("cm"), DEG("°"), G("g"), VOLT("V"), BAR("bar"), KPA("kPa"), UGM3("µg/m³"), CURRENCY("currency"),
        WH_KM("Wh/km"),
    }

    /** The picker's groups, in its order. */
    enum class Group(@StringRes val labelRes: Int) {
        BATTERY(R.string.cv_group_battery),
        CHARGING(R.string.cv_group_charging),
        DRIVING(R.string.cv_group_driving),
        CLIMATE(R.string.cv_group_climate),
        SEATS(R.string.cv_group_seats),
        BODY(R.string.cv_group_body),
        LIGHTS(R.string.cv_group_lights),
        TYRES(R.string.cv_group_tyres),
        SAFETY(R.string.cv_group_safety),
        ROAD(R.string.cv_group_road),
        TRIP(R.string.cv_group_trip),
        SECURITY(R.string.cv_group_security),
        CONNECTIONS(R.string.cv_group_connections),
        OUTSIDE(R.string.cv_group_outside),
    }

    /** One of an [Type.ENUM]'s values: its wire [value] (the automation's word, or a number) and its label. */
    /**
     * One word of a [Type.ENUM] reading and its label. seat-levels: [homeOnly] for a word only the launcher's own
     * reading says ([Source.HOME]) and core's automations don't (a seat's third level, which they call high).
     */
    class Option(val value: String, @StringRes val labelRes: Int, val homeOnly: Boolean = false) {
        override fun toString() = value
    }

    class Signal internal constructor(
        val key: String,
        val group: Group,
        @StringRes val labelRes: Int,
        val unit: Unit,
        val type: Type,
        val min: Double,
        val max: Double,
        val step: Double,
        /** An [Type.ENUM]'s values in order; empty for the other types. */
        val options: List<Option>,
        /** A [Type.BOOL]'s automation words for yes and no ("open", "closed"); null where it has none. */
        val onWord: String?,
        val offWord: String?,
        /** A [Type.BOOL]'s words for yes and no as a tile says them ("Open", "Closed"). */
        @StringRes val yesRes: Int,
        @StringRes val noRes: Int,
        val rate: Rate,
        val source: Source,
        /** The automation signal address (`doorState:area=driver`, the `${signal:…}` form), or null. */
        val auto: String?,
        /** An automation number times this is the reading in [unit] (decivolts to volts: 0.1). */
        val autoScale: Double,
        val flags: Int,
    ) {
        /** Personal: hidden while a Launcher Mode hides personal data. */
        val personal: Boolean get() = flags and PERSONAL != 0
        /** Only a plug-in hybrid has it. */
        val hybrid: Boolean get() = flags and HYBRID != 0
        /** A control's state the launcher already has, not an automation reading. */
        val controlState: Boolean get() = flags and CONTROL_STATE != 0

        /** The option whose wire value is [value] (a word, or a number written whole), or null. */
        fun option(value: Any?): Option? {
            if (value == null || options.isEmpty()) return null
            val s = when (value) {
                is Double -> if (value == Math.rint(value) && !value.isInfinite()) value.toLong().toString() else value.toString()
                is Float -> if (value == Math.rint(value.toDouble()).toFloat()) value.toLong().toString() else value.toString()
                is Number -> value.toString()
                else -> value.toString()
            }
            for (o in options) if (o.value == s) return o
            return null
        }

        override fun toString() = key
    }

    const val PERSONAL = 1
    const val HYBRID = 1 shl 1
    const val CONTROL_STATE = 1 shl 2

    /** A layout's key: lowercase, digits, `_` and `.`, 2..49 characters, starting with a letter. */
    val KEY = Regex("^[a-z][a-z0-9_.]{1,48}$")

    // ── builders ────────────────────────────────────────────────────────────────────────────────────────────────

    private fun num(key: String, group: Group, label: Int, unit: Unit, min: Double, max: Double, step: Double,
                    source: Source, auto: String? = null, rate: Rate = Rate.EVENT, scale: Double = 1.0, flags: Int = 0) =
        Signal(key, group, label, unit, Type.NUMBER, min, max, step, emptyList(), null, null, 0, 0, rate, source, auto,
            scale, flags)

    private fun bool(key: String, group: Group, label: Int, yes: Int, no: Int, source: Source, auto: String? = null,
                     on: String? = if (auto != null) "on" else null, off: String? = if (auto != null) "off" else null,
                     rate: Rate = Rate.EVENT, flags: Int = 0) =
        Signal(key, group, label, Unit.NONE, Type.BOOL, 0.0, 1.0, 1.0, emptyList(), on, off, yes, no, rate, source, auto,
            1.0, flags)

    private fun choice(key: String, group: Group, label: Int, source: Source, auto: String?, vararg options: Option,
                       rate: Rate = Rate.EVENT, flags: Int = 0) =
        Signal(key, group, label, Unit.NONE, Type.ENUM, 0.0, (options.size - 1).toDouble(), 1.0, options.toList(), null,
            null, 0, 0, rate, source, auto, 1.0, flags)

    private fun text(key: String, group: Group, label: Int, auto: String, flags: Int = 0) =
        Signal(key, group, label, Unit.NONE, Type.TEXT, 0.0, 0.0, 0.0, emptyList(), null, null, 0, 0, Rate.EVENT,
            Source.CORE, auto, 1.0, flags)

    private fun o(value: String, label: Int) = Option(value, label)

    private val HOME = Source.HOME
    private val CORE = Source.CORE

    // shared option lists
    private val OFF_LOW_HIGH = arrayOf(o("off", R.string.cv_w_off), o("low", R.string.cv_w_low), o("high", R.string.cv_w_high))
    /**
     * seat-levels: a seat's heating or ventilation: off, low, high, and max on a seat with a third level (the launcher's
     * word; the automations call it high).
     */
    private val SEAT_LEVELS = arrayOf(*OFF_LOW_HIGH, Option("max", R.string.cv_w_max, homeOnly = true))
    private val LOW_NORMAL = arrayOf(o("low", R.string.cv_w_low), o("normal", R.string.cv_w_normal))
    private val NEAR_AWAY = arrayOf(o("near", R.string.cv_w_near), o("away", R.string.cv_w_away), o("unknown", R.string.cv_w_unknown))

    val ALL: List<Signal> = listOf(
        // ── Battery ──────────────────────────────────────────────────────────────────────────────────────────────
        num("soc", Group.BATTERY, R.string.cv_soc, Unit.PERCENT, 0.0, 100.0, 1.0, HOME, "batteryLevel"),
        num("ev_range_km", Group.BATTERY, R.string.cv_ev_range_km, Unit.KM, 0.0, 1000.0, 1.0, HOME),
        // a plug-in hybrid's car figure is electric plus fuel: the automations' range is the electric part
        num("electric_range_km", Group.BATTERY, R.string.cv_electric_range_km, Unit.KM, 0.0, 1000.0, 1.0, HOME, "estimatedRange", flags = HYBRID),
        num("calibrated_range_km", Group.BATTERY, R.string.cv_calibrated_range_km, Unit.KM, 0.0, 1500.0, 1.0, HOME),
        num("fuel_pct", Group.BATTERY, R.string.cv_fuel_pct, Unit.PERCENT, 0.0, 100.0, 1.0, HOME, "fuelLevel", flags = HYBRID),
        bool("is_phev", Group.BATTERY, R.string.cv_is_phev, R.string.cv_w_yes, R.string.cv_w_no, HOME),
        num("battery_soh", Group.BATTERY, R.string.cv_battery_soh, Unit.PERCENT, 0.0, 100.0, 1.0, HOME, "batterySoh"),
        num("battery_temp", Group.BATTERY, R.string.cv_battery_temp, Unit.CELSIUS, -40.0, 90.0, 1.0, HOME),
        bool("battery_preheat", Group.BATTERY, R.string.cv_battery_preheat, R.string.cv_w_on, R.string.cv_w_off, HOME),
        num("aux_12v_v", Group.BATTERY, R.string.cv_aux_12v_v, Unit.VOLT, 9.0, 16.0, 0.1, HOME, "aux12vVoltage", scale = 0.1),
        choice("aux_12v_state", Group.BATTERY, R.string.cv_aux_12v_state, CORE, "aux12vBattery", *LOW_NORMAL),
        choice("key_battery", Group.BATTERY, R.string.cv_key_battery, CORE, "keyBattery", *LOW_NORMAL),
        choice("powertrain_mode", Group.BATTERY, R.string.cv_powertrain_mode, CORE, "powertrainMode",
            o("ev", R.string.cv_w_ev), o("force_ev", R.string.cv_w_force_ev), o("hev", R.string.cv_w_hev),
            o("fuel", R.string.cv_w_fuel), o("keep", R.string.cv_w_keep), flags = HYBRID),

        // ── Charging ─────────────────────────────────────────────────────────────────────────────────────────────
        bool("is_charging", Group.CHARGING, R.string.cv_is_charging, R.string.cv_w_charging, R.string.cv_w_not_charging, HOME, "chargingState"),
        num("charge_power", Group.CHARGING, R.string.cv_charge_power, Unit.KW, 0.0, 350.0, 0.1, HOME, "chargingPower"),
        // the charge limit core can set (its charge cap); a plug-in hybrid's SOC target is the automations' own reading
        num("charge_limit", Group.CHARGING, R.string.cv_charge_limit, Unit.PERCENT, 0.0, 100.0, 1.0, HOME),
        num("soc_target", Group.CHARGING, R.string.cv_soc_target, Unit.PERCENT, 0.0, 100.0, 1.0, CORE, "targetSoc", flags = HYBRID),
        num("charging_eta_minutes", Group.CHARGING, R.string.cv_charging_eta_minutes, Unit.MIN, 0.0, 1440.0, 1.0, HOME, "chargeTimeToFull"),
        bool("is_dcfc", Group.CHARGING, R.string.cv_is_dcfc, R.string.cv_w_dc, R.string.cv_w_ac, HOME),
        num("charge_added_kwh", Group.CHARGING, R.string.cv_charge_added_kwh, Unit.KWH, 0.0, 200.0, 0.1, HOME),
        num("charge_cost", Group.CHARGING, R.string.cv_charge_cost, Unit.CURRENCY, 0.0, 1000.0, 0.01, HOME),
        bool("charge_cable", Group.CHARGING, R.string.cv_charge_cable, R.string.cv_w_plugged_in, R.string.cv_w_unplugged, HOME,
            "chargeGun", on = "connected", off = "disconnected"),

        // ── Driving ──────────────────────────────────────────────────────────────────────────────────────────────
        bool("driving", Group.DRIVING, R.string.cv_driving, R.string.cv_w_driving, R.string.cv_w_stopped, HOME),
        bool("reversing", Group.DRIVING, R.string.cv_reversing, R.string.cv_w_yes, R.string.cv_w_no, HOME),
        num("speed", Group.DRIVING, R.string.cv_speed, Unit.KMH, 0.0, 250.0, 1.0, HOME, "speed:units=kmph"),
        num("power", Group.DRIVING, R.string.cv_power, Unit.KW, -150.0, 300.0, 0.1, HOME),
        num("accel_pct", Group.DRIVING, R.string.cv_accel_pct, Unit.PERCENT, 0.0, 100.0, 1.0, CORE, "accelerator", Rate.LIVE),
        num("brake_pct", Group.DRIVING, R.string.cv_brake_pct, Unit.PERCENT, 0.0, 100.0, 1.0, CORE, "brake", Rate.LIVE),
        num("motor_front_rpm", Group.DRIVING, R.string.cv_motor_front_rpm, Unit.RPM, -16000.0, 16000.0, 10.0, CORE, rate = Rate.LIVE),
        num("motor_rear_rpm", Group.DRIVING, R.string.cv_motor_rear_rpm, Unit.RPM, -16000.0, 16000.0, 10.0, CORE, rate = Rate.LIVE),
        choice("gear", Group.DRIVING, R.string.cv_gear, HOME, "gear",
            o("p", R.string.cv_w_gear_p), o("r", R.string.cv_w_gear_r), o("n", R.string.cv_w_gear_n),
            o("d", R.string.cv_w_gear_d), o("m", R.string.cv_w_gear_m), o("s", R.string.cv_w_gear_s)),
        choice("power_state", Group.DRIVING, R.string.cv_power_state, HOME, "power",
            o("off", R.string.cv_w_off), o("acc", R.string.cv_w_acc), o("on", R.string.cv_w_on)),
        choice("drive_mode", Group.DRIVING, R.string.cv_drive_mode, CORE, "driveMode",
            o("normal", R.string.cv_w_normal), o("eco", R.string.cv_w_eco), o("sport", R.string.cv_w_sport),
            o("snow", R.string.cv_w_snow), rate = Rate.LIVE),
        choice("regen_level", Group.DRIVING, R.string.cv_regen_level, CORE, "energyRegen",
            o("standard", R.string.cv_w_standard), o("high", R.string.cv_w_high), o("max", R.string.cv_w_max), rate = Rate.LIVE),
        num("steering_angle", Group.DRIVING, R.string.cv_steering_angle, Unit.DEG, -540.0, 540.0, 1.0, CORE, "steeringAngle", Rate.LIVE),
        num("hard_brake", Group.DRIVING, R.string.cv_hard_brake, Unit.G, 0.0, 1.5, 0.01, CORE, "hardBrake", Rate.LIVE, scale = 0.01),
        num("hard_accel", Group.DRIVING, R.string.cv_hard_accel, Unit.G, 0.0, 1.5, 0.01, CORE, "hardAccel", Rate.LIVE, scale = 0.01),

        // ── Climate ──────────────────────────────────────────────────────────────────────────────────────────────
        bool("climate_on", Group.CLIMATE, R.string.cv_climate_on, R.string.cv_w_on, R.string.cv_w_off, HOME, "ac"),
        bool("climate_auto", Group.CLIMATE, R.string.cv_climate_auto, R.string.cv_w_on, R.string.cv_w_off, HOME, flags = CONTROL_STATE),
        // climate-parity: the car's dial, LO (17) to HI (33), whole degrees ([ClimateDial])
        num("ac_setpoint", Group.CLIMATE, R.string.cv_ac_setpoint, Unit.CELSIUS, 17.0, 33.0, 1.0, HOME, "acSetpoint"),
        num("fan_level", Group.CLIMATE, R.string.cv_fan_level, Unit.NONE, 0.0, 7.0, 1.0, HOME, "acFanLevel"),
        num("cabin_temp", Group.CLIMATE, R.string.cv_cabin_temp, Unit.CELSIUS, -40.0, 100.0, 0.5, HOME, "temperature"),
        bool("sync", Group.CLIMATE, R.string.cv_sync, R.string.cv_w_on, R.string.cv_w_off, HOME, flags = CONTROL_STATE),
        bool("recirculation", Group.CLIMATE, R.string.cv_recirculation, R.string.cv_w_on, R.string.cv_w_off, HOME, flags = CONTROL_STATE),
        bool("defrost_front", Group.CLIMATE, R.string.cv_defrost_front, R.string.cv_w_on, R.string.cv_w_off, HOME, flags = CONTROL_STATE),
        bool("defrost_rear", Group.CLIMATE, R.string.cv_defrost_rear, R.string.cv_w_on, R.string.cv_w_off, HOME, flags = CONTROL_STATE),
        bool("steering_heat", Group.CLIMATE, R.string.cv_steering_heat, R.string.cv_w_on, R.string.cv_w_off, HOME, "steeringHeat"),
        num("pm25_inside", Group.CLIMATE, R.string.cv_pm25_inside, Unit.UGM3, 0.0, 1000.0, 1.0, HOME, "pm25:area=inside"),

        // ── Seats ────────────────────────────────────────────────────────────────────────────────────────────────
        choice("seat_heat_driver", Group.SEATS, R.string.cv_seat_heat_driver, HOME, "seatClimate:area=driver,type=heat", *SEAT_LEVELS),
        choice("seat_heat_passenger", Group.SEATS, R.string.cv_seat_heat_passenger, HOME, "seatClimate:area=passenger,type=heat", *SEAT_LEVELS),
        choice("seat_vent_driver", Group.SEATS, R.string.cv_seat_vent_driver, HOME, "seatClimate:area=driver,type=cool", *SEAT_LEVELS),
        choice("seat_vent_passenger", Group.SEATS, R.string.cv_seat_vent_passenger, HOME, "seatClimate:area=passenger,type=cool", *SEAT_LEVELS),
        bool("seatbelt_driver", Group.SEATS, R.string.cv_seatbelt_driver, R.string.cv_w_buckled, R.string.cv_w_unbuckled, CORE,
            "seatbelt:seat=driver", rate = Rate.LIVE),
        bool("seatbelt_passenger", Group.SEATS, R.string.cv_seatbelt_passenger, R.string.cv_w_buckled, R.string.cv_w_unbuckled, CORE,
            "seatbelt:seat=passenger", rate = Rate.LIVE),
        bool("occupant_driver", Group.SEATS, R.string.cv_occupant_driver, R.string.cv_w_occupied, R.string.cv_w_empty, CORE,
            "occupant:seat=driver", on = "occupied", off = "empty", rate = Rate.LIVE),
        bool("occupant_passenger", Group.SEATS, R.string.cv_occupant_passenger, R.string.cv_w_occupied, R.string.cv_w_empty, CORE,
            "occupant:seat=passenger", on = "occupied", off = "empty", rate = Rate.LIVE),

        // ── Doors & windows ──────────────────────────────────────────────────────────────────────────────────────
        bool("locked", Group.BODY, R.string.cv_locked, R.string.cv_w_locked, R.string.cv_w_unlocked, HOME, "lock", on = "locked", off = "unlocked"),
        bool("door_any", Group.BODY, R.string.cv_door_any, R.string.cv_w_open, R.string.cv_w_closed, CORE, "doorState:area=any", on = "open", off = "closed"),
        bool("door_driver", Group.BODY, R.string.cv_door_driver, R.string.cv_w_open, R.string.cv_w_closed, CORE, "doorState:area=driver", on = "open", off = "closed"),
        bool("door_passenger", Group.BODY, R.string.cv_door_passenger, R.string.cv_w_open, R.string.cv_w_closed, CORE, "doorState:area=passenger", on = "open", off = "closed"),
        bool("door_rear_left", Group.BODY, R.string.cv_door_rear_left, R.string.cv_w_open, R.string.cv_w_closed, CORE, "doorState:area=rearLeft", on = "open", off = "closed"),
        bool("door_rear_right", Group.BODY, R.string.cv_door_rear_right, R.string.cv_w_open, R.string.cv_w_closed, CORE, "doorState:area=rearRight", on = "open", off = "closed"),
        bool("bonnet", Group.BODY, R.string.cv_bonnet, R.string.cv_w_open, R.string.cv_w_closed, CORE, "doorState:area=hood", on = "open", off = "closed"),
        bool("boot", Group.BODY, R.string.cv_boot, R.string.cv_w_open, R.string.cv_w_closed, CORE, "doorState:area=trunk", on = "open", off = "closed"),
        bool("fuel_cap", Group.BODY, R.string.cv_fuel_cap, R.string.cv_w_open, R.string.cv_w_closed, CORE, "doorState:area=fuelCap", on = "open", off = "closed"),
        bool("windows_open", Group.BODY, R.string.cv_windows_open, R.string.cv_w_open, R.string.cv_w_closed, CORE, "windowState:area=all", on = "open", off = "closed"),
        num("window_fl_pct", Group.BODY, R.string.cv_window_fl_pct, Unit.PERCENT, 0.0, 100.0, 1.0, HOME, "windowOpenPercent:area=lf"),
        num("window_fr_pct", Group.BODY, R.string.cv_window_fr_pct, Unit.PERCENT, 0.0, 100.0, 1.0, HOME, "windowOpenPercent:area=rf"),
        num("window_rl_pct", Group.BODY, R.string.cv_window_rl_pct, Unit.PERCENT, 0.0, 100.0, 1.0, HOME, "windowOpenPercent:area=lr"),
        num("window_rr_pct", Group.BODY, R.string.cv_window_rr_pct, Unit.PERCENT, 0.0, 100.0, 1.0, HOME, "windowOpenPercent:area=rr"),
        num("sunroof_pct", Group.BODY, R.string.cv_sunroof_pct, Unit.PERCENT, 0.0, 100.0, 1.0, HOME, "windowOpenPercent:area=sunroof"),
        num("sunshade_pct", Group.BODY, R.string.cv_sunshade_pct, Unit.PERCENT, 0.0, 100.0, 1.0, CORE, "windowOpenPercent:area=sunshade"),
        bool("window_fl_open", Group.BODY, R.string.cv_window_fl_open, R.string.cv_w_open, R.string.cv_w_closed, CORE, "windowState:area=lf", on = "open", off = "closed"),
        bool("window_fr_open", Group.BODY, R.string.cv_window_fr_open, R.string.cv_w_open, R.string.cv_w_closed, CORE, "windowState:area=rf", on = "open", off = "closed"),
        bool("window_rl_open", Group.BODY, R.string.cv_window_rl_open, R.string.cv_w_open, R.string.cv_w_closed, CORE, "windowState:area=lr", on = "open", off = "closed"),
        bool("window_rr_open", Group.BODY, R.string.cv_window_rr_open, R.string.cv_w_open, R.string.cv_w_closed, CORE, "windowState:area=rr", on = "open", off = "closed"),
        bool("sunroof_open", Group.BODY, R.string.cv_sunroof_open, R.string.cv_w_open, R.string.cv_w_closed, CORE, "windowState:area=sunroof", on = "open", off = "closed"),
        bool("sunshade_open", Group.BODY, R.string.cv_sunshade_open, R.string.cv_w_open, R.string.cv_w_closed, CORE, "sunshadeState", on = "open", off = "closed"),
        bool("mirrors_folded", Group.BODY, R.string.cv_mirrors_folded, R.string.cv_w_folded, R.string.cv_w_unfolded, HOME, flags = CONTROL_STATE),

        // ── Lights & wipers ──────────────────────────────────────────────────────────────────────────────────────
        bool("low_beam", Group.LIGHTS, R.string.cv_low_beam, R.string.cv_w_on, R.string.cv_w_off, HOME, "lights:area=lowBeam"),
        bool("high_beam", Group.LIGHTS, R.string.cv_high_beam, R.string.cv_w_on, R.string.cv_w_off, HOME, "lights:area=highBeam"),
        bool("drl", Group.LIGHTS, R.string.cv_drl, R.string.cv_w_on, R.string.cv_w_off, HOME, "lights:area=drl"),
        bool("hazard_lights", Group.LIGHTS, R.string.cv_hazard_lights, R.string.cv_w_on, R.string.cv_w_off, HOME, "lights:area=hazard"),
        bool("turn_left", Group.LIGHTS, R.string.cv_turn_left, R.string.cv_w_on, R.string.cv_w_off, HOME, "turnSignal:side=left"),
        bool("turn_right", Group.LIGHTS, R.string.cv_turn_right, R.string.cv_w_on, R.string.cv_w_off, HOME, "turnSignal:side=right"),
        bool("auto_lights", Group.LIGHTS, R.string.cv_auto_lights, R.string.cv_w_on, R.string.cv_w_off, CORE, "autoLights", rate = Rate.LIVE),
        bool("ambient_light", Group.LIGHTS, R.string.cv_ambient_light, R.string.cv_w_on, R.string.cv_w_off, CORE, "ambient"),
        bool("auto_wipers", Group.LIGHTS, R.string.cv_auto_wipers, R.string.cv_w_on, R.string.cv_w_off, CORE, "autoWiper", rate = Rate.LIVE),
        bool("wipers", Group.LIGHTS, R.string.cv_wipers, R.string.cv_w_on, R.string.cv_w_off, CORE, "wiperActive", rate = Rate.LIVE),

        // ── Tyres ────────────────────────────────────────────────────────────────────────────────────────────────
        num("tyre_fl", Group.TYRES, R.string.cv_tyre_fl, Unit.BAR, 0.0, 4.0, 0.05, HOME),
        num("tyre_fr", Group.TYRES, R.string.cv_tyre_fr, Unit.BAR, 0.0, 4.0, 0.05, HOME),
        num("tyre_rl", Group.TYRES, R.string.cv_tyre_rl, Unit.BAR, 0.0, 4.0, 0.05, HOME),
        num("tyre_rr", Group.TYRES, R.string.cv_tyre_rr, Unit.BAR, 0.0, 4.0, 0.05, HOME),
        num("tyre_low_bar", Group.TYRES, R.string.cv_tyre_low_bar, Unit.BAR, 0.0, 4.0, 0.05, HOME),
        num("tyre_high_bar", Group.TYRES, R.string.cv_tyre_high_bar, Unit.BAR, 0.0, 4.0, 0.05, HOME),
        num("tyre_lowest", Group.TYRES, R.string.cv_tyre_lowest, Unit.KPA, 0.0, 600.0, 1.0, HOME, "tyrePressureLowest"),
        choice("tyre_pressure_warning", Group.TYRES, R.string.cv_tyre_pressure_warning, CORE, "tyrePressureWarn",
            o("normal", R.string.cv_w_normal), o("under", R.string.cv_w_under), o("over", R.string.cv_w_over)),
        choice("tyre_leak_warning", Group.TYRES, R.string.cv_tyre_leak_warning, CORE, "tyreLeakWarn",
            o("normal", R.string.cv_w_normal), o("slow", R.string.cv_w_slow_leak), o("fast", R.string.cv_w_fast_leak)),

        // ── Safety & ADAS ────────────────────────────────────────────────────────────────────────────────────────
        bool("blind_spot", Group.SAFETY, R.string.cv_blind_spot, R.string.cv_w_warning, R.string.cv_w_clear, CORE, "blindSpot:side=any", rate = Rate.LIVE),
        bool("blind_spot_left", Group.SAFETY, R.string.cv_blind_spot_left, R.string.cv_w_warning, R.string.cv_w_clear, CORE, "blindSpot:side=left", rate = Rate.LIVE),
        bool("blind_spot_right", Group.SAFETY, R.string.cv_blind_spot_right, R.string.cv_w_warning, R.string.cv_w_clear, CORE, "blindSpot:side=right", rate = Rate.LIVE),
        bool("rear_cross_left", Group.SAFETY, R.string.cv_rear_cross_left, R.string.cv_w_warning, R.string.cv_w_clear, CORE, "rearCrossTraffic:side=left", rate = Rate.LIVE),
        bool("rear_cross_right", Group.SAFETY, R.string.cv_rear_cross_right, R.string.cv_w_warning, R.string.cv_w_clear, CORE, "rearCrossTraffic:side=right", rate = Rate.LIVE),
        bool("door_warning_left", Group.SAFETY, R.string.cv_door_warning_left, R.string.cv_w_warning, R.string.cv_w_clear, CORE, "doorOpenWarning:side=left", rate = Rate.LIVE),
        bool("door_warning_right", Group.SAFETY, R.string.cv_door_warning_right, R.string.cv_w_warning, R.string.cv_w_clear, CORE, "doorOpenWarning:side=right", rate = Rate.LIVE),
        num("radar_nearest", Group.SAFETY, R.string.cv_radar_nearest, Unit.CM, 0.0, 155.0, 1.0, CORE, "radarNearest"),
        bool("speed_limit_warning", Group.SAFETY, R.string.cv_speed_limit_warning, R.string.cv_w_on, R.string.cv_w_off, CORE, "slw"),
        choice("child_presence", Group.SAFETY, R.string.cv_child_presence, CORE, "cpd",
            o("on", R.string.cv_w_on), o("off", R.string.cv_w_off), o("delay", R.string.cv_w_delay)),

        // ── Road ─────────────────────────────────────────────────────────────────────────────────────────────────
        bool("hazard_ahead", Group.ROAD, R.string.cv_hazard_ahead, R.string.cv_w_yes, R.string.cv_w_no, CORE, rate = Rate.LIVE),
        choice("hazard_type", Group.ROAD, R.string.cv_hazard_type, CORE, null,
            o("0", R.string.cv_w_speed_breaker), o("1", R.string.cv_w_pothole), o("2", R.string.cv_w_road_hazard),
            o("3", R.string.cv_w_rough_road), rate = Rate.LIVE),
        num("hazard_m", Group.ROAD, R.string.cv_hazard_m, Unit.M, 0.0, 1000.0, 5.0, CORE, rate = Rate.LIVE),
        num("hazard_sev", Group.ROAD, R.string.cv_hazard_sev, Unit.NONE, 1.0, 3.0, 1.0, CORE, rate = Rate.LIVE),
        num("hazard_count", Group.ROAD, R.string.cv_hazard_count, Unit.NONE, 1.0, 4.0, 1.0, CORE, rate = Rate.LIVE),
        num("altitude_m", Group.ROAD, R.string.cv_altitude_m, Unit.M, -500.0, 6000.0, 1.0, CORE, rate = Rate.LIVE),
        num("grade_pct", Group.ROAD, R.string.cv_grade_pct, Unit.PERCENT, -30.0, 30.0, 0.5, CORE, rate = Rate.LIVE),
        num("slope", Group.ROAD, R.string.cv_slope, Unit.DEG, -60.0, 60.0, 1.0, CORE, "slope"),

        // ── Trip ─────────────────────────────────────────────────────────────────────────────────────────────────
        num("trip_km", Group.TRIP, R.string.cv_trip_km, Unit.KM, 0.0, 1000.0, 0.1, HOME),
        num("trip_minutes", Group.TRIP, R.string.cv_trip_minutes, Unit.MIN, 0.0, 1440.0, 1.0, HOME),
        num("trip_wh_per_km", Group.TRIP, R.string.cv_trip_wh_per_km, Unit.WH_KM, 0.0, 400.0, 1.0, HOME),
        num("trip_kwh", Group.TRIP, R.string.cv_trip_kwh, Unit.KWH, 0.0, 150.0, 0.1, HOME),
        num("trip_top_kmh", Group.TRIP, R.string.cv_trip_top_kmh, Unit.KMH, 0.0, 250.0, 1.0, HOME),
        num("trip_cost", Group.TRIP, R.string.cv_trip_cost, Unit.CURRENCY, 0.0, 1000.0, 0.01, HOME),

        // ── Sentry & security ────────────────────────────────────────────────────────────────────────────────────
        bool("sentry_armed", Group.SECURITY, R.string.cv_sentry_armed, R.string.cv_w_armed, R.string.cv_w_off, HOME, "surveillanceArmed"),
        choice("sentry_threat", Group.SECURITY, R.string.cv_sentry_threat, CORE, "surveillanceThreat",
            o("notice", R.string.cv_w_notice), o("alert", R.string.cv_w_alert), o("critical", R.string.cv_w_critical)),
        choice("sentry_object", Group.SECURITY, R.string.cv_sentry_object, CORE, "surveillanceObject",
            o("person", R.string.cv_w_person), o("vehicle", R.string.cv_w_vehicle), o("bike", R.string.cv_w_bike),
            o("animal", R.string.cv_w_animal), o("none", R.string.cv_w_nothing)),
        choice("unlock_source", Group.SECURITY, R.string.cv_unlock_source, CORE, "unlockSource",
            o("fob", R.string.cv_w_key_fob), o("none", R.string.cv_w_other)),
        choice("easy_entry", Group.SECURITY, R.string.cv_easy_entry, CORE, "easyEntry",
            o("idle", R.string.cv_w_idle), o("moving", R.string.cv_w_moving), o("settled", R.string.cv_w_settled)),
        choice("phone_nearby", Group.SECURITY, R.string.cv_phone_nearby, CORE, "proximityPresence", *NEAR_AWAY),
        choice("key_nearby", Group.SECURITY, R.string.cv_key_nearby, CORE, "keyFobProximity", *NEAR_AWAY),

        // ── Phone & connections ──────────────────────────────────────────────────────────────────────────────────
        bool("wifi_connected", Group.CONNECTIONS, R.string.cv_wifi_connected, R.string.cv_w_connected, R.string.cv_w_not_connected, HOME, "wifiState"),
        text("wifi_network", Group.CONNECTIONS, R.string.cv_wifi_network, "wifiSsid", PERSONAL),
        bool("bt_connected", Group.CONNECTIONS, R.string.cv_bt_connected, R.string.cv_w_connected, R.string.cv_w_not_connected, HOME, "btState"),
        text("bt_device", Group.CONNECTIONS, R.string.cv_bt_device, "btDeviceName", PERSONAL),
        choice("call_state", Group.CONNECTIONS, R.string.cv_call_state, CORE, "callState",
            o("idle", R.string.cv_w_no_call), o("ringing", R.string.cv_w_ringing), o("offhook", R.string.cv_w_on_a_call)),

        // ── Weather & place ──────────────────────────────────────────────────────────────────────────────────────
        num("outside_temp", Group.OUTSIDE, R.string.cv_outside_temp, Unit.CELSIUS, -40.0, 60.0, 0.5, HOME, "outsideTemp"),
        num("pm25_outside", Group.OUTSIDE, R.string.cv_pm25_outside, Unit.UGM3, 0.0, 1000.0, 1.0, HOME, "pm25:area=outside"),
        num("rain_chance", Group.OUTSIDE, R.string.cv_rain_chance, Unit.PERCENT, 0.0, 100.0, 1.0, CORE, "rainProbability", Rate.SLOW),
        choice("sun_phase", Group.OUTSIDE, R.string.cv_sun_phase, HOME, "sunPhase",
            o("day", R.string.cv_w_day), o("night", R.string.cv_w_night)),
        text("location_zone", Group.OUTSIDE, R.string.cv_location_zone, "locationZone", PERSONAL),
    )

    /**
     * The Widget Builder's catalog keys, in its list's order ([com.overdrive.app.overlay.glass.CustomSignals]): never
     * renamed, never dropped (saved widgets read them).
     */
    val BUILDER_KEYS: List<String> = listOf(
        "soc", "ev_range_km", "calibrated_range_km", "fuel_pct", "is_phev",
        "is_charging", "charge_power", "charge_limit", "charging_eta_minutes", "is_dcfc", "charge_added_kwh", "charge_cost",
        "driving", "reversing", "speed", "power", "accel_pct", "brake_pct", "motor_front_rpm", "motor_rear_rpm",
        "trip_km", "trip_minutes", "trip_wh_per_km", "trip_kwh", "trip_top_kmh", "trip_cost",
        "tyre_fl", "tyre_fr", "tyre_rl", "tyre_rr", "tyre_low_bar", "tyre_high_bar",
        "hazard_ahead", "hazard_type", "hazard_m", "hazard_sev", "hazard_count", "altitude_m", "grade_pct",
        "locked",
    )

    /**
     * Automation addresses that read the same thing as a catalog key, so no second key is made for them: the speed in
     * mph (a tile follows the car's units) and the sunshade's window state (its own condition reads the same).
     */
    val AUTO_ALIASES: Map<String, String> = mapOf(
        "speed:units=mph" to "speed",
        "windowState:area=sunshade" to "sunshade_open",
    )

    private val byKey: Map<String, Signal> = ALL.associateBy { it.key }

    /** The reading [key] names, or null for one this catalog doesn't know (a newer layout's, say). */
    fun of(key: String?): Signal? = if (key == null) null else byKey[key]

    /** The keys of [group], in the catalog's order. */
    fun inGroup(group: Group): List<Signal> = ALL.filter { it.group == group }
}
