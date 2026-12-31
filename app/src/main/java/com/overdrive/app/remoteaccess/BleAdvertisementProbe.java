package com.overdrive.app.remoteaccess;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.util.Log;

import com.overdrive.app.config.ServiceModeFeatureGate;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** A bounded, user-requested BLE observation, independent of proximity actuation. */
public final class BleAdvertisementProbe {
    private static final String TAG = "BleAdvertisementProbe";
    private static final long SCAN_MS = 5_000;
    private static final long COOLDOWN_MS = 10_000;
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private static volatile long nextAllowedMs;

    private BleAdvertisementProbe() {}

    public static JSONObject measure(String serviceUuid) throws Exception {
        UUID uuid;
        try {
            uuid = UUID.fromString(serviceUuid);
            if (!uuid.toString().equalsIgnoreCase(serviceUuid)) return result("invalid_uuid");
        } catch (IllegalArgumentException invalid) {
            return result("invalid_uuid");
        }
        if (!probeAllowed()) return result("monitoring_on");
        if (!BUSY.compareAndSet(false, true)) return result("busy");
        try {
            if (!probeAllowed()) return result("monitoring_on");
            if (SystemClock.elapsedRealtime() < nextAllowedMs) return result("busy");
            try {
                return scan(new ParcelUuid(uuid));
            } finally {
                nextAllowedMs = SystemClock.elapsedRealtime() + COOLDOWN_MS;
            }
        } finally {
            BUSY.set(false);
        }
    }

    static boolean busy() { return BUSY.get(); }

    private static boolean probeAllowed() {
        return allowsDiagnostic(RemoteAccessSettings.read(), BluetoothAccessMonitor.hasCollector(),
                ServiceModeFeatureGate.isPausedInConfig("proximity"));
    }

    // Key-fob-only access does not own the phone collector. Never scan alongside an
    // enabled phone roster, even when the shared parked Bluetooth setting is off.
    static boolean allowsDiagnostic(JSONObject settings, boolean hasCollector, boolean paused) {
        if (settings == null || hasCollector || paused) return false;
        if (!settings.optBoolean("enabled")) return true;
        if (!settings.optBoolean("keyFobEnabled")) return false;
        JSONArray phones = settings.optJSONArray("phones");
        if (phones == null) return false;
        for (int i = 0; i < phones.length(); i++) {
            JSONObject phone = phones.optJSONObject(i);
            if (phone == null || !Boolean.FALSE.equals(phone.opt("enabled"))) return false;
        }
        return true;
    }

    private static JSONObject scan(ParcelUuid uuid) throws Exception {
        BluetoothAdapter adapter;
        BluetoothLeScanner scanner;
        try {
            adapter = BluetoothAdapter.getDefaultAdapter();
            scanner = adapter != null && adapter.isEnabled() ? adapter.getBluetoothLeScanner() : null;
        } catch (RuntimeException unavailable) {
            return result("unavailable");
        }
        if (scanner == null) return result("unavailable");
        long start = SystemClock.elapsedRealtimeNanos();
        long end = start + TimeUnit.MILLISECONDS.toNanos(SCAN_MS);
        BleAdvertisementSamples samples = new BleAdvertisementSamples(start, end);
        CountDownLatch failed = new CountDownLatch(1);
        ScanCallback callback = new ScanCallback() {
            @Override public void onScanResult(int callbackType, ScanResult reading) {
                if (reading == null) return;
                ScanRecord record = reading.getScanRecord();
                List<ParcelUuid> services = record == null ? null : record.getServiceUuids();
                // Verify the advertised service even if a vendor scanner ignores the filter.
                if (services != null && services.contains(uuid))
                    samples.add(reading.getTimestampNanos(), reading.getRssi());
            }

            @Override public void onBatchScanResults(List<ScanResult> readings) {
                for (ScanResult reading : readings) onScanResult(0, reading);
            }

            @Override public void onScanFailed(int errorCode) {
                samples.fail();
                failed.countDown();
                Log.w(TAG, "BLE scan failed: " + errorCode);
            }
        };
        try {
            scanner.startScan(Collections.singletonList(new ScanFilter.Builder().setServiceUuid(uuid).build()),
                    new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback);
            failed.await(Math.max(0, end - SystemClock.elapsedRealtimeNanos()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            samples.fail();
            Thread.currentThread().interrupt();
        } catch (RuntimeException unavailable) {
            samples.fail();
            Log.w(TAG, "BLE scan unavailable: " + unavailable.getClass().getSimpleName());
        } finally {
            try {
                scanner.stopScan(callback);
            } catch (RuntimeException unavailable) {
                samples.fail();
                Log.w(TAG, "BLE scan stop unavailable: " + unavailable.getClass().getSimpleName());
            }
        }
        BleAdvertisementSamples.Result snapshot = samples.finish();
        if (snapshot.failed) return result("failed");
        if (!probeAllowed()) return result("monitoring_on");
        try {
            if (!adapter.isEnabled()) return result("unavailable");
        } catch (RuntimeException unavailable) {
            return result("unavailable");
        }
        return result(snapshot.count == 0 ? "no_signal" : "observed")
                .put("sampleCount", snapshot.count)
                .put("rssi", snapshot.latestRssi == null ? JSONObject.NULL : snapshot.latestRssi);
    }

    private static JSONObject result(String status) throws Exception {
        return new JSONObject().put("success", true).put("status", status);
    }
}
