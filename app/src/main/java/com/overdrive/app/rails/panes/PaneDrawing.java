package com.overdrive.app.rails.panes;

import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import android.view.SurfaceControl;
import android.view.WindowContentFrameStats;

import androidx.annotation.Nullable;

import com.overdrive.app.daemon.DaemonThreads;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.util.ScratchRoot;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.LongConsumer;

/**
 * panecopy: how what a pane's display renders gets into the pane's layer: straight, the display rendering into the layer's
 * own queue (the cheapest way), or copied there by this process ({@link PaneCopy}).
 *
 * <p>SurfaceFlinger's one drawing thread fills the queue of a display and empties the queue of a layer. Where both are the
 * same, it must never wait for a free buffer: only it could free one. Android sees to that and puts the queue of a display
 * in "async" mode, in which a full queue drops a frame. The firmware of some head units (DiLink 4 in China, Android 10)
 * turns that mode off again for the queues inside SurfaceFlinger, and says so: "XDJA reset setAsyncMode: async = 0". There
 * the first app that kept drawing in a pane stopped the whole screen for good, 0.13 s in (#2781). It leaves the queues of
 * other processes alone, so there a pane's display renders into one of ours. From Android 12 on a layer's queue is in the
 * process that made the layer anyway.
 *
 * <p>That firmware is known by the message in its graphics library. Should another one stop the screen the same way,
 * {@link PaneFreeze} notices some seconds later: the layers are taken away from the waiting screen, which goes on, and
 * panes are copied on that firmware from then on.
 *
 * <p>The same holds for the displays of the cluster's layouts and its mirror, which ask here too.
 *
 * <p>{@code setprop debug.od.panes.draw copy|straight} decides over both, for the outputs made from then on.
 */
public final class PaneDrawing {
    static final String PROP = "debug.od.panes.draw";
    static final String MODE_AUTO = "auto";
    static final String MODE_COPY = "copy";
    static final String MODE_STRAIGHT = "straight";

    static final byte[] MARK = "XDJA reset setAsyncMode".getBytes(StandardCharsets.US_ASCII);
    static final int PIECE = 64 * 1024;
    /** Android 12: no layer's queue is in SurfaceFlinger any more. */
    private static final int QUEUES_OUTSIDE = 31;

    private static final DaemonLogger logger = PaneHost.logger;
    private static final String[] LIBRARIES = {"/system/lib64/libgui.so", "/system/lib/libgui.so"};
    private static final long LOOK_MS = 1_000L;

    // ── Decisions (pure, unit-tested) ───────────────────────────────────────────────────────────────────────────

    static String mode(@Nullable String prop) {
        String p = prop == null ? "" : prop.trim().toLowerCase(Locale.ROOT);
        return p.equals(MODE_COPY) || p.equals(MODE_STRAIGHT) ? p : MODE_AUTO;
    }

    static boolean copies(String mode, int sdk, boolean waits, boolean froze) {
        return mode.equals(MODE_AUTO) ? sdk < QUEUES_OUTSIDE && (waits || froze) : mode.equals(MODE_COPY);
    }

    /** Whether {@code mark} is anywhere in {@code in}, read a piece at a time. */
    static boolean holds(InputStream in, byte[] mark) throws IOException {
        byte[] b = new byte[mark.length - 1 + PIECE];
        int kept = 0;
        for (int n; (n = in.read(b, kept, PIECE)) > 0; ) {
            int end = kept + n;
            for (int i = 0; i + mark.length <= end; i++) {
                int k = 0;
                while (k < mark.length && b[i + k] == mark[k]) k++;
                if (k == mark.length) return true;
            }
            kept = Math.min(end, mark.length - 1);
            System.arraycopy(b, end - kept, b, 0, kept);
        }
        return false;
    }

    /** What is kept of this firmware, and back: {@link PaneFreeze#NOTHING} for another firmware's or none. */
    static String line(int verdict, String firmware) {
        return PaneFreeze.name(verdict) + " " + firmware;
    }

    static int learned(@Nullable String line, String firmware) {
        for (int v : new int[] {PaneFreeze.FINE, PaneFreeze.FROZE}) if (line(v, firmware).equals(line)) return v;
        return PaneFreeze.NOTHING;
    }

    // ── This head unit ──────────────────────────────────────────────────────────────────────────────────────────

    private static boolean known;
    private static boolean waits;
    private static volatile int learned;
    @Nullable private static PaneFreeze freeze;

    /** Whether a display must not render into a layer itself now ({@link PaneCopy} does it then). Any thread. */
    public static synchronized boolean copies() {
        learn();
        return copies(mode(PaneSecureMirror.prop(PROP)), Build.VERSION.SDK_INT, waits, learned == PaneFreeze.FROZE);
    }

    static synchronized String why() {
        learn();
        String mode = mode(PaneSecureMirror.prop(PROP));
        if (!mode.equals(MODE_AUTO)) return PROP + " " + mode;
        if (Build.VERSION.SDK_INT >= QUEUES_OUTSIDE) return "Android 12 or later";
        return waits ? "this firmware lets the screen wait for itself" : learned == PaneFreeze.FROZE
                ? "the screen stopped on this firmware while a pane drew straight" : PaneFreeze.name(learned);
    }

