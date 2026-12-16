package com.overdrive.app.rails.widgets;

import androidx.annotation.Nullable;

import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.rails.VehicleCommand;
import com.overdrive.rails.VehicleSnapshot;
import com.overdrive.rails.widgets.WidgetsState;

import org.json.JSONObject;

/**
 * A scripted car for the launcher's rails on an emulator: debug builds only. The implementation lives in the app's
 * debug source set ({@code DebugCar}) and is looked up by name, so a release build has none and every hook here is
 * inert. In a debug build it switches on only while the scratch file {@code lv2_debug_car} names a scene
 * ("park", "charging", "drive"), and then supplies the snapshot, carries out the launcher's commands against its own
 * state (so their read-back confirms, or a driving gate refuses them) and fills the widgets extension's sections.
 */
public interface DebugCarHooks {
    /** True while the scene file is there (checked at most every couple of seconds; cheap). */
    boolean active();

    /** Feed thread: overwrites the snapshot's fields with the scene's. */
    void sample(VehicleSnapshot out, long nowUptimeMs);

    /**
     * lv2-power, feed thread: the collector's vehicle data as the scene's car would have it, else {@code vd} itself.
     * A scene with the word {@code bus} is a DiLink 3/4 battery-electric car: no pack reading, and the engine device's
     * bus power as the collector's 5 s poll reads it. Core then works the snapshot's power out of it as on such a car,
     * and {@link #sample} leaves that power as it is.
     */
    default BydVehicleData vehicleData(BydVehicleData vd, long nowUptimeMs) {
        return vd;
    }

    /** Command thread: carries out a vehicle-control request; the reply as the real path would give it. */
    JSONObject execute(String path, String body);

    /** Command thread: YES, NO or UNKNOWN for whether the scene reads as {@code c} asked. */
    int readback(VehicleCommand c, @Nullable JSONObject reply);

    /** Widgets worker: the scene's trip, charging session, departure, range, places, shortcuts and seats. */
    void fill(WidgetsState out, long nowWallMs);

    /**
     * lv2-widgetkeys, widgets worker: the scene's Widget Builder readings for the groups in {@code interest}
     * (WidgetsContract.INTEREST_SIGNALS_*), as core's feed would give them for such a car. None by default.
     */
    default void signals(WidgetsState out, int interest, long nowUptimeMs) {}

    /** Widgets action thread: an extension action against the scene. */
    void act(int action, int arg, @Nullable String text);

    /**
     * Car values, widgets worker: the scene's readings of the catalog {@code keys} (glasskit CarSignals, core's own) into
     * {@code out}: a Double in the catalog's unit, a Boolean, an option's word or text; a key it leaves out has no
     * reading. None by default.
     */
    default void values(String[] keys, java.util.Map<String, Object> out, long nowUptimeMs) {}

    /** Car controls: whether the scene's car has control {@code id} (glasskit CarControls); all of them by default. */
    default boolean controlSupported(String id) {
        return true;
    }

    /** The debug car, or null (always null in a release build). */
    @Nullable
    static DebugCarHooks get() {
        return Holder.INSTANCE;
    }

    /** Whether the debug car is driving the rails right now. */
    static boolean on() {
        DebugCarHooks h = Holder.INSTANCE;
        return h != null && h.active();
    }

    final class Holder {
        static final DebugCarHooks INSTANCE = load();

        private Holder() {}

        @Nullable
        private static DebugCarHooks load() {
            if (!com.overdrive.app.BuildConfig.DEBUG) return null;
            try {
                return (DebugCarHooks) Class.forName("com.overdrive.app.rails.widgets.DebugCar").getDeclaredConstructor().newInstance();
            } catch (Throwable absent) {
                return null;
            }
        }
    }
}
