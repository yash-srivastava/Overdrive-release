package com.overdrive.app.byd;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Settings from the car's own settings screens, read and written through the vehicle SDK.
 *
 * <p>Cars differ in which of these they have, so nothing here is tied to a model or DiLink version:
 * a setting is offered once the car answers with a value this table knows. Where 0 is one of those
 * values it proves nothing, so the car must also say it has the setting. The table only holds what the
 * car can't tell us, the meaning of each value.
 */
public final class VehicleSettings {

    public enum Kind { SWITCH, SELECT, NUMBER }

    public static final class Setting {
        public final String key;
        public final Kind kind;
        public final String name;
        public final String icon;
        /** SELECT only. */
        public final List<String> options;
        /** NUMBER only. */
        public final int min, max, step;
        public final String unit;

        /** The car's value for each option; for a switch, off then on. Null for a NUMBER. */
        private final int[] raw;
        /** The value to write for each option, on the few settings where it isn't what the car returns. */
        private int[] written;
        /** More values the car returns for a switch that is on. */
        private int[] alsoOn = {};
        String feature;
        /** Setting-device getter that returns 1 when the car has the setting. */
        String fitted;
        /** Row for {@link BydCarSettings#readEquipment}, above 0 when the car's own screen offers the setting. */
        String shown;
        String getter, setter;
        int readId, writeId;
        /** Feature ids that all read fittedValue when the car has the setting. */
        int[] fittedIds = {};
        int fittedValue;
        /** Light device ids; one that reads 1 means the car has something else instead of the setting. */
        int[] replacedByLights = {};
        boolean charging;
        /** On the ADAS device. */
        boolean adas;
        /**
         * Part of how the car drives. While the car is off these can read "off" when they are on, so they are
         * only read with the car on, and they can only be changed while it isn't moving.
         */
        public boolean driving;

        private Setting(String key, Kind kind, String name, String icon, List<String> options, int[] raw,
                        int min, int max, int step, String unit) {
            this.key = key; this.kind = kind; this.name = name; this.icon = icon;
            this.options = options; this.raw = raw;
            this.min = min; this.max = max; this.step = step; this.unit = unit;
        }

        private Setting methods(String suffix) { getter = "get" + suffix; setter = "set" + suffix; return this; }
        private Setting ids(int read, int write) { readId = read; writeId = write; return this; }
        /** Name for the SDK's hasFeature; only set where it was seen to match the car's screen. */
        private Setting feature(String name) { feature = name; return this; }
        private Setting fittedIf(String getter) { fitted = getter; return this; }
        private Setting shownIf(String row) { shown = row; return this; }
        private Setting fittedIf(int value, int... ids) { fittedValue = value; fittedIds = ids; return this; }
        private Setting replacedByLights(int... ids) { replacedByLights = ids; return this; }
        private Setting writes(int... values) { written = values; return this; }
        private Setting alsoOn(int... values) { alsoOn = values; return this; }
        private Setting driving() { driving = true; return this; }
        private Setting onAdasDevice() { adas = true; return driving(); }
        private Setting onChargingDevice() { charging = true; return this; }

        public String stateKey() { return "setting_" + key; }

        /** The published value for what the car returned, or null when it isn't one we know. */
        Object decode(int value) {
            if (kind == Kind.NUMBER) return value >= min && value <= max ? Integer.valueOf(value) : null;
            for (int on : alsoOn) {
                if (on == value) return 1;
            }
            for (int i = 0; i < raw.length; i++) {
                if (raw[i] == value) return kind == Kind.SWITCH ? (Object) i : options.get(i);
            }
            return null;
        }

        /** As {@link #decode}, but null too when the car lacks the setting (hasFeature 0, or not fitted). */
        Object decodeIfPresent(int value, int hasFeature, boolean isFitted) {
            return !isFitted || feature != null && hasFeature == 0 ? null : decode(value);
        }

