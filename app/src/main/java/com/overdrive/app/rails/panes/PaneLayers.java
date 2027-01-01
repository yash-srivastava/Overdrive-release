package com.overdrive.app.rails.panes;

import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.SystemClock;
import android.view.Surface;
import android.view.SurfaceControl;

import androidx.annotation.Nullable;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.function.Consumer;

/**
 * A pane's SurfaceFlinger layers. {@link Output}: the layer a pane display renders into; the launcher parents it
 * under its own SurfaceView, so the display stays on (and its app running) whether shown or not, and always holds
 * the latest frame. {@link Probe}: an ImageReader the display renders into while an app starts, relayouts or wakes,
 * until there is a frame worth showing. {@link #backdrop}: a colour layer at the bottom of the pane display, so the
 * display never shows black while its app has nothing drawn.
 */
final class PaneLayers {
    private PaneLayers() {}

    /** One output layer of a pane, {@code width}×{@code height}, for one size generation. */
    static final class Output {
        final int generation;
        final int width;
        final int height;
        final SurfaceControl control;
        private final Surface surface;
        /** panecopy: draws what the display renders into {@link #surface}; null where the display renders into it. */
        @Nullable private final PaneCopy copy;

        Output(int generation, int width, int height, SurfaceControl control, Surface surface, @Nullable PaneCopy copy) {
            this.generation = generation;
            this.width = width;
            this.height = height;
            this.control = control;
            this.surface = surface;
            this.copy = copy;
        }

        /** What the pane's display renders into. */
        Surface target() {
            return copy == null ? surface : copy.input();
        }

        boolean copied() {
            return copy != null;
        }

        /** panecopy: frames copied so far. */
        long copiedFrames() {
            return copy == null ? 0L : copy.frames();
        }

        /**
         * panecopy: takes the layer away from what renders into it: a screen that waits for a free buffer of it goes on
         * drawing everything else. The layer keeps its last frame; nothing new comes into it. Any thread.
         */
        void letGo() {
            use(layer -> {
                try {
                    SurfaceControl.class.getMethod("disconnect").invoke(layer);
                } catch (Throwable cant) {
                    PaneHost.logger.warn("Panes: a layer the screen waits for could not be taken away: " + cant);
                }
            });
        }

        private int users;
        private boolean over;

        /** panecopy: {@code r} with the layer, which stays that long; nothing once it is released. Any thread. */
        void use(Consumer<SurfaceControl> r) {
            synchronized (this) {
                if (over) return;
                users++;
            }
            try {
                r.accept(control);
            } finally {
                boolean last;
                synchronized (this) {
                    last = --users == 0 && over;
                }
                if (last) control.release();
            }
        }

        /**
         * {@code r} once the layer shows the first frame of a display that was just given {@link #target}: a little after,
         * SurfaceFlinger composes it on its next frame; panecopy: a copied one once it is drawn.
         */
        void whenDrawn(Handler handler, Runnable r) {
            if (copy == null) handler.postDelayed(r, 32L);
            else copy.whenDrawn(handler, r);
        }

        /**
         * Drops core's references. The layer itself lives on while the launcher holds its own copy (it may still show
         * the last frame), so it is never detached from here.
         */
        void release() {
            try {
                if (copy == null) surface.release();
                else copy.release(); // and the surface with it, once the display left it
            } catch (Throwable ignored) {
                // Already gone.
            }
            synchronized (this) {
                if (over) return;
                over = true;
                if (users > 0) return; // the last one lets go of it
            }
            control.release();
        }
    }

    /**
     * Whether a layer may never show another frame once it was off the screen: Android 12's buffer queues lose track of
     * their buffers there. The launcher takes a pane's layer off as Android takes its own surface, an app covering the
     * home for a second.
     */
    static boolean stuckOnceCovered(int sdk) {
        return sdk == 31 || sdk == 32;
    }

