package com.overdrive.app.rails.widgets;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SystemClock;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.server.RecordingsApiHandler;
import com.overdrive.app.storage.removable.RemovableStorageFs;
import com.overdrive.rails.VehicleSnapshot;
import com.overdrive.rails.widgets.WidgetsContract;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * lv2-sentry: the still of today's latest Sentry event for the OverDrive Launcher's Sentry card, taken from what the
 * Recordings page already has: the hero frame its detection fired on, copied down to at most {@link #MAX_WIDTH} px wide
 * as {@code card_<id>.jpg} in the page's thumbnail cache, or, for an event without a hero, the page's own cached frame
 * of the clip ({@code <id>.jpg}, made by its generator).
 *
 * <p>Work: while a launcher is attached, the rails reader names the event every few seconds ({@link #want}). Its still
 * is made once, on one lowest-priority thread, only while no recording is being written and the SoC is not hot, and is
 * retried a few times at most. Until the copy exists the hero itself is handed out, which costs core nothing.
 *
 * <p>Delivery ({@link #open}, on binder threads after the rails' signature check): a read-only descriptor of the still,
 * only for the event the reader named. The file is core's own: its name comes from the validated id and its folder from
 * core's storage, never from the caller.
 */
public final class SentryStills {
    /** The widest still core makes, in px. */
    public static final int MAX_WIDTH = WidgetsContract.STILL_MAX_WIDTH;
    private static final int QUALITY = 82;
    /** A still bigger than this is not one of ours. */
    static final long MAX_BYTES = 2L << 20;
    /** Card copies kept on disk: today's latest event and the few before it. */
    private static final int KEEP = 3;
    private static final int MAX_TRIES = 4;
    /** The longest wait for the Recordings page's generator to make a frame. */
    private static final long FRAME_WAIT_MS = 20_000L;
    /** VehicleSnapshot.THERMAL_HOT as the rails read the SoC. */
    private static final float HOT_C = 80f;

    /** The daemon's one instance, made on first use (the pure helpers below need none). */
    public static SentryStills get() {
        return Holder.INSTANCE;
    }

    private static final class Holder {
        static final SentryStills INSTANCE = new SentryStills();
    }

    private final DaemonLogger logger = DaemonLogger.getInstance("SentryStill");

    // Guarded by this.
    private String latest;
    private File card, hero, frame;
    private boolean cardChecked, heroChecked, frameChecked;
    private boolean busy;
    private int failures;
    private long retryAt;
    private final ArrayDeque<String> kept = new ArrayDeque<>();
    private boolean swept;

    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(0, 1, 30L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), r -> {
                Thread t = new Thread(() -> {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_LOWEST);
                    r.run();
                }, "SentryStill");
                t.setDaemon(true);
                return t;
            });

    private SentryStills() {}

    /**
     * Rails reader: today's latest event is {@code id} (null: none today), {@code settled} once its sidecar had time to
     * name a hero, and {@code gateOpen} while the reader sees no recording and no heat ({@link #gateOpen}). Starts the
     * still when it is due; returns whether one can be handed out now. Cheap: file checks, and one index lookup per
     * event while it settles.
     */
    public boolean want(String id, boolean settled, boolean gateOpen) {
        String want = WidgetsContract.validEventId(id) ? id : null;
        boolean lookCard, lookHero, lookFrame;
        synchronized (this) {
            if (!equal(want, latest)) {
                latest = want;
                card = hero = frame = null;
                cardChecked = heroChecked = frameChecked = false;
                failures = 0;
                retryAt = 0L;
            }
            if (want == null) return false;
            lookCard = !cardChecked;
            lookHero = hero == null && (!heroChecked || !settled);
            lookFrame = !frameChecked && settled;
        }
        File thumbs = RecordingsApiHandler.thumbnailCacheDir();
        File foundCard = lookCard ? usable(cardFile(thumbs, want)) : null;
        File foundHero = lookHero ? usable(RecordingsApiHandler.heroStillById(want)) : null;
        File foundFrame = lookFrame ? usable(RecordingsApiHandler.frameStillById(want, false, 0L)) : null;
        boolean start;
        boolean ready;
        synchronized (this) {
            if (!want.equals(latest)) return false;
            if (lookCard) { cardChecked = true; if (foundCard != null) card = foundCard; }
            if (lookHero) { heroChecked = true; if (foundHero != null) hero = foundHero; }
            if (lookFrame) { frameChecked = true; if (foundFrame != null) frame = foundFrame; }
            long now = SystemClock.uptimeMillis();
            boolean due = card == null && (hero != null || settled && frame == null);
            start = due && gateOpen && !busy && failures < MAX_TRIES && now >= retryAt;
            if (start) busy = true;
            ready = card != null || hero != null || frame != null;
        }
        if (start) {
            try {
                worker.execute(() -> make(want));
            } catch (RuntimeException rejected) {
                synchronized (this) { busy = false; }
            }
        }
        return ready;
    }

    /**
     * Binder thread, after the rails' caller check: a read-only descriptor of event {@code id}'s still, or null when
     * {@code id} is not the event the reader named or it has none yet.
     */
    public ParcelFileDescriptor open(String id) {
        File f;
        boolean ours;
        synchronized (this) {
            if (!servable(id, latest)) return null;
            f = card != null ? card : hero != null ? hero : frame;
            ours = f != null && f != hero;
        }
        f = usable(f);
        if (f == null || !inPlace(f, ours ? RecordingsApiHandler.thumbnailCacheDir() : null)) return null;
        try {
            return RemovableStorageFs.openPfd(f, "r");
        } catch (IOException | RuntimeException e) {
            logger.warn("still of " + id + " unreadable: " + e.getMessage());
            return null;
        }
    }

    // ── the still (worker thread) ────────────────────────────────────────────────────────────────────────────────

    private void make(String id) {
        File made = null;
        File from = null;
        boolean failed = false;
        try {
            File heroNow;
            synchronized (this) {
                if (!id.equals(latest)) return;
                heroNow = hero;
            }
            // a recording may have started, or the SoC got hot, since the reader looked
            if (!gateNow()) return;
            from = heroNow;
            if (heroNow != null) {
                made = copyDown(heroNow, cardFile(RecordingsApiHandler.thumbnailCacheDir(), id));
            } else {
                made = usable(RecordingsApiHandler.frameStillById(id, true, FRAME_WAIT_MS));
            }
            failed = made == null;
        } catch (Throwable t) {
            failed = true;
            logger.warn("still of " + id + " failed: " + t);
        } finally {
            synchronized (this) {
                busy = false;
                if (id.equals(latest)) {
                    if (made != null && from != null) card = made;
                    else if (made != null) frame = made;
                    else if (failed) retryAt = SystemClock.uptimeMillis() + backoffMs(++failures);
                }
            }
        }
        if (made != null) {
            logger.info("still of " + id + ": " + made.getName() + " (" + (from != null ? "hero" : "clip frame") + ")");
            if (from != null) keep(id);
        }
    }

    /** {@code src} scaled down to {@link #MAX_WIDTH} px wide (copied when it is narrower) as {@code out}. */
    private File copyDown(File src, File out) throws IOException {
        if (out == null) return null;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try (InputStream in = RemovableStorageFs.openInput(src)) {
            BitmapFactory.decodeStream(in, null, o);
        }
        if (o.outWidth <= 0 || o.outHeight <= 0) return null;
        File dir = out.getParentFile();
        if (dir != null && !RemovableStorageFs.exists(dir)) RemovableStorageFs.mkdirs(dir);
        File tmp = new File(out.getPath() + ".tmp");
        if (o.outWidth <= MAX_WIDTH) {
            RemovableStorageFs.copy(src, tmp);
        } else {
            int[] size = scaledSize(o.outWidth, o.outHeight, MAX_WIDTH);
            BitmapFactory.Options d = new BitmapFactory.Options();
            d.inSampleSize = sampleFor(o.outWidth, size[0]);
            Bitmap decoded;
            try (InputStream in = RemovableStorageFs.openInput(src)) {
                decoded = BitmapFactory.decodeStream(in, null, d);
            }
            if (decoded == null) return null;
            Bitmap scaled = decoded.getWidth() == size[0] && decoded.getHeight() == size[1]
                    ? decoded : Bitmap.createScaledBitmap(decoded, size[0], size[1], true);
            try (OutputStream os = RemovableStorageFs.openOutput(tmp)) {
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, QUALITY, os)) {
                    RemovableStorageFs.delete(tmp);
                    return null;
                }
            } finally {
                if (scaled != decoded) scaled.recycle();
                decoded.recycle();
            }
        }
        if (!RemovableStorageFs.renameTo(tmp, out)) {
            RemovableStorageFs.delete(tmp);
            return null;
        }
        return usable(out);
    }

    /** Keeps the newest {@link #KEEP} card copies; the first time, also those an earlier run left. */
    private void keep(String id) {
        File thumbs = RecordingsApiHandler.thumbnailCacheDir();
        java.util.List<String> drop = new java.util.ArrayList<>();
        boolean sweep;
        synchronized (this) {
            kept.remove(id);
            kept.addLast(id);
            while (kept.size() > KEEP) drop.add(kept.removeFirst());
            sweep = !swept;
            swept = true;
        }
        for (String old : drop) {
            File f = cardFile(thumbs, old);
            if (f != null) RemovableStorageFs.delete(f);
        }
        if (!sweep) return;
        File[] leftovers = RemovableStorageFs.listFiles(thumbs, (dir, name) -> cardId(name) != null);
        if (leftovers == null) return;
        for (File f : leftovers) {
            String other = cardId(f.getName());
            boolean mine;
            synchronized (this) { mine = kept.contains(other); }
            if (!mine) RemovableStorageFs.delete(f);
        }
    }

    private static boolean gateNow() {
        int recording;
        try {
            com.overdrive.app.surveillance.GpuSurveillancePipeline p =
                    com.overdrive.app.daemon.CameraDaemon.getGpuPipeline();
            recording = p != null && p.isEncoderWriting() ? VehicleSnapshot.YES : VehicleSnapshot.NO;
        } catch (Throwable unavailable) {
            recording = VehicleSnapshot.UNKNOWN;
        }
        float c = com.overdrive.app.safekeep.util.Thermal.readCelsius();
        int thermal = Float.isNaN(c) ? VehicleSnapshot.UNKNOWN
                : c >= HOT_C ? VehicleSnapshot.THERMAL_HOT : VehicleSnapshot.THERMAL_NORMAL;
        return gateOpen(recording, thermal);
    }

    // ── pure ─────────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Whether a still may be made: no recording is being written (an unknown state counts as one) and the SoC is not
     * hot (an unreadable sensor does not block).
     */
    public static boolean gateOpen(int recording, int thermalLevel) {
        if (recording != VehicleSnapshot.NO) return false;
        return thermalLevel == VehicleSnapshot.UNKNOWN || thermalLevel < VehicleSnapshot.THERMAL_HOT;
    }

    /** Whether a still may be handed out for {@code requested}: only for the event the reader named. */
    static boolean servable(String requested, String latest) {
        return WidgetsContract.validEventId(requested) && requested.equals(latest);
    }

    /** The card copy's file name for event {@code id}, or null for anything that is not an event id. */
    static String cardName(String id) {
        return WidgetsContract.validEventId(id) ? "card_" + id + ".jpg" : null;
    }

    /** The event id a card copy's file name holds, or null for any other name. */
    static String cardId(String name) {
        if (name == null || name.length() != 41 || !name.startsWith("card_") || !name.endsWith(".jpg")) return null;
        String id = name.substring(5, 37);
        return WidgetsContract.validEventId(id) ? id : null;
    }

    /** Event {@code id}'s card copy in {@code thumbs}, or null for anything that is not an event id. */
    public static File cardFile(File thumbs, String id) {
        String name = cardName(id);
        return thumbs == null || name == null ? null : new File(thumbs, name);
    }

    /** {@code w}×{@code h} scaled to at most {@code maxW} wide, aspect kept, never up, never below 1 px. */
    static int[] scaledSize(int w, int h, int maxW) {
        if (w <= maxW) return new int[] {w, h};
        int sh = (int) Math.max(1L, Math.round((double) h * maxW / w));
        return new int[] {maxW, sh};
    }

    /** The largest power-of-two decode step that keeps a {@code srcW} wide image at least {@code targetW} wide. */
    static int sampleFor(int srcW, int targetW) {
        int s = 1;
        while (targetW > 0 && srcW / (s * 2) >= targetW) s *= 2;
        return s;
    }

    /** The wait before attempt {@code failures} + 1. */
    static long backoffMs(int failures) {
        return Math.min(10 * 60_000L, 15_000L << Math.min(6, Math.max(0, failures - 1)));
    }

    /**
     * {@code f} is where core put it, no link to elsewhere: a JPEG under its own real name, directly in {@code dir}
     * (the thumbnail cache), or, for a hero (null {@code dir}), at the real path the Recordings page resolved.
     */
    private static boolean inPlace(File f, File dir) {
        try {
            File real = f.getCanonicalFile();
            if (!real.getName().equals(f.getName()) || !real.getName().endsWith(".jpg")) return false;
            return dir == null ? real.equals(f.getAbsoluteFile()) : dir.getCanonicalFile().equals(real.getParentFile());
        } catch (IOException | SecurityException e) {
            return false;
        }
    }

    private static File usable(File f) {
        if (f == null) return null;
        long n = RemovableStorageFs.isFile(f) ? RemovableStorageFs.length(f) : 0L;
        return n > 0 && n <= MAX_BYTES ? f : null;
    }

    private static boolean equal(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
