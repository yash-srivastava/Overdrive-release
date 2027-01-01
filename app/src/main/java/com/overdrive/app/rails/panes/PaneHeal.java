package com.overdrive.app.rails.panes;

/**
 * panehealth: a shown pane whose display draws nothing of its app (the pane's backdrop alone) gets the app's picture
 * back, one bounded step at a time, while the launcher keeps its cover up ({@code STATE_HEALING}). The car's case: an
 * app in a pane, BYD's camera view up for R, and back on the home the pane blank. Android left the app stopped or
 * paused behind the view, its process went under memory pressure, a woken app drew nothing within the cover's 20 s,
 * or it draws again only once it is resumed or started anew.
 *
 * <p>The ladder, each step only while the pane still shows nothing: a moment for the app to draw by itself (short when
 * its window isn't even shown, longer when it shows and just draws nothing yet); then its display off and on (Android
 * stops and starts the app, as a wake does, and no app switch hold can stop that) and its start again (its task to the
 * front and resumed, a new intent for an app that waits for one), the gentle start first for an app whose window shows
 * (a re-wake would set a slow first picture back to its beginning); then, at most once in {@link #RELAUNCH_EVERY_MS},
 * its task cleared and started anew; then nothing more until the pane shows again: it stays covered, and a frame of
 * the app still uncovers it. Any frame of the app ends it at once. A pane that hides pauses it; the next showing looks
 * again.
 *
 * <p>Also the policy for starts Android holds back (app switches stopped): asked again while the pane shows, ever
 * further apart, up to {@link #HELD_TRIES} times; which showings are worth a look ({@link #checkOnShow}); and the
 * answer of the watch that comes before any look ({@link #watchVerdict}): a healthy pane coming back is only watched,
 * at no cost on screen, and looked at only when it showed the backdrop alone all through {@link #WATCH_MS}. Pure:
 * every input is passed in (uptime ms), so it runs in a plain JVM test. Host thread.
 */
final class PaneHeal {
    /** What the pane does now. */
    static final int NONE = 0;
    /** Its display off ({@link #REWAKE_OFF_MS}) and on: Android stops the app and starts it, and it draws anew. */
    static final int REWAKE = 1;
    /** Its start again: the task to the front and resumed; an app that waits for an intent gets one. */
    static final int RESTART = 2;
    /** Its task cleared and its entry started anew. */
    static final int RELAUNCH = 3;
    /** Nothing more: covered until it draws, until the pane shows again. */
    static final int GIVE_UP = 4;
    /** A pane drawn in part only ({@link #partStep}): watched again in {@link #PART_AGAIN_MS}. */
    static final int PART_LOOK = 5;

    /** A moment for an app whose window isn't shown to come back by itself (it resumes as the view closes). */
    static final long WAIT_MS = 1_500L;
    /** ... and for one whose window shows but draws nothing yet (a map building its first picture). */
    static final long WAIT_DRAWN_MS = 8_000L;
    /** How long the display stays off for a re-wake: long enough that Android stops the app, not just pauses it. */
    static final long REWAKE_OFF_MS = 600L;
    /** After a step, how long the app has to draw before the next one. */
    static final long REWAKE_WAIT_MS = 6_000L;
    static final long RESTART_WAIT_MS = 6_000L;
    static final long RELAUNCH_WAIT_MS = 20_000L;
    /** A pane's app is relaunched at most this often: a broken app is not relaunched on every showing. */
    static final long RELAUNCH_EVERY_MS = 10 * 60_000L;

    /** A showing after at least this long hidden is looked at: what the pane draws may have changed meanwhile. */
    static final long CHECK_HIDDEN_MS = 3_000L;
    /** A look this soon after the last one adds nothing (the pane showing and the view closing come together). */
    static final long CHECK_AGAIN_MS = 2_000L;

    /**
     * How long a pane that shows again is watched ({@link PaneWatch}) for a frame of its app before it is looked at:
     * its first frame comes within a few milliseconds of the watch, its app's next ones as soon as it draws.
     */
    static final long WATCH_MS = 400L;
    /** The watch's answers: still watching; a frame of the app (all is well); the backdrop alone; no frame at all. */
    static final int WATCH_MORE = 0;
    static final int WATCH_PICTURE = 1;
    static final int WATCH_BARE = 2;
    static final int WATCH_NO_FRAME = 3;
    /** The watch's answer for the app's picture in part only: rows of the backdrop alone at one edge. */
    static final int WATCH_PARTIAL = 4;
    /** panehealth: a pane drawn in part is watched again this long after, before anything is done. */
    static final long PART_AGAIN_MS = 1_500L;

    /** panenav: a held start is asked again after this first, then ever further apart, up to {@link #HELD_MAX_MS}. */
    static final long HELD_MS = 5_500L;
    static final long HELD_MAX_MS = 15_000L;
    /** ... at most this many times while the pane shows (about 2.7 minutes: a long camera view, HOME, R shuffles). */
    static final int HELD_TRIES = 12;

    private int step = NONE;
    private long since = -1L;
    private long nextAt = -1L;
    private long relaunchedAt = -1L;
    private boolean canRestart = true;
    /** The app's window shows: its start again comes before a re-wake. */
    private boolean gentle;

    /** An episode runs: the pane shows nothing of its app and is being brought back. */
    boolean active() {
        return since >= 0L;
    }

    /** The last step taken ({@link #NONE} before the first). */
    int step() {
        return step;
    }

