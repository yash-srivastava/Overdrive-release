package com.overdrive.app.remoteaccess;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.Collections;

/** Optional corroboration for one enrolled phone. Never initiates a connection or a command. */
final class DepartureScan {
    private final String address;
    private final DepartureWindow window;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable timeout = this::stop;
    private BluetoothLeScanner scanner;
    private ScanCallback callback;
    private String generation;

    DepartureScan(String address, int near) {
        this.address = address;
        window = new DepartureWindow(address, near);
    }

    synchronized long update(BluetoothAdapter adapter, Integer power, Integer raw,
            BluetoothConnectionStateReader.Snapshot proof) {
        if (!proof.connectionModeGeneration.equals(generation)) {
            stop();
            generation = proof.connectionModeGeneration;
        }
        if (adapter == null || power == null || power != 0 || !proof.connectionReadKnown
                || (proof.connected() && raw == null) || !proof.radioReadKnown || !proof.radioOn || proof.unprovenLink
                || BleAdvertisementProbe.busy()) {
            stop();
            return -1;
        }
        if (!proof.connected()) {
            long at = window.disconnected(proof.connectionObservedAtElapsedMs);
            stop();
            return at;
        }
        if (!window.connected(SystemClock.elapsedRealtime(), raw)) {
            stopRadio();
            return -1;
        }
        if (callback != null) return -1;
        try {
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) {
                stop();
                return -1;
            }
            callback = new ScanCallback() {
                @Override public void onScanResult(int type, ScanResult result) {
                    synchronized (DepartureScan.this) {
                        if (callback != this || result == null || result.getDevice() == null) return;
                        long at = result.getTimestampNanos() / 1_000_000;
                        try {
                            if (at <= SystemClock.elapsedRealtime())
                                window.advertisement(result.getDevice().getAddress(), at, result.getRssi());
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
            // Stop even if a later RSSI read or the relay blocks the collector.
            if (!handler.postDelayed(timeout, DepartureWindow.LIMIT_MS)) {
                stop();
                return -1;
            }
            scanner.startScan(Collections.singletonList(new ScanFilter.Builder().setDeviceAddress(address).build()),
                    new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback);
        } catch (RuntimeException | LinkageError unavailable) {
            stop();
        }
        return -1;
    }

    synchronized void stop() {
        window.reset();
        stopRadio();
    }

    private void stopRadio() {
        ScanCallback previous = callback;
        callback = null;
        if (previous == null) return;
        handler.removeCallbacks(timeout);
        try {
            scanner.stopScan(previous);
        } catch (RuntimeException | LinkageError ignored) {}
    }
}
