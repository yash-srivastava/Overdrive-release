package com.overdrive.app.automation.action;

import com.overdrive.app.automation.AutomationAction;
import com.overdrive.app.automation.type.EnumType;
import com.overdrive.app.automation.type.Type;
import com.overdrive.app.automation.value.Label;
import com.overdrive.app.keygrab.KeyGrabDaemon;
import com.overdrive.app.keygrab.SteeringKeys;
import com.overdrive.app.server.Messages;

import java.util.ArrayList;
import java.util.List;

/**
 * Press a steering-wheel key on the car: the car gets a short press of that key, as if the
 * driver pressed it, and does what it normally does with it. Used to give a press type the
 * car does nothing with a stock function, e.g. "Rotate screen, long press -> press Rotate
 * screen" when the car only rotates on a short press.
 *
 * <p>With the exclusive key capture active the key goes through its uinput clone (a few
 * milliseconds, and the car sees it from the same device as a real press); from a
 * steering-key automation the key-grab fast path presses it inline on the key thread, through
 * the clone only. Without the grab it falls back to {@code input keyevent} (about 1.5-3 s on this
 * head unit, up to 5 s), which always runs on the automation runner, never on the key thread.
 *
 * <p>{@code key} is a key from this car's list ({@link SteeringKeys#keys}), stored as its
 * Android keycode; a hand-edited config may hold any keycode 1..999.
 */
public class CarKeyAction extends BaseAction {
    public static final String TYPE = "carKey";

    private final Label label;
    private final String description;

    public CarKeyAction(Label label, String description) {
        this.label = label;
        this.description = description;
    }

    public String getType() { return TYPE; }
    public Label getLabel() { return label; }
    public String getDescription() { return Messages.get(description); }

    /** This car's keys, built when asked (the schema), like the steering-key trigger. */
    public List<Type> getVariables() {
        List<Label> opts = new ArrayList<>();
        for (SteeringKeys.Key k : SteeringKeys.keys()) {
            opts.add(new Label(String.valueOf(k.code), k.nameId != null ? k.nameId : k.fallback));
        }
        List<Type> out = new ArrayList<>();
        out.add(new EnumType(new Label("key", "automation.car_key_key"), opts.toArray(new Label[0])) {
            @Override
            public boolean isValidValue(String value) {
                return keycode(value) > 0;
            }
        });
        return out;
    }

    public void trigger(AutomationAction automationAction) {
        triggerWithResult(automationAction);
    }

    @Override
    public boolean triggerWithResult(AutomationAction automationAction) {
        String result = pressNow(automationAction);
        logger.info("CarKeyAction: " + result);
        return !result.startsWith("skipped") && !result.startsWith("failed");
    }

    /** Presses the configured key now, on the calling thread. Returns a short log text. */
    public static String pressNow(AutomationAction a) {
        Object v = a.getVariables().get("key");
        int code = keycode(v == null ? null : v.toString());
        if (code <= 0) return "skipped: key '" + v + "' is not a keycode";
        long t0 = System.nanoTime();
        if (KeyGrabDaemon.injectAndroidKey(code)) {
            return "key " + code + " pressed through the clone " + (System.nanoTime() - t0) / 1_000_000 + "ms";
        }
        try {
            Process p = new ProcessBuilder("input", "keyevent", String.valueOf(code)).redirectErrorStream(true).start();
            boolean done = p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            return (done && p.exitValue() == 0 ? "key " : "failed: key ") + code + " via input keyevent "
                    + (System.nanoTime() - t0) / 1_000_000 + "ms";
        } catch (Throwable t) {
            return "failed: key " + code + ": " + t;
        }
    }

    /**
     * The key thread's part: presses the configured key through the clone only. Null when the clone
     * can't take it; the caller then queues the action for the automation runner, where
     * {@link #pressNow} tries the clone again and falls back to {@code input keyevent}.
     */
    public static String pressThroughCloneNow(AutomationAction a) {
        Object v = a.getVariables().get("key");
        int code = keycode(v == null ? null : v.toString());
        if (code <= 0) return "skipped: key '" + v + "' is not a keycode";
        long t0 = System.nanoTime();
        if (KeyGrabDaemon.injectAndroidKey(code)) {
            return "key " + code + " pressed through the clone " + (System.nanoTime() - t0) / 1_000_000 + "ms";
        }
        return null;
    }

    public static boolean isCarKey(AutomationAction a) {
        return a != null && TYPE.equals(a.getType());
    }

    private static int keycode(String value) {
        if (value == null) return -1;
        try {
            int k = Integer.parseInt(value.trim());
            return k > 0 && k < 1000 ? k : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
