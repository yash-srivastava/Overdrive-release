package com.overdrive.app.automation.condition;

import com.overdrive.app.automation.type.EnumType;
import com.overdrive.app.automation.value.Label;
import com.overdrive.app.keygrab.SteeringKeys;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Trigger: a steering-wheel key press, captured by the exclusive key grab
 * ({@link com.overdrive.app.keygrab.KeyGrabDaemon}).
 *
 * <p>Variables: {@code key}, the physical key as the Android keycode of its short press (the
 * code the key mapping page uses), and {@code press}, "short" or "long". The keys offered are
 * this car's own ({@link SteeringKeys#keys}: the known keys in its key layout plus any other
 * key pressed on it), and "long" exists only for keys where the car sends a separate long-press
 * code; the head unit never sees how long a key is held. A stored trigger without
 * {@code press} is a short press, and one stored with a long-press keycode is read as that
 * key's long press.
 *
 * <p>The trigger is TRIGGER-ONLY and never goes through
 * {@link com.overdrive.app.automation.Automations#update}: a key press is not state, nothing
 * publishes it into the state map and the queue never sees it. It is evaluated only by the
 * synchronous fast path {@link com.overdrive.app.automation.Automations#matchKeyNow}, called on
 * the key's DOWN from the grab loop, so a matching automation can consume the key before it
 * reaches the key bindings or Android.
 *
 * <p>Requires the exclusive key capture (keymap.exclusiveCapture) to be on; without it no key
 * reaches the fast path and these automations never fire.
 */
public class SteeringKeyTrigger extends EventCondition {
    public static final String TYPE = "steeringKey";
    public static final String KEY = "key";
    public static final String PRESS = "press";
    public static final String SHORT = "short";
    public static final String LONG = "long";

    private static final EnumType PRESS_TYPE = new EnumType(new Label(PRESS, "automation.steering_key_press"),
            new Label(SHORT, "automation.steering_key_short"),
            new Label(LONG, "automation.steering_key_long"));

    public SteeringKeyTrigger() {
        super(new Label(TYPE, "automation.steering_key"),
                "automation.steering_key_description",
                // Value is never compared (trigger-only); a single "pressed" state documents it.
                new EnumType(new Label("state", "automation.state"),
                        new Label("pressed", "automation.steering_key_pressed")));
    }

    /** This car's keys, built when asked (the schema), so keys pressed since show up. */
    @Override
    public List<EnumType> getVariables() {
        List<Label> opts = new ArrayList<>();
        for (SteeringKeys.Key k : SteeringKeys.keys()) {
            String text = k.nameId != null ? k.nameId : k.fallback;
            opts.add(new Label(String.valueOf(k.code), text));
        }
        List<EnumType> out = new ArrayList<>();
        out.add(new EnumType(new Label(KEY, "automation.steering_key_key"), opts.toArray(new Label[0])));
        out.add(PRESS_TYPE);
        return out;
    }

    /** The trigger key for a received keycode: its physical key and press. Matched by EventData equality. */
    public static EventData event(int keycode) {
        SteeringKeys.Press p = SteeringKeys.resolve(keycode);
        return event(p.key, p.press);
    }

    static EventData event(int key, String press) {
        Map<String, String> v = new HashMap<>();
        v.put(KEY, Integer.toString(key));
        v.put(PRESS, press);
        return new EventData(TYPE, v);
    }

    /**
     * Lenient on load: any keycode is kept, not only keys in today's list, because the list is
     * built from the car and a key missing from it (layout unreadable at boot, a key not pressed
     * yet) must not make the automation fail to load. {@code press} defaults to short; "long"
     * on a key without a long-press code is refused. A stored long-press keycode becomes its
     * key's long press.
     */
    @Override
    public EventData eventData(JSONObject input) {
        try {
            JSONObject vars = input.optJSONObject("variables");
            if (vars == null) return null;
            int code = Integer.parseInt(vars.optString(KEY, "").trim());
            if (code <= 0 || code > 9999) return null;
            String press = vars.optString(PRESS, SHORT).trim();
            if (press.isEmpty()) press = SHORT;
            if (!PRESS_TYPE.isValidValue(press)) return null;
            SteeringKeys.Press p = SteeringKeys.resolve(code);
            if (LONG.equals(p.press)) return event(p.key, LONG);   // stored as the long-press keycode
            if (LONG.equals(press) && SteeringKeys.longCodeOf(code) < 0 && SteeringKeys.layoutLoaded()) {
                return null;   // this car sends no long press for that key
            }
            return event(code, press);
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public JSONObject toJson() {
        JSONObject json = super.toJson();
        try {
            // Which keys have a long press, so the editor can offer "long" only there.
            org.json.JSONArray withLong = new org.json.JSONArray();
            for (SteeringKeys.Key k : SteeringKeys.keys()) if (k.longCode >= 0) withLong.put(String.valueOf(k.code));
            json.put("longPressKeys", withLong);
        } catch (Exception ignored) { }
        return json;
    }

    @Override
    public boolean canCondition() {
        return false;
    }
}
