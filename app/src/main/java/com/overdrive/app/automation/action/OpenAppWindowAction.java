package com.overdrive.app.automation.action;

import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;

import com.overdrive.app.automation.AutomationAction;
import com.overdrive.app.automation.type.AppType;
import com.overdrive.app.automation.type.Type;
import com.overdrive.app.automation.value.Label;
import com.overdrive.app.launcher.AppLauncher;
import com.overdrive.app.launcher.ClusterCast;
import com.overdrive.app.launcher.ClusterLayouts;
import com.overdrive.app.launcher.layout.ClusterLayoutAppOverlay;
import com.overdrive.app.server.Messages;

import java.util.List;

/**
 * Open an app's window where the driver is looking: on the driver cluster while a projection
 * is shown there (on top of it; the projection keeps running), otherwise on the head unit. For
 * small floating apps (a dialer, a quick control) that should appear over whatever is on screen.
 * Started in-process from the daemon with a launch display; `am start --display` as fallback.
 */
public class OpenAppWindowAction extends BaseAction {
    public static final String TYPE = "openAppWindow";

    private final Label label;
    private final String description;
    private final List<Type> variables = List.of(new AppType(new Label("package", "automation.open_app_window_package")));

    public OpenAppWindowAction(Label label, String description) {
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
        String r = openNow(a);
        logger.info("OpenAppWindowAction: " + r);
        return !r.startsWith("skipped") && !r.startsWith("failed");
    }

    public static String openNow(AutomationAction a) {
        Object p = a.getVariables().get("package");
        String pkg = p == null ? "" : p.toString().trim();
        if (pkg.isEmpty()) return "skipped: package is required";
        String comp = AppLauncher.resolveLauncherComponent(pkg);
        if (comp == null) return "failed: no launcher activity for " + pkg;
        int display = ClusterCast.projectionDisplayId();
        // A running cluster layout covers every window of the cluster display: open over it instead.
        if (display > 0 && !ClusterCast.isActive() && ClusterLayouts.isActive()) {
            int overlay = ClusterLayoutAppOverlay.displayForApp();
            if (overlay > 0) display = overlay;
        }
        if (display <= 0) display = 0;
        long t0 = System.nanoTime();
        Context ctx = com.overdrive.app.daemon.CameraDaemon.getAppContext();
        try {
            if (ctx == null) throw new IllegalStateException("no daemon context");
            Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(ComponentName.unflattenFromString(comp))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ActivityOptions o = ActivityOptions.makeBasic();
            o.setLaunchDisplayId(display);
            ctx.startActivity(i, o.toBundle());
            return comp + " on display " + display + " " + (System.nanoTime() - t0) / 1_000_000 + "ms";
        } catch (Throwable t) {
            try {
                Process pr = new ProcessBuilder("am", "start", "--user", "0", "--display", String.valueOf(display), "-n", comp)
                        .redirectErrorStream(true).start();
                pr.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
                return comp + " on display " + display + " via am (" + t.getClass().getSimpleName() + ") "
                        + (System.nanoTime() - t0) / 1_000_000 + "ms";
            } catch (Throwable t2) {
                return "failed: " + comp + ": " + t2;
            }
        }
    }
}
