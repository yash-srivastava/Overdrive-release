package com.overdrive.app.rails.panes;

import android.os.Handler;

import androidx.annotation.Nullable;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.ProjectionApps;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * projpane-diag: where a phone projection receiver puts the phone's picture while it runs in a pane, copied into
 * OverDrive's log, so one log upload shows why a picture sits too high or too low there.
 *
 * <p>BYD's Android Auto receiver works the picture's place out once, when its video starts: its video view sits
 * between two strips of its own (the status bar's and the navigation bar's heights), and the phone's video is scaled
 * to cover that space and centred ({@code DimensionUtils.makeViewport}). It logs the numbers under the tag
 * {@code AHU.VIDEO} ("Surface … becomes … for video …", the margins it set, the codec's frame), and its service logs
 * the screen it told the phone ({@code AAPService}: emulatedWidth, emulatedHeight, the bars' heights). Those lines,
 * with the pane display's own size, say where the picture went. CarPlay's receiver keeps its panel height in
 * {@code sys.carplay.real_height}.
 *
 * <p>Twice per screen that comes into a pane: once its first layout settled, and once more. Off the pane thread.
 */
final class ProjectionPlacementLog {
    private ProjectionPlacementLog() {}

    /** After the receiver's screen came into the pane: once its first layout settled, and once more. */
    static final long[] DELAYS_MS = {4_000L, 15_000L};
    /** The most lines one capture copies (the latest). */
    static final int MAX_LINES = 14;
    /** The longest line copied. */
    static final int MAX_LINE = 240;
    /** The lines that say where the picture goes (geometry only). */
    private static final String[] KEYS = {
            "becomes", "layout margin", "surfaceChanged, format", "Configure codec", "updateSurface surface",
            "emulatedWidth", "renderFrame", "statusBarHeight", "naviBarHeight",
    };

    private static final ExecutorService RUNNER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PanePlacementLog");
        t.setDaemon(true);
        return t;
    });

    /** What the pane's display is when a capture runs, or null once the pane has ended (pane thread). */
    interface Dims {
        @Nullable
        String now();
    }

    /** Schedules the captures for {@code pkg} in pane {@code key} (pane thread). */
    static void schedule(Handler handler, String key, @Nullable String pkg, Dims dims) {
        if (!ProjectionApps.isProjection(pkg)) return;
        for (long delay : DELAYS_MS) {
            String when = (delay / 1000L) + " s in";
            handler.postDelayed(() -> {
                String d = dims.now();
                if (d != null) RUNNER.execute(() -> capture(key, pkg, when, d));
            }, delay);
        }
    }

    private static void capture(String key, String pkg, String when, String dims) {
        DaemonLogger logger = PaneHost.logger;
        if (ProjectionApps.CARPLAY.equals(pkg)) {
            String h = PaneTasks.shell(1_500L, "getprop", "sys.carplay.real_height");
            logger.info("Pane " + key + ": CarPlay placement " + when + ": display " + dims
                    + ", sys.carplay.real_height=" + (h == null || h.trim().isEmpty() ? "?" : h.trim()));
            return;
        }
        String out = PaneTasks.shell(3_000L, "logcat", "-d", "-v", "time", "-s", "AHU.VIDEO:V", "AAPService:V");
        List<String> lines = placementLines(out, MAX_LINES);
        logger.info("Pane " + key + ": Android Auto placement " + when + ": display " + dims
                + (out == null ? ", logcat unreadable" : lines.isEmpty() ? ", no receiver lines in logcat" : ""));
        for (String l : lines) logger.info("Pane " + key + ":   " + l);
    }

    /** The receiver's placement lines in {@code logcat}, the latest {@code max}, each cut to {@link #MAX_LINE}. */
    static List<String> placementLines(@Nullable String logcat, int max) {
        List<String> out = new ArrayList<>();
        if (logcat == null || max <= 0) return out;
        for (String raw : logcat.split("\n")) {
            String l = raw.trim();
            if (l.isEmpty() || !matches(l)) continue;
            out.add(l.length() > MAX_LINE ? l.substring(0, MAX_LINE) + "…" : l);
        }
        return out.size() > max ? new ArrayList<>(out.subList(out.size() - max, out.size())) : out;
    }

    private static boolean matches(String line) {
        for (String k : KEYS) if (line.contains(k)) return true;
        return false;
    }
}
