package com.overdrive.app.rails.panes;

import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.view.Surface;
import android.view.SurfaceControl;

import androidx.annotation.Nullable;

import com.overdrive.app.logging.DaemonLogger;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Locale;

/**
 * panesecuremirror: a pane whose app shows a secure window (FLAG_SECURE, as most streaming players do) draws through a
 * secure display of its own instead of the pane display's own output, so the video shows instead of black.
 *
 * <p>A pane display can't be secure ({@link PaneWindows}): SurfaceFlinger draws a secure layer black into it. But on
 * Android 10 and 11 the shell that runs core may create a secure SurfaceControl display
 * ({@code SurfaceControl.createDisplay(name, true)}), and such a display may show any layer stack, including the pane
 * display's own. Proven on a DiLink 3 (2026-12-15): a FLAG_SECURE app on a non-secure display showed through a secure
 * mirror of its layer stack (17.5% of the pixels lit), and stayed black through a non-secure one (0%). Android 12 lets
 * only the system make secure displays, so there the pane keeps the full-screen offer.
 *
 * <p>While mirrored, the mirror draws into a buffer layer made a child of the pane's output layer, which the launcher
 * already shows, so it covers that layer exactly and follows its moves, crops and scale. The pane display itself
 * renders into a tiny stand-in surface meanwhile: it stays on (an app on a display with no surface stops) while its
 * own composition costs next to nothing, so the mirror replaces the pane's drawing pass rather than adding one.
 *
 * <p>Protected (hardware DRM, Widevine L1) video buffers are another matter. Android 10's SurfaceFlinger switches its
 * GPU composition to a protected context only for the primary display ({@code SurfaceFlinger::doComposeSurfaces}:
 * {@code displayDevice->isPrimary() && supportProtectedContent}), and only the head unit's own display can scan such a
 * buffer out directly, so in a pane that video likely stays black even through the mirror. Its layers' usage isn't in
 * the window or layer dumps, so it isn't detected here; the launcher's pane menu still has Full screen for it.
 *
 * <p>{@code setprop debug.od.panes.securemirror auto|always|off}: auto (the default) mirrors panes whose app shows a
 * secure window; always mirrors every app pane, to test it, and checks one frame each time it starts (also on in auto
 * with {@code debug.od.panes.securemirror.check 1}); off keeps today's full-screen offer. Host thread only.
 */
final class PaneSecureMirror {
    static final String PROP = "debug.od.panes.securemirror";
    static final String PROP_CHECK = "debug.od.panes.securemirror.check";
    static final String MODE_AUTO = "auto";
    static final String MODE_ALWAYS = "always";
    static final String MODE_OFF = "off";
    /** How long a stand-in or a checked frame waits for its surface switch to land before it is closed. */
    private static final long RETIRE_MS = 250L;
    /** The frame check's width; its height follows the display's shape. */
    static final int CHECK_WIDTH = 256;
    private static final long CHECK_WAIT_MS = 3_000L;
    /** The pane display's stand-in surface while mirrored: tiny, so its own composition costs next to nothing. */
    private static final int STAND_IN = 32;

    // ── Decisions (pure, unit-tested) ───────────────────────────────────────────────────────────────────────────

    /** The switch's value as a mode: unset or unknown is {@link #MODE_AUTO}. */
    static String mode(@Nullable String prop) {
        if (prop == null) return MODE_AUTO;
        String p = prop.trim().toLowerCase(Locale.ROOT);
        switch (p) {
            case "always": case "on": case "1": case "true": return MODE_ALWAYS;
            case "off": case "0": case "false": case "no": return MODE_OFF;
            default: return MODE_AUTO;
        }
    }

    /** Android 10 and 11: from 12 the shell may no longer create a secure display. */
    static boolean supported(int sdk) {
        return sdk >= 29 && sdk <= 30;
    }

    /**
     * Whether a pane in this state draws through the mirror: only a running app pane (never a phone projection
     * receiver, which has its own path), only while the display renders into its own output (not parked, not standing
     * in for the head unit, no probe watching its frames), and only after a failure for this app was not seen. Never where
     * panes are copied (panecopy): the mirror is a display that renders straight into a layer.
     */
    static boolean wanted(String mode, int sdk, boolean secureSeen, boolean running, boolean projection, boolean parked,
                          boolean away, boolean probing, boolean failedBefore, boolean copied) {
        if (MODE_OFF.equals(mode) || !supported(sdk) || failedBefore || copied) return false;
        if (!running || projection || parked || away || probing) return false;
        return MODE_ALWAYS.equals(mode) || secureSeen;
    }

