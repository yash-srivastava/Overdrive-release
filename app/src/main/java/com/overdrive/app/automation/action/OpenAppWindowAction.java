package com.overdrive.app.automation.action;

import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Intent;

import com.overdrive.app.automation.AutomationAction;
import com.overdrive.app.automation.type.AppType;
import com.overdrive.app.automation.type.EnumType;
import com.overdrive.app.automation.type.Type;
import com.overdrive.app.automation.value.Label;
import com.overdrive.app.byd.routing.DrivingSafetyGuard;
import com.overdrive.app.launcher.AppLauncher;
import com.overdrive.app.launcher.ClusterCast;
import com.overdrive.app.launcher.ClusterLayouts;
import com.overdrive.app.launcher.layout.ClusterLayoutAppOverlay;
import com.overdrive.app.rails.bar.BarSystem;
import com.overdrive.app.server.Messages;

import java.util.List;

/**
 * Open an app's window where the driver is looking: on the driver cluster while a projection
 * is shown there (on top of it; the projection keeps running), otherwise on the head unit. For
 * small floating apps (a dialer, a quick control) that should appear over whatever is on screen.
 * Over a running layout it is limited to the layout's projection area, or covers the whole cluster
 * when the action asks for it (for apps made for the cluster that place themselves). While the car moves, a
 * cluster window is refused unless the owner turned off the "App window on the cluster" guard.
 * Started in-process from the daemon with a launch display; `am start --display` as fallback.
 */
public class OpenAppWindowAction extends BaseAction {
    public static final String TYPE = "openAppWindow";

    private final Label label;
    private final String description;
    /** Variable "area": the layout's projection area (default, also when missing) or the whole cluster. */
    static final String AREA_CLUSTER = "cluster";
    private static volatile boolean directFailureLogged;
    private final List<Type> variables = List.of(
            new AppType(new Label("package", "automation.open_app_window_package")),
            new EnumType(new Label("area", "automation.open_app_window_area"),
                    new Label("projection", "automation.open_app_window_area_projection"),
                    new Label(AREA_CLUSTER, "automation.open_app_window_area_cluster")));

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
        if (display > 0) {
            // The cluster shows speed and warnings: follow the owner's driving-safety guard.
            String blocked = DrivingSafetyGuard.getActionBlockReason(DrivingSafetyGuard.GUARD_CLUSTER_APP_WINDOW);
            if (blocked != null)
                return "skipped: " + pkg + " not opened on the cluster, driving-safety guard ("
                        + blocked + ")";
        }
        // A running cluster layout covers every window of the cluster display: open over its
        // projection area instead. Without that display, use the head unit: behind the slots the
        // app would be hidden, and it would stay on the cluster after the layout ends.
        if (display > 0 && !ClusterCast.isActive() && ClusterLayouts.isActive()) {
            Object area = a.getVariables().get("area");
            int overlay = ClusterLayoutAppOverlay.displayForApp(AREA_CLUSTER.equals(area));
            display = overlay > 0 ? overlay : 0;
        }
        if (display <= 0) display = 0;
        long t0 = System.nanoTime();
        try {
            Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(ComponentName.unflattenFromString(comp))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ActivityOptions o = ActivityOptions.makeBasic();
            o.setLaunchDisplayId(display);
            // As the shell, like am start but without a process (the daemon's Context can't start activities).
            int r = BarSystem.startActivity(i, o.toBundle(), 0);
            if (r < 0) throw new IllegalStateException("activity manager refused the start (" + r + ")");
            return comp + " on display " + display + " " + (System.nanoTime() - t0) / 1_000_000 + "ms";
        } catch (Throwable t) {
            if (!directFailureLogged) {
                directFailureLogged = true;
                logger.error("OpenAppWindowAction: direct start failed (logged once per run), falling back to am", t);
            }
            try {
                Process pr = new ProcessBuilder("am", "start", "--user", "0", "--display", String.valueOf(display), "-n", comp)
                        .redirectErrorStream(true).start();
                if (!pr.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    pr.destroy();
                    return "failed: " + comp + ": am start timed out (" + t + ")";
                }
                String out = readAll(pr.getInputStream());
                // am start prints "Error: ..." and can still exit 0.
                if (pr.exitValue() != 0 || out.contains("Error"))
                    return "failed: " + comp + ": am start exit " + pr.exitValue() + ": " + out.trim()
                            + " (" + t + ")";
                return comp + " on display " + display + " via am (" + t.getClass().getSimpleName() + ") "
                        + (System.nanoTime() - t0) / 1_000_000 + "ms";
            } catch (Throwable t2) {
                return "failed: " + comp + ": " + t2;
            }
        }
    }

    private static String readAll(java.io.InputStream in) throws java.io.IOException {
        StringBuilder sb = new StringBuilder();
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))) {
            for (String line; (line = r.readLine()) != null && sb.length() < 2000; ) sb.append(line).append('\n');
        }
        return sb.toString();
    }
}
