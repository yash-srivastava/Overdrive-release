package com.overdrive.app.keygrab;

import android.util.SparseArray;
import android.util.SparseIntArray;
import android.view.KeyEvent;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.Locale;

/**
 * Raw evdev code <-> Android keycode for an input device, read from the same .kl file
 * Android uses for it, so the bindings see exactly the keycodes they see today. Labels
 * are resolved with {@link KeyEvent#keyCodeFromString}, which knows the firmware's own
 * labels (AUTO_MEDIA_NEXT_LP etc.) because it runs on the car's framework.
 */
final class KeyLayout {

    private final String path;
    private final SparseIntArray rawToAndroid = new SparseIntArray();
    private final SparseIntArray androidToRaw = new SparseIntArray();
    /** Raw code -> the label written in the .kl file (e.g. AUTO_MEDIA_NEXT_LP). */
    private final SparseArray<String> rawLabel = new SparseArray<>();
    private final StringBuilder unresolved = new StringBuilder();

    private KeyLayout(String path) { this.path = path; }

    static KeyLayout load(String path) throws IOException {
        KeyLayout l = new KeyLayout(path);
        try (BufferedReader r = new BufferedReader(new FileReader(path))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] f = line.trim().split("\\s+");
                // "key <raw> <LABEL> [flags]"; "key usage ..." lines are HID usages, not codes.
                if (f.length < 3 || !"key".equals(f[0]) || "usage".equals(f[1])) continue;
                int raw;
                try { raw = Integer.parseInt(f[1]); } catch (NumberFormatException e) { continue; }
                l.rawLabel.put(raw, f[2]);
                int code = KeyEvent.keyCodeFromString(f[2]);
                if (code == KeyEvent.KEYCODE_UNKNOWN) {
                    l.unresolved.append(' ').append(raw).append('=').append(f[2]);
                    continue;
                }
                l.rawToAndroid.put(raw, code);
                if (l.androidToRaw.indexOfKey(code) < 0) l.androidToRaw.put(code, raw);
            }
        }
        return l;
    }

    private static final String[] DIRS = {
        "/odm/usr/keylayout", "/vendor/usr/keylayout", "/system/usr/keylayout", "/data/system/devices/keylayout"
    };

    /**
     * The .kl file Android picks for a device, in Android's order: Vendor_Product_Version,
     * Vendor_Product, then the device name (characters other than letters, digits, '-' and '_'
     * become '_'), each looked up in /odm, /vendor, /system, /data/system/devices; then
     * Generic.kl. Null when none exists.
     */
    static String findPath(String name, int vendor, int product, int version) {
        java.util.List<String> names = new java.util.ArrayList<>();
        if (vendor != 0 || product != 0) {
            if (version != 0) {
                names.add(String.format(Locale.US, "Vendor_%04x_Product_%04x_Version_%04x", vendor, product, version));
            }
            names.add(String.format(Locale.US, "Vendor_%04x_Product_%04x", vendor, product));
        }
        if (name != null && !name.isEmpty()) names.add(name.replaceAll("[^A-Za-z0-9_-]", "_"));
        names.add("Generic");
        for (String n : names) {
            for (String d : DIRS) {
                File f = new File(d, n + ".kl");
                if (f.isFile()) return f.getPath();
            }
        }
        return null;
    }

    String path() { return path; }

    /** Android keycode for a raw code, or -1 when the layout doesn't map it. */
    int toAndroid(int raw) { return rawToAndroid.get(raw, -1); }

    /** Raw code for an Android keycode, or -1. */
    int toRaw(int androidCode) { return androidToRaw.get(androidCode, -1); }

    /** The .kl label for a raw code, or null. */
    String label(int raw) { return rawLabel.get(raw); }

    /** The .kl label for an Android keycode (its first raw code), or null. */
    String labelOfAndroid(int androidCode) {
        int raw = toRaw(androidCode);
        return raw < 0 ? null : rawLabel.get(raw);
    }

    int size() { return rawToAndroid.size(); }

    /** Raw codes in the file order of their keys (ascending raw code). */
    int rawAt(int i) { return rawToAndroid.keyAt(i); }

    String unresolved() { return unresolved.length() == 0 ? "none" : unresolved.toString().trim(); }

    String describe() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < rawToAndroid.size(); i++) {
            if (i > 0) sb.append(' ');
            sb.append(rawToAndroid.keyAt(i)).append("->").append(rawToAndroid.valueAt(i));
        }
        return sb.toString();
    }
}
