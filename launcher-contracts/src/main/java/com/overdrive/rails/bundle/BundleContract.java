package com.overdrive.rails.bundle;

/**
 * Names and codes of the rails "bundle" extension ({@link IRailsBundle}). The main app's official build carries the
 * launcher APK as an asset; core (the shell-UID daemon) keeps it installed and current, turns it on and off, and hands
 * the HOME role to it or back to the head unit's own home.
 */
public final class BundleContract {
    /** The extension's name for {@code ILauncherRails.extension} and {@code RailsClient.addExtensionListener}. */
    public static final String EXTENSION = "bundle";
    /**
     * Interface version; calls and parcel fields are only ever appended. 2 (lv2-fixcore): the HOME watch, its notices to
     * the main app, and the recovery actions (prepare, restart, reset, keep the current home).
     */
    public static final int VERSION = 2;

    /** The launcher's package. */
    public static final String LAUNCHER_PACKAGE = "com.overdrive.launcher";
    /** The launcher's opt-in HOME entry, an activity-alias that ships disabled. */
    public static final String LAUNCHER_HOME_ALIAS = "com.overdrive.launcher.HomeAlias";
    /**
     * The launcher's provider that turns its own HOME entry on and off for core: call method "setHomeEntry" with arg
     * "on" or "off" ("homeEntry" only reads); the reply's boolean "on" is the entry's state. Shell UID only.
     */
    public static final String LAUNCHER_HOME_AUTHORITY = "com.overdrive.launcher.bundle";
    /**
     * lv2-fixcore: the launcher's activity that asks Android for the HOME role for itself (Android's own dialog: only the
     * app that wants a role may request it). The main app starts it for a result once ACTION_PREPARE_DEFAULT made the
     * launcher a home candidate; RESULT_OK means the launcher holds the role. Only callers holding the main app's
     * LAUNCHER_RAILS permission may start it.
     */
    public static final String LAUNCHER_HOME_ROLE_ACTIVITY = "com.overdrive.launcher.bundle.HomeRoleActivity";

    /** The launcher APK inside the main app's APK, under {@code assets/}. */
    public static final String ASSET_APK = "launcher/launcher.apk";
    /** Its description (a properties file with the INFO_* keys), so nobody has to open the APK to compare versions. */
    public static final String ASSET_INFO = "launcher/launcher.properties";
    public static final String INFO_VERSION_CODE = "versionCode";
    public static final String INFO_VERSION_NAME = "versionName";
    /** Lower-case hex SHA-256 of the APK's bytes. */
    public static final String INFO_SHA256 = "sha256";
    /** The APK's size in bytes. */
    public static final String INFO_SIZE = "size";
    /** The launcher build type that was bundled: "debug" or "release". */
    public static final String INFO_BUILD_TYPE = "buildType";

    /** Install the bundled launcher now if it is missing or older; it never downgrades. */
    public static final int ACTION_CHECK = 1;
    /** Turn the launcher on (pm enable). */
    public static final int ACTION_ENABLE = 2;
    /** Turn the launcher off (pm disable-user), handing HOME back to the head unit's home first. */
    public static final int ACTION_DISABLE = 3;
    /** Make the launcher the default HOME (turning it on first). */
    public static final int ACTION_MAKE_DEFAULT = 4;
    /**
     * Restore the head unit as it came: its own home as the default HOME, and the launcher off (still installed), so
     * BYD's bar comes back too. ACTION_MAKE_DEFAULT turns it on again.
     */
    public static final int ACTION_RESTORE_HOME = 5;

    // ── lv2-fixcore (VERSION 2): keeping HOME, and recovery. A core before them answers RESULT_INVALID. ─────────────
    /**
     * Turn the launcher on and its HOME entry on, without moving HOME: the launcher can then ask Android for the HOME
     * role itself (the owner's own choice in Android's dialog), with ACTION_MAKE_DEFAULT as the fallback.
     */
    public static final int ACTION_PREPARE_DEFAULT = 6;
    /** Stop the launcher (am force-stop) and press Home: the default home comes up again. */
    public static final int ACTION_RESTART_LAUNCHER = 7;
    /**
     * Clear the launcher's data (pm clear: its layouts, settings and runtime permissions), put back what core manages
     * (on, its HOME entry, the default HOME when it had it) and press Home.
     */
    public static final int ACTION_RESET_LAUNCHER = 8;
    /** The owner keeps the home that took over: core stops watching for the launcher to be put back. */
    public static final int ACTION_KEEP_CURRENT_HOME = 9;

