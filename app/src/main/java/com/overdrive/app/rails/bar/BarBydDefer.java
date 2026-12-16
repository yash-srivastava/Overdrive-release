package com.overdrive.app.rails.bar;

import androidx.annotation.Nullable;

/**
 * BYD's bar writes (display 0's overscan and the global {@code policy_control}) wait while BYD's camera view holds the
 * bar away ({@link BarNativeScreens}: the car in R, {@code com.byd.avc} in front, or its window on top), and the latest
 * of them goes once, when that hold ends: {@link BarNativeScreens#SETTLE_MS} after BYD's view closed and R ended.
 *
 * <p>Why: those writes reconfigure display 0. BYD's camera activity ({@code com.byd.avc/.AutoVideoActivity}) doesn't
 * handle a smallest-screen-size change, so Android relaunches it, and BYD's camera app then treats a view that was up
 * as opened by hand: it stays up at any speed and in P until the steering-wheel camera key (reverse-camera-exit report,
 * M1). R counts too. OverDrive hears R after BYD has started its view (0.3 s after on the Seal, 2026-12-04 16:29:26.9),
 * so a write in R lands while the view is being created, and the one car log with writes while {@code com.byd.avc} was
 * in front (2026-12-05 21:14:59.9, in R) had the view stay up past P.
 *
 * <p>How long a write waits depends on what the latest waiting one is:
 * <ul>
 *   <li>a restore (our bar gone: the launcher died or hangs, the bar turned off, no launcher after start, the launcher
 *   package changed) waits at most {@link #RESTORE_CAP_MS} from when it was asked, so BYD's bar always comes back;</li>
 *   <li>any other write (the step-aside, auto-hide, park, margins, heal) waits for the view to close, however long:
 *   BYD's turn-signal side view can stay up for minutes at a light, and a write under it would make it stick. Only
 *   {@link #BOUND_MS}, a sanity bound for a hold that never ends, lets one go with the view up, and the caller logs it.</li>
 * </ul>
 * Neither is ever forced in R: both clocks count from R's end.
 *
 * <p>OverDrive's own windows still step aside at once ({@link BarHost}); only BYD's display writes wait. Pure (every
 * time is passed in), so it runs in a plain JVM test. Bar state thread.
 */
final class BarBydDefer {
    /** Write kinds. */
    static final int NONE = 0;
    static final int APPLY = 1;
    static final int RESTORE = 2;

    /** What {@link #defer} answers: write now; wait (its reason said already in this hold); wait, and say so. */
    static final int GO = 0;
    static final int WAIT = 1;
    static final int WAIT_NEW = 2;

    /** What let a taken write go. */
    static final int BY_HOLD_END = 0;
    static final int BY_RESTORE_CAP = 1;
    static final int BY_BOUND = 2;

    /** The longest a restore waits out of R: BYD's bar must come back when ours is gone. */
    static final long RESTORE_CAP_MS = 60_000L;
    /** The longest any write waits out of R: a sanity bound for a hold that never ends. */
    static final long BOUND_MS = 10L * 60_000L;

    private boolean held;
    private int pending = NONE;
    @Nullable private String pendingWhy;
    private int deferred;
    private long firstDeferredAt;
    /** The bound's clock: the first write's wait in this run of waiting writes, moved on while the car is in R. */
    private long waitFrom;
    /** The cap's clock: when the waiting write last became a restore, moved on while the car is in R. */
    private long restoreFrom;
    /** A limit let the waiting write go ({@link #forcedBy} says which): writes go until it is taken. */
    private boolean forced;
    private int forcedBy = BY_HOLD_END;
    /** The last reason said in this hold. */
    @Nullable private String lastSaid;

    // What the last take() took, for the caller's line.
    @Nullable private String takenWhy;
    private int takenCount;
    private long takenFirstAt;
    private int takenBy = BY_HOLD_END;

    /** BYD's camera view (or R) holds the bar away: BYD's writes wait. */
    boolean held() {
        return held;
    }

    /** A write waits. */
    boolean waiting() {
        return pending != NONE;
    }

    /**
     * The hold as it is now; call at every look. True when the waiting write is due now: the hold ended, or out of R a
     * restore waited {@link #RESTORE_CAP_MS} or any write {@link #BOUND_MS}. The caller then {@link #take}s it once its
     * own work is done, so a write that work makes goes instead of it.
     */
    boolean update(boolean hold, boolean freshReverse, long now) {
        if (hold) {
            if (!held) {
                held = true;
                forced = false;
                lastSaid = null;
            }
            if (pending == NONE || forced) return false;
            if (freshReverse) {
                waitFrom = now;
                restoreFrom = now;
                return false;
            }
            if (pending == RESTORE && now - restoreFrom >= RESTORE_CAP_MS) {
                forced = true;
                forcedBy = BY_RESTORE_CAP;
                return true;
            }
            if (now - waitFrom >= BOUND_MS) {
                forced = true;
                forcedBy = BY_BOUND;
                return true;
            }
            return false;
        }
        if (!held) return false;
        held = false;
        lastSaid = null;
        return pending != NONE;
    }

    /**
     * A write of {@code kind} (APPLY or RESTORE) for {@code why}. {@link #GO} when it may go now (it then stands for
     * any write that waited); else {@link #WAIT} or {@link #WAIT_NEW}, and it is now the waiting one: the latest wins.
     */
    int defer(int kind, String why, long now) {
        if (!held || forced) {
            clearPending();
            return GO;
        }
        if (pending == NONE) {
            firstDeferredAt = now;
            waitFrom = now;
            deferred = 0;
        }
        if (kind == RESTORE && pending != RESTORE) restoreFrom = now;
        pending = kind;
        pendingWhy = why;
        deferred++;
        if (why.equals(lastSaid)) return WAIT;
        lastSaid = why;
        return WAIT_NEW;
    }

    /**
     * The due write, taken: APPLY, RESTORE, or NONE when a write went meanwhile, or when a new hold began before this
     * ran (the write then waits for that one to end).
     */
    int take() {
        if (held && !forced) return NONE;
        int kind = pending;
        takenWhy = pendingWhy;
        takenCount = deferred;
        takenFirstAt = firstDeferredAt;
        takenBy = forced && held ? forcedBy : BY_HOLD_END;
        forced = false;
        forcedBy = BY_HOLD_END;
        clearPending();
        return kind;
    }

    /** The reason of the write {@link #take} took. */
    @Nullable
    String takenWhy() {
        return takenWhy;
    }

    /** How many writes waited for the one {@link #take} took (itself included). */
    int takenCount() {
        return takenCount;
    }

    /** When the first of them waited. */
    long takenFirstAt() {
        return takenFirstAt;
    }

    /** What let it go: {@link #BY_HOLD_END}, or with the hold still on {@link #BY_RESTORE_CAP} or {@link #BY_BOUND}. */
    int takenBy() {
        return takenBy;
    }

    private void clearPending() {
        pending = NONE;
        pendingWhy = null;
        deferred = 0;
    }
}