    /** A hidden, unparented opaque buffer layer for what a pane display renders. Host thread. */
    static Output output(String name, int generation, int width, int height) {
        SurfaceControl sc = new SurfaceControl.Builder()
                .setName(name + " #" + generation)
                .setBufferSize(width, height)
                .setFormat(PixelFormat.OPAQUE)
                .build();
        // Created on the head unit's layer stack: hide it until the launcher parents and shows it.
        new SurfaceControl.Transaction().setVisibility(sc, false).apply();
        Surface s = new Surface(sc);
        return new Output(generation, width, height, sc, s, PaneDrawing.copies() ? new PaneCopy(width, height, s, s::release) : null);
    }

    /**
     * A colour layer under everything on layer stack {@code layerStack} (a pane display), or null where Android's
     * hidden layer calls are missing; the pane then shows black until its app draws.
     */
    @Nullable
    static SurfaceControl backdrop(String name, int layerStack, int argb) {
        try {
            SurfaceControl.Builder b = new SurfaceControl.Builder().setName(name + " backdrop");
            Method color = SurfaceControl.Builder.class.getMethod("setColorLayer");
            color.invoke(b);
            SurfaceControl sc = b.build();
            SurfaceControl.Transaction t = new SurfaceControl.Transaction();
            SurfaceControl.Transaction.class.getMethod("setLayerStack", SurfaceControl.class, int.class)
                    .invoke(t, sc, layerStack);
            SurfaceControl.Transaction.class.getMethod("setWindowCrop", SurfaceControl.class, int.class, int.class)
                    .invoke(t, sc, 8192, 8192);
            setColor(t, sc, argb);
            t.setLayer(sc, Integer.MIN_VALUE / 2).setVisibility(sc, true).apply();
            return sc;
        } catch (Throwable unavailable) {
            return null;
        }
    }

    static void recolour(@Nullable SurfaceControl backdrop, int argb) {
        if (backdrop == null) return;
        try {
            SurfaceControl.Transaction t = new SurfaceControl.Transaction();
            setColor(t, backdrop, argb);
            t.apply();
        } catch (Throwable ignored) {
            // Keeps its colour.
        }
    }

    private static void setColor(SurfaceControl.Transaction t, SurfaceControl sc, int argb) throws Exception {
        SurfaceControl.Transaction.class.getMethod("setColor", SurfaceControl.class, float[].class).invoke(t, sc,
                new float[] {((argb >> 16) & 255) / 255f, ((argb >> 8) & 255) / 255f, (argb & 255) / 255f});
    }

    static void releaseBackdrop(@Nullable SurfaceControl backdrop) {
        if (backdrop == null) return;
        try {
            new SurfaceControl.Transaction().setVisibility(backdrop, false).apply();
        } catch (Throwable ignored) {
            // Gone.
        }
        try {
            backdrop.release();
        } catch (Throwable ignored) {
            // Gone.
        }
    }

    /** What a probe waits for. */
    static final int PROBE_LAUNCH = 1;
    static final int PROBE_RESIZE = 2;
    static final int PROBE_WAKE = 3;
    /**
     * panehealth: an app moved here from another display (taken back, demoted, a refused screen brought back). Android
     * relaunches it for this display, so like a launch it shows once it drew: settled on the first frame, as a resize
     * is, the cover dropped on the backdrop alone while a map rebuilt its picture.
     */
    static final int PROBE_MOVE = 4;
    /**
     * panehealth: a look at what a shown pane's display draws now (back from under BYD's camera view, say). The display
     * composes once as the probe takes over, so its first frame is the picture the pane shows: an app's, settled at
     * once, or the backdrop alone, which the pane then brings back ({@link PaneHeal}).
     */
    static final int PROBE_CHECK = 5;

    /** Listens to a probe's verdict on the host thread. */
    interface ProbeListener {
        void onSettled(Probe probe, boolean content);

