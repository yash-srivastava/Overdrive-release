package com.overdrive.rails.panes;

/**
 * The panes extension of the launcher rails ({@code ILauncherRails.extension("panes")}): app panes whose displays,
 * apps and touch injection live in core, shown inside the launcher.
 *
 * <p>Core owns one public virtual display per pane and renders it into a SurfaceControl layer of its own, so the app
 * keeps running whether or not the launcher shows it. The launcher reparents that layer under a SurfaceView of its own
 * ({@link PaneSurface}), forwards touches ({@link TouchBatch}, display pixels of the pane) and draws everything else.
 * Every call is checked against the main app's signer.
 */
public final class PanesContract {
    private PanesContract() {}

    /** The rails extension name. */
    public static final String EXTENSION = "panes";

    /**
     * Contract version. Parcels are forward compatible: fields are only ever appended, calls only appended.
     *
     * <p>2 (panefit): the client lays each layer into its pane uniformly scaled and centred where its fit leaves bands
     * ({@link PaneState#fitKind}), fills those itself and sends no touches from them; core then plans each pane's
     * display by its app's fit ({@link PaneFit}, {@link PaneApp#fit}, {@code setFit}). A version 1 client keeps the
     * display the pane's size (the head unit's for an app that can't resize), as before.
     *
     * <p>3 (panesize): the client sends the owner's Size for an app ({@link PaneApp#size}, {@code setSize}), which
     * scales the density its fit plans ({@link PaneFit.Plan#sized}); core reports it ({@link PaneState#sizePercent}).
     * The display's pixels stay the fit's, so a client lays it out as for contract 2. A version 2 client gets Auto.
     */
    public static final int VERSION = 3;

    /** panefit: the first client version that lays its panes out by their fit. */
    public static final int VERSION_FIT = 2;

    /** panesize: the first client version that sends the owner's Size per app. */
    public static final int VERSION_SIZE = 3;

    /** Most panes one launcher may hold open at once (layout panes, the split pair and the floating pane). */
    public static final int MAX_PANES = 6;

    /**
     * The pane app ({@link PaneApp#packageName}, no class) that names OverDrive Map: core starts its own map there,
     * sized for the pane and in a task of its own, never OverDrive's main task. Not an installed package; a core
     * that doesn't know it answers {@link #REASON_NOT_FOUND}.
     */
    public static final String APP_OVERDRIVE_MAP = "com.overdrive.app.map";

    // ── App flags ({@link PaneApp#flags}) ────────────────────────────────────────────────────────────────────────
    /**
     * projpane: the launcher offers phone projection (CarPlay, Android Auto) with this launch: the owner switched on
     * "Phone projection in panes (experimental)" and the tile is at least {@link com.overdrive.rails.ProjectionApps#PANE_MIN_WIDTH}
     * of the head unit wide. Core then runs the receiver on a display the head unit's full size and density (its
     * window, margins and touch mapping exactly as full screen), which the launcher scales into the tile. Without it,
     * or from a launcher that doesn't know it, core refuses them ({@link #REASON_DISPLAY_DENIED}).
     */
    public static final int APP_PROJECTION_OK = 1;
    /**
     * paneapps: not a start. The pane shows again and asks for its app back, which is away ({@link #PHASE_MOVED}): in
     * the head unit's background (another pane replaced it there) or in a pane that is hidden now (the park and drive
     * layouts sharing it). Core moves its task here only while nothing shows it elsewhere (never from the head unit's
     * front, a pane that shows, the cluster or another display), looking again for a moment while the pane shows; the
     * pane otherwise keeps its state.
     */
    public static final int APP_TAKE_BACK = 2;

    // ── Status codes (attach, open) ──────────────────────────────────────────────────────────────────────────────
    public static final int OK = 0;
    /** The caller is not signed like the main app, or the rails are down. */
    public static final int ERR_REFUSED = -1;
    /** Bad arguments: key, size or density out of range. */
    public static final int ERR_INVALID = -2;
    /** This head unit's Android cannot make pane displays. */
    public static final int ERR_UNAVAILABLE = -3;
    /** {@link #MAX_PANES} reached. */
    public static final int ERR_LIMIT = -4;
    /** The client's contract version is not supported. */
    public static final int ERR_INCOMPATIBLE = -5;
    /** {@code open} before {@code attach}. */
    public static final int ERR_NOT_ATTACHED = -6;