    /**
     * Core's HOME notice to the main app: {@code ContentResolver.call} on the main app's rails provider
     * ({@code RailsContract.AUTHORITY}) with this method, from the shell UID, with {@link #EXTRA_NOTICE} and
     * {@link #EXTRA_HOME_PACKAGE}. It starts the main app when needed, so the notice is shown even when nothing of the
     * app is running. An app before it answers null, which core ignores.
     */
    public static final String METHOD_HOME_NOTICE = "bundle.homeNotice";
    /** int: NOTICE_*. */
    public static final String EXTRA_NOTICE = "notice";
    /** String: the package that has HOME now (null when Android asks which one). */
    public static final String EXTRA_HOME_PACKAGE = "homePackage";
    /** Nothing to tell any more: the launcher is the home again, or the owner moved on. */
    public static final int NOTICE_CLEAR = 0;
    /** The launcher was the default HOME and is on, but another app (or nobody) has HOME now. */
    public static final int NOTICE_HOME_TAKEN = 1;
    /** The launcher is the default HOME but keeps stopping (it died several times in a short while). */
    public static final int NOTICE_HOME_FAILING = 2;

    public static final int RESULT_OK = 0;
    /** The caller is not signed like the main app. */
    public static final int RESULT_REFUSED = 1;
    /** Not an ACTION_* this core knows. */
    public static final int RESULT_INVALID = 2;
    /** The main app carries no launcher (the open-source build). */
    public static final int RESULT_NO_BUNDLE = 3;
    /** The launcher is not installed (yet). */
    public static final int RESULT_NOT_INSTALLED = 4;
    /** The launcher (installed or bundled) is not signed like the main app; core leaves it alone. */
    public static final int RESULT_FOREIGN = 5;
    /** No other home is installed, so the launcher must stay the home. */
    public static final int RESULT_NO_STOCK_HOME = 6;
    /** The change did not take; see the detail. Installs retry by themselves. */
    public static final int RESULT_FAILED = 7;
    /** Core is stopping or has no context yet. */
    public static final int RESULT_UNAVAILABLE = 8;
    /** The installed launcher is newer than the bundled one, which core never installs over it. */
    public static final int RESULT_NEWER_INSTALLED = 9;

    public static final int PHASE_IDLE = 0;
    public static final int PHASE_CHECKING = 1;
    public static final int PHASE_INSTALLING = 2;
    /** An install failed; another try is scheduled ({@link BundleStatus#nextRetryAtMs}). */
    public static final int PHASE_RETRY_WAIT = 3;
    /** An action other than an install is running. */
    public static final int PHASE_WORKING = 4;

    public static final int SIGNER_UNKNOWN = 0;
    /** Signed with the main app's certificate. */
    public static final int SIGNER_MATCH = 1;
    /** Signed with another certificate. */
    public static final int SIGNER_FOREIGN = 2;
    /**
     * lv2-contribcore: signed with the official certificate, not the main app's: a main app that carries no launcher (a
     * contributor's build) accepts the official one already installed. Core never installs over it or removes it.
     */
    public static final int SIGNER_OFFICIAL = 3;

    private BundleContract() {}

    /** A short English name of an ACTION_* code, for logs. */
    public static String actionName(int action) {
        switch (action) {
            case ACTION_CHECK: return "check";
            case ACTION_ENABLE: return "enable";
            case ACTION_DISABLE: return "disable";
            case ACTION_MAKE_DEFAULT: return "make-default";
            case ACTION_RESTORE_HOME: return "restore-home";
            case ACTION_PREPARE_DEFAULT: return "prepare-default";
            case ACTION_RESTART_LAUNCHER: return "restart-launcher";
            case ACTION_RESET_LAUNCHER: return "reset-launcher";
            case ACTION_KEEP_CURRENT_HOME: return "keep-current-home";
            default: return "action " + action;
        }
    }

    /** A short English name of a RESULT_* code, for logs. */
    public static String resultName(int result) {
        switch (result) {
            case RESULT_OK: return "ok";
            case RESULT_REFUSED: return "refused";
            case RESULT_INVALID: return "invalid";
            case RESULT_NO_BUNDLE: return "no bundle";
            case RESULT_NOT_INSTALLED: return "not installed";
            case RESULT_FOREIGN: return "foreign signer";
            case RESULT_NO_STOCK_HOME: return "no other home";
            case RESULT_FAILED: return "failed";
            case RESULT_UNAVAILABLE: return "unavailable";
            case RESULT_NEWER_INSTALLED: return "newer installed";
            default: return "result " + result;
        }
    }

    /** A short English name of a PHASE_* code, for logs. */
    public static String phaseName(int phase) {
        switch (phase) {
            case PHASE_IDLE: return "idle";
            case PHASE_CHECKING: return "checking";
            case PHASE_INSTALLING: return "installing";
            case PHASE_RETRY_WAIT: return "retry-wait";
            case PHASE_WORKING: return "working";
            default: return "phase " + phase;
        }
    }
}
