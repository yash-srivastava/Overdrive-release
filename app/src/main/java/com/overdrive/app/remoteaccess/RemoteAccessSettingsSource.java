package com.overdrive.app.remoteaccess;

import com.overdrive.app.config.BluetoothKeepAlivePolicy;
import com.overdrive.app.config.UnifiedConfigManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Iterator;
import java.util.Objects;

/**
 * What {@link RemoteAccessSettings#read()} derives its settings from: the config's
 * {@code remoteAccess} section, copied exactly (keys in the same order, values of the same
 * types), and its keep-alive answer. read() keeps nothing else but the DI5 fallback detail, so
 * while the config holds the same source and that detail is unchanged, read() derives the same
 * settings again; a holder of them need not re-derive, print and compare them to know that.
 * Not thread-safe: callers serialize use of one instance.
 */
public final class RemoteAccessSettingsSource {

    private final JSONObject section; // exact private copy; null when the config has none
    private final boolean keepBluetoothOn;
    private boolean derived;
    private String fallbackAfterDerive;

    private RemoteAccessSettingsSource(JSONObject section, boolean keepBluetoothOn) {
        this.section = section;
        this.keepBluetoothOn = keepBluetoothOn;
    }

    /** The current config's source; null when it cannot be read or copied exactly. */
    public static RemoteAccessSettingsSource current() {
        try {
            return of(UnifiedConfigManager.loadConfig());
        } catch (Exception unreadable) {
            return null;
        }
    }

    static RemoteAccessSettingsSource of(JSONObject config) {
        if (config == null) return null;
        try {
            JSONObject live = config.optJSONObject(RemoteAccessSettings.SECTION);
            return new RemoteAccessSettingsSource(live == null ? null : copyObject(live),
                    BluetoothKeepAlivePolicy.enabled(config));
        } catch (RuntimeException uncopyable) {
            // A value of a type with no exact copy, or a concurrent in-place writer.
            return null;
        }
    }

    /** {@link RemoteAccessSettings#read()} for a config holding this source. */
    public JSONObject settings() {
        JSONObject settings = RemoteAccessSettings.read(section, keepBluetoothOn);
        fallbackAfterDerive = RemoteAccessSettings.di5PersistedFallbackDetail();
        derived = true;
        return settings;
    }

    /**
     * After {@link #settings()}: true when the current config still holds this source and the
     * DI5 fallback detail is what that derivation left, so read() would derive equal settings.
     */
    public boolean isCurrent() {
        if (!derived) return false;
        try {
            return holdsThisSource(UnifiedConfigManager.loadConfig());
        } catch (Exception unreadable) {
            return false;
        }
    }

    boolean holdsThisSource(JSONObject config) {
        if (!derived || config == null) return false;
        try {
            return keepBluetoothOn == BluetoothKeepAlivePolicy.enabled(config)
                    && Objects.equals(fallbackAfterDerive, RemoteAccessSettings.di5PersistedFallbackDetail())
                    && sameObject(section, config.optJSONObject(RemoteAccessSettings.SECTION));
        } catch (RuntimeException concurrentWriter) {
            return false;
        }
    }

    private static JSONObject copyObject(JSONObject source) {
        JSONObject copy = new JSONObject();
        Iterator<String> keys = source.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            try {
                copy.put(key, copyValue(source.opt(key)));
            } catch (JSONException invalid) {
                throw new IllegalArgumentException(invalid);
            }
        }
        return copy;
    }

    private static Object copyValue(Object value) {
        if (value instanceof JSONObject) return copyObject((JSONObject) value);
        if (value instanceof JSONArray) {
            JSONArray source = (JSONArray) value;
            JSONArray copy = new JSONArray();
            for (int i = 0; i < source.length(); i++) copy.put(copyValue(source.opt(i)));
            return copy;
        }
        if (isImmutableLeaf(value)) return value;
        throw new IllegalArgumentException("No exact copy of a settings value");
    }

    // The types JSON text parses to, plus the other immutable ones a put() may store.
    private static boolean isImmutableLeaf(Object value) {
        return value == JSONObject.NULL || value instanceof String || value instanceof Boolean
                || value instanceof Integer || value instanceof Long || value instanceof Double
                || value instanceof Float || value instanceof Short || value instanceof Byte
                || value instanceof BigInteger || value instanceof BigDecimal;
    }

    // Same keys in the same iteration order (toString prints them in it), same leaf types and values.
    private static boolean sameObject(JSONObject copy, JSONObject live) {
        if (copy == null || live == null) return copy == live;
        if (copy.length() != live.length()) return false;
        Iterator<String> copyKeys = copy.keys();
        Iterator<String> liveKeys = live.keys();
        while (copyKeys.hasNext()) {
            if (!liveKeys.hasNext()) return false;
            String key = copyKeys.next();
            if (!key.equals(liveKeys.next()) || !sameValue(copy.opt(key), live.opt(key))) return false;
        }
        return !liveKeys.hasNext();
    }

    private static boolean sameValue(Object copy, Object live) {
        if (copy instanceof JSONObject) {
            return live instanceof JSONObject && sameObject((JSONObject) copy, (JSONObject) live);
        }
        if (copy instanceof JSONArray) {
            if (!(live instanceof JSONArray)) return false;
            JSONArray copyArray = (JSONArray) copy;
            JSONArray liveArray = (JSONArray) live;
            if (copyArray.length() != liveArray.length()) return false;
            for (int i = 0; i < copyArray.length(); i++) {
                if (!sameValue(copyArray.opt(i), liveArray.opt(i))) return false;
            }
            return true;
        }
        return live != null && copy.getClass() == live.getClass() && copy.equals(live);
    }
}
