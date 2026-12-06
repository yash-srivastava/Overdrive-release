package com.overdrive.app.notifications.push;

import com.overdrive.app.notifications.CategoryRegistry;
import com.overdrive.app.notifications.NotificationEvent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Set;

/**
 * Per-device Web Push subscription with user preferences.
 *
 * <p>Persisted as JSON; one entry per phone the user installed the PWA on.
 * Preferences (muted categories, severity floor, quiet hours) are scoped to
 * this subscription so each device can have its own notification settings.
 */
public final class PushSubscription {

    /** Stable identifier — derived from the endpoint URL hash to keep PII out of file names. */
    public final String id;
    public final String endpoint;
    /** P-256 public key from PushSubscription.toJSON().keys.p256dh, raw 65 bytes. */
    public final byte[] p256dh;
    /** 16-byte auth secret from PushSubscription.toJSON().keys.auth. */
    public final byte[] auth;
    /** User-visible label, e.g. "iPhone 11 Pro". May be null. */
    public final String label;
    public final long createdAt;

    public volatile long lastSeenAt;
    /** Categories the user has muted on this device. */
    public final Set<String> mutedCategories;
    /** Severity floor — events below this are dropped before encryption. */
    public volatile NotificationEvent.Severity minSeverity;
    /** Quiet hours window. May be null. */
    public volatile QuietHours quietHours;

    public PushSubscription(String id, String endpoint, byte[] p256dh, byte[] auth,
                            String label, long createdAt) {
        this.id = id;
        this.endpoint = endpoint;
        this.p256dh = p256dh;
        this.auth = auth;
        this.label = label;
        this.createdAt = createdAt;
        this.lastSeenAt = createdAt;
        this.mutedCategories = new HashSet<>();
        this.minSeverity = NotificationEvent.Severity.INFO;
        this.quietHours = null;
    }

    /**
     * The set of category ids a BRAND-NEW device should start out muting —
     * every registry entry marked {@code defaultEnabled:false} (e.g.
     * {@code surveillance.motion.notice}, the legacy {@code surveillance.motion},
     * and the two door categories).
     *
     * <p>Historically {@code defaultEnabled} was dead metadata: a fresh
     * subscription began with an EMPTY mute set, so a category the registry
     * declared off-by-default actually delivered until the user hunted it down
     * on the Notifications page and muted it manually. This seeds the mute set
     * so "off by default" is honoured on first subscribe, for ALL such
     * categories, not just surveillance notices.
     *
     * <p>Only ever called for a genuinely new device — re-subscribe keeps the
     * device's existing explicit choices (see {@code NotificationApiHandler}),
     * so a user who deliberately turned a default-off category ON is never
     * re-muted. Null-safe: a null registry yields an empty set (fail-open to
     * the pre-existing "nothing muted" behaviour rather than muting blindly).
     */
    public static Set<String> defaultMutedCategories(CategoryRegistry registry) {
        Set<String> muted = new HashSet<>();
        if (registry == null) return muted;
        for (CategoryRegistry.Entry e : registry.all().values()) {
            if (!e.defaultEnabled) muted.add(e.id);
        }
        return muted;
    }

    public boolean isMuted(String category) {
        if (mutedCategories.contains(category)) return true;
        // dotted-prefix mute: muting "vehicle.health" mutes "vehicle.health.tyre.leak" too
        for (String muted : mutedCategories) {
            if (muted.endsWith(".*")) {
                String prefix = muted.substring(0, muted.length() - 1);
                if (category.startsWith(prefix)) return true;
            }
        }
        return false;
    }

    public boolean inQuietHours(long now) {
        return quietHours != null && quietHours.contains(now);
    }

    /** Disk representation; includes the delivery credentials. */
    public JSONObject toJson() {
        JSONObject j = new JSONObject();
        try {
            j.put("id", id);
            j.put("endpoint", endpoint);
            j.put("p256dh", B64Url.enc(p256dh));
            j.put("auth", B64Url.enc(auth));
            putMetadata(j, label);
        } catch (Exception ignored) {}
        return j;
    }

