package com.overdrive.app.rails.bar;

import androidx.annotation.Nullable;

import com.overdrive.app.util.ScratchRoot;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongSupplier;

/**
 * Whether this head unit's screen can be turned from the launcher's Rotate screen key, as core last found. A setter
 * that failed, or a car core has no route on, marks it unsupported: the bar draws the key off
 * ({@code BarState.screenRotate}) and a tap says so once, instead of every tap failing on a car whose screen doesn't
 * turn. The mark lives in core's scratch ({@code bar/rotate.json}) and is forgotten after a day or with a core of
 * another version, so a failure that was the car's moment, not its screen, doesn't switch the key off for good; a turn
 * that works clears it. A turn that the car took but the screen didn't follow (no read-back in time) leaves it alone:
 * BYD may hold the screen still for reasons of its own.
 */
public final class RotateSupport {
    /** A day. */
    public static final long FORGET_MS = 24L * 60L * 60L * 1000L;

    /** What an outcome does to the mark. */
    static final int KEEP = 0;
    static final int MARK = 1;
    static final int CLEAR = 2;

    private static volatile RotateSupport instance;

    /** Core's one mark, in its scratch. */
    public static RotateSupport get() {
        RotateSupport r = instance;
        if (r != null) return r;
        synchronized (RotateSupport.class) {
            if (instance == null) {
                instance = new RotateSupport(ScratchRoot.file("bar/rotate.json"),
                        com.overdrive.app.BuildConfig.VERSION_CODE, System::currentTimeMillis);
            }
            return instance;
        }
    }

    private final File file;
    private final int version;
    private final LongSupplier clock;
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
    private boolean loaded;
    private long markedAtMs;
    private int markedVersion;
    @Nullable private String why;

    RotateSupport(File file, int version, LongSupplier clock) {
        this.file = file;
        this.version = version;
        this.clock = clock;
    }

    /** The key's command can't turn this head unit's screen, as core last found and still believes. */
    public boolean unsupported() {
        boolean forgot;
        synchronized (this) {
            load();
            if (markedAtMs == 0L) return false;
            if (counts(markedAtMs, markedVersion, clock.getAsLong(), version)) return true;
            forgot = forget();
        }
        if (forgot) changed();
        return false;
    }

    /** How long until a mark set now or earlier is forgotten (0 without one), for a republish then. */
    public synchronized long msUntilForgotten() {
        load();
        if (markedAtMs == 0L) return 0L;
        return Math.max(0L, markedAtMs + FORGET_MS - clock.getAsLong());
    }

    /** Why it is marked (English, for logs), or null. */
    @Nullable
    public synchronized String why() {
        load();
        return markedAtMs == 0L ? null : why;
    }

    /**
     * A rotate command's outcome as the router named it, in lower case ("success", "failed", "not_supported", …):
     * a failed setter or no route marks the screen unsupported, a turn the car took clears that, anything else (a
     * safety gate, a refusal for another reason) leaves it as it was.
     */
    public void record(@Nullable String outcome, @Nullable String detail) {
        switch (effect(outcome)) {
            case MARK:
                mark(outcome + (detail != null && !detail.isEmpty() ? ": " + detail : ""));
                break;
            case CLEAR:
                clear();
                break;
            default:
                break;
        }
    }

    public void mark(String reason) {
        synchronized (this) {
            load();
            markedAtMs = clock.getAsLong();
            markedVersion = version;
            why = reason;
            try {
                write();
            } catch (Throwable notKept) {
                // Kept in memory for this core's life.
            }
        }
        changed();
    }

    public void clear() {
        boolean was;
        synchronized (this) {
            load();
            was = forget();
        }
        if (was) changed();
    }

    /** Hears every change of {@link #unsupported} (the bar host republishes its state). Any thread. */
    public void addListener(Runnable l) {
        listeners.addIfAbsent(l);
    }

    public void removeListener(Runnable l) {
        listeners.remove(l);
    }

    /**
     * A mark set at {@code atMs} by core version {@code atVersion} still counts at {@code nowMs} for core version
     * {@code versionNow}: the same core, less than a day ago (a clock that went back forgets it).
     */
    static boolean counts(long atMs, int atVersion, long nowMs, int versionNow) {
        return atMs > 0L && atVersion == versionNow && nowMs >= atMs && nowMs - atMs < FORGET_MS;
    }

    static int effect(@Nullable String outcome) {
        if (outcome == null) return KEEP;
        switch (outcome) {
            case "failed":
            case "not_supported":
                return MARK;
            case "success":
                return CLEAR;
            default:
                return KEEP;
        }
    }

    private void changed() {
        for (Runnable l : listeners) {
            try {
                l.run();
            } catch (RuntimeException ignored) {
                // A listener's own problem.
            }
        }
    }

    // Under the lock: true when a mark was there to forget.
    private boolean forget() {
        boolean was = markedAtMs != 0L;
        markedAtMs = 0L;
        markedVersion = 0;
        why = null;
        if (file.exists() && !file.delete()) {
            try {
                write();
            } catch (Throwable ignored) {
                // Its expiry still applies.
            }
        }
        return was;
    }

    private void load() {
        if (loaded) return;
        loaded = true;
        if (!file.isFile()) return;
        try {
            JSONObject j = new JSONObject(new String(java.nio.file.Files.readAllBytes(file.toPath()),
                    StandardCharsets.UTF_8));
            markedAtMs = j.optLong("atMs", 0L);
            markedVersion = j.optInt("version", 0);
            why = j.optString("why", null);
        } catch (Throwable unreadable) {
            markedAtMs = 0L;
        }
    }

    private void write() throws Exception {
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IllegalStateException("cannot create " + dir);
        }
        JSONObject j = new JSONObject();
        j.put("atMs", markedAtMs);
        j.put("version", markedVersion);
        if (why != null) j.put("why", why);
        File tmp = new File(file.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(j.toString().getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!tmp.renameTo(file)) throw new IllegalStateException("cannot replace " + file);
    }
}