        /** panewake: past its deadline with the backdrop alone to show: it waits for the app ({@link #AWAIT_MS}). */
        void onAwaiting(Probe probe);
    }

    /** A probe's look: look again in a frame, settle now, or wait for the app's first drawing (frames bring it). */
    static final int LOOK_AGAIN = 0;
    static final int SETTLE = 1;
    static final int AWAIT_DRAWING = 2;

    /**
     * panewake: how long after it starts a launch or wake probe waits at most, past its deadline, for a frame that
     * shows anything of its app: a pane is not revealed on a frame of nothing but its display's backdrop.
     */
    static final long AWAIT_MS = 20_000L;

    /**
     * One look of a probe of {@code kind} at {@code now} (uptime ms): {@link #SETTLE}, {@link #LOOK_AGAIN} or
     * {@link #AWAIT_DRAWING}. {@code frames} came so far, the last at {@code lastFrameAt}, the first with content at
     * {@code contentAt} (0: none); {@code bare}: the last one (or none yet) is the display's backdrop alone. Pure.
     */
    static int verdict(int kind, long now, long startedAt, long deadline, int frames, long lastFrameAt, long contentAt,
                       boolean bare) {
        return verdict(kind, now, startedAt, deadline, frames, lastFrameAt, contentAt, bare, startedAt + AWAIT_MS);
    }

    /**
     * {@link #verdict} with the end of the wait for drawing at {@code awaitEnd} (uptime ms; {@link Long#MAX_VALUE}:
     * until the app draws): panehealth's pane bringing its app back waits as long as that takes. Pure.
     */
    static int verdict(int kind, long now, long startedAt, long deadline, int frames, long lastFrameAt, long contentAt,
                       boolean bare, long awaitEnd) {
        boolean settled;
        switch (kind) {
            case PROBE_LAUNCH:
            case PROBE_MOVE:
                // The first app frame (its starting window counts) plus a moment for the next.
                settled = contentAt > 0L && (frames >= 3 || now - contentAt >= 120L);
                break;
            case PROBE_RESIZE:
                // At least one frame at the new size, then 64 ms without a new one: the relayout is drawn.
                settled = frames >= 1 && now - lastFrameAt >= 64L && now - startedAt >= 48L;
                break;
            case PROBE_CHECK:
                // panehealth: the frame composed as the probe took over is the picture already; one more, or a moment
                // without one (a still app), and the pane's own layer takes it back. A live map pauses for ~100 ms.
                settled = contentAt > 0L && (frames >= 2 || now - contentAt >= 80L);
                break;
            default:
                settled = contentAt > 0L && now - lastFrameAt >= 48L;
                break;
        }
        if (settled) return SETTLE;
        if (now < deadline) return LOOK_AGAIN;
        // panewake: past the deadline it settles as things stand, unless they stand at the display's backdrop alone
        // (its app drew nothing yet, or nothing since the display woke): then the launcher's cover stays until the app
        // draws. Revealed, that frame was the black pane (2026-12-16: a woken OverDrive Map drew nothing for seconds
        // on the car, "settled wake in 1546 ms after 1 frame(s) (no content yet)").
        return kind != PROBE_RESIZE && bare && now < awaitEnd ? AWAIT_DRAWING : SETTLE;
    }

    /**
     * panewake: whether a frame's 64 samples ({@code b}: RGBA rows of {@code rowStride} bytes, {@code pixelStride} a
     * pixel) are all the backdrop {@code backdropArgb} itself: the display composed nothing of its app. A dark app
     * (OverDrive Map at night, a black video) doesn't match it: its colours differ from the pane's. Pure.
     */
    static boolean backdropOnly(ByteBuffer b, int width, int height, int rowStride, int pixelStride, int backdropArgb) {
        int br = (backdropArgb >> 16) & 255, bg = (backdropArgb >> 8) & 255, bb = backdropArgb & 255;
        int read = 0;
        for (int gy = 0; gy < 8; gy++) {
            int y = (int) ((gy + 0.5f) * height / 8f);
            for (int gx = 0; gx < 8; gx++) {
                int x = (int) ((gx + 0.5f) * width / 8f);
                int o = y * rowStride + x * pixelStride;
                if (o + 2 >= b.limit()) continue;
                read++;
                boolean backdrop = Math.abs((b.get(o) & 255) - br) <= BACKDROP_SLACK
                        && Math.abs((b.get(o + 1) & 255) - bg) <= BACKDROP_SLACK
                        && Math.abs((b.get(o + 2) & 255) - bb) <= BACKDROP_SLACK;
                if (!backdrop) return false;
            }
        }
        return read > 0;
    }

