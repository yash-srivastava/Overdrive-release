package com.overdrive.app.rails.panes;

import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.IBinder;
import android.os.SystemClock;

import androidx.annotation.Nullable;

/**
 * panehealth: what a pane that shows again draws, seen without touching its picture. An ordinary display of
 * SurfaceFlinger's own shows the pane display's layer stack into a small reader for a moment ({@link PaneHeal#WATCH_MS}),
 * as the secure mirror's frame check does ({@link PaneSecureMirror#check}). The pane display renders on into the output
 * the launcher shows, so a healthy pane coming back costs nothing on screen: no new output layer, no pause of a moving
 * picture (a look with a probe takes the display's frames for ~0.1 s and names a new layer). Any frame that is not the
 * pane's backdrop alone answers {@link PaneHeal#WATCH_PICTURE} at once; the backdrop alone all through the moment
 * {@link PaneHeal#WATCH_BARE}, which sends the pane to its look and the steps that bring its app back. Everything it
 * makes goes when it answers. Host thread.
 */
final class PaneWatch implements ImageReader.OnImageAvailableListener {
    interface Listener {
        /** The watch's answer ({@link PaneHeal}{@code .WATCH_PICTURE}, {@code _BARE}, {@code _NO_FRAME}), once. */
        void onWatched(PaneWatch watch, int verdict);
    }

    /** The reader is closed this long after its display goes: SurfaceFlinger may still compose a frame into it. */
    private static final long RETIRE_MS = 250L;

    /** Why no watch can be made in this process (the platform's display calls missing or refused), once known. */
    @Nullable private static volatile String unavailable;

    final long startedAt = SystemClock.uptimeMillis();
    private final Handler handler;
    private final Listener listener;
    private final int backdropArgb;
    private final ImageReader reader;
    @Nullable private IBinder token;
    /** Frames seen so far. */
    int frames;
    /** panehealth: the last frame's {@link PaneLayers#blankRows}. */
    int rows;
    private boolean done;
    private final Runnable end = this::end;

    private PaneWatch(Handler handler, Listener listener, int backdropArgb, ImageReader reader) {
        this.handler = handler;
        this.listener = listener;
        this.backdropArgb = backdropArgb;
        this.reader = reader;
    }

    /**
     * Watches layer stack {@code layerStack} (a pane display, {@code displayW}x{@code displayH}) whose backdrop is
     * {@code backdropArgb}. Null where no watch can be made ({@link #unavailable}): the caller judges otherwise.
     */
    @Nullable
    static PaneWatch start(String name, int layerStack, int displayW, int displayH, int backdropArgb, Handler handler,
            Listener listener) {
        if (unavailable != null) return null;
        String missing = PaneSecureMirror.Displays.resolve();
        if (missing != null) {
            unavailable = missing;
            return null;
        }
        int[] size = PaneSecureMirror.checkSize(displayW, displayH);
        PaneWatch w;
        try {
            w = new PaneWatch(handler, listener, backdropArgb,
                    ImageReader.newInstance(size[0], size[1], PixelFormat.RGBA_8888, 2));
        } catch (Throwable t) {
            return null;
        }
        try {
            IBinder t = PaneSecureMirror.Displays.create(name + " watch", false);
            if (t == null) {
                unavailable = "Android made no display";
                w.close();
                return null;
            }
            w.token = t;
            w.reader.setOnImageAvailableListener(w, handler);
            PaneSecureMirror.Displays.bind(t, w.reader.getSurface(), layerStack,
                    PaneSecureMirror.projection(displayW, displayH, size[0], size[1]));
        } catch (Throwable t) {
            Throwable c = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            if (c instanceof SecurityException) unavailable = "Android refused the display";
            w.close();
            return null;
        }
        handler.postDelayed(w.end, PaneHeal.WATCH_MS);
        return w;
    }

    /** Why no watch can be made here, or null while one can. */
    @Nullable
    static String unavailable() {
        return unavailable;
    }

    @Override
    public void onImageAvailable(ImageReader r) {
        Image img;
        try {
            img = r.acquireLatestImage();
        } catch (Throwable closed) {
            return;
        }
        if (img == null) return;
        boolean picture;
        boolean part = false;
        try {
            frames++;
            Image.Plane p = img.getPlanes()[0];
            boolean bare = PaneLayers.backdropOnly(p.getBuffer(), img.getWidth(), img.getHeight(), p.getRowStride(),
                    p.getPixelStride(), backdropArgb);
            rows = bare ? 0xFF : PaneLayers.blankRows(p.getBuffer(), img.getWidth(), img.getHeight(),
                    p.getRowStride(), p.getPixelStride(), backdropArgb);
            part = PaneLayers.partly(rows);
            picture = !bare && !part; // panehealth: a frame drawn in part waits for a whole one
        } catch (Throwable unreadable) {
            rows = 0;
            picture = true; // never send a pane to its look on a frame that couldn't be read
        } finally {
            img.close();
        }
        if (!done && PaneHeal.watchVerdict(frames, picture, part, ageMs()) == PaneHeal.WATCH_PICTURE) {
            finish(PaneHeal.WATCH_PICTURE);
        }
    }

    private void end() {
        if (done) return;
        finish(PaneHeal.watchVerdict(frames, false, PaneLayers.partly(rows), Math.max(ageMs(), PaneHeal.WATCH_MS)));
    }

    long ageMs() {
        return SystemClock.uptimeMillis() - startedAt;
    }

    private void finish(int verdict) {
        if (done) return;
        close();
        listener.onWatched(this, verdict);
    }

    /** Ends it without an answer (the pane hid, its app changed, the pane goes). */
    void stop() {
        close();
    }

    private void close() {
        done = true;
        handler.removeCallbacks(end);
        IBinder t = token;
        token = null;
        if (t != null) PaneSecureMirror.Displays.destroy(t);
        handler.postDelayed(() -> {
            try {
                reader.setOnImageAvailableListener(null, null);
                reader.close();
            } catch (Throwable ignored) {
                // Closed.
            }
        }, RETIRE_MS);
    }
}
