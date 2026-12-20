package com.overdrive.app.rails.panes;

import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * panesecure: whether an app shows a window here that Android draws black.
 *
 * <p>A window with FLAG_SECURE (most streaming apps' players, so nobody can record the video), like a protected DRM
 * video buffer, shows only on a secure display. SurfaceFlinger draws it black everywhere else
 * ({@code BufferLayer::prepareClientLayer}: {@code blackOutLayer = (isProtected() && !supportProtectedContent) ||
 * (isSecure() && !renderArea.isSecure())}). A pane's display can't be secure: {@code DisplayManagerService} lets only
 * the system or a holder of CAPTURE_SECURE_VIDEO_OUTPUT make one (a MediaProjection never may), and the shell that runs
 * core doesn't hold it (AOSP's Shell manifest, Android 10 and 11; BYD declares it signature-only). BYD's split screen
 * works because it shows the app on the head unit's own display, which is secure.
 *
 * <p>So a pane reads its app's own windows ({@code dumpsys window <package>}, in this process, a few KB and a few ms)
 * when a new screen shows. On Android 10 and 11 the pane then draws through a secure display of its own
 * ({@link PaneSecureMirror}), and the video shows; only where that can't be made does it tell the launcher, which
 * offers full screen. DRM video in a window without FLAG_SECURE is not seen here.
 *
 * <p>panehealth: the same dump says why a pane whose display draws its backdrop alone shows nothing of its app
 * ({@link #stateOn}): no window there, a hidden one, or one drawn empty. Read only then.
 */
final class PaneWindows {
    private PaneWindows() {}

    /** A named window dump's block header: {@code Window #3 Window{1a2b u0 pkg/cls}:}. */
    private static final Pattern HEADER = Pattern.compile("^\\s*Window #\\d+ Window\\{[0-9a-f]+ u\\d+ (.*)\\}:\\s*$");
    private static final Pattern DISPLAY_ID = Pattern.compile("\\bmDisplayId=(\\d+)\\b");
    private static final Pattern IS_VISIBLE = Pattern.compile("^\\s*isVisible=(true|false)\\s*$");
    private static final Pattern VIEW_VISIBILITY = Pattern.compile("\\bmViewVisibility=0x([0-9a-f]+)");
    private static final Pattern HAS_SURFACE = Pattern.compile("\\bmHasSurface=(true|false)\\b");
    private static final Pattern DRAW_STATE = Pattern.compile("\\bmDrawState=([A-Z_]+)\\b");
    private static final int MAX_BYTES = 256 * 1024;
    private static final long TIMEOUT_MS = 300L;

    /** panehealth: the app's window on a pane's display ({@link #stateOn}). Unreadable: the dump didn't come. */
    static final int WINDOW_UNKNOWN = 0;
    /** No window of the app there: its activity has none (stopped and gone, or its process died). */
    static final int WINDOW_NONE = 1;
    /** Its windows there neither show nor have a surface: Android stopped or hid it. */
    static final int WINDOW_HIDDEN = 2;
    /** One shows with a surface but hasn't been drawn yet. */
    static final int WINDOW_UNDRAWN = 3;
    /** One shows, drawn: the app draws an empty picture (or a slow first one). */
    static final int WINDOW_DRAWN = 4;

    /**
     * panehealth: the best state of the windows in {@code dump} ({@code dumpsys window <package>}) on display
     * {@code displayId}: why a pane whose display composes its backdrop alone shows nothing of its app. Pure.
     */
    static int stateOn(@Nullable String dump, int displayId) {
        if (dump == null || displayId <= 0) return WINDOW_UNKNOWN;
        int best = WINDOW_NONE;
        Block b = null;
        for (String line : dump.split("\n")) {
            Matcher h = HEADER.matcher(line);
            if (h.find()) {
                if (b != null) best = Math.max(best, b.stateOn(displayId));
                b = new Block(h.group(1).trim());
                continue;
            }
            if (b != null) b.read(line);
        }
        if (b != null) best = Math.max(best, b.stateOn(displayId));
        return best;
    }

    /** panehealth: a window state in a few words, for the log (no window titles). */
    static String stateName(int state) {
        switch (state) {
            case WINDOW_NONE: return "no window there";
            case WINDOW_HIDDEN: return "its window hidden, no surface";
            case WINDOW_UNDRAWN: return "its window shown, not drawn yet";
            case WINDOW_DRAWN: return "its window shown and drawn, an empty picture";
            default: return "its window unreadable";
        }
    }

    /**
     * The first window in {@code dump} ({@code dumpsys window <package>}) that is on display {@code displayId}, has a
     * surface, shows, and has FLAG_SECURE: its title ({@code pkg/cls}). Null when there is none or the dump is null.
     */
    @Nullable
    static String secureOn(@Nullable String dump, int displayId) {
        if (dump == null || displayId <= 0) return null;
        Block b = null;
        for (String line : dump.split("\n")) {
            Matcher h = HEADER.matcher(line);
            if (h.find()) {
                if (b != null && b.secureShownOn(displayId)) return b.title;
                b = new Block(h.group(1).trim());
                continue;
            }
            if (b != null) b.read(line);
        }
        return b != null && b.secureShownOn(displayId) ? b.title : null;
    }

    /** One window's facts from its block. */
    private static final class Block {
        final String title;
        int display = -1;
        boolean secure;
        boolean flagsRead;
        @Nullable Boolean wmVisible;
        @Nullable Integer viewVisibility;
        @Nullable Boolean surface;
        @Nullable String drawState;

        Block(String title) {
            this.title = title;
        }

        /** panehealth: this window's state on {@code displayId} ({@link #WINDOW_NONE} when it is elsewhere). */
        int stateOn(int displayId) {
            if (display != displayId) return WINDOW_NONE;
            boolean shows = wmVisible != null ? wmVisible : viewVisibility != null && viewVisibility == 0;
            if (!shows || !Boolean.TRUE.equals(surface)) return WINDOW_HIDDEN;
            return "HAS_DRAWN".equals(drawState) ? WINDOW_DRAWN : WINDOW_UNDRAWN;
        }

        void read(String line) {
            String t = line.trim();
            // The params' own flags line comes first (paramsForRotation's later ones are not the window's).
            if (!flagsRead && t.startsWith("fl=")) {
                flagsRead = true;
                secure = (" " + t.substring(3) + " ").contains(" SECURE ");
            }
            if (display < 0) {
                Matcher d = DISPLAY_ID.matcher(line);
                if (d.find()) display = parse(d.group(1), -1, 10);
            }
            Matcher v = IS_VISIBLE.matcher(line);
            if (v.find()) wmVisible = "true".equals(v.group(1));
            if (viewVisibility == null) {
                Matcher vv = VIEW_VISIBILITY.matcher(line);
                if (vv.find()) viewVisibility = parse(vv.group(1), -1, 16);
            }
            if (surface == null) {
                Matcher s = HAS_SURFACE.matcher(line);
                if (s.find()) surface = "true".equals(s.group(1));
            }
            if (drawState == null) {
                Matcher ds = DRAW_STATE.matcher(line);
                if (ds.find()) drawState = ds.group(1);
            }
        }

        boolean secureShownOn(int displayId) {
            if (!secure || display != displayId || !Boolean.TRUE.equals(surface)) return false;
            if (wmVisible != null) return wmVisible;
            return viewVisibility != null && viewVisibility == 0;
        }

        private static int parse(String s, int otherwise, int radix) {
            try {
                return Integer.parseInt(s, radix);
            } catch (NumberFormatException e) {
                return otherwise;
            }
        }
    }

    /** {@code dumpsys window <pkg>}, read in this process (no dumpsys process); null when unreadable or late. */
    @Nullable
    static String windowsOf(String pkg) {
        IBinder b;
        try {
            b = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, "window");
        } catch (Throwable t) {
            return null;
        }
        if (b == null) return null;
        ParcelFileDescriptor[] pipe;
        try {
            pipe = ParcelFileDescriptor.createPipe();
        } catch (Throwable t) {
            return null;
        }
        try (ParcelFileDescriptor in = pipe[0]) {
            try (ParcelFileDescriptor out = pipe[1]) {
                // One way: the window manager writes on its own thread into its copy of the write end and closes it
                // when done; ours closes here, so the end of its dump is the end of the pipe.
                b.dumpAsync(out.getFileDescriptor(), new String[] {pkg});
            }
            return readAll(in.getFileDescriptor());
        } catch (Throwable t) {
            return null;
        }
    }

    @Nullable
    private static String readAll(FileDescriptor fd) throws Exception {
        long deadline = SystemClock.uptimeMillis() + TIMEOUT_MS;
        StructPollfd poll = new StructPollfd();
        poll.fd = fd;
        poll.events = (short) OsConstants.POLLIN;
        StructPollfd[] polls = {poll};
        byte[] buf = new byte[8192];
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        while (out.size() < MAX_BYTES) {
            long left = deadline - SystemClock.uptimeMillis();
            if (left <= 0) return null;
            poll.revents = 0;
            if (Os.poll(polls, (int) left) == 0) return null;
            int n = Os.read(fd, buf, 0, Math.min(buf.length, MAX_BYTES - out.size()));
            if (n <= 0) break;
            out.write(buf, 0, n);
        }
        return out.toString("UTF-8");
    }
}
