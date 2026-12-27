package com.overdrive.app.remoteaccess;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.os.SystemClock;
import java.util.Collections;

/** Optional corroboration for one enrolled phone. Never initiates a connection or a command. */
final class DepartureScan {
    private final String address;
    private final int near;
    private BluetoothLeScanner scanner;
    private ScanCallback callback;
    private AdvertisementRetreat retreat;
    private long started = -1;
    private String generation;
    private static final long SCAN_MS = 30_000;
    private static final long RETRY_MS = 60_000;

    DepartureScan(String address, int near) {
        this.address = address;
        this.near = near;
    }

    synchronized long update(BluetoothAdapter adapter, Integer power, Integer raw,
            BluetoothConnectionStateReader.Snapshot proof) {
        long now = SystemClock.elapsedRealtime();
        boolean usable = adapter != null && power != null && power == 0 && proof.connectionReadKnown
                && proof.radioOn && !proof.unprovenLink;
        if (!usable || !proof.connectionModeGeneration.equals(generation)) {
            stop();
            generation = proof.connectionModeGeneration;
        }
        if (!usable) return -1;
        if (callback != null && now - started >= SCAN_MS) stop();
        if (!proof.connected() || raw == null) {
            long at = !proof.connected() && callback != null
                    ? retreat.retreatAt(proof.connectionObservedAtElapsedMs) : -1;
            stop();
            return at;
        }
        if (raw < near || started >= 0 && now - started < RETRY_MS
                || BleAdvertisementProbe.busy()) return -1;
        started = now;
        try {
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) return -1;
            retreat = new AdvertisementRetreat();
            callback = new ScanCallback() {
                @Override public void onScanResult(int type, ScanResult result) {
                    synchronized (DepartureScan.this) {
                        if (callback != this || result == null || result.getDevice() == null) return;
                        long at = result.getTimestampNanos() / 1_000_000;
                        try {
                            if (at >= started && at <= SystemClock.elapsedRealtime()
                                    && address.equalsIgnoreCase(result.getDevice().getAddress()))
                                retreat.sample(at, result.getRssi());
                        } catch (SecurityException unavailable) {
                            stop();
                        }
                    }
                }
                @Override public void onScanFailed(int code) {
                    synchronized (DepartureScan.this) {
                        if (callback == this) stop();
                    }
                }
            };
            scanner.startScan(Collections.singletonList(new ScanFilter.Builder().setDeviceAddress(address).build()),
                    new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(), callback);
        } catch (RuntimeException | LinkageError unavailable) {
            stop();
        }
        return -1;
    }

    synchronized void stop() {
        ScanCallback previous = callback;
        callback = null;
        retreat = null;
        try {
            if (previous != null) scanner.stopScan(previous);
        } catch (RuntimeException | LinkageError ignored) {}
    }
}
