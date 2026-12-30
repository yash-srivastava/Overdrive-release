package com.overdrive.app.rails.bundle;

import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * What the bundle remembers and what it did, in core's scratch directory ({@code launcher-bundle/}).
 * <ul>
 *   <li>{@code journal.log}: one line per event, appended, rolled over to {@code journal.1.log} past 256 KB. It is
 *   plain file I/O, so release builds, which strip the daemon's log calls, keep it.</li>
 *   <li>{@code state.json}: the small {@link State} the decisions need across daemon restarts.</li>
 * </ul>
 * Core's bundle thread writes; any thread may append to the journal.
 */
final class BundleJournal {
    private static final long MAX_BYTES = 256 * 1024;
    private static final DaemonLogger logger = DaemonLogger.getInstance("LauncherBundle");

    /** The decisions' memory. Every field has a safe default for a first start. */
    static final class State {
        /** The home the launcher replaced, as a flattened component; null when unknown. */
        String previousHome;
        /** The owner's last choice in the app: true on, false off, null never chosen. */
        Boolean wantOn;
        /** Core installed the launcher itself (rather than finding it installed). */
        boolean installedByCore;
        /** The installed launcher was last seen signed like the main app. */
        boolean signerOk;
        /** SHA-256 of a bundled APK refused for its signer or contents; not staged again until the main app changes. */
        String refusedSha;
        /** The main app's last update time when it was refused: an updated app (and core) tries again. */
        long refusedAppUpdate;
        /** The launcher disappeared without core removing it, at this wall-clock time; 0 when not. */
        long removedAtMs;
        int lastAction;
        int lastResult;
        String lastDetail;
        long lastAtMs;
        int failures;
        // lv2-fixcore: the HOME watch.
        /** The launcher was made the default HOME and HOME wasn't given back in OverDrive since; null: never known. */
        Boolean homeWanted;
        /** When HOME was seen taken from the launcher (wall clock), 0 when it wasn't. */
        long homeTakenAtMs;
        /** Who took it; null when Android asks which home to use. */
        String homeTakenBy;
        /**
         * A home picker (Android's settings or role dialog) was on screen when that home took HOME: the owner chose it,
         * so it is never put back by itself. False for a take recorded before this was kept.
         */
        boolean homeTakenPicked;
        /**
         * lv2-optin: the launcher has been on (turned on or made the home in OverDrive, or seen as the home), so the
         * main app's first-run invitation to try it is over. A state from before it counts an owner's earlier choice.
         */
        boolean everOn;
        /** lv2-boothome: the boot (the kernel's boot_id) of the daemon's last start; null before one was recorded. */
        String lastBoot;

        State copy() {
            State s = new State();
            s.previousHome = previousHome;
            s.wantOn = wantOn;
            s.installedByCore = installedByCore;
            s.signerOk = signerOk;
            s.refusedSha = refusedSha;
            s.refusedAppUpdate = refusedAppUpdate;
            s.removedAtMs = removedAtMs;
            s.lastAction = lastAction;
            s.lastResult = lastResult;
            s.lastDetail = lastDetail;
            s.lastAtMs = lastAtMs;
            s.failures = failures;
            s.homeWanted = homeWanted;
            s.homeTakenAtMs = homeTakenAtMs;
            s.homeTakenBy = homeTakenBy;
            s.homeTakenPicked = homeTakenPicked;
            s.everOn = everOn;
            s.lastBoot = lastBoot;
            return s;
        }
    }