    /**
     * The mirror's projection: the pane display's whole layer stack onto the whole output, as Android projects a
     * virtual display onto its own surface: {layer stack l, t, r, b, output l, t, r, b}.
     */
    static int[] projection(int displayW, int displayH, int outW, int outH) {
        return new int[] {0, 0, Math.max(1, displayW), Math.max(1, displayH), 0, 0, Math.max(1, outW), Math.max(1, outH)};
    }

    /** The frame check's size: {@link #CHECK_WIDTH} wide, the display's shape. */
    static int[] checkSize(int displayW, int displayH) {
        int w = CHECK_WIDTH;
        int h = displayW <= 0 ? w : Math.max(16, Math.round((float) w * Math.max(1, displayH) / displayW));
        return new int[] {w, h};
    }

    /**
     * The share of lit pixels (R+G+B over 60) of an RGBA frame, sampling every 4th pixel each way: a frame drawn black
     * reads 0. {@code bytes} holds rows of {@code rowStride} bytes, {@code pixelStride} bytes a pixel.
     */
    static float litShare(ByteBuffer bytes, int width, int height, int rowStride, int pixelStride) {
        long lit = 0;
        long n = 0;
        for (int y = 0; y < height; y += 4) {
            for (int x = 0; x < width; x += 4) {
                int o = y * rowStride + x * pixelStride;
                if (o + 2 >= bytes.limit()) continue;
                int sum = (bytes.get(o) & 255) + (bytes.get(o + 1) & 255) + (bytes.get(o + 2) & 255);
                n++;
                if (sum > 60) lit++;
            }
        }
        return n == 0 ? 0f : lit * 100f / n;
    }

    // ── The live mirror ─────────────────────────────────────────────────────────────────────────────────────────

    @Nullable private IBinder token;
    @Nullable private SurfaceControl layer;
    @Nullable private Surface layerSurface;
    @Nullable private ImageReader standIn;
    /** The output generation the mirror draws over. */
    int generation = -1;

    /** Android refused this process a secure display once: no pane asks again until core restarts. */
    private static volatile boolean platformRefused;

    static boolean refused() {
        return platformRefused;
    }

    boolean on() {
        return token != null;
    }

    /**
     * Starts drawing the pane display's layer stack through a secure display over {@code out}, and puts the pane
     * display on a tiny stand-in. Null once on; else why not (everything it made is undone).
     */
    @Nullable
    String start(String name, int layerStack, int displayW, int displayH, PaneLayers.Output out, VirtualDisplay vd,
                 Handler handler) {
        if (on()) return null;
        if (!supported(Build.VERSION.SDK_INT)) {
            return "Android " + Build.VERSION.RELEASE + " lets only the system make a secure display";
        }
        String missing = Displays.resolve();
        if (missing != null) return missing;
        try {
            layer = new SurfaceControl.Builder()
                    .setName(name + " mirror #" + out.generation)
                    .setParent(out.control)
                    .setBufferSize(out.width, out.height)
                    .setFormat(PixelFormat.OPAQUE)
                    .build();
            new SurfaceControl.Transaction().setLayer(layer, 1).setVisibility(layer, true).apply();
            layerSurface = new Surface(layer);
            token = Displays.create(name + " secure", true);
            if (token == null) {
                platformRefused = true;
                stop(null, null, handler);
                return "Android refused the secure display";
            }
            Displays.bind(token, layerSurface, layerStack, projection(displayW, displayH, out.width, out.height));
            standIn = ImageReader.newInstance(STAND_IN, STAND_IN, PixelFormat.RGBA_8888, 2);
            standIn.setOnImageAvailableListener(PaneSecureMirror::drain, handler);
            vd.setSurface(standIn.getSurface());
            generation = out.generation;
            return null;
        } catch (Throwable t) {
            Throwable c = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            if (c instanceof SecurityException) platformRefused = true;
            stop(vd, out.target(), handler);
            return c.getClass().getSimpleName() + (c.getMessage() != null ? ": " + c.getMessage() : "");
        }
    }

