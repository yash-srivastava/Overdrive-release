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
    private final Runnable timeout = () -> {
        synchronized (DepartureScan.this) { stop("time_limit"); }
    };
    private BluetoothLeScanner scanner;
    private ScanCallback callback;
    private String generation;

    DepartureScan(String address, int near) {
        this.address = address;
        window = new DepartureWindow(address, near);
    }

    synchronized long update(BluetoothAdapter adapter, Integer power, Integer raw,
            BluetoothConnectionStateReader.Snapshot proof) {
        String source = proof.connectionModeGeneration;
        if (!source.isEmpty() && !source.equals(generation)) {
            if (generation != null) stop("source_changed");
            generation = source;
        }
        String ended = adapter == null ? "no_adapter" : power != null && power > 0 ? "power_on"
                : proof.radioReadKnown && !proof.radioOn ? "radio_off"
                : proof.unprovenLink ? "link_unproven" : BleAdvertisementProbe.busy() ? "probe" : null;
        if (ended != null) {
            stop(ended);
            return -1;
        }
        // An unreadable power, link or signal only waits. The scan has its own time limit,
        // and the lock decision needs fresh readings of its own.
        if (!proof.connectionReadKnown || !proof.radioReadKnown || proof.connected() && raw == null) return -1;
        if (!proof.connected()) {
            long at = window.disconnected(proof.connectionObservedAtElapsedMs);
            stop("disconnected");
            return at;
        }
        if (!window.connected(SystemClock.elapsedRealtime(), raw, power != null && power == 0)) {
            stopRadio();
            return -1;
        }
        if (callback != null) return -1;
        try {
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) {
                stop("no_scanner");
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
                            stop("not_allowed");
                        }
                    }
                }
                @Override public void onScanFailed(int code) {
                    synchronized (DepartureScan.this) {
                        if (callback == this) stop("scan_failed_" + code);
                    }
                }
            };
            // Stop even if a later RSSI read or the relay blocks the collector.
            if (!handler.postDelayed(timeout, DepartureWindow.LIMIT_MS)) {
                stop("no_timer");
                return -1;
            }
            scanner.startScan(Collections.singletonList(new ScanFilter.Builder().setDeviceAddress(address).build()),
                    new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback);
        } catch (RuntimeException | LinkageError unavailable) {
            stop("scan_refused");
        }
        return -1;
    }

    /** For the walk log: how the latest scan went. */
    synchronized String summary() {
        return window.summary(SystemClock.elapsedRealtime());
    }

    synchronized void stop() {
        stop("stopped");
    }

    private void stop(String reason) {
        window.end(reason);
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
