package com.overdrive.app.rails.bar;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Build;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.bar.BarContract;

/**
 * Core's bar windows on display 0, both TYPE_NAVIGATION_BAR_PANEL (the shell UID may add it: INTERNAL_SYSTEM_WINDOW),
 * which sits above apps, the status bar, the IME and BYD's navigation bar. Each holds one SurfaceView, on top and
 * translucent, whose surface the launcher renders into; the window itself draws nothing (software, transparent).
 *
 * <ul>
 *   <li>{@link BarContract#SURFACE_BAR}: the band at the bottom. Not focusable, so apps keep key focus.</li>
 *   <li>{@link BarContract#SURFACE_SHEET}: full screen while expanded, above the bar (added after it). Focusable, so
 *       Back reaches the launcher while it is open; gone (surface freed) while closed.</li>
 *   <li>{@link BarContract#SURFACE_TOP}: the top band, exactly over BYD's status bar ({@link BarTop}). Not focusable.
 *       Android 12+ marks every input window an untrusted uid owns as obscuring the apps beside and under it, and
 *       drops the touches an untouchable one passes through: so its SurfaceView's layer is made a trusted overlay each
 *       time it is created ({@link #setTrusted}).</li>
 * </ul>
 *
 * Touches and keys go straight to the {@link Sink} on this window thread, as the window's input queue batched them
 * (one MotionEvent per input frame). A window can be made untouchable (FLAG_NOT_TOUCHABLE), passing every touch to the
 * window under it: the bar's edge strip while BYD's own screen is up. Window thread only.
 *
 * <p>lv2-reverse: the bar's window can also paint a plain cover under the launcher's surface ({@link #setCover}), over
 * BYD's own bar parked below it while BYD's camera view holds ours away; it may swallow the touches then, so none
 * reaches BYD's bar under it.
 *
 * <p>fewer-layers: the band's and the top band's SurfaceView layer turns opaque while the launcher says every pixel it
 * draws is ({@link #setLayer}, {@link BarLayer}), so SurfaceFlinger leaves out BYD's bars under them.
 */
final class BarWindows implements BarClose.Windows {
    interface Sink {
        void surface(int id, int generation, @NonNull Surface surface, int width, int height);

        void surfaceGone(int id, int generation);

        void touch(int id, @NonNull MotionEvent event);

        void key(int id, @NonNull KeyEvent event);

        void systemUi(int visibility);

        /** Window thread: the top band's window heard a system UI visibility (Android 10; see {@link TopSensor}). */
        void topSystemUi(int visibility);

        /** Window thread: window id's surface was made a trusted overlay (ok), or that failed. */
        void trusted(int id, boolean ok);

        /**
         * lv2-reverseshown, window thread: a gesture that started on window id was held off (it swallows touches now,
         * {@link #setCover}): none of it goes to the launcher.
         */
        void held(int id);

        /**
         * fewer-layers, window thread: window id's layer is at a new epoch, unasked (a resize landed, after the launcher
         * heard the new size): the launcher may ask for an opaque layer again.
         */
        void layer(int id, int generation, int epoch, int mode);
    }

    /** lv2-reverse: the cover's paint, black like the panel's edge below the overscan and most camera pictures. */
    static final int COVER_COLOR = 0xFF000000;

    /** WindowManager.LayoutParams.TYPE_NAVIGATION_BAR_PANEL (hidden in the SDK). */
    static final int TYPE_NAVIGATION_BAR_PANEL = WindowManager.LayoutParams.FIRST_SYSTEM_WINDOW + 24;
    private static final int PRIVATE_FLAG_SHOW_FOR_ALL_USERS = 0x00000010;
    private static final int PRIVATE_FLAG_NO_MOVE_ANIMATION = 0x00000040;

