package com.overdrive.app.automation.action;

import android.content.Context;
import android.content.Intent;

import com.overdrive.app.automation.AutomationAction;
import com.overdrive.app.automation.type.AppType;
import com.overdrive.app.automation.type.StringType;
import com.overdrive.app.automation.type.Type;
import com.overdrive.app.automation.value.Label;
import com.overdrive.app.server.Messages;

import java.util.List;

/**
 * Send a command to an app: a broadcast with the given action, limited to that package, sent
 * in-process from the daemon (a few milliseconds; `am broadcast` takes about a second). The
 * daemon runs as the shell user, so the app can protect its receiver with
 * android.permission.DUMP and no ordinary app can send the same command.
 *
 * <p>Example: while a phone app's window is shown, send com.example.phone.UP to
 * com.example.phone.
 */
public class AppCommandAction extends BaseAction {
    /** Long extra on every command: SystemClock.elapsedRealtime() when it was sent. */
    public static final String EXTRA_SENT_AT = "sentAt";
    public static final String TYPE = "appCommand";

    private final Label label;
    private final String description;
    private final List<Type> variables = List.of(
            new AppType(new Label("package", "automation.app_command_package")),
            new StringType(new Label("action", "automation.app_command_action"), 200));

    public AppCommandAction(Label label, String description) {
        this.label = label;
        this.description = description;
    }

    public String getType() { return TYPE; }
    public Label getLabel() { return label; }
    public String getDescription() { return Messages.get(description); }
    public List<Type> getVariables() { return variables; }

    public void trigger(AutomationAction a) { triggerWithResult(a); }

    @Override
    public boolean triggerWithResult(AutomationAction a) {
        String r = sendNow(a);
        logger.info("AppCommandAction: " + r);
        return !r.startsWith("skipped") && !r.startsWith("failed");
    }

    public static String sendNow(AutomationAction a) {
        Object p = a.getVariables().get("package"), act = a.getVariables().get("action");
        String pkg = p == null ? "" : p.toString().trim(), action = act == null ? "" : act.toString().trim();
        if (pkg.isEmpty() || action.isEmpty()) return "skipped: package and action are required";
        Context ctx = com.overdrive.app.daemon.CameraDaemon.getAppContext();
        if (ctx == null) return "failed: no daemon context";
        try {
            long t0 = System.nanoTime();
            // Foreground queue: a command answers a key press now, and the background queue can
            // hold it for tens of seconds behind wake-up broadcasts (2026-11-29: 16 s and 37 s).
            // sentAt (elapsedRealtime) lets the receiving app drop a command that still came late.
            ctx.sendBroadcast(new Intent(action).setPackage(pkg)
                    .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES | Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra(EXTRA_SENT_AT, android.os.SystemClock.elapsedRealtime()));
            return action + " -> " + pkg + " " + (System.nanoTime() - t0) / 1_000_000 + "ms";
        } catch (Throwable t) {
            return "failed: " + action + " -> " + pkg + ": " + t;
        }
    }

    public static boolean isAppCommand(AutomationAction a) {
        return a != null && TYPE.equals(a.getType());
    }
}