        /** The value to send for an option index (switch: 0 off, 1 on) or a number; null if out of range. */
        public Integer encode(int choice) {
            if (kind != Kind.NUMBER) {
                return choice >= 0 && choice < raw.length ? (written != null ? written : raw)[choice] : null;
            }
            if (choice < min || choice > max) return null;
            return Math.min(max, min + Math.round((choice - min) / (float) step) * step);
        }

        /** What the car returns once it has taken a value from {@link #encode}. */
        int readBack(int value) {
            for (int i = 0; written != null && i < written.length; i++) {
                if (written[i] == value) return raw[i];
            }
            return value;
        }
    }

    private static final List<Setting> ALL = build();

    private VehicleSettings() {}

    public static List<Setting> all() { return ALL; }

    private static List<Setting> build() {
        List<Setting> r = new ArrayList<>();
        r.add(onOff("lock_while_driving", "Auto Lock while Driving", "mdi:car-door-lock", 0)
                .methods("OverspeedLockingState").fittedIf("getAutoLock"));
        r.add(select("remote_unlock", "Remote Unlock", "mdi:car-key",
                new String[]{"all doors", "driver door"}, 0, 1).methods("RemoteCtlUnlockingState")
                .fittedIf("getUnlockSettingOnlineState"));
        r.add(onOff("fob_close_windows", "Key Fob Hold Closes Windows", "mdi:car-key", 0)
                .methods("RemoteControlUpwindowState").fittedIf("getRemoteControlUpwindow"));
        r.add(onOff("fob_open_windows", "Key Fob Hold Opens Windows", "mdi:car-key", 0)
                .methods("RemoteControlDownwindowState").fittedIf("getRemoteControlDownwindow"));
        r.add(onOff("handle_close_windows", "Door Button Hold Closes Windows", "mdi:car-door", 0)
                .methods("MicroSwitchLockWindowState").fittedIf("getLPSwitchUpwindow"));
        r.add(onOff("handle_open_windows", "Door Button Hold Opens Windows", "mdi:car-door", 0)
                .methods("LongPressUnlockWindow").fittedIf("getLPSwitchDownwindow"));
        r.add(select("handle_auto_fold", "Door Handle Auto Fold", "mdi:car-door",
                new String[]{"off", "2 min", "5 min", "10 min"}, 1, 2, 3, 4).methods("HandleAutoResetTime"));
        r.add(number("tailgate_height", "Tailgate Opening Height", "mdi:car-back", 15, 100, 1, "%")
                .methods("BackDoorOpenedHeight").feature("BackDoor"));
        r.add(number("headlights_after_exit", "Headlights after Exit", "mdi:car-light-high", 0, 60, 10, "s")
                .methods("BackHomeLightDelayValue").fittedIf("getHomeLightTime"));
        r.add(number("headlights_before_entry", "Headlights before Entry", "mdi:car-light-high", 0, 60, 10, "s")
                .methods("LeftHomeLightDelayValue").fittedIf("getLeaveHomeLightTime"));
        r.add(onOff("auto_wiper", "Auto Wiper", "mdi:wiper", 2)
                .methods("AutoRainWiperState").feature("AutoRainWiper"));
        r.add(onOff("mirror_tilt_reversing", "Mirror Tilt while Reversing", "mdi:car-side", 0)
                .methods("RearViewMirrorFlip").fittedIf("getRearMirrorFlip"));
        r.add(onOff("seat_auto_return", "Automatic Driver Seat", "mdi:car-seat", 0)
                .methods("DriverSeatAutoReturn").fittedIf("getDriverSeatBack"));
        r.add(onOff("auto_power_on", "Auto Power On", "mdi:power", 2)
                .ids(BydFeatureIds.SETTING_AUTO_POWER_ON, BydFeatureIds.SETTING_AUTO_POWER_ON_SET));
        r.add(onOff("auto_power_off", "Auto Power Off", "mdi:power", 2)
                .ids(BydFeatureIds.CHARGING_AUTO_POWER_OFF, BydFeatureIds.CHARGING_AUTO_POWER_OFF_SET)
                .onChargingDevice());
        r.add(onOff("courtesy_light", "Courtesy Light", "mdi:car-light-dimmed", 2)
                .methods("SmartWelcomeLightState").feature("SmartWelcomeLightState"));
        r.add(select("ambient_area", "Ambient Light Area", "mdi:led-strip-variant",
                new String[]{"front", "rear", "whole"}, 1, 2, 3).methods("IALArea").feature("IALAreaConfig"));
        // On keeps the plug locked until the car is unlocked. Some cars also have a third mode, 2; there the
        // switch stays unknown while that is chosen.
        r.add(onOff("charging_port_lock", "Charging Port Anti-Theft Lock", "mdi:ev-plug-type2", 0)
                .methods("ChargingPort").shownIf("charging_work_mode_setting_visible"));
        // Written through AcChargeCurrentLimitCommand, which the app's own control uses too.
        r.add(select("ac_charge_current", "AC Charging Current Limit", "mdi:current-ac",
                new String[]{"6 A", "8 A", "10 A", "16 A", "max"}, 1, 2, 3, 4, 5)
                .ids(BydFeatureIds.SETTING_AC_CHARGING_CURRENT_LIMIT_STATUS,
                        BydFeatureIds.SETTING_AC_CHARGING_CURRENT_LIMIT_STATUS_SET));
        // 1 to 3 are on: waiting, standby and active. Cars with adaptive headlights have another switch for this.
        r.add(onOff("high_beam", "Intelligent High Beam", "mdi:car-light-high", 0).alsoOn(2, 3)
                .methods("HMAState").feature("IntelligentFarAndNearLight")
                .replacedByLights(BydFeatureIds.LIGHT_LF_ADB_CONFIG, BydFeatureIds.LIGHT_RF_ADB_CONFIG).onAdasDevice());
        r.add(onOff("comfort_parking", "Comfort Parking", "mdi:car-brake-parking", 0)
                .methods("CSTState").feature("CST").onAdasDevice());
        r.add(select("lane_alert", "Lane Alert Mode", "mdi:road-variant",
                new String[]{"sound", "vibration", "both"}, 1, 0, 2)
                .methods("LDSWType").feature("LaneDepartureWarning").onAdasDevice());
        r.add(onOff("cruise_assist", "Intelligent Cruise Control", "mdi:car-cruise-control", 0)
                .methods("TJAState").fittedIf(1, BydFeatureIds.ADAS_HAS2_TJA, BydFeatureIds.ADAS_HAS_TJA_ICA_BUTTON)
                .onAdasDevice());
        // Reads 0 for on and 1 for off, but takes 2 for on and 1 for off.
        r.add(new Setting("speed_limit_tone", Kind.SWITCH, "Speed Limit Change Tone", "mdi:volume-high", null,
                new int[]{1, 0}, 0, 0, 0, null).writes(1, 2)
                .ids(BydFeatureIds.SETTING_SPEED_LIMIT_CHANGE_SWITCH,
                        BydFeatureIds.SETTING_SPEED_LIMIT_CHANGE_SWITCH_SET)
                .fittedIf(2, BydFeatureIds.SETTING_SPEED_LIMIT_CHANGE_CONFIG).driving());
        // Written through HudPowerCommand, which won't turn it off while driving.
        r.add(onOff("hud", "Head-Up Display", "mdi:car-windshield-outline", 2)
                .ids(BydFeatureIds.SETTING_HUD_SWITCH_STATUS_FEEDBACK, BydFeatureIds.SETTING_HUD_SWITCH_SET));
        return Collections.unmodifiableList(r);
    }

    /** On is always 1; off is 0 or 2 depending on the setting. */
    private static Setting onOff(String key, String name, String icon, int off) {
        return new Setting(key, Kind.SWITCH, name, icon, null, new int[]{off, 1}, 0, 0, 0, null);
    }

    private static Setting select(String key, String name, String icon, String[] options, int... raw) {
        return new Setting(key, Kind.SELECT, name, icon, Arrays.asList(options), raw, 0, 0, 0, null);
    }

    private static Setting number(String key, String name, String icon, int min, int max, int step, String unit) {
        return new Setting(key, Kind.NUMBER, name, icon, null, null, min, max, step, unit);
    }
}