    private final Context context;
    private final WindowManager wm;
    private final Sink sink;
    /** LayoutParams.hasSystemUiListeners is hidden; without it, the listener is registered again after each update. */
    private static boolean listenerFieldMissing;
    private final Slot[] slots = {new Slot(BarContract.SURFACE_BAR), new Slot(BarContract.SURFACE_SHEET),
            new Slot(BarContract.SURFACE_TOP)};
    /** SurfaceControl.Transaction.setTrustedOverlay(SurfaceControl, boolean), hidden; looked up once. */
    private static java.lang.reflect.Method setTrustedOverlay;
    private static boolean trustLooked;
    /**
     * fewer-layers: this head unit's hidden SurfaceControl.Transaction calls for the bands' layers ({@link BarLayerCalls}:
     * BYD's Android 10 framework has other ones than AOSP's), looked up once; null where layers can't change.
     */
    @Nullable private static BarLayerCalls layerCalls;
    private static boolean layerLooked;
    /** fewer-layers, debug builds: the band layers' decisions, in the daemon's log. */
    private static final DaemonLogger log = DaemonLogger.getInstance(BarHost.TAG);

    BarWindows(Context context, Sink sink) {
        this.context = context;
        this.wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        this.sink = sink;
    }

    /**
     * Shows window id over frame, in display px. The window manager places these windows relative to the display less
     * its overscan, so parentLeft and parentTop are the display's left and top overscan. Adds the window, or moves and
     * resizes it. Throws when the window manager refuses it.
     */
    void show(int id, Rect frame, int parentLeft, int parentTop) {
        show(id, frame, parentLeft, parentTop, true);
    }

    /**
     * {@link #show(int, Rect, int, int)}, taking touches or not: an untouchable window passes every touch through to
     * the window under it (the bar's edge strip while BYD's own screen is up, see {@link BarNativeScreens}).
     */
    void show(int id, Rect frame, int parentLeft, int parentTop, boolean touchable) {
        Slot s = slots[id];
        s.touchable = touchable;
        s.parentLeft = parentLeft;
        s.parentTop = parentTop;
        WindowManager.LayoutParams lp = s.params(frame, parentLeft, parentTop);
        if (!s.added) {
            if (s.root == null) s.build();
            wm.addView(s.root, lp);
            s.added = true;
        } else {
            if (s.root.getVisibility() != View.VISIBLE) s.root.setVisibility(View.VISIBLE);
            // fewer-layers: frames the launcher draws for the surface's size may land in buffers of the new one, with
            // see-through rows: translucent until it has heard the new size; a size taken back ends that at once
            if (s.layer != null) relayer(s, s.layer.showing(frame.width(), frame.height()));
            wm.updateViewLayout(s.root, lp);
            if (listenerFieldMissing) s.listenAgain();
        }
        s.frame.set(frame);
    }

    /**
     * The system UI visibility window id asks for while focused: the sheet takes the focus, so over a fullscreen app it
     * asks for fullscreen too and the app sees no change in the status bar.
     */
    void setSystemUi(int id, int visibility) {
        Slot s = slots[id];
        if (s.root == null) s.build();
        if (s.root.getSystemUiVisibility() != visibility) s.root.setSystemUiVisibility(visibility);
    }

    /**
     * Window id takes touches again, or passes them through to the window under it, staying where it is and keeping
     * its surface (a slide the launcher is drawing goes on undisturbed). Nothing to do for a window not added.
     */
    @Override
    public void setTouchable(int id, boolean touchable) {
        Slot s = slots[id];
        if (s.touchable == touchable) return;
        s.touchable = touchable;
        if (!s.added || s.root == null) return;
        wm.updateViewLayout(s.root, s.params(s.frame, s.parentLeft, s.parentTop));
        if (listenerFieldMissing) s.listenAgain();
    }

    /**
     * Makes window id's SurfaceView layer a trusted overlay (Android 12+: {@code SurfaceControl.Transaction
     * #setTrustedOverlay}, which SurfaceFlinger takes from a caller with ACCESS_SURFACE_FLINGER, as the shell is), and
     * tells the sink. A new layer comes with every new surface, so this runs on each surfaceCreated. Android 11 and
     * earlier have no such marking to do: true at once.
     */
    void setTrusted(int id) {
        Slot s = slots[id];
        if (Build.VERSION.SDK_INT < 31) {
            sink.trusted(id, true);
            return;
        }
        boolean ok = false;
        try {
            if (s.view != null) {
                if (!trustLooked) {
                    trustLooked = true;
                    BarSystem.bypassHiddenApi();
                    setTrustedOverlay = android.view.SurfaceControl.Transaction.class.getMethod("setTrustedOverlay",
                            android.view.SurfaceControl.class, boolean.class);
                }
                android.view.SurfaceControl sc = s.view.getSurfaceControl();
                if (setTrustedOverlay != null && sc != null && sc.isValid()) {
                    android.view.SurfaceControl.Transaction t = new android.view.SurfaceControl.Transaction();
                    setTrustedOverlay.invoke(t, sc, true);
                    t.apply();
                    ok = true;
                }
            }
        } catch (Throwable t) {
            ok = false;
        }
        sink.trusted(id, ok);
    }

