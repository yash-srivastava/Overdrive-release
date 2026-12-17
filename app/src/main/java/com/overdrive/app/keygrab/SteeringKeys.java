package com.overdrive.app.keygrab;

import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What this car's steering-wheel keys are, built from the car itself rather than a fixed list.
 *
 * <ul>
 *   <li><b>Physical keys.</b> The grabbed device's .kl file (the one Android uses) maps raw codes
 *       to labels and Android keycodes. Where the car sends a separate code for a long press, the
 *       file has a pair of labels, X and X_LP (or AUTO_X_LP): such a pair is ONE physical key
 *       with a short and a long press. A key without a partner is short only, since the head unit
 *       never sees how long a key was held (DOWN and UP arrive together).</li>
 *   <li><b>Names.</b> Known labels get a readable name; any other key that was actually pressed
 *       on this car is listed as "Key &lt;code&gt; (&lt;LABEL&gt;)".</li>
 *   <li><b>Keys seen.</b> Which keys the grab loop saw on the steering device, with a press
 *       count only (no times), kept in {@code key_observer.json} across restarts.</li>
 *   <li><b>Model gate.</b> Exclusive capture is confirmed on the BYD Seal (DiLink 3), when the
 *       owner picked that model or it was detected. On any other model, or a model that is only
 *       a historic default, it runs only after the owner acknowledged it once, the same approach
 *       as seat positions.</li>
 * </ul>
 */
public final class SteeringKeys {

    private static final DaemonLogger log = DaemonLogger.getInstance("KeyGrab");

    private static final String STATE_FILE = com.overdrive.app.util.ScratchRoot.path("key_observer.json");

    /** Models exclusive capture was built and tested on (lower case, as the vehicle settings store them). */
    private static final String[] CONFIRMED_MODELS = {"seal"};

    /** Readable names for known .kl labels. The i18n id is automation.steering_key_&lt;label lower case&gt;. */
    private static final String[] KNOWN = {
        "MEDIA_NEXT", "MEDIA_PREVIOUS", "AUTO_MODE", "AUTO_VOLUME_UP", "AUTO_VOLUME_DOWN",
        "AUTO_VOLUME_MUTE", "AUTO_MEDIA_VOICE", "DIAL_ANSWER_CALL", "HANGUP_CALL",
        "AUTO_MULTIPLEXING", "AUTO_VIDEO", "AUTO_CUSTOM_KEY", "SCREEN_SAVER",
    };

    private static volatile KeyLayout layout;
    /** The .kl file the layout was read from (or looked for), as Android picks it for the device. */
    private static volatile String layoutPath;
    private static volatile int devVendor, devProduct, devVersion;
    /** longToShort of the loaded layout, computed once (resolve() runs on every key). */
    private static volatile Map<Integer, Integer> l2s = new HashMap<>();

    private SteeringKeys() {}

    // ── Layout and physical keys ─────────────────────────────────────────────────────────

    /** The wheel device's ids, from the daemon's device scan, so the layout matches Android's choice. */
    static void setDeviceIds(int vendor, int product, int version) {
        devVendor = vendor;
        devProduct = product;
        devVersion = version;
    }

    /**
     * The wheel device's layout, found like Android does ({@link KeyLayout#findPath}: vendor and
     * product file, then the device name, then Generic) and loaded once per file; null without one.
     */
    static KeyLayout layout() {
        String want = KeyLayout.findPath(KeyGrabDaemon.DEVICE_NAME, devVendor, devProduct, devVersion);
        KeyLayout l = layout;
        if (want == null ? layoutPath == null && l == null : want.equals(layoutPath)) return l;
        synchronized (SteeringKeys.class) {
            if (want == null) {
                if (layoutPath != null || layout != null) log.info("no key layout for " + KeyGrabDaemon.DEVICE_NAME);
                layout = null;
                layoutPath = null;
                return null;
            }
            if (want.equals(layoutPath)) return layout;
            layoutPath = want;
            try {
                KeyLayout l0 = KeyLayout.load(want);
                l2s = longToShort(l0);
                layout = l0;
                log.info("layout " + want + ": " + l0.size() + " keys [" + l0.describe()
                        + "] unresolved: " + l0.unresolved());
            } catch (Throwable t) {
                layout = null;
                log.info("no layout " + want + " (" + t.getMessage() + "): key list from keys seen only");
            }
            return layout;
        }
    }

