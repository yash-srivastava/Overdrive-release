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
        final Surface surface;

        Output(int generation, int width, int height, SurfaceControl control, Surface surface) {
            this.generation = generation;
            this.width = width;
            this.height = height;
            this.control = control;
            this.surface = surface;
        }

        /**
         * Drops core's references. The layer itself lives on while the launcher holds its own copy (it may still show
         * the last frame), so it is never detached from here.
         */
        void release() {
            try {
                surface.release();
            } catch (Throwable ignored) {
                // Already gone.
            }
            try {
                control.release();
            } catch (Throwable ignored) {
                // Already gone.
            }
        }
    }

    /** A hidden, unparented opaque buffer layer for a pane display to render into. */
    static Output output(String name, int generation, int width, int height) {
        SurfaceControl sc = new SurfaceControl.Builder()
                .setName(name + " #" + generation)
                .setBufferSize(width, height)
                .setFormat(PixelFormat.OPAQUE)
                .build();
        // Created on the head unit's layer stack: hide it until the launcher parents and shows it.
        new SurfaceControl.Transaction().setVisibility(sc, false).apply();
        return new Output(generation, width, height, sc, new Surface(sc));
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

    /** Listens to a probe's verdict on the host thread. */
    interface ProbeListener {
        void onSettled(Probe probe, boolean content);
    }

    /**
     * Watches the frames of a pane display for a while and calls back once: after a launch when the app drew
     * something other than the backdrop; after a resize when the frames went quiet (the app relayouted); after a wake
     * when content is back and quiet. Each kind has a deadline, after which it settles anyway. Pixels are sampled on a
     * coarse 8×8 grid; nothing is copied.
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
        private long lastFrameAt;
        private long contentAt;
        int frames;
        private boolean done;

        Probe(int kind, int width, int height, int backdropArgb, Handler handler, ProbeListener listener) {
            this.kind = kind;
            this.width = width;
            this.height = height;
            this.handler = handler;
            this.listener = listener;
            this.backdropArgb = backdropArgb;
            this.deadline = startedAt + (kind == PROBE_LAUNCH ? 6_000L : kind == PROBE_RESIZE ? 700L : 1_500L);
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
            reader.setOnImageAvailableListener(this, handler);
            handler.postDelayed(checker, 16L);
        }

        private final Runnable checker = this::check;

        Surface surface() {
            return reader.getSurface();
        }

        long ageMs() {
            return SystemClock.uptimeMillis() - startedAt;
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
            } finally {
                img.close();
            }
        }

        private void check() {
            if (done) return;
            long now = SystemClock.uptimeMillis();
            boolean settled;
            switch (kind) {
                case PROBE_LAUNCH:
                    // The first app frame (its starting window counts) plus a moment for the next.
                    settled = contentAt > 0L && (frames >= 3 || now - contentAt >= 120L);
                    break;
                case PROBE_RESIZE:
                    // At least one frame at the new size, then 64 ms without a new one: the relayout is drawn.
                    settled = frames >= 1 && now - lastFrameAt >= 64L && now - startedAt >= 48L;
                    break;
                default:
                    settled = contentAt > 0L && now - lastFrameAt >= 48L;
                    break;
            }
            if (settled || now >= deadline) {
                finish(settled || contentAt > 0L);
                return;
            }
            handler.postDelayed(checker, 16L);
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
    }
}