    /**
     * Ends the mirror. {@code restoreTo}: the surface the pane display renders into again (its output), or null when
     * the caller is about to give it one of its own (a probe, a new output, none when parking).
     */
    void stop(@Nullable VirtualDisplay vd, @Nullable Surface restoreTo, Handler handler) {
        ImageReader was = standIn;
        standIn = null;
        if (vd != null && restoreTo != null && was != null) {
            try {
                vd.setSurface(restoreTo);
            } catch (Throwable ignored) {
                // The caller's next surface switch puts it right.
            }
        }
        IBinder t = token;
        token = null;
        if (t != null) Displays.destroy(t);
        SurfaceControl l = layer;
        layer = null;
        if (l != null) {
            try {
                new SurfaceControl.Transaction().setVisibility(l, false).apply();
            } catch (Throwable ignored) {
                // Gone with its output.
            }
            try {
                l.release();
            } catch (Throwable ignored) {
                // Gone.
            }
        }
        Surface s = layerSurface;
        layerSurface = null;
        if (s != null) {
            try {
                s.release();
            } catch (Throwable ignored) {
                // Gone.
            }
        }
        generation = -1;
        // The pane display leaves the stand-in a frame or so later: close it after that.
        if (was != null) handler.postDelayed(() -> {
            try {
                was.close();
            } catch (Throwable ignored) {
                // Gone.
            }
        }, RETIRE_MS);
    }

    private static void drain(ImageReader r) {
        try {
            Image i = r.acquireLatestImage();
            if (i != null) i.close();
        } catch (Throwable ignored) {
            // Closed meanwhile.
        }
    }

    /**
     * debug: one frame of the pane display's layer stack through a secure and through an ordinary temporary display,
     * read back and logged as their shares of lit pixels: a FLAG_SECURE app reads lit through the secure one and 0%
     * through the other. Everything it makes is closed again. Proves the mirror on a car with its screen dark.
     */
    static void check(String key, int layerStack, int displayW, int displayH, Handler handler, DaemonLogger logger) {
        if (Displays.resolve() != null) return;
        int[] size = checkSize(displayW, displayH);
        float[] lit = {-1f, -1f};
        Object[] parts = new Object[4];
        Runnable done = () -> {
            for (int i = 0; i < 2; i++) {
                if (parts[2 * i] != null) Displays.destroy((IBinder) parts[2 * i]);
                if (parts[2 * i + 1] != null) {
                    try {
                        ((ImageReader) parts[2 * i + 1]).close();
                    } catch (Throwable ignored) {
                        // Gone.
                    }
                }
                parts[2 * i] = null;
                parts[2 * i + 1] = null;
            }
        };
        Runnable report = () -> {
            if (parts[0] == null && parts[2] == null) return;
            logger.info("Pane " + key + ": secure mirror check, one frame of layer stack " + layerStack + " at " + size[0]
                    + "x" + size[1] + ": through the secure display " + share(lit[0]) + " of pixels lit, through an"
                    + " ordinary one " + share(lit[1]) + " (a secure window shows only through the first)");
            done.run();
        };
        try {
            for (int i = 0; i < 2; i++) {
                boolean secure = i == 0;
                int slot = i;
                ImageReader r = ImageReader.newInstance(size[0], size[1], PixelFormat.RGBA_8888, 2);
                IBinder t = Displays.create("OverDrive pane " + key + " check " + (secure ? "secure" : "plain"), secure);
                parts[2 * i] = t;
                parts[2 * i + 1] = r;
                if (t == null) continue;
                r.setOnImageAvailableListener(reader -> {
                    if (lit[slot] >= 0f) {
                        drain(reader);
                        return;
                    }
                    Image img = null;
                    try {
                        img = reader.acquireLatestImage();
                        if (img == null) return;
                        Image.Plane p = img.getPlanes()[0];
                        lit[slot] = litShare(p.getBuffer(), img.getWidth(), img.getHeight(), p.getRowStride(), p.getPixelStride());
                    } catch (Throwable ignored) {
                        lit[slot] = -2f;
                    } finally {
                        if (img != null) img.close();
                    }
                    if (lit[0] != -1f && lit[1] != -1f) report.run();
                }, handler);
                Displays.bind(t, r.getSurface(), layerStack, projection(displayW, displayH, size[0], size[1]));
            }
        } catch (Throwable t) {
            logger.info("Pane " + key + ": secure mirror check could not run: " + t);
            done.run();
            return;
        }
        handler.postDelayed(report, CHECK_WAIT_MS);
    }