    private final File dir;
    private final File log;
    private final File oldLog;
    private final File stateFile;
    private final SimpleDateFormat stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);

    BundleJournal(File dir) {
        this.dir = dir;
        this.log = new File(dir, "journal.log");
        this.oldLog = new File(dir, "journal.1.log");
        this.stateFile = new File(dir, "state.json");
    }

    File dir() {
        return dir;
    }

    /** Appends one event. Never throws. */
    synchronized void write(String event, String detail) {
        String line = stamp.format(new Date()) + " " + event
                + (detail == null || detail.isEmpty() ? "" : " " + oneLine(detail)) + "\n";
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            if (log.length() > MAX_BYTES) {
                //noinspection ResultOfMethodCallIgnored
                oldLog.delete();
                //noinspection ResultOfMethodCallIgnored
                log.renameTo(oldLog);
            }
            try (FileOutputStream out = new FileOutputStream(log, true)) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
            // The journal is best effort; the daemon log below still has it in debug builds.
        }
        logger.info(event + (detail == null || detail.isEmpty() ? "" : ": " + detail));
    }

    State load() {
        State s = new State();
        try {
            if (!stateFile.isFile()) return s;
            JSONObject j = new JSONObject(new String(Files.readAllBytes(stateFile.toPath()), StandardCharsets.UTF_8));
            s.previousHome = j.isNull("previousHome") ? null : j.optString("previousHome", null);
            s.wantOn = j.has("wantOn") && !j.isNull("wantOn") ? j.optBoolean("wantOn") : null;
            s.installedByCore = j.optBoolean("installedByCore", false);
            s.signerOk = j.optBoolean("signerOk", false);
            s.refusedSha = j.isNull("refusedSha") ? null : j.optString("refusedSha", null);
            s.refusedAppUpdate = j.optLong("refusedAppUpdate", 0);
            s.removedAtMs = j.optLong("removedAtMs", 0);
            s.lastAction = j.optInt("lastAction", 0);
            s.lastResult = j.optInt("lastResult", 0);
            s.lastDetail = j.isNull("lastDetail") ? null : j.optString("lastDetail", null);
            s.lastAtMs = j.optLong("lastAtMs", 0);
            s.failures = j.optInt("failures", 0);
            s.homeWanted = j.has("homeWanted") && !j.isNull("homeWanted") ? j.optBoolean("homeWanted") : null;
            s.homeTakenAtMs = j.optLong("homeTakenAtMs", 0);
            s.homeTakenBy = j.isNull("homeTakenBy") ? null : j.optString("homeTakenBy", null);
            s.homeTakenPicked = j.optBoolean("homeTakenPicked", false);
            s.everOn = j.has("everOn") ? j.optBoolean("everOn") : s.wantOn != null || s.homeWanted != null;
            s.lastBoot = j.isNull("lastBoot") ? null : j.optString("lastBoot", null);
        } catch (Throwable t) {
            write("state-unreadable", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        return s;
    }

    /** Writes the state atomically (a temp file, then a rename). */
    synchronized void save(State s) {
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            JSONObject j = new JSONObject();
            j.put("previousHome", s.previousHome == null ? JSONObject.NULL : s.previousHome);
            j.put("wantOn", s.wantOn == null ? JSONObject.NULL : s.wantOn);
            j.put("installedByCore", s.installedByCore);
            j.put("signerOk", s.signerOk);
            j.put("refusedSha", s.refusedSha == null ? JSONObject.NULL : s.refusedSha);
            j.put("refusedAppUpdate", s.refusedAppUpdate);
            j.put("removedAtMs", s.removedAtMs);
            j.put("lastAction", s.lastAction);
            j.put("lastResult", s.lastResult);
            j.put("lastDetail", s.lastDetail == null ? JSONObject.NULL : s.lastDetail);
            j.put("lastAtMs", s.lastAtMs);
            j.put("failures", s.failures);
            j.put("homeWanted", s.homeWanted == null ? JSONObject.NULL : s.homeWanted);
            j.put("homeTakenAtMs", s.homeTakenAtMs);
            j.put("homeTakenBy", s.homeTakenBy == null ? JSONObject.NULL : s.homeTakenBy);
            j.put("homeTakenPicked", s.homeTakenPicked);
            j.put("everOn", s.everOn);
            j.put("lastBoot", s.lastBoot == null ? JSONObject.NULL : s.lastBoot);
            File tmp = new File(dir, "state.json.tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(j.toString(1).getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            if (!tmp.renameTo(stateFile)) write("state-write-failed", "rename");
        } catch (Throwable t) {
            write("state-write-failed", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static String oneLine(String s) {
        String t = s.replace('\n', ' ').replace('\r', ' ');
        return t.length() > 600 ? t.substring(0, 600) + "…" : t;
    }
}
