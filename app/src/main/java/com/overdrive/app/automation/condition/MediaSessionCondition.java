package com.overdrive.app.automation.condition;

import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.os.Bundle;

import com.overdrive.app.automation.AutomationCondition;
import com.overdrive.app.automation.MediaSessions;
import com.overdrive.app.automation.type.AppType;
import com.overdrive.app.automation.type.EnumType;
import com.overdrive.app.automation.type.StringType;
import com.overdrive.app.automation.value.Label;
import com.overdrive.app.automation.value.StringValue;
import com.overdrive.app.automation.value.Value;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;

/**
 * Condition: another app's media session, read LIVE when the condition is evaluated.
 *
 * <p>Variables: {@code package} (the app), {@code check} (what to read) and {@code extraKey}
 * (for {@code check=extra}). The value is a string compared with eq/neq:
 * <ul>
 *   <li>{@code present}: "true" when the app has an active media session, else "false"</li>
 *   <li>{@code state}: the PlaybackState as playing / paused / stopped / buffering /
 *       connecting / error / none ("none" also when there is no session)</li>
 *   <li>{@code extra}: the PlaybackState extra {@code extraKey} as a string
 *       (String.valueOf, so a boolean extra reads "true"/"false"); "" when the extra, the
 *       state or the session is missing</li>
 * </ul>
 * Example: package com.example.radio, check extra, extraKey radio.active, eq "true".
 *
 * <p><b>How it fits the engine.</b> Conditions compare the value
 * {@code Automations.getStateValue(eventData)} returns for their {@link EventData} key. For
 * every other condition that is the value a publisher stored in the state map; for
 * {@code mediaSession} keys {@code getStateValue} instead calls {@link #liveValue}, which
 * queries the MediaSessionManager there and then. Nothing is stored and there is no poller,
 * so the condition works wherever conditions are evaluated: in the key fast path
 * ({@code Automations.matchKeyNow}), in ordinary event-triggered automations (checked when
 * their trigger fires and again at fire time after a delay), in If / Wait-until actions and
 * as a {@code ${signal:mediaSession:...}} reference. It is CONDITION-ONLY: a media session
 * change publishes no event, so it cannot trigger an automation.
 */
public class MediaSessionCondition extends EventCondition {
    public static final String TYPE = "mediaSession";
    static final String PACKAGE = "package";
    static final String CHECK = "check";
    static final String EXTRA_KEY = "extraKey";
    static final String CHECK_PRESENT = "present";
    static final String CHECK_STATE = "state";
    static final String CHECK_EXTRA = "extra";

    private static final AppType PACKAGE_TYPE =
            new AppType(new Label(PACKAGE, "automation.media_session_package"));
    private static final EnumType CHECK_TYPE = new EnumType(
            new Label(CHECK, "automation.media_session_check"),
            new Label(CHECK_PRESENT, "automation.media_session_check_present"),
            new Label(CHECK_STATE, "automation.media_session_check_state"),
            new Label(CHECK_EXTRA, "automation.media_session_check_extra"));
    private static final StringType EXTRA_KEY_TYPE =
            new StringType(new Label(EXTRA_KEY, "automation.media_session_extra_key"), 128);

    public MediaSessionCondition() {
        super(new Label(TYPE, "automation.media_session"),
                "automation.media_session_description",
                new StringType(new Label("value", "automation.media_session_value"), 256));
    }

    @Override
    public boolean canTrigger() {
        return false;
    }

    /**
     * The condition key: package + check (+ extraKey for check=extra). Null on a missing or
     * invalid package/check, or a blank extraKey for check=extra.
     */
    @Override
    public EventData eventData(JSONObject input) {
        try {
            JSONObject vars = input.optJSONObject("variables");
            if (vars == null) return null;
            String pkg = vars.optString(PACKAGE, "").trim();
            String check = vars.optString(CHECK, "").trim();
            if (!PACKAGE_TYPE.isValidValue(pkg) || !CHECK_TYPE.isValidValue(check)) return null;
            Map<String, String> out = new HashMap<>();
            out.put(PACKAGE, pkg);
            out.put(CHECK, check);
            if (CHECK_EXTRA.equals(check)) {
                String key = vars.optString(EXTRA_KEY, "").trim();
                if (key.isEmpty() || !EXTRA_KEY_TYPE.isValidValue(key)) return null;
                out.put(EXTRA_KEY, key);
            }
            return new EventData(TYPE, out);
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public AutomationCondition automationCondition(JSONObject input) {
        try {
            EventData eventData = eventData(input);
            if (eventData == null) return null;
            String comparator = input.getString("comparator");
            if (!getValue().isValidComparator(comparator)) return null;
            Object value = input.get("value");
            if (!isAcceptableConditionValue(value)) return null;
            return new AutomationCondition(eventData, comparator, value);
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public JSONObject toJson() {
        JSONObject json = getLabel().toJson();
        try {
            json.put("type", "event");
            JSONArray variables = new JSONArray();
            variables.put(PACKAGE_TYPE.toJson());
            variables.put(CHECK_TYPE.toJson());
            variables.put(EXTRA_KEY_TYPE.toJson());
            json.put("variables", variables);
            json.put("description", getDescription());
            json.put("comparator", getValue().getComparators().toJson());
            json.put("value", getValue().toJson());
        } catch (Exception e) {
            // JSONObject.put only throws on null key
        }
        return json;
    }

    /**
     * The live value for a {@code mediaSession} key, read from the MediaSessionManager now.
     * Null (→ condition not met) only for a malformed key or when reading throws.
     */
    public static Value liveValue(EventData key) {
        try {
            Map<String, String> vars = key.getVariables();
            String pkg = vars.get(PACKAGE);
            String check = vars.get(CHECK);
            if (pkg == null || check == null) return null;
            MediaController c = MediaSessions.controller(pkg);
            switch (check) {
                case CHECK_PRESENT:
                    return new StringValue(c != null ? "true" : "false");
                case CHECK_STATE:
                    return new StringValue(MediaSessions.stateName(c == null ? null : c.getPlaybackState()));
                case CHECK_EXTRA: {
                    String extraKey = vars.get(EXTRA_KEY);
                    if (extraKey == null) return null;
                    PlaybackState st = c == null ? null : c.getPlaybackState();
                    Bundle extras = st == null ? null : st.getExtras();
                    Object v = extras == null ? null : extras.get(extraKey);
                    return new StringValue(v == null ? "" : String.valueOf(v));
                }
                default:
                    return null;
            }
        } catch (Throwable t) {
            return null;
        }
    }
}