    // ── Phases of a pane ({@link PaneState#phase}) ────────────────────────────────────────────────────────────────
    /** The display is ready and shows no app. */
    public static final int PHASE_EMPTY = 0;
    /** An app was asked to start here and has not shown a window yet. */
    public static final int PHASE_LAUNCHING = 1;
    /** The app runs here. */
    public static final int PHASE_RUNNING = 2;
    /** The app finished or died ({@link PaneState#reason}); it can be launched again. */
    public static final int PHASE_ENDED = 3;
    /** The app's task went to another display, by the user or the app ({@link PaneState#reason}). */
    public static final int PHASE_MOVED = 4;
    /** The app runs full screen on the head unit after {@code promote}; showing the pane again brings it back. */
    public static final int PHASE_PROMOTED = 5;
    /** Android refused to start this app on a pane display ({@link PaneState#reason}). */
    public static final int PHASE_REFUSED = 6;
    /** The pane's display could not be made or was lost. */
    public static final int PHASE_FAILED = 7;

    // ── Reasons ({@link PaneState#reason}) ───────────────────────────────────────────────────────────────────────
    public static final int REASON_NONE = 0;
    /** The app closed its last screen. */
    public static final int REASON_FINISHED = 1;
    /** The app's process died. */
    public static final int REASON_CRASHED = 2;
    /** The app is not installed or has no launcher entry. */
    public static final int REASON_NOT_FOUND = 3;
    /** Android does not allow this app on a secondary display. */
    public static final int REASON_DISPLAY_DENIED = 4;
    /** The start was refused or failed. */
    public static final int REASON_START_FAILED = 5;
    /** The app opened on the head unit instead of the pane. */
    public static final int REASON_OPENED_ELSEWHERE = 6;
    /** The user opened the app full screen. */
    public static final int REASON_FULL_SCREEN = 7;
    /** Another pane took the app. */
    public static final int REASON_OTHER_PANE = 8;
    /** No window appeared in time. */
    public static final int REASON_TIMEOUT = 9;
    /** The display went away (core stopping, Android removed it). */
    public static final int REASON_DISPLAY_LOST = 10;
    /**
     * projpane: a phone projection app waits for the head unit to be landscape again: whenever its screen resumes it
     * turns an upright screen to landscape (BYD's own rotation), so core never starts, moves or wakes it while upright.
     */
    public static final int REASON_PROJECTION_UPRIGHT = 11;
    /** projpane: the phone projection app shows on the cluster (Custom Layouts' Navigator); it isn't taken from there. */
    public static final int REASON_PROJECTION_CLUSTER = 12;
    /** projpane: the tile is narrower than {@link com.overdrive.rails.ProjectionApps#PANE_MIN_WIDTH} of the head unit. */
    public static final int REASON_PROJECTION_SMALL = 13;
    /**
     * panecam: BYD's camera app ({@link com.overdrive.rails.CameraApps}): its view is the head unit's, so core never
     * starts, moves or takes it back into a pane. A launcher that doesn't know it shows its plain refusal.
     */
    public static final int REASON_CAMERA_VIEW = 14;