    /**
     * fewer-layers: the launcher's ask for window id's layer ({@link BarLayer#ask}) for surface generation; the bar's
     * and the top band's only. Returns the answer, {epoch, mode}: the layer's now (opaque together with frame; still
     * translucent while a resize is under way), or {LAYER_EPOCH_NONE, LAYER_TRANSLUCENT} where layers can't change here;
     * null for a generation that is no longer the current one (its surface is going, and the launcher hears so).
     */
    @Nullable
    int[] setLayer(int id, int generation, int epoch, int mode, long frame, int seq) {
        if (id != BarContract.SURFACE_BAR && id != BarContract.SURFACE_TOP) return noLayers();
        Slot s = slots[id];
        BarLayer l = s.layer;
        if (l == null || s.view == null || s.generation != generation) {
            if (com.overdrive.app.BuildConfig.DEBUG) {
                log.info("Bar layer: " + title(id) + " ask #" + seq + " for gen " + generation + " dropped: "
                        + (l == null || s.view == null ? "no surface now" : "the surface is gen " + s.generation));
            }
            return null;
        }
        if (!layersSupported()) return noLayers();
        int was = l.mode();
        int apply = l.ask(epoch, mode, frame);
        if (apply != BarLayer.KEEP && !applyLayer(s, apply == BarContract.LAYER_OPAQUE, frame)) {
            l.failed(was); // (after a failed clear a new surface follows)
            return noLayers();
        }
        if (com.overdrive.app.BuildConfig.DEBUG) {
            log.info("Bar layer: " + title(id) + " gen " + generation + " ask #" + seq + " "
                    + (mode == BarContract.LAYER_OPAQUE ? "opaque from frame " + frame : "translucent") + " at e" + epoch
                    + ": " + BarLayer.describe(l.why()) + (apply == BarContract.LAYER_OPAQUE ? " (deferred to that frame)"
                    : "") + "; layer " + modeName(l.mode()) + " e" + l.epoch() + (l.blocked() ? ", resizing from "
                    + l.size() : ""));
        }
        return new int[] {l.epoch(), l.mode()};
    }

    private static int[] noLayers() {
        return new int[] {BarContract.LAYER_EPOCH_NONE, BarContract.LAYER_TRANSLUCENT};
    }

    private static String modeName(int mode) {
        return mode == BarContract.LAYER_OPAQUE ? "opaque" : "translucent";
    }

    /**
     * fewer-layers: Android 10, where the band's SurfaceView owns a buffer-queue layer these calls drive, and this head
     * unit's framework has them ({@link BarLayerCalls}).
     */
    private static boolean layersSupported() {
        if (!layerLooked) {
            layerLooked = true;
            String said;
            if (Build.VERSION.SDK_INT != 29) {
                said = "band layers stay translucent on SDK " + Build.VERSION.SDK_INT;
            } else {
                try {
                    BarSystem.bypassHiddenApi();
                    layerCalls = BarLayerCalls.find(SurfaceControl.Transaction.class, SurfaceControl.class,
                            Surface.class);
                    said = "band layers turn opaque with " + layerCalls.describe();
                } catch (Throwable t) {
                    layerCalls = null;
                    said = "band layers can't change here (" + BarSystem.describe(t) + ")";
                }
            }
            if (com.overdrive.app.BuildConfig.DEBUG) log.info("Bar layer: " + said);
        }
        return layerCalls != null;
    }