    /** API representation: deliberately excludes endpoint and delivery credentials. */
    public JSONObject toPublicJson() throws JSONException {
        JSONObject j = new JSONObject().put("id", id);
        putMetadata(j, label == null ? "" : label);
        return j;
    }

    private void putMetadata(JSONObject j, String jsonLabel) throws JSONException {
        if (jsonLabel != null) j.put("label", jsonLabel);
        j.put("createdAt", createdAt);
        j.put("lastSeenAt", lastSeenAt);
        JSONArray muted = new JSONArray();
        for (String c : mutedCategories) muted.put(c);
        j.put("mutedCategories", muted);
        j.put("minSeverity", minSeverity.name().toLowerCase(java.util.Locale.US));
        QuietHours hours = quietHours;
        if (hours != null) j.put("quietHours", hours.toJson());
    }

    /** Apply only the preference fields present in an API request. */
    public void applyPreferences(JSONObject j) throws JSONException {
        if (j.has("mutedCategories")) replaceMuted(j.getJSONArray("mutedCategories"));
        if (j.has("minSeverity")) {
            try { minSeverity = parseSeverity(j.getString("minSeverity")); }
            catch (Exception ignored) {}
        }
        if (j.has("quietHours")) {
            Object raw = j.get("quietHours");
            quietHours = raw == JSONObject.NULL ? null : QuietHours.fromJson((JSONObject) raw);
        }
    }

    private void replaceMuted(JSONArray muted) throws JSONException {
        mutedCategories.clear();
        for (int i = 0; i < muted.length(); i++) mutedCategories.add(muted.getString(i));
    }

    private static NotificationEvent.Severity parseSeverity(String severity) {
        return NotificationEvent.Severity.valueOf(severity.toUpperCase(java.util.Locale.US));
    }

    public static PushSubscription fromJson(JSONObject j) throws Exception {
        byte[] p256dh = B64Url.dec(j.getString("p256dh"));
        byte[] auth = B64Url.dec(j.getString("auth"));

        PushSubscription s = new PushSubscription(
                j.getString("id"),
                j.getString("endpoint"),
                p256dh,
                auth,
                j.optString("label", null),
                j.optLong("createdAt", System.currentTimeMillis())
        );
        s.lastSeenAt = j.optLong("lastSeenAt", s.createdAt);

        JSONArray muted = j.optJSONArray("mutedCategories");
        if (muted != null) s.replaceMuted(muted);

        String sev = j.optString("minSeverity", "info");
        try {
            s.minSeverity = parseSeverity(sev);
        } catch (Exception ignored) {
            s.minSeverity = NotificationEvent.Severity.INFO;
        }

        JSONObject qh = j.optJSONObject("quietHours");
        if (qh != null) s.quietHours = QuietHours.fromJson(qh);

        return s;
    }

    public static final class QuietHours {
        public final int startMin; // minutes since local midnight
        public final int endMin;
        public final boolean allowCritical;

        public QuietHours(int startMin, int endMin, boolean allowCritical) {
            this.startMin = startMin;
            this.endMin = endMin;
            this.allowCritical = allowCritical;
        }

        private JSONObject toJson() throws JSONException {
            return new JSONObject().put("startMin", startMin).put("endMin", endMin)
                    .put("allowCritical", allowCritical);
        }

        private static QuietHours fromJson(JSONObject j) throws JSONException {
            return new QuietHours(j.getInt("startMin"), j.getInt("endMin"),
                    j.optBoolean("allowCritical", true));
        }

        public boolean contains(long epochMillis) {
            java.util.Calendar c = java.util.Calendar.getInstance();
            c.setTimeInMillis(epochMillis);
            int min = c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE);
            if (startMin == endMin) return false;
            if (startMin < endMin) {
                return min >= startMin && min < endMin;
            } else {
                // wraps midnight
                return min >= startMin || min < endMin;
            }
        }
    }
}
