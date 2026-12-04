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
}