    /** True once the layout file was read (false on a car without it, or before the first use). */
    public static boolean layoutLoaded() { return layout() != null; }

    private static String norm(String label) {
        String s = label.toUpperCase(Locale.ROOT);
        if (s.endsWith("_LP")) s = s.substring(0, s.length() - 3);
        if (s.startsWith("AUTO_")) s = s.substring(5);
        return s;
    }

    private static boolean isLongLabel(String label) {
        return label != null && label.toUpperCase(Locale.ROOT).endsWith("_LP");
    }

    /** Long-press keycode -> its short partner's keycode, from the label pairs. */
    private static Map<Integer, Integer> longToShort(KeyLayout l) {
        Map<String, Integer> shortByNorm = new HashMap<>();
        for (int i = 0; i < l.size(); i++) {
            int raw = l.rawAt(i);
            String lab = l.label(raw);
            if (lab != null && !isLongLabel(lab)) shortByNorm.putIfAbsent(norm(lab), l.toAndroid(raw));
        }
        Map<Integer, Integer> out = new HashMap<>();
        for (int i = 0; i < l.size(); i++) {
            int raw = l.rawAt(i);
            String lab = l.label(raw);
            if (!isLongLabel(lab)) continue;
            Integer s = shortByNorm.get(norm(lab));
            if (s != null) out.put(l.toAndroid(raw), s);
        }
        return out;
    }

    /** A received keycode as (physical key = its short keycode, press). */
    public static final class Press {
        public final int key;
        public final String press;
        Press(int key, String press) { this.key = key; this.press = press; }
    }

    /** Which physical key and press a received keycode is: a long-press code maps to its short partner. */
    public static Press resolve(int keycode) {
        layout();
        Integer s = l2s.get(keycode);
        return s != null ? new Press(s, "long") : new Press(keycode, "short");
    }

    /** The long-press keycode of a physical key, or -1 when the car sends none for it. */
    public static int longCodeOf(int key) {
        layout();
        for (Map.Entry<Integer, Integer> e : l2s.entrySet()) {
            if (e.getValue() == key) return e.getKey();
        }
        return -1;
    }

    /** One physical key for the trigger list. */
    public static final class Key {
        public final int code;
        public final String label;       // .kl label, or null
        public final String nameId;      // i18n id, or null when unnamed
        public final String fallback;    // "Key 309 (AUTO_MULTIPLEXING)"
        public final int longCode;       // -1 when no long press
        public final boolean seen;
        Key(int code, String label, String nameId, int longCode, boolean seen) {
            this.code = code;
            this.label = label;
            this.nameId = nameId;
            this.fallback = "Key " + code + (label != null ? " (" + label + ")" : "");
            this.longCode = longCode;
            this.seen = seen;
        }
    }

    /**
     * The keys a steering-key trigger can use on this car: every known key in the layout, plus
     * every other key that was pressed on the grabbed device. Long-press codes are folded into
     * their physical key.
     */
    public static List<Key> keys() {
        Map<Integer, Key> out = new LinkedHashMap<>();
        KeyLayout l = layout();
        java.util.Set<Integer> seen = seenCodes();
        if (l != null) {
            for (String known : KNOWN) {
                for (int i = 0; i < l.size(); i++) {
                    int raw = l.rawAt(i);
                    if (!known.equals(l.label(raw))) continue;
                    int code = l.toAndroid(raw);
                    if (!out.containsKey(code)) out.put(code, key(l, code, seen.contains(code)));
                }
            }
        }
        for (int code : seen) {
            Integer s = l2s.get(code);
            int k = s != null ? s : code;
            if (!out.containsKey(k)) out.put(k, key(l, k, true));
        }
        return new ArrayList<>(out.values());
    }

    private static Key key(KeyLayout l, int code, boolean seen) {
        String lab = l == null ? null : l.labelOfAndroid(code);
        String nameId = null;
        if (lab != null) {
            for (String k : KNOWN) {
                if (k.equals(lab)) { nameId = "automation.steering_key_" + k.toLowerCase(Locale.ROOT); break; }
            }
        }
        return new Key(code, lab, nameId, longCodeOf(code), seen);
    }

    // ── Keys seen (grab loop, steering device only) ──────────────────────────────────────

    /** device name -> raw code -> {code,label,count,repeats}. No times: this is not a key log. */
    private static final Map<String, Map<Integer, JSONObject>> seenByDevice = new LinkedHashMap<>();
    private static boolean loaded;
    private static boolean dirty;

