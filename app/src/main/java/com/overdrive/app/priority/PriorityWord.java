package com.overdrive.app.priority;

/**
 * How the camera daemon tells the app process that OverDrive steps back ({@link ReversePriority}): a broadcast only
 * the shell daemon may send ({@link #SENDER_PERMISSION}), to the app's own registered receiver
 * ({@link PriorityClient}), on every change; and the same word in core's /status under {@link #STATUS_KEY}, for a
 * receiver that missed one.
 * {@link #EXTRA_EPOCH} names the daemon run and {@link #EXTRA_SEQ} orders its words, so a status read before a
 * broadcast can't undo it.
 */
public final class PriorityWord {
    public static final String ACTION = "com.overdrive.app.action.PRIORITY";
    /** Held by the shell daemon (and the system), never by an ordinary app. */
    public static final String SENDER_PERMISSION = "android.permission.DUMP";
    /** Core's own package: the word goes nowhere else. */
    public static final String CORE = "com.overdrive.app";
    /** Non-critical work waits now (BYD's camera view or the ACC-on start-up). */
    public static final String EXTRA_HELD = "held";
    /** BYD's camera view (or R) is why, or the short hold after it. */
    public static final String EXTRA_REVERSE = "reverse";
    public static final String EXTRA_EPOCH = "epoch";
    public static final String EXTRA_SEQ = "seq";
    /** /status: {"held":…, "reverse":…, "epoch":…, "seq":…}. */
    public static final String STATUS_KEY = "priority";

    private PriorityWord() {}
}
