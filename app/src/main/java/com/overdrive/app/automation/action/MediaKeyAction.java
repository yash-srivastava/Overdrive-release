package com.overdrive.app.automation.action;

import com.overdrive.app.automation.AutomationAction;
import com.overdrive.app.automation.MediaSessions;
import com.overdrive.app.automation.type.AppType;
import com.overdrive.app.automation.type.EnumType;
import com.overdrive.app.automation.type.Type;
import com.overdrive.app.automation.value.Label;
import com.overdrive.app.server.Messages;

import java.util.List;
import java.util.Map;

/**
 * Send a media key (ACTION_DOWN then ACTION_UP) to one app's media session via
 * {@code MediaController.dispatchMediaButtonEvent}.
 *
 * <p>{@code key} is {@link #SAME_KEY} ("the steering-wheel key that triggered this
 * automation") or an explicit Android keycode. The editor offers the common media keycodes;
 * a hand-edited config may hold any keycode 1..999.
 *
 * <p>From a steering-key automation the key-grab fast path
 * ({@link com.overdrive.app.keygrab.KeyAutomations}) calls {@link #sendNow} directly on the
 * key thread, with the pressed key, before the key's DOWN is consumed; it does not go
 * through {@link #trigger}. When the action runs through the normal automation path (any
 * other trigger, Run now, nested in an If) there is no pressed key unless
 * {@link #KEY_CONTEXT} is set on that thread: {@link #SAME_KEY} then logs a warning and
 * does nothing, an explicit keycode is sent.
 */
public class MediaKeyAction extends BaseAction {
    public static final String TYPE = "mediaKeyToApp";
    public static final String SAME_KEY = "same";

    /**
     * The steering-wheel key that triggered the running automation, for {@link #SAME_KEY}.
     * Set by the key fast path around the actions it runs off the key thread.
     */
    public static final ThreadLocal<Integer> KEY_CONTEXT = new ThreadLocal<>();

    private static final EnumType KEY_TYPE = new EnumType(
            new Label("key", "automation.media_key_key"),
            new Label(SAME_KEY, "automation.media_key_same"),
            new Label("85", "automation.media_key_85"),
            new Label("126", "automation.media_key_126"),
            new Label("127", "automation.media_key_127"),
            new Label("86", "automation.media_key_86"),
            new Label("87", "automation.media_key_87"),
            new Label("88", "automation.media_key_88"),
            new Label("90", "automation.media_key_90"),
            new Label("89", "automation.media_key_89")) {
        @Override
        public boolean isValidValue(String value) {
            return super.isValidValue(value) || explicitKeycode(value) > 0;
        }
    };

    private final Label label;
    private final String description;
    private final List<Type> variables = List.of(
            new AppType(new Label("package", "automation.media_key_package")),
            KEY_TYPE);

    public MediaKeyAction(Label label, String description) {
        this.label = label;
        this.description = description;
    }

    public String getType() { return TYPE; }
    public Label getLabel() { return label; }
    public String getDescription() { return Messages.get(description); }
    public List<Type> getVariables() { return variables; }

    public void trigger(AutomationAction automationAction) {
        triggerWithResult(automationAction);
    }

    @Override
    public boolean triggerWithResult(AutomationAction automationAction) {
        Integer pressed = KEY_CONTEXT.get();
        String result = sendNow(automationAction, pressed == null ? -1 : pressed);
        logger.info("MediaKeyAction: " + result);
        return !result.startsWith("skipped");
    }

    /**
     * Sends the configured key to the configured app now, on the calling thread.
     *
     * @param pressed the steering-wheel key that triggered the automation, or -1 for none
     * @return a short log text; starts with "skipped" when nothing was sent
     */
    public static String sendNow(AutomationAction automationAction, int pressed) {
        Map<String, Object> vars = automationAction.getVariables();
        String pkg = vars.get("package") == null ? "" : vars.get("package").toString().trim();
        String key = vars.get("key") == null ? SAME_KEY : vars.get("key").toString().trim();
        int code = SAME_KEY.equals(key) ? pressed : explicitKeycode(key);
        if (code <= 0) {
            return "skipped: key '" + key + "' to " + pkg
                    + (SAME_KEY.equals(key) ? " needs a steering-key trigger (no pressed key)" : " is not a keycode");
        }
        return MediaSessions.sendKey(pkg, code);
    }

    /** True for an action of this type; the key fast path runs these inline. */
    public static boolean isMediaKey(AutomationAction a) {
        return a != null && TYPE.equals(a.getType());
    }

    private static int explicitKeycode(String value) {
        if (value == null) return -1;
        try {
            int k = Integer.parseInt(value.trim());
            return k > 0 && k < 1000 ? k : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