    private static void learn() {
        if (known) return;
        known = true;
        long from = SystemClock.uptimeMillis();
        if (Build.VERSION.SDK_INT < QUEUES_OUTSIDE) {
            for (String path : LIBRARIES) {
                try (InputStream in = new FileInputStream(path)) {
                    if (holds(in, MARK)) waits = true;
                } catch (IOException missing) {
                    // Not a library of this head unit.
                }
            }
            learned = learned(read(), firmware());
            freeze = new PaneFreeze(!waits && learned == PaneFreeze.NOTHING, PaneDrawing::ask);
        }
        logger.info("Panes draw " + (copies() ? "copied" : "straight") + " into their layers (" + why() + "; read in "
                + (SystemClock.uptimeMillis() - from) + " ms)");
    }

    private static String firmware() {
        return Build.FINGERPRINT + "|" + Build.VERSION.INCREMENTAL;
    }

    private static File file() {
        return new File(ScratchRoot.path("pane_drawing"));
    }

    @Nullable
    private static String read() {
        try {
            return new String(Files.readAllBytes(file().toPath()), StandardCharsets.UTF_8).trim();
        } catch (IOException none) {
            return null;
        }
    }

    /** Safely on the storage before it returns: the driver may be about to hold the reset button. */
    private static void write(String line) {
        File f = file();
        File part = new File(f.getPath() + ".part");
        try {
            try (FileOutputStream out = new FileOutputStream(part)) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            if (!part.renameTo(f)) throw new IOException("rename refused");
        } catch (IOException e) {
            logger.warn("Panes: how this firmware draws them could not be kept: " + e);
        }
    }

    // ── The watch: on a thread of its own, which never waits for Android ────────────────────────────────────────

    private static volatile List<PaneLayers.Output> straight = Collections.emptyList();
    /** Gives the panes new outputs; asks from any thread. */
    @Nullable private static volatile Runnable renew;
    @Nullable private static Handler watch;
    private static boolean watching;

    /**
     * Host thread, as soon as that changes and about once a second: the outputs that apps in panes draw straight into.
     * {@code again} (any thread) gives the panes new outputs, should the screen have stopped on these.
     */
    static void drawsStraight(List<PaneLayers.Output> outs, Runnable again) {
        straight = outs;
        renew = again;
        if (outs.isEmpty()) return;
        synchronized (PaneDrawing.class) {
            if (watching || freeze == null || !freeze.open()) return;
            watching = true;
            if (watch == null) watch = handler("PaneFreeze");
        }
        watch.post(LOOK);
    }

    private static final Runnable LOOK = new Runnable() {
        @Override
        public void run() {
            boolean drawing = !straight.isEmpty();
            int verdict = freeze.look(SystemClock.uptimeMillis(), drawing);
            if (verdict != PaneFreeze.NOTHING) told(verdict);
            if (drawing && freeze.open()) {
                watch.postDelayed(this, LOOK_MS);
                return;
            }
            synchronized (PaneDrawing.class) {
                watching = false;
                if (freeze.open()) return; // until a pane draws straight again
                watch.getLooper().quitSafely();
                if (asker == null) return;
                asker.post(() -> {
                    if (dot != null) dot.release();
                });
                asker.getLooper().quitSafely();
            }
        }
    };

    private static Handler handler(String name) {
        android.os.HandlerThread t = DaemonThreads.handlerThread(name, DaemonThreads.Work.CONTROL);
        t.start();
        return new Handler(t.getLooper());
    }

    private static void told(int verdict) {
        learned = verdict;
        write(line(verdict, firmware()));
        if (verdict == PaneFreeze.FROZE) {
            logger.warn("Panes: the screen stopped answering while an app drew straight into a pane; on this firmware panes"
                    + " are copied from now on");
            for (PaneLayers.Output o : straight) o.letGo();
            Runnable r = renew;
            if (r != null) r.run();
        } else {
            logger.info("Panes: the screen is fine with apps drawing straight into panes on this firmware");
        }
    }

    // ── The question ────────────────────────────────────────────────────────────────────────────────────────────

    @Nullable private static volatile Handler asker;
    /** Hidden, one pixel. */
    @Nullable private static SurfaceControl dot;
    private static int turn;

    /** On another thread: a change to a hidden dot, which returns once SurfaceFlinger's drawing thread took it. */
    private static void ask(LongConsumer answered) {
        if (asker == null) asker = handler("PaneFreezeAsk");
        asker.post(() -> {
            long frames = -1L;
            for (PaneLayers.Output o : straight) frames = Math.max(frames, frames(o));
            try {
                if (dot == null) dot = new SurfaceControl.Builder().setName("OverDrive pane check").setBufferSize(1, 1).build();
                Method apply = SurfaceControl.Transaction.class.getMethod("apply", boolean.class);
                SurfaceControl.Transaction t = new SurfaceControl.Transaction();
                t.setVisibility(dot, false).setLayer(dot, ++turn % 2);
                apply.invoke(t, true);
                t.close();
            } catch (Throwable cant) {
                // No such question on this Android: nothing can be told, so nothing is held against the screen.
            }
            answered.accept(frames);
        });
    }

    /** How many frames Android remembers of the output's layer, or -1 where it doesn't tell. */
    private static long frames(PaneLayers.Output out) {
        long[] n = {-1L};
        out.use(layer -> {
            try {
                WindowContentFrameStats s = WindowContentFrameStats.class.getDeclaredConstructor().newInstance();
                Object ok = SurfaceControl.class.getMethod("getContentFrameStats", WindowContentFrameStats.class)
                        .invoke(layer, s);
                if (Boolean.TRUE.equals(ok)) n[0] = s.getFrameCount();
            } catch (Throwable cant) {
                // Not told.
            }
        });
        return n[0];
    }

    private PaneDrawing() {}
}