    /** When the next step is due (uptime ms), or -1. */
    long nextAt() {
        return nextAt;
    }

    /** Since when the episode runs (uptime ms), or -1. */
    long since() {
        return since;
    }

    /**
     * The shown pane's display draws its backdrop alone at {@code now}: an episode starts (one already running goes
     * on). {@code windowShown}: the app's window shows and was drawn (it draws an empty picture, which may just be
     * slow); {@code restartable}: its start and relaunch may be asked (never for a phone projection receiver, whose
     * screen the phone drives). Returns when the first step is due.
     */
    long begin(long now, boolean windowShown, boolean restartable) {
        if (active()) return nextAt;
        since = now;
        step = NONE;
        canRestart = restartable;
        gentle = windowShown && restartable;
        nextAt = now + (windowShown ? WAIT_DRAWN_MS : WAIT_MS);
        return nextAt;
    }

    /** The step due at {@code now} ({@link #NONE} when none is), which is taken; {@link #nextAt} says the one after. */
    int due(long now) {
        if (!active() || nextAt < 0L || now < nextAt) return NONE;
        int next = following(step, canRestart, gentle, relaunchedAt, now);
        step = next;
        switch (next) {
            case REWAKE:
                nextAt = now + REWAKE_OFF_MS + REWAKE_WAIT_MS;
                break;
            case RESTART:
                nextAt = now + RESTART_WAIT_MS;
                break;
            case RELAUNCH:
                relaunchedAt = now;
                nextAt = now + RELAUNCH_WAIT_MS;
                break;
            default:
                nextAt = -1L;
                break;
        }
        return next;
    }

    /**
     * The step after {@code last}: a re-wake and a start ({@code gentle}: the start first), a relaunch (at most once a
     * while), then nothing more; a screen that can't be started again only wakes. Pure.
     */
    static int following(int last, boolean restartable, boolean gentle, long relaunchedAt, long now) {
        if (!restartable) return last == NONE ? REWAKE : GIVE_UP;
        int first = gentle ? RESTART : REWAKE;
        int second = gentle ? REWAKE : RESTART;
        if (last == NONE) return first;
        if (last == first) return second;
        if (last == second) return relaunchedAt >= 0L && now - relaunchedAt < RELAUNCH_EVERY_MS ? GIVE_UP : RELAUNCH;
        return GIVE_UP;
    }

    /** The app drew: the episode ends. Returns how long it ran (ms), or -1 when none ran. */
    long drew(long now) {
        long ran = active() ? now - since : -1L;
        end();
        return ran;
    }

    /** The pane hid, or its app changed or left: the episode ends unfinished (the next showing looks again). */
    void end() {
        since = -1L;
        nextAt = -1L;
        step = NONE;
        gentle = false;
    }

    /** A new app is put in the pane: its own relaunch budget. */
    void forget() {
        end();
        relaunchedAt = -1L;
    }

    /**
     * Whether a pane that shows again after {@code hiddenMs} hidden is looked at: one still covered (its last picture
     * was the backdrop alone, or its output is new since the launcher left), or one hidden a while.
     */
    static boolean checkOnShow(long hiddenMs, boolean flagged) {
        return flagged || hiddenMs >= CHECK_HIDDEN_MS;
    }

    /** Whether a look at {@code now} adds anything after the last one at {@code lastAt} (-1: none). */
    static boolean checkAgain(long lastAt, long now) {
        return lastAt < 0L || now - lastAt >= CHECK_AGAIN_MS;
    }

    /**
     * The watch's answer after {@code frames} frames, {@code picture} whether any was more than the backdrop alone,
     * {@code ageMs} into it: a picture at once; the backdrop alone, or no frame at all, only at its end. Pure.
     */
    static int watchVerdict(int frames, boolean picture, long ageMs) {
        return watchVerdict(frames, picture, false, ageMs);
    }

    /** {@link #watchVerdict}; {@code part}: the last frame showed the app in part only, answered at the end. Pure. */
    static int watchVerdict(int frames, boolean picture, boolean part, long ageMs) {
        if (picture) return WATCH_PICTURE;
        if (ageMs < WATCH_MS) return WATCH_MORE;
        if (part) return WATCH_PARTIAL;
        return frames > 0 ? WATCH_BARE : WATCH_NO_FRAME;
    }

    /**
     * What a pane drawn in part for the {@code seen}-th look in a row this showing gets: watched again, then one
     * re-wake where {@code mayRewake} and none was taken ({@code rewoken}), then nothing more: it shows as drawn. Pure.
     */
    static int partStep(int seen, boolean rewoken, boolean mayRewake) {
        if (seen < 2) return PART_LOOK;
        return !rewoken && mayRewake ? REWAKE : NONE;
    }

    /** How long after its {@code tries}-th hold (1, 2, ...) a held start is asked again. Pure. */
    static long heldDelayMs(int tries) {
        double d = HELD_MS;
        for (int i = 1; i < tries && d < HELD_MAX_MS; i++) d *= 1.5;
        return Math.min(HELD_MAX_MS, Math.round(d));
    }

    /** Whether a start held back {@code tries} times is asked again. */
    static boolean heldAgain(int tries) {
        return tries < HELD_TRIES;
    }

    /** The step's name for the log. */
    static String name(int step) {
        switch (step) {
            case REWAKE: return "re-wake";
            case RESTART: return "start again";
            case RELAUNCH: return "relaunch";
            case GIVE_UP: return "gave up";
            default: return "wait";
        }
    }
}
