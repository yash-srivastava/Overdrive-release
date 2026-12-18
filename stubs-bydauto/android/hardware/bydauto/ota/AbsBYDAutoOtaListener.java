package android.hardware.bydauto.ota;

import android.hardware.bydauto.BYDAutoEventValue;

/**
 * Compile-time stub for the platform OTA listener. At runtime the real framework class (same FQN)
 * shadows this one. On DiLink 5 the OTA device takes a subclass in
 * {@code registerListener(AbsBYDAutoOtaListener, int[])}; only the callbacks this app overrides
 * are declared here.
 */
public abstract class AbsBYDAutoOtaListener {

    /**
     * Called when battery power voltage changes.
     */
    public void onBatteryPowerVoltageChanged(double voltage) {
        // Stub - not called
    }

    public void onDataEventChanged(int eventId, BYDAutoEventValue value) {}
    public void onError(int code, String msg) {}
}