    /**
     * fewer-layers: window id's SurfaceView layer opaque or not, opaque deferred to frame (a frame already queued):
     * SurfaceFlinger latches that frame and the flag together, never an older frame with it. False when it failed: no
     * more layer changes then, and a layer that may still be opaque gets a new surface (born translucent) on the next
     * turn of the window thread (this may run inside the SurfaceView's own callback). A surface going away just fails.
     */
    private boolean applyLayer(Slot s, boolean opaque, long frame) {
        BarLayerCalls calls = layerCalls;
        if (calls == null) return false; // (callers ask layersSupported first)
        SurfaceControl sc = s.view != null ? s.view.getSurfaceControl() : null;
        // the frame to defer to is one of the band's own buffers, so its surface is the barrier where calls want one
        Surface barrier = opaque && s.view != null ? s.view.getHolder().getSurface() : null;
        if (sc == null || !sc.isValid() || (opaque && calls.kind == BarLayerCalls.SURFACE
                && (barrier == null || !barrier.isValid()))) {
            if (com.overdrive.app.BuildConfig.DEBUG) {
                log.info("Bar layer: " + title(s.id) + " " + modeName(opaque ? BarContract.LAYER_OPAQUE
                        : BarContract.LAYER_TRANSLUCENT) + " not applied: its surface is going");
            }
            return false;
        }
        SurfaceControl.Transaction t = new SurfaceControl.Transaction();
        try {
            calls.apply(t, sc, barrier, opaque, frame);
            t.apply();
            return true;
        } catch (Throwable e) {
            layerCalls = null;
            if (com.overdrive.app.BuildConfig.DEBUG) {
                log.info("Bar layer: " + title(s.id) + " " + modeName(opaque ? BarContract.LAYER_OPAQUE
                        : BarContract.LAYER_TRANSLUCENT) + " failed, band layers stay translucent now ("
                        + BarSystem.describe(e) + ")");
            }
            int id = s.id;
            int generation = s.generation;
            if (!opaque && s.root != null) s.root.post(() -> renew(id, generation));
            return false;
        } finally {
            t.close();
        }
    }

    /**
     * fewer-layers: what {@link BarLayer#showing} or {@link BarLayer#resized} decided for window s: its layer
     * translucent now ({@link BarLayer#CLEAR}), and the launcher told the layer's new epoch ({@link BarLayer#NOTIFY}),
     * on the window thread after the surface's own news.
     */
    private void relayer(Slot s, int todo) {
        BarLayer l = s.layer;
        if (todo == 0 || l == null || !layersSupported()) return;
        // (a clear that fails brings a new surface, born translucent, which the launcher hears of)
        if ((todo & BarLayer.CLEAR) != 0 && !applyLayer(s, false, 0L)) return;
        if ((todo & BarLayer.NOTIFY) != 0) sink.layer(s.id, s.generation, l.epoch(), l.mode());
        if (com.overdrive.app.BuildConfig.DEBUG) {
            log.info("Bar layer: " + title(s.id) + " gen " + s.generation + ((todo & BarLayer.NOTIFY) != 0
                    ? " resized to " + l.size() + ": e" + l.epoch() + ", told the launcher"
                    : " resizing from " + l.size() + ": translucent until it lands"));
        }
    }

    /**
     * fewer-layers: the renderer changed (or went): both bands' layers translucent at epoch 0 ({@link BarLayer#renderer}),
     * so the next renderer, which takes every surface for born translucent, is right even where a surface outlives the
     * change. The old renderer's asks never get here (BarHost checks who asks).
     */
    void resetLayers() {
        for (int id : new int[] {BarContract.SURFACE_BAR, BarContract.SURFACE_TOP}) {
            Slot s = slots[id];
            if (s.layer != null && s.layer.renderer() && layersSupported()) {
                boolean ok = applyLayer(s, false, 0L);
                if (com.overdrive.app.BuildConfig.DEBUG) {
                    log.info("Bar layer: renderer changed: " + title(id) + (ok ? " translucent again" : " not cleared"));
                }
            }
        }
    }

    /** lv2-reverse and the top band's debug cover: the cover's colour for window id. */
    void setCoverColor(int id, int argb) {
        Slot s = slots[id];
        s.coverColor = argb;
        if (s.coverView != null) s.coverView.setBackgroundColor(argb);
    }

    /**
     * lv2-reverse: window id paints a plain cover under its surface (seen wherever the launcher draws nothing, as over
     * a slid-away bar), and, with {@code swallow}, takes every touch that starts on it without passing it on.
     */
    void setCover(int id, boolean cover, boolean swallow) {
        Slot s = slots[id];
        s.cover = cover;
        s.swallow = swallow;
        if (s.coverView != null) s.coverView.setVisibility(cover ? View.VISIBLE : View.GONE);
    }