    // ── State flags ({@link PaneState#flags}) ────────────────────────────────────────────────────────────────────
    /** The pane's display has input focus: keys and the IME go to its app. */
    public static final int STATE_FOCUSED = 1;
    /** The IME shows inside the pane (trusted displays, Android 11+); otherwise it shows on the head unit. */
    public static final int STATE_IME_IN_PANE = 2;
    /** The app declares itself non-resizeable; Android runs it here anyway and may warn. */
    public static final int STATE_UNRESIZEABLE = 4;
    /** Hidden and stopped to spare the GPU; its last frame stays and it wakes when shown. */
    public static final int STATE_PARKED = 8;
    /** Core renders the pane at reduced resolution (FidelityGate). */
    public static final int STATE_REDUCED = 16;
    /**
     * projpane: the pane's phone projection app is held parked while the head unit stands upright (its screen would
     * turn the head unit to landscape as it resumed); it wakes once the screen is landscape again.
     */
    public static final int STATE_UPRIGHT_HOLD = 32;
    /**
     * panesecure: the pane's app shows a secure window (FLAG_SECURE: most streaming apps' players), which Android draws
     * black on a display that isn't secure, and a pane's display can't be: its picture (the video) is black here. The
     * launcher offers full screen.
     */
    public static final int STATE_PROTECTED = 64;
    /**
     * panehealth: the pane's display draws nothing of its app (its backdrop alone), and core brings the app's picture
     * back (BYD's camera view came and went, a parked pane woke, a start Android held back went through late): the
     * launcher covers the pane ("bringing it back") until a frame of the app clears this. A launcher that doesn't know
     * it shows the pane as before.
     */
    public static final int STATE_HEALING = 128;

    // ── Spec flags ({@link PaneSpec#flags}) ──────────────────────────────────────────────────────────────────────
    /** The floating pane; only naming and the parking order differ. */
    public static final int SPEC_FLOATING = 1;

    // ── Release modes ────────────────────────────────────────────────────────────────────────────────────────────
    /** The app keeps running in the background of the head unit (it stays in Recents). */
    public static final int RELEASE_KEEP_APP = 0;
    /** The app's task is closed. */
    public static final int RELEASE_CLOSE_APP = 1;

    // ── Fidelity ({@code setFidelity}) ───────────────────────────────────────────────────────────────────────────
    public static final int FIDELITY_FULL = 0;
    /** Recording or warm: hidden panes park quickly. */
    public static final int FIDELITY_REDUCED = 1;
    /** Recording and hot, or reduce-all: hidden panes park at once and visible panes render at half resolution. */
    public static final int FIDELITY_MINIMAL = 2;

    /** A pane key: 1..32 of [A-Za-z0-9:_.-]. */
    public static boolean validKey(String key) {
        if (key == null || key.isEmpty() || key.length() > 32) return false;
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == ':' || c == '_' || c == '.' || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    /** Whether a pane of this size and density can be made. */
    public static boolean validSize(int width, int height, int densityDpi) {
        return width >= 64 && height >= 64 && width <= 4096 && height <= 4096
                && (long) width * height <= 8_388_608L && densityDpi >= 72 && densityDpi <= 640;
    }

    /** A short English name of a phase, for logs. */
    public static String phaseName(int phase) {
        switch (phase) {
            case PHASE_EMPTY: return "empty";
            case PHASE_LAUNCHING: return "launching";
            case PHASE_RUNNING: return "running";
            case PHASE_ENDED: return "ended";
            case PHASE_MOVED: return "moved";
            case PHASE_PROMOTED: return "promoted";
            case PHASE_REFUSED: return "refused";
            case PHASE_FAILED: return "failed";
            default: return "phase-" + phase;
        }
    }

    /** A short English name of a reason, for logs. */
    public static String reasonName(int reason) {
        switch (reason) {
            case REASON_NONE: return "none";
            case REASON_FINISHED: return "finished";
            case REASON_CRASHED: return "crashed";
            case REASON_NOT_FOUND: return "not-found";
            case REASON_DISPLAY_DENIED: return "display-denied";
            case REASON_START_FAILED: return "start-failed";
            case REASON_OPENED_ELSEWHERE: return "opened-elsewhere";
            case REASON_FULL_SCREEN: return "full-screen";
            case REASON_OTHER_PANE: return "other-pane";
            case REASON_TIMEOUT: return "timeout";
            case REASON_DISPLAY_LOST: return "display-lost";
            case REASON_PROJECTION_UPRIGHT: return "projection-upright";
            case REASON_PROJECTION_CLUSTER: return "projection-cluster";
            case REASON_PROJECTION_SMALL: return "projection-small";
            case REASON_CAMERA_VIEW: return "camera-view";
            default: return "reason-" + reason;
        }
    }
}