    /** panewake: how far (per channel) a sample may be from the backdrop and still be it (composition rounding). */
    private static final int BACKDROP_SLACK = 2;

    /**
     * panehealth: which of a frame's 8 sample rows ({@link #backdropOnly}'s grid, bit 0 the top one) show one colour
     * only: bits 0-7 the backdrop alone, bits 8-15 black alone. A row with nothing read is neither. Pure.
     */
    static int blankRows(ByteBuffer b, int width, int height, int rowStride, int pixelStride, int backdropArgb) {
        int br = (backdropArgb >> 16) & 255, bg = (backdropArgb >> 8) & 255, bb = backdropArgb & 255;
        int rows = 0;
        for (int gy = 0; gy < 8; gy++) {
            int y = (int) ((gy + 0.5f) * height / 8f);
            int read = 0;
            boolean backdrop = true;
            boolean black = true;
            for (int gx = 0; gx < 8; gx++) {
                int x = (int) ((gx + 0.5f) * width / 8f);
                int o = y * rowStride + x * pixelStride;
                if (o + 2 >= b.limit()) continue;
                read++;
                int r = b.get(o) & 255, g = b.get(o + 1) & 255, bl = b.get(o + 2) & 255;
                backdrop &= Math.abs(r - br) <= BACKDROP_SLACK && Math.abs(g - bg) <= BACKDROP_SLACK
                        && Math.abs(bl - bb) <= BACKDROP_SLACK;
                black &= r + g + bl < 12;
            }
            if (read == 0) continue;
            if (backdrop) rows |= 1 << gy;
            else if (black) rows |= 1 << (8 + gy);
        }
        return rows;
    }

    /** panehealth: rows of the backdrop alone from one edge that make a frame drawn in part: a quarter of it. */
    static final int PART_ROWS = 2;

    /**
     * panehealth: whether rows {@code mask} (bits 0-7 of {@link #blankRows}) leave the app's picture in part: at least
     * {@link #PART_ROWS} from one edge only (both edges: a letterbox, a centred dialog), two rows of picture. Pure.
     */
    static boolean partly(int mask) {
        mask &= 0xFF;
        int top = 0;
        while (top < 8 && (mask & (1 << top)) != 0) top++;
        int bottom = 0;
        while (bottom < 8 && (mask & (0x80 >> bottom)) != 0) bottom++;
        if (top > 0 && bottom > 0) return false;
        return Math.max(top, bottom) >= PART_ROWS && Integer.bitCount(~mask & 0xFF) >= 2;
    }

    /** panehealth: {@link #blankRows} top to bottom, for the log: b the backdrop alone, k black, . the picture. */
    static String rowsName(int rows) {
        StringBuilder s = new StringBuilder(8);
        for (int i = 0; i < 8; i++) s.append((rows & (1 << i)) != 0 ? 'b' : (rows & (1 << (8 + i))) != 0 ? 'k' : '.');
        return s.toString();
    }

