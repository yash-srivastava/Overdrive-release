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
 * <p>Because it is sent with the shell user's rights, it follows the automation shell switch
 * (automation.allowShell), never targets Android or BYD system packages, and the action must be
 * in the target's own namespace (it starts with the package name and a dot).
 *
 * <p>An optional text goes along as the String extra {@link #EXTRA_TEXT}, e.g. which profile
 * the app should switch to. {@code ${var:…}} and {@code ${signal:…}} in it are resolved first;
 * when that leaves nothing (or an unknown reference), the command is not sent.
 *
 * <p>Example: while a phone app's window is shown, send com.example.phone.UP to
 * com.example.phone.
 */
public class AppCommandAction extends BaseAction {
    /** Long extra on every command: SystemClock.elapsedRealtime() when it was sent. */
    public static final String EXTRA_SENT_AT = "sentAt";
    /** String extra with the action's optional text; left out when the text is empty. */
    public static final String EXTRA_TEXT = "text";
    public static final String TYPE = "appCommand";

    private final Label label;
    private final String description;
    private final List<Type> variables = List.of(
            new AppType(new Label("package", "automation.app_command_package")),
            new StringType(new Label("action", "automation.app_command_action"), 200),
            new StringType(new Label("text", "automation.app_command_text"), 500));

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
        boolean skipped = r.startsWith("skipped");
        if (!skipped && !r.startsWith("failed")) return true;
        // A code only: the text names the package and the action.
        com.overdrive.app.automation.Automations.noteActionFailure(skipped ? "refused" : "failed", null);
        return false;
    }

    public static String sendNow(AutomationAction a) {
        Object p = a.getVariables().get("package"), act = a.getVariables().get("action");
        String pkg = p == null ? "" : p.toString().trim(), action = act == null ? "" : act.toString().trim();
        if (pkg.isEmpty() || action.isEmpty()) return "skipped: package and action are required";
        String refused = refusal(pkg, action);
        if (refused != null) return "skipped: " + refused;
        if (!com.overdrive.app.config.UnifiedConfigManager.isAutomationShellAllowed())
            return "skipped: automation shell is disabled (automation.allowShell=false)";
        Context ctx = com.overdrive.app.daemon.CameraDaemon.getAppContext();
        if (ctx == null) return "failed: no daemon context";
        if (isSystemApp(ctx, pkg)) return "skipped: " + pkg + " is a system app";
        try {
            long t0 = System.nanoTime();
            // Foreground queue: a command answers a key press now, and the background queue can
            // hold it for tens of seconds behind wake-up broadcasts (2026-11-29: 16 s and 37 s).
            // sentAt (elapsedRealtime) lets the receiving app drop a command that still came late.
            Intent intent = new Intent(action).setPackage(pkg)
                    .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES | Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra(EXTRA_SENT_AT, android.os.SystemClock.elapsedRealtime());
            Object x = a.getVariables().get("text");
            String text = x == null ? "" : x.toString();
            // ${var:…} / ${signal:…} resolve to live values, as in a notification's text. A text that
            // resolves to nothing (or keeps an unknown reference) is not sent: the app would act
            // on an empty or literal value, e.g. a profile switch without a profile.
            if (text.contains("${")) {
                text = com.overdrive.app.automation.TextInterpolator.interpolate(text);
                if (text.trim().isEmpty() || text.contains("${"))
                    return "skipped: text resolved to nothing (" + action + " -> " + pkg + ")";
            }
            if (!text.isEmpty()) intent.putExtra(EXTRA_TEXT, text);
            ctx.sendBroadcast(intent);
            return action + " -> " + pkg + (text.isEmpty() ? "" : " +text") + " "
                    + (System.nanoTime() - t0) / 1_000_000 + "ms";
        } catch (Throwable t) {
            return "failed: " + action + " -> " + pkg + ": " + t;
        }
    }

    /** Why [pkg]/[action] may not be sent, or null when it may. Pure, for tests. */
    static String refusal(String pkg, String action) {
        if (pkg.equals("android") || pkg.startsWith("android.") || pkg.startsWith("com.android.")
                || pkg.startsWith("com.byd."))
            return pkg + " is a system package";
        if (!action.startsWith(pkg + ".") || action.length() == pkg.length() + 1)
            return "action " + action + " is not in " + pkg + "'s namespace";
        return null;
    }

    /** True for a preinstalled (or updated preinstalled) app; false when it cannot be read. */
    private static boolean isSystemApp(Context ctx, String pkg) {
        try {
            int flags = ctx.getPackageManager().getApplicationInfo(pkg, 0).flags;
            return (flags & (android.content.pm.ApplicationInfo.FLAG_SYSTEM
                    | android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isAppCommand(AutomationAction a) {
        return a != null && TYPE.equals(a.getType());
    }
}