    private static void loadState() {
        if (loaded) return;
        loaded = true;
        try {
            File f = new File(STATE_FILE);
            if (!f.isFile()) return;
            JSONObject root = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            JSONObject seen = root.optJSONObject("seen");
            if (seen != null) {
                for (java.util.Iterator<String> it = seen.keys(); it.hasNext(); ) {
                    String dev = it.next();
                    // Earlier builds also counted keys of other input devices; keep the wheel only.
                    if (!KeyGrabDaemon.DEVICE_NAME.equals(dev)) continue;
                    JSONObject codes = seen.optJSONObject(dev);
                    if (codes == null) continue;
                    Map<Integer, JSONObject> m = new LinkedHashMap<>();
                    for (java.util.Iterator<String> c = codes.keys(); c.hasNext(); ) {
                        String raw = c.next();
                        try {
                            JSONObject e = codes.getJSONObject(raw);
                            // Files from earlier builds also held press times; drop them.
                            for (String old : new String[]{"first", "last", "downAt", "minHoldMs", "maxHoldMs"}) e.remove(old);
                            m.put(Integer.parseInt(raw), e);
                        } catch (Throwable ignored) { }
                    }
                    seenByDevice.put(dev, m);
                }
                dirty = true;   // rewrite once so times from earlier builds leave the file
            }
            JSONObject acked = root.optJSONObject("ackedModels");
            if (acked != null) {
                for (java.util.Iterator<String> it = acked.keys(); it.hasNext(); ) ackedModels.add(it.next());
            }
        } catch (Throwable t) {
            log.warn("could not read " + STATE_FILE + ": " + t);
        }
    }

    /**
     * Records one key event: a press count per key, no times. Returns true the first time this
     * raw code is seen on this device (the caller logs it).
     */
    static synchronized boolean record(String device, int raw, int code, String label, int value) {
        loadState();
        Map<Integer, JSONObject> m = seenByDevice.get(device);
        if (m == null) { m = new LinkedHashMap<>(); seenByDevice.put(device, m); }
        JSONObject e = m.get(raw);
        boolean first = e == null;
        try {
            if (first) {
                e = new JSONObject();
                e.put("code", code);
                if (label != null) e.put("label", label);
                e.put("count", 0);
                m.put(raw, e);
            }
            if (value == 1) {
                e.put("count", e.optInt("count") + 1);
            } else if (value == 2) {
                e.put("repeats", e.optInt("repeats") + 1);
            }
        } catch (Throwable ignored) { }
        dirty = true;
        return first;
    }

    /** Keycodes seen on the grabbed device. */
    private static synchronized java.util.Set<Integer> seenCodes() {
        loadState();
        java.util.Set<Integer> out = new java.util.LinkedHashSet<>();
        Map<Integer, JSONObject> m = seenByDevice.get(KeyGrabDaemon.DEVICE_NAME);
        if (m != null) for (JSONObject e : m.values()) {
            int c = e.optInt("code", -1);
            if (c > 0) out.add(c);
        }
        return out;
    }

    /** Writes the state file when something changed. Called from the observer thread, throttled. */
    static void flush() {
        String text;
        synchronized (SteeringKeys.class) {
            if (!dirty) return;
            dirty = false;
            text = stateJson(true).toString();
        }
        try {
            File f = new File(STATE_FILE);
            File tmp = new File(STATE_FILE + ".tmp");
            Files.write(tmp.toPath(), text.getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(f)) log.warn("could not save " + STATE_FILE);
        } catch (Throwable t) {
            log.warn("save " + STATE_FILE + " failed: " + t);
        }
    }

    private static synchronized JSONObject stateJson(boolean forFile) {
        loadState();
        JSONObject root = new JSONObject();
        try {
            JSONObject seen = new JSONObject();
            for (Map.Entry<String, Map<Integer, JSONObject>> d : seenByDevice.entrySet()) {
                JSONObject codes = new JSONObject();
                for (Map.Entry<Integer, JSONObject> e : d.getValue().entrySet()) codes.put(String.valueOf(e.getKey()), e.getValue());
                seen.put(d.getKey(), codes);
            }
            root.put("seen", seen);
            if (forFile) {
                JSONObject acked = new JSONObject();
                for (String m : ackedModels) acked.put(m, true);
                root.put("ackedModels", acked);
            }
        } catch (Throwable ignored) { }
        return root;
    }