    private static String share(float v) {
        if (v == -1f) return "no frame";
        if (v < 0f) return "unreadable";
        return String.format(Locale.ROOT, "%.1f%%", v);
    }

    /** {@code debug.od.panes.securemirror}'s mode now. */
    static String modeNow() {
        return mode(prop(PROP));
    }

    /** Whether a starting mirror also checks one frame ({@link #check}). */
    static boolean checkNow(String mode) {
        return MODE_ALWAYS.equals(mode) || "1".equals(prop(PROP_CHECK).trim());
    }

    static String prop(String key) {
        try {
            Object v = Class.forName("android.os.SystemProperties").getMethod("get", String.class, String.class)
                    .invoke(null, key, "");
            return v instanceof String ? (String) v : "";
        } catch (Throwable unavailable) {
            return "";
        }
    }

    /**
     * SurfaceControl's hidden display calls (Android 10/11), by reflection: the Transaction's own setters where present,
     * else the static ones over the global transaction (what the 2026-12-15 test used). panehealth: also the ordinary
     * display a showing pane is watched through ({@link PaneWatch}).
     */
    static final class Displays {
        private static boolean resolved;
        @Nullable private static String missing;
        private static Method create;
        private static Method destroy;
        @Nullable private static Method txSurface;
        @Nullable private static Method txLayerStack;
        @Nullable private static Method txProjection;
        @Nullable private static Method openTx;
        @Nullable private static Method closeTx;
        @Nullable private static Method surface;
        @Nullable private static Method layerStack;
        @Nullable private static Method projection;

        @Nullable
        static synchronized String resolve() {
            if (resolved) return missing;
            resolved = true;
            try {
                Class<?> sc = SurfaceControl.class;
                create = sc.getMethod("createDisplay", String.class, boolean.class);
                destroy = sc.getMethod("destroyDisplay", IBinder.class);
                Class<?> tx = SurfaceControl.Transaction.class;
                try {
                    txSurface = tx.getMethod("setDisplaySurface", IBinder.class, Surface.class);
                    txLayerStack = tx.getMethod("setDisplayLayerStack", IBinder.class, int.class);
                    txProjection = tx.getMethod("setDisplayProjection", IBinder.class, int.class, Rect.class, Rect.class);
                } catch (NoSuchMethodException none) {
                    txSurface = null;
                    txLayerStack = null;
                    txProjection = null;
                    openTx = sc.getMethod("openTransaction");
                    closeTx = sc.getMethod("closeTransaction");
                    surface = sc.getMethod("setDisplaySurface", IBinder.class, Surface.class);
                    layerStack = sc.getMethod("setDisplayLayerStack", IBinder.class, int.class);
                    projection = sc.getMethod("setDisplayProjection", IBinder.class, int.class, Rect.class, Rect.class);
                }
                missing = null;
            } catch (Throwable t) {
                missing = "Android's display calls are missing (" + t.getClass().getSimpleName() + ")";
            }
            return missing;
        }

        @Nullable
        static IBinder create(String name, boolean secure) throws Exception {
            return (IBinder) create.invoke(null, name, secure);
        }

        static void bind(IBinder token, Surface target, int stack, int[] p) throws Exception {
            Rect from = new Rect(p[0], p[1], p[2], p[3]);
            Rect to = new Rect(p[4], p[5], p[6], p[7]);
            if (txSurface != null && txLayerStack != null && txProjection != null) {
                SurfaceControl.Transaction t = new SurfaceControl.Transaction();
                txSurface.invoke(t, token, target);
                txLayerStack.invoke(t, token, stack);
                txProjection.invoke(t, token, 0, from, to);
                t.apply();
                return;
            }
            openTx.invoke(null);
            try {
                surface.invoke(null, token, target);
                layerStack.invoke(null, token, stack);
                projection.invoke(null, token, 0, from, to);
            } finally {
                closeTx.invoke(null);
            }
        }

        static void destroy(IBinder token) {
            try {
                destroy.invoke(null, token);
            } catch (Throwable ignored) {
                // Gone with the process.
            }
        }
    }
}