    /**
     * lv2-reverseshown: window id's surface goes, and with it everything the launcher drew, leaving the window and its
     * plain cover where they are (our bar gone over BYD's screen); or a new one comes, which the sink hands to the
     * launcher attached then. Nothing to do for a window not added.
     */
    void setSurfaceShown(int id, boolean shown) {
        Slot s = slots[id];
        if (!s.added || s.view == null) return;
        int v = shown ? View.VISIBLE : View.GONE;
        if (s.view.getVisibility() != v) s.view.setVisibility(v);
    }

    /** Hides window id and frees its surface, keeping the window for a fast show. */
    @Override
    public void hide(int id) {
        Slot s = slots[id];
        if (s.added && s.root.getVisibility() != View.GONE) s.root.setVisibility(View.GONE);
    }

    @Override
    public void remove(int id) {
        Slot s = slots[id];
        if (!s.added) return;
        s.added = false;
        try {
            wm.removeViewImmediate(s.root);
        } catch (Throwable ignored) {
            // Already gone with its token.
        }
        s.root = null;
        s.view = null;
        s.coverView = null;
    }

    /** Every window, the top band's too: core stopping. */
    void removeAll() {
        removeBottom();
        remove(BarContract.SURFACE_TOP);
    }

    /** The bottom bar's windows: the bar and its sheet. The top band is the top's own ({@link BarTop}). */
    void removeBottom() {
        // The sheet first: it must never outlive the bar it sits above.
        remove(BarContract.SURFACE_SHEET);
        remove(BarContract.SURFACE_BAR);
    }

    boolean isShown(int id) {
        Slot s = slots[id];
        return s.added && s.root != null && s.root.getVisibility() == View.VISIBLE;
    }

    /**
     * Gives window id's SurfaceView a new surface, the window itself staying as it is: the old surface is destroyed and
     * a new one created at once, so the sink hears surfaceGone for generation, then the next generation. False when the
     * window isn't shown or generation is no longer the current one.
     */
    boolean renew(int id, int generation) {
        Slot s = slots[id];
        if (!isShown(id) || s.view == null || s.generation != generation) return false;
        s.view.setVisibility(View.GONE);
        s.view.setVisibility(View.VISIBLE);
        return true;
    }

    Rect frame(int id) {
        return slots[id].frame;
    }

    private final class Slot {
        final int id;
        Root root;
        SurfaceView view;
        /** lv2-reverse: the plain cover under the surface, and whether touches that start on the window stop here. */
        View coverView;
        boolean cover;
        boolean swallow;
        int coverColor = COVER_COLOR;
        boolean added;
        int generation;
        /** fewer-layers: the current surface's layer, the bar's and the top band's (null without a surface). */
        BarLayer layer;
        final Rect frame = new Rect();
        /** Takes touches (false: FLAG_NOT_TOUCHABLE, every touch goes to the window under it). */
        boolean touchable = true;
        int parentLeft;
        int parentTop;

        Slot(int id) {
            this.id = id;
        }

