package com.overdrive.app.rails.bundle;

import android.content.pm.PackageManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.rails.bundle.BundleContract;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * A hidden Service Mode visit ("Hide OverDrive") and OverDrive Launcher, which core keeps as the home.
 *
 * <p>For the visit HOME goes to the head unit's own home, the launcher's HOME entry and drawer icon (its two aliases)
 * go off, BYD's home comes forward if the launcher was on screen, and core's bar and top band are held, so BYD's own
 * show. What was there is recorded first, in core's scratch directory ({@link #FILE_NAME}), so a daemon restart or a
 * reboot mid-visit carries on hidden. Nothing saved is written: homeWanted stays as it is, and the bundle's HOME
 * watch, its notices and its restore windows hold still ({@link #mutes()}), which would otherwise put the launcher
 * back or take its HOME entry being off for the owner's choice.
 *
 * <p>After the visit what it changed comes back, and nothing else: the entries it turned off, on again, then HOME, when
 * the visit took it from the launcher and the launcher is still wanted as the home. A launcher the visit never changed
 * (off at the start, say) has nothing to put back, and End is done at once. Home is pressed for it only in P; out of P
 * {@link HomeDrivingYield} presses it once P is reached, so the car's block screen never meets the launcher. The bars
 * come back last: core's bar opens the launcher through its icon, so while an entry can't be put back yet (the
 * launcher's provider not answering) they stay held and every HOME watch round tries again. A launcher turned off
 * meanwhile gets its entries back when it is on again. An entry once back is the owner's again: never put back twice.
 *
 * <p>Everything is read and changed in one user: the one the launcher's provider changes its entries in and HOME is
 * set for (the driver's, on a head unit whose system user runs headless, while core itself runs in user 0). The
 * entries are the launcher's own answer, read through its provider like every change; while a visit holds they are
 * read again about once a minute once they are as it wants them ({@link #ENTRY_RECHECK_MS}).
 *
 * <p>Plain Java behind {@link Env}; the bundle thread runs it. {@link #mutes()} and {@link #refuses()} may be read on
 * any thread.
 */
final class LauncherVisit {
    /** In core's scratch directory (ScratchRoot); gone once everything is back. */
    static final String FILE_NAME = "service-visit-launcher.json";
    /** Why core's bars are held, for the bar's log and state. */
    static final String BAR_REASON = "OverDrive is hidden for a Service Mode visit";
    /** The launcher's provider methods for its two entries ({@link BundleContract#LAUNCHER_HOME_AUTHORITY}). */
    static final String SET_HOME_ENTRY = "setHomeEntry";
    static final String SET_ICON_ENTRY = "setIconEntry";
    /** Its methods that only read them, in the user the call names; a launcher before {@code iconEntry} answers null. */
    static final String HOME_ENTRY = "homeEntry";
    static final String ICON_ENTRY = "iconEntry";
    /** The launcher as HOME, "package/class". */
    static final String HOME_ALIAS = BundleContract.LAUNCHER_PACKAGE + "/" + BundleContract.LAUNCHER_HOME_ALIAS;

    /** Giving HOME back is tried at this many HOME watch rounds at most; then the HOME watch's notice offers it. */
    static final int MAX_HOME_TRIES = 3;
    /**
     * While a visit holds and both entries read as it wants them, they are read again (a content call each) at most
     * this often; at once after anything else, and whenever HOME is the launcher's again.
     */
    static final long ENTRY_RECHECK_MS = 60_000L;
    private static final long NOT_CHECKED = Long.MIN_VALUE;

    static final int NONE = 0;
    /** A hidden visit is on: HOME is the head unit's, the entries are off, the bars are held. */
    static final int SUSPENDED = 1;
    /** The visit is over; an entry isn't back yet: the bars stay held and the HOME watch still holds still. */
    static final int RESTORING = 2;
    /** The visit is over with the launcher off: its entries come back once it is on again. */
    static final int DEFERRED = 3;

    // What the visit has done with HOME, for Service Mode's status ({@link #homeCode}).
    /** Nothing of the launcher in hand: no visit, or the launcher isn't installed or OverDrive's, or all is back. */
    static final String HOME_NONE = "none";
    /** A visit is on and HOME is still the launcher's: handing it to the head unit's home, tried again each round. */
    static final String HOME_HANDING = "handing";
    /** A visit is on and the head unit's own home (BYD's) has HOME. */
    static final String HOME_HANDED = "handed";
    /** A visit is on with no other home installed: the launcher stays the home for it. */
    static final String HOME_KEPT = "kept";
    /** The visit is over and the launcher's entries or HOME are not back yet: tried again each round. */
    static final String HOME_RESTORING = "restoring";
    /** The visit is over with the launcher off: its entries come back once it is on again. */
    static final String HOME_DEFERRED = "deferred";

    /** The head unit as the visit needs it, in the visit's user. Bundle thread. */
    interface Env {
        boolean installed();

        /** Signed like the main app, or the official launcher a contributor's build accepts: core's to manage. */
        boolean ours();

        /** Installed and turned on: its provider can answer. */
        boolean on();

        /** As saved by the bundle; never written for a visit. */
        @Nullable
        Boolean homeWanted();

        /** The default HOME, "package/class"; null when Android would ask. */
        @Nullable
        String home();

        /** The head unit's own home to hand HOME to, "package/class"; null when there is none. */
        @Nullable
        String stockHome();

        /** The HOME alias as the launcher reads it: ENABLED or DISABLED ({@link #entryState}), -1 with no answer. */
        int homeEntryState();

        /** The drawer icon alias as the launcher reads it: ENABLED or DISABLED, -1 with no answer. */
        int iconEntryState();

        /** A monotonic clock, ms. */
        long elapsedMs();

        /** The launcher is what is on display 0. */
        boolean launcherInFront();

        /** Another home, or Android's chooser, is what is on display 0. */
        boolean homeInFront();

        /** Out of P, or moving. */
        boolean driving();

        /** Service Mode's saved state holds a hidden visit: true or false, null when it can't be read. */
        @Nullable
        Boolean hiddenInConfig();

        /** Makes {@code component} the default HOME (HomeRole.set); how, or throws with the reasons. */
        String setHome(@NonNull String component) throws Exception;

        /** Waits a few seconds for the default HOME to be the launcher (true) or another home (false). */
        boolean awaitHome(boolean launcher);

        /** {@code content call} of {@code method} with {@code arg} on the launcher's entry provider. */
        @NonNull
        ShellCmd.Result entry(@NonNull String method, @NonNull String arg);

        /** A Home press (the HOME intent, as the shell). */
        @NonNull
        ShellCmd.Result pressHome();

        /** Out of P: Home is pressed once P is reached, if {@code stockHome} is still in front. */
        void homeAtPark(@Nullable String stockHome);

        /** Core's bar and top band held for {@code reason}, or released (null). */
        void holdBars(@Nullable String reason);

        /** The main app's HOME notice, if one is up, goes (the HOME watch brings it back after the visit). */
        void clearNotice();

        void journal(@NonNull String event, @NonNull String detail);
    }

    /** What the launcher and HOME were before the visit. */
    static final class Snapshot {
        long atMs;
        /** Who had HOME, "package/class"; null when Android would have asked. */
        @Nullable String home;
        boolean homeEntryOn;
        boolean iconOn;
        /** homeWanted as saved then (it stays so; for the journal). */
        @Nullable Boolean homeWanted;
        // What the visit itself changed, recorded before each change. The visit only ever turns entries off, so End
        // turns one on again when the visit turned it off and it was on before; one that was off is left as it is (as
        // the visit left it, or as the owner set it since). Cleared once it is back.
        /** The visit turned the HOME entry off. */
        boolean homeEntryChanged;
        /** The visit turned the icon off. */
        boolean iconChanged;
        /** The visit handed HOME to the head unit's home. */
        boolean homeChanged;
        /** The launcher knows setIconEntry; false: too old for it (its icon stays on); null: not asked yet. */
        @Nullable Boolean iconMethod;
        /** The visit is over and this is being put back. */
        boolean ended;
        /** HOME still goes back to the launcher once its HOME entry is back. */
        boolean homeOwed;
        /** Tries at giving HOME back that Android didn't confirm ({@link #MAX_HOME_TRIES}). */
        int homeTries;

        boolean homeWasOurs() {
            return isLauncher(home);
        }

        /** End still turns the HOME entry on: the visit turned it off, and it was on before. */
        boolean homeEntryOwed() {
            return homeEntryChanged && homeEntryOn;
        }

        /** End still turns the icon on (a launcher too old for its method never had it changed). */
        boolean iconOwed() {
            return iconChanged && iconOn && !Boolean.FALSE.equals(iconMethod);
        }

        boolean entriesOwed() {
            return homeEntryOwed() || iconOwed();
        }

        JSONObject toJson() throws Exception {
            JSONObject j = new JSONObject();
            j.put("atMs", atMs);
            j.put("home", home == null ? JSONObject.NULL : home);
            j.put("homeEntryOn", homeEntryOn);
            j.put("iconOn", iconOn);
            j.put("homeWanted", homeWanted == null ? JSONObject.NULL : homeWanted);
            j.put("iconMethod", iconMethod == null ? JSONObject.NULL : iconMethod);
            j.put("homeEntryChanged", homeEntryChanged);
            j.put("iconChanged", iconChanged);
            j.put("homeChanged", homeChanged);
            j.put("ended", ended);
            j.put("homeOwed", homeOwed);
            j.put("homeTries", homeTries);
            return j;
        }

        static Snapshot fromJson(JSONObject j) {
            Snapshot s = new Snapshot();
            s.atMs = j.optLong("atMs", 0);
            s.home = j.isNull("home") ? null : j.optString("home", null);
            // A missing entry reads as on: never left off after a visit.
            s.homeEntryOn = j.optBoolean("homeEntryOn", true);
            s.iconOn = j.optBoolean("iconOn", true);
            s.homeWanted = j.has("homeWanted") && !j.isNull("homeWanted") ? j.optBoolean("homeWanted") : null;
            s.iconMethod = j.has("iconMethod") && !j.isNull("iconMethod") ? j.optBoolean("iconMethod") : null;
            // A file from before these were recorded: what it says was on counts as changed, so it comes back.
            s.homeEntryChanged = j.has("homeEntryChanged") ? j.optBoolean("homeEntryChanged") : s.homeEntryOn;
            s.iconChanged = j.has("iconChanged") ? j.optBoolean("iconChanged") : s.iconOn;
            s.homeChanged = j.has("homeChanged") ? j.optBoolean("homeChanged") : s.homeWasOurs();
            s.ended = j.optBoolean("ended", false);
            s.homeOwed = j.optBoolean("homeOwed", false);
            s.homeTries = j.optInt("homeTries", 0);
            return s;
        }
    }

    /** What the launcher's provider answered a set. */
    enum Answer {
        /** The entry is as asked. */
        DONE,
        /** A launcher before the method: it answers null, as for any method it doesn't know. */
        UNKNOWN_METHOD,
        /** No answer (not running yet, an error, a timeout) or the entry isn't as asked. */
        FAILED,
    }

    private final File file;
    private final Env env;
    @Nullable private Snapshot snap;
    private volatile int phase = NONE;
    /** This visit found no other home: the launcher stays the home (with its HOME entry) for it. Any thread. */
    private volatile boolean keptHome;
    /** An end heard only as core started, with a visit on record here: the saved state must confirm it. */
    private boolean unconfirmed;
    /** When both entries last read (or were set) as the visit wants them; {@link #NOT_CHECKED} to read them now. */
    private long entriesCheckedAtMs = NOT_CHECKED;
    private String lastNote;

    LauncherVisit(@NonNull File file, @NonNull Env env) {
        this.file = file;
        this.env = env;
        snap = load();
        if (snap != null) {
            // Core started mid-visit (or before the last one was put back): hidden from the start, before Service
            // Mode says anything, so nothing of the launcher shows meanwhile.
            phase = snap.ended ? RESTORING : SUSPENDED;
            env.holdBars(BAR_REASON);
            env.journal("service-visit", "core started " + (snap.ended ? "before the last Service Mode visit was put"
                    + " back" : "during a hidden Service Mode visit") + ": HOME, the launcher's entries and the bars"
                    + " stay as the visit left them (" + describe(snap) + ")");
        }
    }

    // ── State (any thread) ───────────────────────────────────────────────────────────────────────────────────────

    /** The HOME watch, its notices and the restore windows hold still: a visit is on, or not put back yet. */
    boolean mutes() {
        int p = phase;
        return p == SUSPENDED || p == RESTORING;
    }

    /** The bundle's requests wait: they would move HOME or the entries under the visit. */
    boolean refuses() {
        return phase == SUSPENDED;
    }

    /** Something of a visit is still in hand: the HOME watch's rounds go through {@link #tick()}. */
    boolean active() {
        return phase != NONE;
    }

    /** An end heard only as core started, still to be confirmed by Service Mode's saved state ({@link #recheck()}). */
    boolean unconfirmed() {
        return unconfirmed;
    }

    /**
     * What the visit has done with HOME now, for Service Mode's status; {@code stockHome}: the head unit's own home
     * has HOME (true), the launcher has it (false), or that can't be told (null). Any thread.
     */
    String homeCode(@Nullable Boolean stockHome) {
        return homeCode(phase, keptHome, stockHome);
    }

    static String homeCode(int phase, boolean keptHome, @Nullable Boolean stockHome) {
        switch (phase) {
            case SUSPENDED:
                if (keptHome) return HOME_KEPT;
                if (Boolean.TRUE.equals(stockHome)) return HOME_HANDED;
                return Boolean.FALSE.equals(stockHome) ? HOME_HANDING : HOME_NONE;
            case RESTORING:
                return HOME_RESTORING;
            case DEFERRED:
                return HOME_DEFERRED;
            default:
                return HOME_NONE;
        }
    }

    // ── Service Mode's word (bundle thread) ──────────────────────────────────────────────────────────────────────

    /**
     * Service Mode says a hidden visit is on or not. {@code atRegistration}: the participant's first call since core
     * started, which says only what Service Mode had dispatched by then; with a visit on record here its end is then
     * taken from the saved state.
     */
    void onVisit(boolean hidden, boolean atRegistration) {
        if (hidden) {
            unconfirmed = false;
            suspendForVisit();
            return;
        }
        Snapshot s = snap;
        if (atRegistration && phase == SUSPENDED && s != null && !s.ended) {
            Boolean saved = env.hiddenInConfig();
            if (!Boolean.FALSE.equals(saved)) {
                if (!unconfirmed) {
                    env.journal("service-visit", "core started mid-visit and Service Mode hasn't said yet that it is"
                            + " over (" + (saved == null ? "its state is unreadable" : "its state says hidden")
                            + "): the launcher stays as the visit left it");
                }
                unconfirmed = true;
                return;
            }
        }
        unconfirmed = false;
        resumeAfterVisit();
    }

    /** The bundle's re-check of an end heard only as core started. */
    void recheck() {
        if (!unconfirmed) return;
        if (!Boolean.FALSE.equals(env.hiddenInConfig())) return;
        unconfirmed = false;
        resumeAfterVisit();
    }

    /** A HOME watch round, or a package change: the visit's state kept, or what is left put back. */
    void tick() {
        switch (phase) {
            case SUSPENDED:
                apply(false);
                break;
            case RESTORING:
            case DEFERRED:
                restore();
                break;
            default:
                break;
        }
    }

    // ── The visit ────────────────────────────────────────────────────────────────────────────────────────────────

    /** A hidden visit is on: the bars held, then HOME and the entries as the visit wants them (again: idempotent). */
    private void suspendForVisit() {
        phase = SUSPENDED;
        entriesCheckedAtMs = NOT_CHECKED;
        env.holdBars(BAR_REASON);
        Snapshot s = snap;
        if (s != null && s.ended) {
            // A new visit before the last one was put back: what is on file is still how it was before both.
            s.ended = false;
            s.homeOwed = false;
            s.homeTries = 0;
            save(s);
            env.journal("service-visit", "a new hidden visit before the last one was put back; " + describe(s)
                    + " stays on file");
        }
        apply(s == null);
    }

    /** The visit's state: recorded first (once), then HOME to the head unit's home, the entries off, BYD's in front. */
    private void apply(boolean start) {
        if (!env.installed()) {
            keptHome = false;
            if (start) note("service-visit", "OverDrive Launcher isn't installed: nothing of it to hand over");
            return;
        }
        if (!env.ours()) {
            keptHome = false;
            if (start) note("service-visit", "OverDrive Launcher isn't signed like OverDrive: core leaves it alone");
            return;
        }
        Snapshot s = snap;
        if (s == null) {
            s = take();
            snap = s;
            boolean saved = save(s);
            env.journal("service-visit-suspend", "before: " + describe(s) + (saved ? "" : " (kept in memory only)"));
            env.clearNotice();
        }
        StringBuilder how = new StringBuilder();
        String home = env.home();
        boolean on = env.on();
        long now = env.elapsedMs();
        // The entries cost a content call each: read again once a while when they were as the visit wants them, at
        // once at the start, after anything else, and when HOME is the launcher's again (something gave it back; a
        // launcher that stays the home, with no other home, is no news).
        boolean gaveBack = isLauncher(home) && !keptHome;
        boolean check = on && (start || gaveBack || !entriesChecked(now));
        boolean homeEntry = check && entryOn(env.homeEntryState(), false);
        // (Asked only while HOME or the HOME entry still has to move: a visit in place reads two things a round.)
        String stock = isLauncher(home) || homeEntry ? env.stockHome() : null;
        boolean moveHome = isLauncher(home) && stock != null;
        keptHome = isLauncher(home) && stock == null;
        if (keptHome) {
            note("service-visit-no-stock-home", "no other home is installed: the launcher stays the home and keeps its"
                    + " HOME entry for the visit");
        }
        if (moveHome) {
            // (Each change is on file before it is made: a restart in between still puts it back.)
            if (!s.homeChanged) {
                s.homeChanged = true;
                save(s);
            }
            String r;
            try {
                r = env.setHome(stock);
            } catch (Exception e) {
                r = e.getMessage();
            }
            add(how, "HOME to " + stock + ": " + r);
        }
        if (check) {
            boolean asWanted = true;
            // Never the last HOME entry off: with no other home the launcher keeps it.
            if (homeEntry && stock != null) {
                if (!s.homeEntryChanged) {
                    s.homeEntryChanged = true;
                    save(s);
                }
                ShellCmd.Result r = env.entry(SET_HOME_ENTRY, "off");
                add(how, "HOME entry off: " + r.brief());
                if (answer(r, false) != Answer.DONE) asWanted = false;
            }
            if (!Boolean.FALSE.equals(s.iconMethod) && entryOn(env.iconEntryState(), true)) {
                boolean was = s.iconChanged;
                if (!was) {
                    s.iconChanged = true;
                    save(s);
                }
                ShellCmd.Result r = env.entry(SET_ICON_ENTRY, "off");
                Answer a = answer(r, false);
                add(how, "icon off: " + r.brief());
                if (a == Answer.UNKNOWN_METHOD) {
                    s.iconMethod = false;
                    s.iconChanged = was;
                    save(s);
                    add(how, "this launcher is too old to hide its icon; it stays");
                } else if (a == Answer.DONE && s.iconMethod == null) {
                    s.iconMethod = true;
                    save(s);
                } else if (a == Answer.FAILED) {
                    asWanted = false;
                }
            }
            entriesCheckedAtMs = asWanted ? now : NOT_CHECKED;
        } else if (!on || moveHome) {
            // Off: read at once when it is on again. HOME moved without a read (the last round kept it, with no other
            // home then): the HOME entry it kept on is read, and goes off, at the next round.
            entriesCheckedAtMs = NOT_CHECKED;
        }
        if (moveHome) add(how, env.awaitHome(false) ? "HOME moved" : "HOME not confirmed yet");
        if (env.launcherInFront() && !isLauncher(env.home())) {
            add(how, "the launcher was on screen; Home pressed (" + env.pressHome().brief() + ")");
        }
        if (how.length() > 0) env.journal(start ? "service-visit-suspended" : "service-visit-kept", how.toString());
    }

    private Snapshot take() {
        Snapshot s = new Snapshot();
        s.atMs = System.currentTimeMillis();
        s.home = env.home();
        s.homeWanted = env.homeWanted();
        // A launcher that is off has no provider to ask, and one may not answer: then what is saved says it, as for
        // an unreadable file (load()): the HOME entry on only for a launcher wanted as the home, the icon as it ships.
        boolean on = env.on();
        int homeEntry = on ? env.homeEntryState() : -1;
        int icon = on ? env.iconEntryState() : -1;
        s.homeEntryOn = homeEntry >= 0 ? entryOn(homeEntry, false) : Boolean.TRUE.equals(s.homeWanted);
        s.iconOn = icon < 0 || entryOn(icon, true);
        return s;
    }

    /** The visit is over: what the file holds is put back, as far as it can be now. */
    private void resumeAfterVisit() {
        keptHome = false;
        Snapshot s = snap;
        if (s == null) {
            int was = phase;
            phase = NONE;
            env.holdBars(null);
            if (was != NONE) {
                env.journal("service-visit-over", "nothing of the launcher was hidden; the bars come back");
            }
            return;
        }
        if (!s.ended) {
            s.ended = true;
            // HOME goes back only to a launcher the visit took it from, and that is still wanted as the home.
            s.homeOwed = s.homeChanged && s.homeWasOurs() && Boolean.TRUE.equals(env.homeWanted());
            if (!s.homeOwed && !s.entriesOwed()) {
                // Nothing of it is the visit's to put back (off at the start, say): nothing to wait for either.
                finish("nothing of the launcher to put back (before the visit: " + describe(s) + ")");
                return;
            }
            save(s);
            env.journal("service-visit-over", "putting back " + owed(s) + " (" + describe(s) + ")");
        }
        restore();
    }

    private void restore() {
        Snapshot s = snap;
        if (s == null) {
            finish(null);
            return;
        }
        if (!env.installed()) {
            finish("OverDrive Launcher is gone: nothing of it to put back");
            return;
        }
        if (!env.ours()) {
            finish("OverDrive Launcher isn't signed like OverDrive any more: core leaves it alone");
            return;
        }
        if (!env.on()) {
            // Its provider can't answer while it is off, and a launcher that is off is no home and shows no icon.
            if (s.homeOwed) {
                s.homeOwed = false;
                save(s);
            }
            if (!s.entriesOwed()) {
                finish("OverDrive Launcher is off, and no entry of it is the visit's to put back");
                return;
            }
            if (phase != DEFERRED) {
                phase = DEFERRED;
                env.holdBars(null);
                env.journal("service-visit-deferred", "OverDrive Launcher is off: its entries come back when it is"
                        + " turned on again; HOME is the owner's to give it then");
            }
            return;
        }
        phase = RESTORING;
        StringBuilder how = new StringBuilder();
        boolean homeEntry = putBack(s, SET_HOME_ENTRY, how);
        boolean icon = putBack(s, SET_ICON_ENTRY, how);
        boolean home = !s.homeOwed;
        if (s.homeOwed && !Boolean.TRUE.equals(env.homeWanted())) {
            // The owner gave HOME away meanwhile (kept the home that has it, say): that stands.
            s.homeOwed = false;
            save(s);
            home = true;
            add(how, "HOME stays: the launcher is no longer wanted as the home");
        } else if (s.homeOwed && homeEntry) {
            // An end step like the others: tried again at each round until Android confirms it, a few rounds at most.
            if (homeBack(how)) {
                s.homeOwed = false;
                home = true;
            } else if (++s.homeTries >= MAX_HOME_TRIES) {
                s.homeOwed = false;
                home = true;
                add(how, "HOME not back after " + s.homeTries + " tries: the HOME watch offers it back");
            }
            save(s);
        }
        if (!homeEntry || !icon || !home) {
            // (Held already when the visit just ended; again after a launcher that was off came back.)
            env.holdBars(BAR_REASON);
            note("service-visit-restore-waits", how + "; tried again at the next HOME watch round, the bars held"
                    + " meanwhile");
            return;
        }
        finish(how.length() > 0 ? how.toString() : "nothing had changed");
    }

    /**
     * One entry the visit turned off, on again; true when it is, or when it isn't the visit's to put back (it never
     * changed it, or it was off before). Once back it is the owner's: not put back again.
     */
    private boolean putBack(Snapshot s, String method, StringBuilder how) {
        boolean icon = SET_ICON_ENTRY.equals(method);
        if (!(icon ? s.iconOwed() : s.homeEntryOwed())) return true;
        // The icon on again is always asked for, and its reply (read back by the launcher, in its user) decides: no
        // read that says it is on already may leave it off for good.
        if (!icon) {
            int state = env.homeEntryState();
            if (state >= 0 && entryOn(state, false)) {
                back(s, false);
                return true;
            }
        }
        ShellCmd.Result r = env.entry(method, "on");
        Answer a = answer(r, true);
        add(how, (icon ? "icon" : "HOME entry") + " on: " + r.brief());
        if (a == Answer.DONE) {
            back(s, icon);
            return true;
        }
        if (icon && a == Answer.UNKNOWN_METHOD) {
            s.iconMethod = false;
            back(s, true);
            return true;
        }
        return false;
    }

    /** An entry the visit turned off is on again. */
    private void back(Snapshot s, boolean icon) {
        if (icon) s.iconChanged = false;
        else s.homeEntryChanged = false;
        save(s);
    }

    /** HOME back to the launcher; Home pressed only in P, else once P is reached. True once HOME is the launcher's. */
    private boolean homeBack(StringBuilder how) {
        String before = env.home();
        if (isLauncher(before)) return true;
        String r;
        try {
            r = env.setHome(HOME_ALIAS);
        } catch (Exception e) {
            add(how, "HOME back failed: " + e.getMessage());
            return false;
        }
        if (!env.awaitHome(true)) {
            add(how, "HOME back not confirmed (" + r + ")");
            return false;
        }
        add(how, "HOME back (" + r + ")");
        if (env.driving()) {
            String front = before != null ? before : env.stockHome();
            env.homeAtPark(front);
            add(how, "out of P: Home is pressed once P is reached");
        } else if (env.homeInFront()) {
            add(how, "Home pressed (" + env.pressHome().brief() + ")");
        }
        return true;
    }

    private void finish(@Nullable String why) {
        snap = null;
        unconfirmed = false;
        phase = NONE;
        //noinspection ResultOfMethodCallIgnored
        file.delete();
        env.holdBars(null);
        if (why != null) env.journal("service-visit-restored", why);
    }

    // ── Rules ────────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Whether an alias in {@code state} is on. DEFAULT is the manifest's: the icon ships on, the HOME entry off. One
     * that can't be read counts as on, so it is turned off for a visit and never left off after one.
     */
    static boolean entryOn(int state, boolean shipsOn) {
        switch (state) {
            case PackageManager.COMPONENT_ENABLED_STATE_DEFAULT:
                return shipsOn;
            case PackageManager.COMPONENT_ENABLED_STATE_ENABLED:
                return true;
            case PackageManager.COMPONENT_ENABLED_STATE_DISABLED:
            case PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER:
            case PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED:
                return false;
            default:
                return true;
        }
    }

    /**
     * What {@code content call} of a read says: ENABLED or DISABLED by its {@code on}, the entry as the launcher has it
     * in its own user; -1 with no answer (not running, an error, a timeout, a launcher without the read method), which
     * {@link #entryOn} counts as on.
     */
    static int entryState(@Nullable ShellCmd.Result r) {
        if (r == null || !r.ok()) return -1;
        if (r.out.contains("on=true")) return PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        if (r.out.contains("on=false")) return PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
        return -1;
    }

    /** Both entries read as the visit wants them less than {@link #ENTRY_RECHECK_MS} ago. */
    private boolean entriesChecked(long now) {
        long at = entriesCheckedAtMs;
        return at != NOT_CHECKED && now >= at && now - at < ENTRY_RECHECK_MS;
    }

    /** What {@code content call} of a set says: the reply's {@code on} is the entry's state, read back. */
    static Answer answer(@Nullable ShellCmd.Result r, boolean wantOn) {
        if (r == null || !r.ok()) return Answer.FAILED;
        if (r.out.contains("on=" + wantOn)) return Answer.DONE;
        if (r.out.contains("Result: null")) return Answer.UNKNOWN_METHOD;
        return Answer.FAILED;
    }

    /**
     * Service Mode's saved section holds a hidden visit: enabled, hidden, not ending, not expired. The same rule as
     * {@code ServiceVisit.refreshFromConfigIfStale} (config/ServiceVisit.java): keep the two in step.
     */
    static boolean hiddenIn(@Nullable JSONObject section, long nowMs) {
        return section != null
                && section.optBoolean("enabled", false)
                && section.optBoolean("hidden", false)
                && !section.optBoolean("ending", false)
                && section.optLong("endsAtEpochMs", 0L) > nowMs;
    }

    static boolean isLauncher(@Nullable String component) {
        return component != null && component.startsWith(BundleContract.LAUNCHER_PACKAGE + "/");
    }

    // ── The file ─────────────────────────────────────────────────────────────────────────────────────────────────

    @Nullable
    private Snapshot load() {
        if (!file.isFile()) return null;
        try {
            return Snapshot.fromJson(new JSONObject(new String(Files.readAllBytes(file.toPath()),
                    StandardCharsets.UTF_8)));
        } catch (Throwable t) {
            // Unreadable: rebuilt from what is saved. The icon always comes back; the HOME entry and HOME only for a
            // launcher wanted as the home (an owner who never made it the home never had its HOME entry on).
            Snapshot s = new Snapshot();
            s.homeWanted = env.homeWanted();
            s.home = Boolean.TRUE.equals(s.homeWanted) ? HOME_ALIAS : null;
            s.homeEntryOn = Boolean.TRUE.equals(s.homeWanted);
            s.iconOn = true;
            s.homeEntryChanged = s.homeEntryOn;
            s.iconChanged = true;
            s.homeChanged = s.homeWasOurs();
            env.journal("service-visit-file-unreadable", t.getClass().getSimpleName() + ": " + t.getMessage()
                    + "; taken as " + describe(s));
            return s;
        }
    }

    /** Written atomically (a temp file, then a rename); the car's power can drop at any time. */
    private boolean save(Snapshot s) {
        File tmp = new File(file.getPath() + ".tmp");
        try {
            File dir = file.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("no directory " + dir);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(s.toJson().toString(1).getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            if (!tmp.renameTo(file)) throw new IOException("rename to " + file + " failed");
            return true;
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            env.journal("service-visit-file-failed", t.getClass().getSimpleName() + ": " + t.getMessage());
            return false;
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────────────────────────────────────────

    private static String describe(Snapshot s) {
        return "HOME " + (s.home == null ? "unset" : s.home) + ", HOME entry " + (s.homeEntryOn ? "on" : "off")
                + ", icon " + (s.iconOn ? "on" : "off") + (Boolean.TRUE.equals(s.homeWanted)
                ? ", wanted as the home" : "");
    }

    /** What End still puts back, for the journal. */
    private static String owed(Snapshot s) {
        StringBuilder b = new StringBuilder();
        if (s.homeEntryOwed()) add(b, "the HOME entry on");
        if (s.iconOwed()) add(b, "the icon on");
        if (s.homeOwed) add(b, "HOME to the launcher");
        return b.length() == 0 ? "nothing" : b.toString();
    }

    private static void add(StringBuilder how, String part) {
        if (how.length() > 0) how.append("; ");
        how.append(part);
    }

    private void note(String event, String detail) {
        String key = event + ":" + detail;
        if (key.equals(lastNote)) return;
        lastNote = key;
        env.journal(event, detail);
    }
}
