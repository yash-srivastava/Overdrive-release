package com.overdrive.app.remoteaccess;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.ParcelUuid;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** App-process only. Keep secrets out of the shared, exportable phone settings. */
final class PhoneBeaconScan {
    private static final ParcelUuid SERVICE = ParcelUuid.fromString("d2385d27-3e07-4624-8fda-e4710b95776c");
    private final SharedPreferences prefs;
    private final SharedPreferences history;
    private final Map<Integer, byte[]> keys = new HashMap<>();
    private final Map<Integer, String> addresses = new HashMap<>();
    private final Map<Integer, Integer> accepted = new HashMap<>();
    private final Map<String, Long> seen = new HashMap<>();
    private final Set<String> pending = new HashSet<>();
    private BluetoothLeScanner scanner;
    private ScanCallback callback;
    private long retryAt;
    private boolean closed;

    PhoneBeaconScan(Context context) {
        history = context.getSharedPreferences("phone_beacon_history", Context.MODE_PRIVATE);
        prefs = context.getSharedPreferences("phone_beacons", Context.MODE_PRIVATE);
    }

    // Also called on settings apply to forget phones removed from the approved roster.
    synchronized boolean configure(JSONArray phones, JSONObject change) throws Exception {
        Set<String> approved = new HashSet<>();
        Set<String> enabled = new HashSet<>();
        for (int i = 0; i < phones.length(); i++) {
            JSONObject phone = phones.getJSONObject(i);
            String address = phone.getString("address");
            approved.add(address);
            if (phone.optBoolean("enabled")) enabled.add(address);
        }
        SharedPreferences.Editor edit = prefs.edit();
        SharedPreferences.Editor replay = history.edit();
        for (String address : prefs.getAll().keySet()) {
            if (!approved.contains(address)) {
                replay.remove("hint:" + address);
                edit.remove(address);
                replay.remove(address);
            }
        }
        if (change != null) {
            String address = change.getString("address");
            if (!approved.contains(address)) return false;
            String registration = null;
            if (change.has("key")) {
                int id = change.getInt("phoneId");
                for (String other : approved) {
                    if (!other.equals(address) && prefs.getString(other, "").startsWith(id + ":"))
                        return false;
                }
                registration = id + ":" + change.getString("key");
            }
            if (!java.util.Objects.equals(registration, prefs.getString(address, null))) {
                edit.putString(address, registration);
                replay.remove(address);
                seen.remove(address);
                pending.remove(address);
            }
        }
        if (!edit.commit()) {
            keys.clear();
            addresses.clear();
            stop();
            return false;
        }
        replay.apply();
        accepted.clear();
        keys.clear();
        addresses.clear();
        for (String address : enabled) {
            String value = prefs.getString(address, null);
            if (value == null) continue;
            int split = value.indexOf(':');
            int id = Integer.parseInt(value.substring(0, split));
            keys.put(id, Base64.getDecoder().decode(value.substring(split + 1)));
            addresses.put(id, address);
            accepted.put(id, history.getInt(address, Integer.MIN_VALUE));
        }
        if (keys.isEmpty()) stop();
        return true;
    }

    synchronized void update(BluetoothAdapter adapter, Integer power) {
        if (closed || keys.isEmpty()) return;
        try {
            if (power == null || power != 0 || adapter == null || !adapter.isEnabled()) {
                stop();
                return;
            }
            if (callback != null || BleAdvertisementProbe.busy() || SystemClock.elapsedRealtime() < retryAt) return;
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) return;
            callback = new ScanCallback() {
                @Override public void onScanResult(int type, ScanResult result) {
                    receive(this, result.getScanRecord());
                }

                @Override public void onScanFailed(int error) {
                    synchronized (PhoneBeaconScan.this) {
                        if (callback == this) failed();
                    }
                }
            };
            // The manufacturer field is in the scan response. Keep Android's default scan requests.
            scanner.startScan(Collections.singletonList(new ScanFilter.Builder().setServiceUuid(SERVICE).build()),
                    new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(), callback);
        } catch (RuntimeException unavailable) {
            failed();
        }
    }

    private void failed() {
        stop();
        retryAt = SystemClock.elapsedRealtime() + 30_000;
    }

    private synchronized void receive(ScanCallback source, ScanRecord record) {
        if (source != callback || record == null || record.getServiceUuids() == null
                || !record.getServiceUuids().contains(SERVICE)) return;
        byte[] data = record.getManufacturerSpecificData(0xffff);
        Integer id = PhoneBeaconVerifier.verify(data, System.currentTimeMillis() / 1000, keys, accepted);
        if (id == null) return;
        int window = ByteBuffer.wrap(data).getInt(5);
        String address = addresses.get(id);
        accepted.put(id, window);
        history.edit().putInt(address, window).apply();
        seen.put(address, SystemClock.elapsedRealtime());
        pending.add(address);
        notifyAll();
    }

    synchronized boolean scanning(String address) {
        return callback != null && addresses.containsValue(address);
    }

    synchronized boolean awaitHint(String address, long deadline) throws InterruptedException {
        while (!closed && !pending.contains(address)) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) return false;
            wait(remaining);
        }
        return !closed;
    }

    synchronized boolean take(String address, boolean disconnected) {
        if (!pending.remove(address) || !disconnected) return false;
        long now = SystemClock.elapsedRealtime();
        long previous = history.getLong("hint:" + address, -15_000);
        if (now - seen.get(address) >= 5_000 || now >= previous && now - previous < 15_000) return false;
        history.edit().putLong("hint:" + address, now).apply();
        return true;
    }

    synchronized void describe(String address, JSONObject status) throws Exception {
        if (!addresses.containsValue(address)) return;
        status.put("beaconRegistered", true);
        if (seen.containsKey(address))
            status.put("beaconAgeMs", SystemClock.elapsedRealtime() - seen.get(address));
    }

    synchronized void close() {
        closed = true;
        notifyAll();
        stop();
    }

    private void stop() {
        ScanCallback old = callback;
        callback = null;
        pending.clear();
        try {
            if (old != null) scanner.stopScan(old);
        } catch (RuntimeException ignored) {}
    }
}
