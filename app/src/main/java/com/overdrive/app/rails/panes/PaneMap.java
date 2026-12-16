package com.overdrive.app.rails.panes;

import android.content.ComponentName;

import androidx.annotation.Nullable;

import com.overdrive.rails.panes.PanesContract;

/**
 * OverDrive Map in a pane. The launcher names it by {@link PanesContract#APP_OVERDRIVE_MAP}; core maps that name, and
 * only that name, to its pane map activity (exported for the shell, DUMP-protected, in a task of its own). A caller
 * never starts one of core's own activities by sending its class name.
 */
final class PaneMap {
    static final String CORE = "com.overdrive.app";
    static final String ACTIVITY = "com.overdrive.app.navmap.RoadSensePaneMapActivity";

    private PaneMap() {}

    /** Whether a pane app of {@code pkg} and {@code cls} names OverDrive Map. */
    static boolean named(@Nullable String pkg, @Nullable String cls) {
        return PanesContract.APP_OVERDRIVE_MAP.equals(pkg) && cls == null;
    }

    /** Whether core may start what a pane app names: OverDrive Map by its name only, core itself by its entry only. */
    static boolean allowed(@Nullable String pkg, @Nullable String cls) {
        if (PanesContract.APP_OVERDRIVE_MAP.equals(pkg)) return cls == null;
        return cls == null || !CORE.equals(pkg);
    }

    /** The name the launcher knows a running activity by: OverDrive Map's for the pane map, else its package. */
    @Nullable
    static String packageOf(@Nullable String pkg, @Nullable String cls) {
        return CORE.equals(pkg) && ACTIVITY.equals(cls) ? PanesContract.APP_OVERDRIVE_MAP : pkg;
    }

    @Nullable
    static String packageOf(@Nullable ComponentName c) {
        return c == null ? null : packageOf(c.getPackageName(), c.getClassName());
    }

    /** The package whose process runs {@code pkg}: OverDrive's for OverDrive Map. */
    @Nullable
    static String processOf(@Nullable String pkg) {
        return PanesContract.APP_OVERDRIVE_MAP.equals(pkg) ? CORE : pkg;
    }

    static ComponentName component() {
        return new ComponentName(CORE, ACTIVITY);
    }

    /** {@link #parkAfterMs}: never. */
    static final long NEVER = Long.MAX_VALUE;

    /**
     * How long a hidden pane renders before it parks (its display stops and its app stops) at core's FidelityGate
     * level {@code fidelity}: two minutes, recording and a warm SoC included (owner, 2026-12-17: a quick trip to
     * another app must not cost Waze a restart), and one second only when hot while recording (MINIMAL).
     * OverDrive Map told it is hidden ({@code map}) never parks: it draws nothing meanwhile
     * ({@link com.overdrive.app.navmap.MapPaneVisibility}), so parking it saves no work, hot or not, and only gives
     * back its window's buffers (about 24 MB in a 1048x944 pane). Woken, its activity starts again and builds its GL
     * surface anew, seconds on the car, whose main thread the cluster HUD shares: the pane showed black meanwhile
     * (2026-12-16). Kept, its last frame is there the moment the pane shows, and it catches up from there.
     */
    static long parkAfterMs(int fidelity, boolean map) {
        if (map) return NEVER;
        if (fidelity >= PanesContract.FIDELITY_MINIMAL) return 1_000L;
        return 120_000L;
    }

    /**
     * Whether OverDrive Map, running here as task {@code task}, is to hear that its pane shows ({@code shown}):
     * when it never heard ({@code told} null), heard otherwise, or heard as another task (the map started again).
     */
    static boolean mustTell(@Nullable Boolean told, int toldTask, boolean shown, int task) {
        return told == null || told != shown || toldTask != task;
    }

    /** The word itself: to OverDrive's own registered receiver only, on the foreground queue (a showing map catches up). */
    static android.content.Intent shownIntent(int displayId, boolean shown) {
        return new android.content.Intent(com.overdrive.app.navmap.MapPaneVisibility.ACTION)
                .setPackage(CORE)
                .addFlags(android.content.Intent.FLAG_RECEIVER_REGISTERED_ONLY
                        | android.content.Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(com.overdrive.app.navmap.MapPaneVisibility.EXTRA_DISPLAY, displayId)
                .putExtra(com.overdrive.app.navmap.MapPaneVisibility.EXTRA_SHOWN, shown);
    }
}