    /**
     * Watches the frames of a pane display for a while and calls back once: after a launch when the app drew
     * something other than the backdrop; after a resize when the frames went quiet (the app relayouted); after a wake
     * when content is back and quiet. Each kind has a deadline, after which it settles anyway, unless the display still
     * shows nothing but its backdrop: then it waits for the app's first frame ({@link #verdict}), the frames bringing
     * each look, no polling, up to {@link #AWAIT_MS} (panehealth: or as long as the pane says, {@link #awaitUntil}).
     * Pixels are sampled on a coarse 8×8 grid; nothing is copied.
     */
    static final class Probe implements ImageReader.OnImageAvailableListener {
        final int kind;
        final int width;
        final int height;
        private final ImageReader reader;
        private final Handler handler;
        private final ProbeListener listener;
        private final int backdropArgb;
        private final long startedAt = SystemClock.uptimeMillis();
        private final long deadline;
        /** panehealth: until when (uptime ms) it waits for drawing past its deadline; MAX_VALUE: until it draws. */
        private long awaitEnd;
        private long lastFrameAt;
        private long contentAt;
        int frames;
        private boolean done;
        /** panewake: the last frame (or none yet) is the display's backdrop alone. */
        boolean bare = true;
        /** panehealth: the last frame's {@link #blankRows} (0 before one, or unreadable). */
        int rows;
        /** panewake: past its deadline, waiting for a frame of its app: that frame brings the next look. */
        private boolean awaiting;
        /** panewake: it waited so (for the log). */
        boolean waited;

        Probe(int kind, int width, int height, int backdropArgb, Handler handler, ProbeListener listener) {
            this.kind = kind;
            this.width = width;
            this.height = height;
            this.handler = handler;
            this.listener = listener;
            this.backdropArgb = backdropArgb;
            this.deadline = startedAt + deadlineMs(kind);
            this.awaitEnd = startedAt + AWAIT_MS;
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
            reader.setOnImageAvailableListener(this, handler);
            handler.postDelayed(checker, 16L);
        }

        private final Runnable checker = this::check;

        /** How long a probe of {@code kind} looks before it settles as things stand (see {@link #verdict}). */
        static long deadlineMs(int kind) {
            switch (kind) {
                case PROBE_LAUNCH: return 6_000L;
                case PROBE_MOVE: return 4_000L;
                case PROBE_RESIZE:
                case PROBE_CHECK: return 700L;
                default: return 1_500L;
            }
        }

        Surface surface() {
            return reader.getSurface();
        }

        long ageMs() {
            return SystemClock.uptimeMillis() - startedAt;
        }

        /** panehealth: past its deadline with the backdrop alone, it waits for drawing now. */
        boolean awaiting() {
            return awaiting && !done;
        }

        /** panehealth: it waits for drawing for as long as that takes ({@link #awaitUntil}). */
        boolean awaitsLong() {
            return !done && awaitEnd == Long.MAX_VALUE;
        }

        /**
         * panehealth: waits for drawing until {@code end} (uptime ms; {@link Long#MAX_VALUE}: until the app draws, the
         * frames bringing each look, nothing timed).
         */
        void awaitUntil(long end) {
            if (done) return;
            awaitEnd = end;
            if (!awaiting) return;
            handler.removeCallbacks(checker);
            if (end != Long.MAX_VALUE) handler.postDelayed(checker, Math.max(16L, end - SystemClock.uptimeMillis()));
        }

        @Override
        public void onImageAvailable(ImageReader r) {
            Image img;
            try {
                img = r.acquireLatestImage();
            } catch (Throwable t) {
                return;
            }
            if (img == null) return;
            try {
                frames++;
                lastFrameAt = SystemClock.uptimeMillis();
                if (contentAt == 0L && hasContent(img)) contentAt = lastFrameAt;
                bare = isBare(img); // panewake (panehealth: a resize's too, though its verdict never waits on it)
                rows = bare ? 0xFF : rowsOf(img);
            } finally {
                img.close();
            }
            if (awaiting && !done && !bare) {
                // panewake: the app drew at last: the next look settles
                awaiting = false;
                handler.removeCallbacks(checker);
                handler.postDelayed(checker, 16L);
            }
        }

