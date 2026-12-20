package com.overdrive.app.updater;

import android.content.Context;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import com.overdrive.app.BuildConfig;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.util.ScratchRoot;
import com.overdrive.rails.RailsSigners;
import com.overdrive.rails.widgets.WidgetsContract;
import com.overdrive.rails.widgets.WidgetsState;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * updnotice: the newer Braveheart release core offers the OverDrive Launcher's update notice, and the progress of an
 * install. The daemon's own release check (AutoUpdateScheduler, while a launcher sees the car on and parked) keeps what
 * it found here and under the scratch root, so a restart still knows it; the widgets extension shows the launcher
 * {@link #shown()} with {@link #lastProgress()}.
 *
 * <p>Only an official Braveheart core offers one: signed with the official key alone (a contributor's core, or any
 * other key, can't take the official APK), labelled {@code braveheart-v<version>} (not Alpha, not a PR's test build),
 * on the Braveheart channel, with automatic updates off (those update by themselves), outside public mode and a hidden
 * Service Mode visit. Only a release strictly newer than the running build is one. With none kept, {@link #shown()}
 * costs a field read.
 */
public final class UpdateNotice {
    private static final DaemonLogger logger = DaemonLogger.getInstance("CameraDaemon");
    private static final File FILE = new File(ScratchRoot.path("overdrive_update_notice"));
    /** What core keeps is a version and three lines; anything longer is junk. */
    static final int FILE_MAX = 2048;
    /** The eligibility's inputs (settings, public mode, the visit) are read again at most this often. */
    private static final long ELIGIBLE_MS = 5_000L;
    /** An install's progress counts this long after its last record; a failure a little longer, for the sheet. */
    static final long IN_FLIGHT_MS = 5 * 60_000L;
    static final long FAILED_MS = 10 * 60_000L;
    private static final Pattern BRAVEHEART = Pattern.compile("braveheart-v(\\d+(?:\\.\\d+)*)");

    /** One newer release: its version ("73.1"), up to three lines of what's new, and their hash. Immutable. */
    public static final class Offer {
        public final String version;
        public final String[] lines;
        public final int notesHash;

        public Offer(String version, String[] lines) {
            this.version = version;
            this.lines = lines;
            this.notesHash = UpdateNotes.hash(lines);
        }
    }

    /** An install's latest progress: its WidgetsState.UPDATE_* phase, percent, core's words and when. Immutable. */
    public static final class Progress {
        public final int phase;
        public final int percent;
        public final String message;
        public final long atElapsedMs;

        public Progress(int phase, int percent, String message, long atElapsedMs) {
            this.phase = phase;
            this.percent = percent;
            this.message = message;
            this.atElapsedMs = atElapsedMs;
        }
    }

    private static volatile Offer known;
    private static volatile Progress last;
    private static volatile Runnable listener;
    private static volatile Boolean official;
    private static volatile boolean eligible;
    private static volatile long eligibleAt;
    private static volatile boolean eligibleRead;
    private static volatile boolean loaded;
    // the elapsed clock progress is timed on (SystemClock.elapsedRealtime); a JVM test sets its own
    private static volatile java.util.function.LongSupplier clock = SystemClock::elapsedRealtime;

    private UpdateNotice() {}

    /** Tests only: the elapsed clock progress is timed on; null for the system's. */
    public static void setClockForTest(@Nullable java.util.function.LongSupplier c) {
        clock = c != null ? c : SystemClock::elapsedRealtime;
    }

    /** The offer the home may show now, or null: none kept, this core may not offer one, or it is no longer newer. */
    @Nullable
    public static Offer shown() {
        Offer o = known;
        if (o == null || !eligibleNow()) return null;
        return stillNewer(o, AppUpdater.getInstalledVersion()) ? o : null;
    }

    /** Whether this core may offer an update now (the release check runs only then). */
    static boolean mayOffer() {
        return eligibleNow();
    }

    /** A release check found {@code remoteLabel} with {@code notesBody}: kept when newer than this build, else forgotten. */
    static void found(String remoteLabel, @Nullable String notesBody) {
        String v = newer(AppUpdater.getInstalledVersion(), remoteLabel);
        if (v == null) {
            forget();
            return;
        }
        Offer o = new Offer(v, UpdateNotes.highlights(notesBody));
        Offer was = known;
        if (was != null && was.version.equals(o.version) && was.notesHash == o.notesHash) return;
        known = o;
        if (!write(encode(o))) logger.warn("Update notice: could not keep the offer; it is kept until a restart");
        logger.info("Update notice: Braveheart " + v + " offered (" + o.lines.length + " lines, notes "
                + Integer.toHexString(o.notesHash) + ")");
        changed();
    }

    /** A release check found nothing newer: no offer. */
    static void forget() {
        boolean had = known != null;
        known = null;
        if (FILE.exists() && !FILE.delete()) logger.warn("Update notice: could not remove the kept offer");
        if (had) {
            logger.info("Update notice: no newer Braveheart release");
            changed();
        }
    }

    /** Daemon start: the offer kept on disk, while it is still newer than this build; else it goes. */
    static void load() {
        if (loaded) return;
        loaded = true;
        Offer o = decode(read());
        if (o != null && stillNewer(o, AppUpdater.getInstalledVersion())) {
            known = o;
            logger.info("Update notice: kept offer " + o.version + " still newer");
            changed();
        } else if (FILE.exists() && !FILE.delete()) {
            logger.warn("Update notice: could not remove a stale offer");
        }
    }

    /** Any install's progress writer (the app's, Telegram's and the launcher's IPC path; the web's): its record. */
    public static void progress(String phase, int percent, @Nullable String message, @Nullable String error) {
        try {
            String storageLow = AppUpdater.isStorageError(error)
                    ? com.overdrive.app.server.Messages.get("errors.update_storage_low") : null;
            String shown = shownMessage(message, error, storageLow);
            last = new Progress(phaseOf(phase), percent, shown != null ? shown : "", clock.getAsLong());
            changed();
        } catch (Throwable ignored) {
            // Progress is best effort: the install never waits on the notice.
        }
    }

    /** The latest install progress while it counts, else null. */
    @Nullable
    public static Progress lastProgress() {
        return fresh(last, clock.getAsLong());
    }

    /** The widgets feed: told (on the caller's thread) whenever the offer or the progress changed. */
    public static void setListener(@Nullable Runnable onChange) {
        listener = onChange;
    }

    private static void changed() {
        Runnable l = listener;
        if (l == null) return;
        try {
            l.run();
        } catch (Throwable ignored) {
            // The feed reads again on its next tick.
        }
    }

    private static boolean eligibleNow() {
        long now = SystemClock.elapsedRealtime();
        if (eligibleRead && now >= eligibleAt && now - eligibleAt < ELIGIBLE_MS) return eligible;
        boolean e;
        try {
            e = offers(official(), AppUpdater.getInstalledVersion(),
                    com.overdrive.app.config.UnifiedConfigManager.getUpdateChannel(),
                    com.overdrive.app.config.UnifiedConfigManager.isAutoUpdateEnabled(),
                    com.overdrive.app.daemon.CameraDaemon.isPublicMode(), UpdateHold.isHeld());
        } catch (Throwable unavailable) {
            e = false;
        }
        eligible = e;
        eligibleAt = now;
        eligibleRead = true;
        return e;
    }

    /** Signed with the official key alone, read once; a debug build stands in only for an emulator's release mock. */
    private static boolean official() {
        if (BuildConfig.DEBUG && AppUpdater.debugReleaseBase() != null) return true;
        Boolean o = official;
        if (o != null) return o;
        Context c = com.overdrive.app.daemon.CameraDaemon.getAppContext();
        if (c == null) return false; // asked again once the daemon has its context
        boolean v = RailsSigners.only(RailsSigners.current(c.getPackageManager(), BuildConfig.APPLICATION_ID),
                RailsSigners.OFFICIAL_SHA256);
        official = v;
        return v;
    }

    // ── Pure rules (JVM tests) ──────────────────────────────────────────────────────────────────────────────────

    /** Whether a core with these facts offers an update. */
    static boolean offers(boolean official, @Nullable String installedLabel, @Nullable String channel,
                          boolean autoInstall, boolean publicMode, boolean held) {
        return official && installedLabel != null && BRAVEHEART.matcher(installedLabel).matches()
                && AppUpdater.CHANNEL_BRAVEHEART.equals(channel) && !autoInstall && !publicMode && !held;
    }

    /** {@code remoteLabel}'s version when both are Braveheart labels and it is strictly newer, else null. */
    @Nullable
    static String newer(@Nullable String installedLabel, @Nullable String remoteLabel) {
        if (installedLabel == null || remoteLabel == null) return null;
        Matcher installed = BRAVEHEART.matcher(installedLabel);
        Matcher remote = BRAVEHEART.matcher(remoteLabel);
        if (!installed.matches() || !remote.matches()) return null;
        String v = remote.group(1);
        if (!WidgetsContract.validUpdateVersion(v)) return null;
        return AppUpdater.isNewerVersion(installed.group(1), v) ? v : null;
    }

    /** Whether {@code offer} is still newer than the build labelled {@code installedLabel}. */
    static boolean stillNewer(@Nullable Offer offer, @Nullable String installedLabel) {
        return offer != null && newer(installedLabel, "braveheart-v" + offer.version) != null;
    }

    /** What the sheet says for a record: an error's own words (the storage one in the app's language), else its message. */
    @Nullable
    static String shownMessage(@Nullable String message, @Nullable String error, @Nullable String storageLow) {
        if (error != null && !error.trim().isEmpty()) {
            return AppUpdater.isStorageError(error) && storageLow != null ? storageLow : error.trim();
        }
        return message;
    }

    /** A progress record's phase (as the progress file names it) as a WidgetsState.UPDATE_* phase. */
    static int phaseOf(@Nullable String phase) {
        if (phase == null) return WidgetsState.UPDATE_IDLE;
        switch (phase) {
            case "queued": return WidgetsState.UPDATE_QUEUED;
            case "downloading": return WidgetsState.UPDATE_DOWNLOADING;
            case "verifying": return WidgetsState.UPDATE_VERIFYING;
            case "stopping_daemons":
            case "installing": return WidgetsState.UPDATE_INSTALLING;
            case "error": return WidgetsState.UPDATE_FAILED;
            default: return WidgetsState.UPDATE_IDLE;
        }
    }

    /** {@code p} while it still counts at {@code nowElapsedMs}, else null. */
    @Nullable
    static Progress fresh(@Nullable Progress p, long nowElapsedMs) {
        if (p == null) return null;
        long age = nowElapsedMs - p.atElapsedMs;
        switch (p.phase) {
            case WidgetsState.UPDATE_QUEUED:
            case WidgetsState.UPDATE_DOWNLOADING:
            case WidgetsState.UPDATE_VERIFYING:
            case WidgetsState.UPDATE_INSTALLING:
                return age <= IN_FLIGHT_MS ? p : null;
            case WidgetsState.UPDATE_FAILED:
                return age <= FAILED_MS ? p : null;
            default:
                return null;
        }
    }

    /** What core keeps of an offer: its version and lines (the hash is theirs). */
    static String encode(Offer o) {
        try {
            JSONArray lines = new JSONArray();
            for (String l : o.lines) lines.put(l);
            return new JSONObject().put("v", o.version).put("l", lines).toString();
        } catch (Exception impossible) {
            return "";
        }
    }

    /** An offer from what {@link #encode} wrote, cleaned again; null for anything else. */
    @Nullable
    static Offer decode(@Nullable String s) {
        if (s == null || s.isEmpty() || s.length() > FILE_MAX) return null;
        try {
            JSONObject j = new JSONObject(s);
            String v = j.optString("v", null);
            if (!WidgetsContract.validUpdateVersion(v)) return null;
            List<String> lines = new ArrayList<>(WidgetsState.UPDATE_LINES);
            JSONArray l = j.optJSONArray("l");
            for (int i = 0; l != null && i < l.length() && lines.size() < WidgetsState.UPDATE_LINES; i++) {
                String t = WidgetsContract.updateText(l.optString(i, null), WidgetsContract.UPDATE_LINE_MAX);
                if (t != null) lines.add(t);
            }
            return new Offer(v, lines.toArray(new String[0]));
        } catch (Exception junk) {
            return null;
        }
    }

    // ── The kept offer ──────────────────────────────────────────────────────────────────────────────────────────

    @Nullable
    private static String read() {
        if (!FILE.isFile() || FILE.length() > FILE_MAX) return null;
        try (FileInputStream in = new FileInputStream(FILE)) {
            byte[] data = new byte[(int) FILE.length()];
            int n = 0;
            while (n < data.length) {
                int r = in.read(data, n, data.length - n);
                if (r < 0) break;
                n += r;
            }
            return new String(data, 0, n, StandardCharsets.UTF_8);
        } catch (Exception unreadable) {
            return null;
        }
    }

    private static synchronized boolean write(String contents) {
        if (contents.isEmpty()) return false;
        File temp = new File(FILE.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temp)) {
            out.write(contents.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (Exception e) {
            temp.delete();
            return false;
        }
        if (!temp.renameTo(FILE)) {
            temp.delete();
            return false;
        }
        return true;
    }
}