        void build() {
            root = new Root(context, id);
            // lv2-reverse: drawn in the window's own surface, so under the SurfaceView's (on top): it shows only where
            // the launcher draws nothing.
            coverView = new View(context);
            coverView.setBackgroundColor(coverColor);
            coverView.setVisibility(cover ? View.VISIBLE : View.GONE);
            root.addView(coverView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
            view = new SurfaceView(context);
            view.setZOrderOnTop(true);
            SurfaceHolder holder = view.getHolder();
            holder.setFormat(PixelFormat.TRANSLUCENT);
            holder.addCallback(new SurfaceHolder.Callback() {
                @Override
                public void surfaceCreated(SurfaceHolder h) {
                    generation++;
                    Rect r = h.getSurfaceFrame();
                    // fewer-layers: every new surface's layer is born translucent
                    layer = id == BarContract.SURFACE_SHEET ? null : new BarLayer(r.width(), r.height());
                    // The top band's layer is trusted before the launcher hears of the surface: no touch beside it
                    // reads obscured, not even the first.
                    if (id == BarContract.SURFACE_TOP) setTrusted(id);
                    sink.surface(id, generation, h.getSurface(), r.width(), r.height());
                }

                @Override
                public void surfaceChanged(SurfaceHolder h, int format, int width, int height) {
                    sink.surface(id, generation, h.getSurface(), width, height);
                    // fewer-layers: after the launcher heard the size, so the layer's next epoch reaches it after it
                    if (layer != null) relayer(Slot.this, layer.resized(width, height));
                }

                @Override
                public void surfaceDestroyed(SurfaceHolder h) {
                    layer = null;
                    sink.surfaceGone(id, generation);
                }
            });
            root.addView(view, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
            listenAgain();
        }

        /**
         * The bar's window hears the system UI visibility; so does the top band's on Android 10 (above the status bar,
         * Android 11+ tells it nothing: {@link TopSensor} hears it there).
         */
        void listenAgain() {
            if (root == null) return;
            if (id == BarContract.SURFACE_BAR) {
                root.setOnSystemUiVisibilityChangeListener(sink::systemUi);
            } else if (id == BarContract.SURFACE_TOP && Build.VERSION.SDK_INT < 30) {
                root.setOnSystemUiVisibilityChangeListener(sink::topSystemUi);
            }
        }

        boolean listens() {
            return id == BarContract.SURFACE_BAR || (id == BarContract.SURFACE_TOP && Build.VERSION.SDK_INT < 30);
        }

        WindowManager.LayoutParams params(Rect f, int parentLeft, int parentTop) {
            int flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                    | WindowManager.LayoutParams.FLAG_SPLIT_TOUCH;
            if (!touchable) flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            if (id == BarContract.SURFACE_BAR || id == BarContract.SURFACE_TOP) {
                flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
            } else {
                // Modal and focused while open: the app below keeps its state, Back comes here.
                flags |= WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM;
            }
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(f.width(), f.height(),
                    TYPE_NAVIGATION_BAR_PANEL, flags, PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.LEFT;
            lp.x = f.left - parentLeft;
            lp.y = f.top - parentTop;
            lp.windowAnimations = 0;
            lp.setTitle(title(id));
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            try {
                java.lang.reflect.Field pf = WindowManager.LayoutParams.class.getField("privateFlags");
                pf.setInt(lp, pf.getInt(lp) | PRIVATE_FLAG_SHOW_FOR_ALL_USERS | PRIVATE_FLAG_NO_MOVE_ANIMATION);
            } catch (Throwable ignored) {
                // Shown for the current user only, and animated moves: cosmetic.
            }
            if (listens()) {
                // Every move or resize hands over fresh params, and the window manager only tells a window about a
                // fullscreen app going away while its params say it listens: a fresh copy would say it doesn't, and the
                // bar would stay hidden over the next ordinary app.
                try {
                    WindowManager.LayoutParams.class.getField("hasSystemUiListeners").setBoolean(lp, true);
                } catch (Throwable t) {
                    listenerFieldMissing = true;
                }
            }
            return lp;
        }
    }

    /** Window id's title, as the window manager's dumps name it. */
    static String title(int id) {
        return id == BarContract.SURFACE_BAR ? "OverDriveBar"
                : id == BarContract.SURFACE_TOP ? TOP_TITLE : "OverDriveBarSheet";
    }

    /** The top band's window title (its SurfaceView's layer is named after it). */
    static final String TOP_TITLE = "OverDriveBarTop";

    /** The window's root: hands every touch and key to the sink, draws nothing (but the cover, when it is on). */
    @SuppressLint("ViewConstructor")
    private final class Root extends FrameLayout {
        private final int id;
        /** lv2-reverse: the gesture under way started on the cover while it swallowed touches. */
        private boolean swallowing;

        Root(Context c, int id) {
            super(c);
            this.id = id;
            setWillNotDraw(true);
            setFocusable(id == BarContract.SURFACE_SHEET);
            setFocusableInTouchMode(id == BarContract.SURFACE_SHEET);
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            // lv2-reverse: decided once per gesture, so the launcher never gets half of one
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                swallowing = slots[id].swallow;
                if (swallowing) sink.held(id); // lv2-reverseshown
            }
            if (swallowing) return true;
            sink.touch(id, ev);
            return true;
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            sink.key(id, event);
            return true;
        }
    }
}