        private void check() {
            if (done) return;
            long now = SystemClock.uptimeMillis();
            switch (verdict(kind, now, startedAt, deadline, frames, lastFrameAt, contentAt, bare, awaitEnd)) {
                case SETTLE:
                    finish(contentAt > 0L || (kind == PROBE_RESIZE && frames >= 1));
                    return;
                case AWAIT_DRAWING:
                    // panewake: no polling meanwhile: the app's next frame looks again, or this at the end of the wait
                    if (!awaiting) {
                        awaiting = true;
                        waited = true;
                        listener.onAwaiting(this);
                        if (done) return; // the listener ended it (panehealth: a step that replaces it)
                    }
                    handler.removeCallbacks(checker);
                    if (awaitEnd != Long.MAX_VALUE) handler.postDelayed(checker, Math.max(16L, awaitEnd - now));
                    return;
                default:
                    handler.postDelayed(checker, 16L);
            }
        }

        private void finish(boolean content) {
            if (done) return;
            done = true;
            listener.onSettled(this, content);
        }

        /** No more verdicts; frames still drain until {@link #release}. */
        void stop() {
            done = true;
            handler.removeCallbacks(checker);
        }

        void release() {
            done = true;
            handler.removeCallbacks(checker);
            try {
                reader.setOnImageAvailableListener(null, null);
            } catch (Throwable ignored) {
                // Closed.
            }
            try {
                reader.close();
            } catch (Throwable ignored) {
                // Closed.
            }
        }

        /** Whether at least two of 64 samples differ clearly from the backdrop (and from pure black). */
        private boolean hasContent(Image img) {
            try {
                Image.Plane plane = img.getPlanes()[0];
                ByteBuffer b = plane.getBuffer();
                int rs = plane.getRowStride();
                int ps = plane.getPixelStride();
                int w = img.getWidth();
                int h = img.getHeight();
                int br = (backdropArgb >> 16) & 255, bg = (backdropArgb >> 8) & 255, bb = backdropArgb & 255;
                int hits = 0;
                for (int gy = 0; gy < 8; gy++) {
                    int y = (int) ((gy + 0.5f) * h / 8f);
                    for (int gx = 0; gx < 8; gx++) {
                        int x = (int) ((gx + 0.5f) * w / 8f);
                        int o = y * rs + x * ps;
                        if (o + 2 >= b.limit()) continue;
                        int r = b.get(o) & 255, g = b.get(o + 1) & 255, bl = b.get(o + 2) & 255;
                        boolean backdrop = Math.abs(r - br) < 20 && Math.abs(g - bg) < 20 && Math.abs(bl - bb) < 20;
                        boolean black = r + g + bl < 12;
                        if (!backdrop && !black && ++hits >= 2) return true;
                    }
                }
            } catch (Throwable unreadable) {
                // Treat as content: never hold a pane hidden on an unreadable buffer.
                return true;
            }
            return false;
        }

        /** panewake: whether the frame is the display's backdrop alone ({@link #backdropOnly}). */
        private boolean isBare(Image img) {
            try {
                Image.Plane plane = img.getPlanes()[0];
                return backdropOnly(plane.getBuffer(), img.getWidth(), img.getHeight(), plane.getRowStride(),
                        plane.getPixelStride(), backdropArgb);
            } catch (Throwable unreadable) {
                // Not bare: never hold a pane covered on an unreadable buffer.
                return false;
            }
        }

        /** panehealth: the frame's {@link #blankRows}; 0 (all picture) when unreadable. */
        private int rowsOf(Image img) {
            try {
                Image.Plane plane = img.getPlanes()[0];
                return blankRows(plane.getBuffer(), img.getWidth(), img.getHeight(), plane.getRowStride(),
                        plane.getPixelStride(), backdropArgb);
            } catch (Throwable unreadable) {
                return 0;
            }
        }
    }
}
