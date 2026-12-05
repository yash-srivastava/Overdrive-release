package com.overdrive.app.rails.log;

import android.content.Context;
import android.os.Binder;
import android.os.SystemClock;

import com.overdrive.app.BuildConfig;
import com.overdrive.app.logging.DaemonLogConfig;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.rails.host.RailsExtensions;
import com.overdrive.rails.bundle.BundleContract;
import com.overdrive.rails.log.IRailsLog;
import com.overdrive.rails.log.LogContract;

import java.util.function.Supplier;

/**
 * The rails "log" extension: the OverDrive Launcher's own log lines, written into the daemon log under {@link #TAG} at
 * each line's level, so they land in cam_daemon.log (and in Braveheart also in their own overdrivelauncher.log):
 * {@code OverDriveLauncher: [time] W/LauncherPhoto: …}.
 *
 * <p>Offered only by a build that keeps its daemon logs ({@link #keepsLogs}: debug and Braveheart). An Alpha core
 * never registers it, so the launcher, which looks it up once per link, sends it nothing.
 *
 * <p>Only the launcher may write: the rails' signer check, then the launcher's package. A call keeps at most
 * {@link LogContract#MAX_LINES} lines, each cut to {@link LogContract#MAX_LINE_CHARS} characters and kept on one line,
 * and core writes at most {@link #MAX_PER_MINUTE} a minute whatever arrives. The calls are one way and come a few a
 * minute, so the binder thread writes them itself.
 */
public final class LauncherLogExtension extends IRailsLog.Stub {
    /** The daemon log's tag for the launcher's lines. */
    public static final String TAG = "OverDriveLauncher";
    /** Core's own ceiling, above the launcher's (about 120 a minute, plus its summaries and a crash's trace). */
    static final int MAX_PER_MINUTE = 300;
    static final long MINUTE_MS = 60_000L;

    private static final DaemonLogger logger = DaemonLogger.getInstance(TAG);

    private static LauncherLogExtension instance;

    private final Supplier<Context> context;
    private final LauncherLines.MinuteCap cap = new LauncherLines.MinuteCap(MAX_PER_MINUTE, MINUTE_MS);
    private volatile boolean stopped;
    /** The launcher's uid once seen; the signer check still runs on every call. */
    private volatile int launcherUid = -1;
    private volatile boolean refusalLogged;

    private LauncherLogExtension(Supplier<Context> context) {
        this.context = context;
    }

    /** Whether this build keeps daemon logs, so the launcher's lines would land somewhere. */
    static boolean keepsLogs() {
        return BuildConfig.DEBUG || DaemonLogConfig.isFileLoggingEnabled(TAG);
    }

    /** Offers the extension; call after {@code RailsHost.start()}. Does nothing in a build without logs. Never throws. */
    public static synchronized void start() {
        if (instance != null || !keepsLogs()) return;
        try {
            LauncherLogExtension ext = new LauncherLogExtension(com.overdrive.app.daemon.CameraDaemon::getAppContext);
            RailsExtensions.register(LogContract.EXTENSION, ext);
            instance = ext;
            logger.info("log extension up");
        } catch (Throwable t) {
            logger.warn("log extension unavailable: " + t);
        }
    }

    /** Withdraws the extension (daemon shutdown). */
    public static synchronized void stop() {
        LauncherLogExtension ext = instance;
        instance = null;
        if (ext == null) return;
        ext.stopped = true;
        RailsExtensions.unregister(LogContract.EXTENSION, ext);
    }

    @Override
    public int version() {
        if (!callerIsLauncher("log.version")) return 0;
        return LogContract.VERSION;
    }

    @Override
    public void write(String[] lines) {
        if (lines == null || lines.length == 0 || stopped || !callerIsLauncher("log.write")) return;
        int n = Math.min(lines.length, LogContract.MAX_LINES);
        int ended;
        int allowed;
        synchronized (cap) {
            ended = cap.roll(SystemClock.elapsedRealtime());
            allowed = cap.take(n);
        }
        if (ended > 0) logger.warn("dropped " + ended + " launcher lines (over " + MAX_PER_MINUTE + " a minute)");
        for (int i = 0; i < allowed; i++) {
            String line = lines[i];
            if (line == null || line.isEmpty()) continue;
            logger.log(LauncherLines.levelOf(line), LauncherLines.oneLine(line));
        }
    }

    private boolean callerIsLauncher(String call) {
        if (!RailsExtensions.callerAllowed(call)) return false;
        int uid = Binder.getCallingUid();
        if (uid == launcherUid) return true;
        if (isLauncher(uid)) {
            launcherUid = uid;
            return true;
        }
        if (!refusalLogged) {
            refusalLogged = true;
            logger.warn("Refused " + call + " from uid " + uid + ": not the launcher");
        }
        return false;
    }

    private boolean isLauncher(int uid) {
        try {
            Context c = context.get();
            String[] pkgs = c != null ? c.getPackageManager().getPackagesForUid(uid) : null;
            if (pkgs == null) return false;
            for (String p : pkgs) {
                if (BundleContract.LAUNCHER_PACKAGE.equals(p)) return true;
            }
        } catch (RuntimeException unavailable) {
            // Refused below.
        }
        return false;
    }
}