    /**
     * For GET /api/keymap/keys: model gate, the trigger key list, the input devices of the last
     * scan with their layout files, and every key seen per device.
     */
    public static JSONObject describe() {
        JSONObject out = stateJson(false);
        try {
            putGate(out);
            KeyLayout l = layout();
            out.put("layout", l == null ? JSONObject.NULL : l.path());
            JSONArray keys = new JSONArray();
            for (Key k : keys()) {
                JSONObject j = new JSONObject();
                j.put("code", k.code);
                if (k.label != null) j.put("label", k.label);
                j.put("name", k.nameId != null ? com.overdrive.app.server.Messages.get(k.nameId) : k.fallback);
                j.put("long", k.longCode >= 0);
                j.put("seen", k.seen);
                keys.put(j);
            }
            out.put("keys", keys);
        } catch (Throwable ignored) { }
        return out;
    }

    // ── Model gate ───────────────────────────────────────────────────────────────────────

    private static final java.util.Set<String> ackedModels = new java.util.LinkedHashSet<>();

    /** The selected vehicle model (lower case), or "" when none is set. */
    public static String modelId() {
        try {
            String m = com.overdrive.app.config.UnifiedConfigManager.getSelectedVehicleModelId();
            return m == null ? "" : m.trim().toLowerCase(Locale.US);
        } catch (Throwable t) {
            return "";
        }
    }

    /** How the model was set: user, auto, legacy (written before provenance existed) or unset. */
    static String modelSource() {
        try {
            JSONObject v = com.overdrive.app.config.UnifiedConfigManager.getVehicle();
            return com.overdrive.app.config.VehicleModelSelection.normalizeSource(
                    v.optString("modelSource", ""), v.optString("modelId", ""));
        } catch (Throwable t) {
            return com.overdrive.app.config.VehicleModelSelection.SOURCE_UNSET;
        }
    }

    /** Exclusive capture was tested on this model (the Seal, on DiLink 3). */
    public static boolean isModelConfirmed(String model) {
        boolean diLink5 = false;
        try { diLink5 = com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected(); } catch (Throwable ignored) { }
        return isModelConfirmed(model, modelSource(), diLink5);
    }

    /**
     * A confirmed model counts only when the owner picked it or it was detected. Older installs
     * carry "seal" as the historic default (source legacy or unset), which says nothing about
     * the car, so those need the one-time acknowledgement like any other model.
     */
    static boolean isModelConfirmed(String model, String source, boolean diLink5) {
        if (diLink5) return false;
        if (!com.overdrive.app.config.VehicleModelSelection.SOURCE_USER.equals(source)
                && !com.overdrive.app.config.VehicleModelSelection.SOURCE_AUTO.equals(source)) return false;
        for (String c : CONFIRMED_MODELS) if (c.equals(model)) return true;
        return false;
    }

    /** The owner acknowledged running it on this (unconfirmed) model. "" stands for "no model set". */
    public static synchronized boolean isModelAcknowledged(String model) {
        loadState();
        return ackedModels.contains(model == null ? "" : model);
    }

    public static synchronized void acknowledgeModel(String model) {
        loadState();
        if (ackedModels.add(model == null ? "" : model)) {
            dirty = true;
            log.info("exclusive capture acknowledged for unconfirmed model '" + model + "'");
        }
        flush();
    }

    /**
     * False on DiLink 5: the wheel keys don't reach Android's input devices there, so there is
     * nothing to grab. Refused whatever the model or an acknowledgement says.
     */
    public static boolean captureSupported() {
        try {
            return !com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected();
        } catch (Throwable t) {
            return true;
        }
    }

    /** Supported here, and confirmed or acknowledged by the owner: the grab may run on this car. */
    public static boolean modelAllowed() {
        if (!captureSupported()) return false;
        String m = modelId();
        return isModelConfirmed(m) || isModelAcknowledged(m);
    }

    /** modelId, modelConfirmed, modelAcknowledged, exclusiveSupported, for the key mapping page. */
    public static void putGate(JSONObject out) {
        String m = modelId();
        try {
            out.put("modelId", m.isEmpty() ? JSONObject.NULL : m);
            out.put("modelConfirmed", isModelConfirmed(m));
            out.put("modelAcknowledged", isModelAcknowledged(m));
            out.put("exclusiveSupported", captureSupported());
        } catch (Throwable ignored) { }
    }
}
