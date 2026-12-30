package com.overdrive.app.rails.panes;

import android.content.Context;
import android.os.Handler;

import androidx.annotation.Nullable;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.ProjectionApps;
import com.overdrive.rails.panes.PaneFit;
import com.overdrive.rails.panes.PanesContract;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * projpane-diag: where a phone projection receiver puts the phone's picture while it runs in a pane, copied into
 * OverDrive's log, so one log upload shows why a picture sits too high, too low or out of proportion there.
 *
 * <p>BYD's Android Auto receiver works the picture's place out once, when its video starts: its video view sits
 * between two strips of its own (the status bar's and the navigation bar's heights), and the phone's video is scaled
 * to cover that space and centred ({@code DimensionUtils.makeViewport}). It logs the numbers under the tag
 * {@code AHU.VIDEO} ("Surface … becomes … for video …", the margins it set, the codec's frame), its service logs
 * the screen it told the phone ({@code AAPService}: emulatedWidth, emulatedHeight, the bars' heights), and its video
 * screen its view's size ({@code AAPVideoActivity}). CarPlay's receiver keeps its panel height in
 * {@code sys.carplay.real_height}. Google's Android Auto receiver ({@link ProjectionApps#ANDROID_AUTO_SINK}) has the
 * same video screen class, but what it logs is not known here: so every receiver's own process is read too
 * ({@code logcat --pid}), down to its lines about the video's size and place ({@link #placement}).
 *
 * <p>Each capture also says what the pane is (its display's size and density, the tile, the fit) and what Android
 * made of the receiver's window there (its frame, the size it asked for, its app bounds, a size compatibility frame or
 * scale), from the window manager's dump of that one window.
 *
 * <p>Copied lines are capped ({@link #MAX_LINES}, {@link #MAX_CHARS}) and carry no personal data: a line that may
 * name a person, a phone, an account or a place, or holds a MAC or email address, is never copied; addresses and IDs
 * in the rest are replaced ({@link #clean}).
 *
 * <p>Twice per receiver screen that comes into a pane (once its first layout settled, and once more), each only while
 * that screen still runs there: never for a receiver full screen. Off the pane thread; every read is bounded in time.
 */
final class ProjectionPlacementLog {
    private ProjectionPlacementLog() {}

    /** After the receiver's screen came into the pane: once its first layout settled, and once more. */
    static final long[] DELAYS_MS = {4_000L, 15_000L};
    /** The most receiver lines one capture copies (the latest). */
    static final int MAX_LINES = 40;
    /** And at most this many characters of them. */
    static final int MAX_CHARS = 8_000;
    /** The longest line copied. */
    static final int MAX_LINE = 240;
    /** At most this many lines of one shape (the same words, other numbers): one logged per frame crowds out none. */
    static final int MAX_SAME = 3;
    /** The receiver process's latest lines a capture reads ({@code logcat -t}). */
    static final int PID_TAIL = 3_000;
    /** A logcat read gives up after this. */
    static final long LOGCAT_MS = 3_000L;
    /** The window manager's dump of the receiver's window: at most this much, within this long. */
    static final int WINDOW_BYTES = 32 * 1024;
    static final long WINDOW_MS = 1_000L;

    /** A "-v time" logcat line: "12-09 17:01:02.310 D/AHU.VIDEO( 812): " and the message. */
    private static final Pattern LINE =
            Pattern.compile("^(\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3} [VDIWEFS]/[^(]*\\(\\s*\\d+\\): )(.*)$");
    /** Words of a message about the video's size or place, which also needs a number of two digits or more. */
    private static final String[] TERMS = {
            "width", "height", "resolution", "video", "codec", "surface", "viewport", "density", "dpi", "margin",
            "emulated", "display", "rect(", "rect=",
    };
    /** A size such as 1920x1080: a message about the size or place by itself. */
    private static final Pattern SIZE = Pattern.compile("(?<![0-9])\\d{3,4} ?[x×*] ?\\d{3,4}(?![0-9])");
    private static final Pattern NUMBER = Pattern.compile("\\d{2,}");
    /** Object hashes and hex values, whose digits are not numbers. */
    private static final Pattern HEX = Pattern.compile("@?(?<![0-9A-Za-z])0x[0-9a-fA-F]+|@[0-9a-fA-F]+");
    /** A surface's name ("Surface(name=…)/@0x…"), which says nothing here and would read as a name below. */
    private static final Pattern SURFACE_NAME = Pattern.compile("Surface\\(name=[^)]*\\)");
    /**
     * A line that may name a person, a phone, an account or a place, or carry a secret or a hardware address, is never
     * copied: these words (in the tag too: a navigation or Bluetooth line goes, whatever it says), a phone's make (a
     * phone's default name), a MAC address, an email-like string, a masked value, a phone number, or a long number (an
     * account or device ID).
     */
    private static final Pattern PRIVATE = Pattern.compile("(?i)"
            + "name|model|manufacturer|owner|user|account|e-?mail|gaia|serial|serail|imei|imsi|iccid|msisdn"
            + "|connected to|connecting to|paired|pairing|caller|contact|sms"
            + "|iphone|galaxy|pixel ?\\d|samsung|xiaomi|redmi|oneplus|huawei|motorola|xperia|realme"
            + "|(?<![a-z])(?:oppo|vivo|honor|nokia|poco)(?![a-z])"
            + "|passw|passphrase|passcode|psk|token|secret|credential|cookie"
            + "|(?<![a-z])(?:pin|key)(?![a-z])|ssid|wi-?fi|wlan|p2p|bluetooth|(?<![a-z])bt(?![a-z])|bt_|rfcomm|a2dp|hfp"
            + "|(?<![a-z])mac(?![a-z])|addr|location|latitude|longitude|(?<![a-z])(?:lat|lng|lon)(?![a-z])|gps"
            + "|navigation|(?<![a-z])road|street|(?<![a-z])turn|maneuver|manoeuvre|destination|distance"
            + "|metadata|song|artist|album|playback|media_|mediasession|(?<![a-z])title"
            + "|(?<![0-9a-f])[0-9a-f]{2}(?:[:-][0-9a-f]{2}){5}(?![0-9a-f])"
            + "|[a-z0-9._%+-]+@[a-z0-9-]+(?:\\.[a-z0-9-]+)*\\.[a-z]{2,}"
            + "|\\*{3,}|\\+\\d[\\d ()-]{7,}\\d|\\d{10,}");
    /** An address: a URL, an IPv4 address (and port), an IPv6 address; replaced by "<addr>". */
    private static final Pattern ADDRESS = Pattern.compile("(?i)[a-z][a-z0-9+.-]*://\\S+"
            + "|(?<![0-9.])\\d{1,3}(?:\\.\\d{1,3}){3}(?::\\d{1,5})?(?![0-9.])"
            + "|(?<![0-9a-z:.])[0-9a-f]{1,4}(?::[0-9a-f]{1,4}){5,7}(?![0-9a-z:.])"
            + "|(?<![0-9a-z:.])(?:[0-9a-f]{1,4}:)+:[0-9a-f]{1,4}(?::[0-9a-f]{1,4})*(?![0-9a-z:.])");
    /** An ID: a UUID, a hex value of eight digits or more, a number of seven digits or more; replaced by "<id>". */
    private static final Pattern ID = Pattern.compile("(?i)(?<![0-9a-z])(?:"
            + "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
            + "|(?:0x)?(?=[0-9a-f]*[0-9])[0-9a-f]{8,}|\\d{7,})(?![0-9a-z])");

    // The window manager's dump of one window (dumpsys window <name>), Android 10 to 13
    private static final Pattern DISPLAY_ID = Pattern.compile("mDisplayId=(\\d{1,9})");
    private static final String R4 = "\\[(-?\\d{1,6}),(-?\\d{1,6})\\]\\[(-?\\d{1,6}),(-?\\d{1,6})\\]";
    /** Android 10 and 11 "mFrame=[0,0][1920,1080]", Android 12+ "Frames: … frame=[0,0][1920,1080]". */
    private static final Pattern FRAME = Pattern.compile("(?<![A-Za-z])(?:mFrame|frame)=" + R4);
    private static final Pattern COMPAT_FRAME = Pattern.compile("mCompatFrame=" + R4);
    private static final Pattern REQUESTED = Pattern.compile("Requested w=(-?\\d{1,6}) h=(-?\\d{1,6})");
    private static final Pattern APP_BOUNDS = Pattern.compile(
            "mAppBounds=Rect\\((-?\\d{1,6}), (-?\\d{1,6}) - (-?\\d{1,6}), (-?\\d{1,6})\\)");
    private static final Pattern GLOBAL_SCALE = Pattern.compile("mGlobalScale=([0-9.]{1,12})");
    private static final Pattern SCALES = Pattern.compile("mHScale=([0-9.]{1,12}) mVScale=([0-9.]{1,12})");

    private static final ExecutorService RUNNER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PanePlacementLog");
        t.setDaemon(true);
        return t;
    });

    /** A pane as a capture finds it (pane thread): its display, its tile and its fit, as its state says. */
    static final class Geometry {
        final int displayId;
        final int width;
        final int height;
        final int densityDpi;
        final int tileWidth;
        final int tileHeight;
        /** The display is the receiver's full-screen size, scaled into the tile. */
        final boolean fixedSize;
        /** {@link PaneFit}{@code .MODE_*}. */
        final int fitMode;
        /** {@link PaneFit}{@code .KIND_*}. */
        final int fitKind;
        /** {@link PanesContract}{@code .STATE_*}. */
        final int flags;

        Geometry(int displayId, int width, int height, int densityDpi, int tileWidth, int tileHeight,
                boolean fixedSize, int fitMode, int fitKind, int flags) {
            this.displayId = displayId;
            this.width = width;
            this.height = height;
            this.densityDpi = densityDpi;
            this.tileWidth = tileWidth;
            this.tileHeight = tileHeight;
            this.fixedSize = fixedSize;
            this.fitMode = fitMode;
            this.fitKind = fitKind;
            this.flags = flags;
        }

        /** "1920x1080@240, tile 1150x700, fixed size, fit auto/scaled, unresizeable". */
        @Override
        public String toString() {
            StringBuilder b = new StringBuilder().append(width).append('x').append(height).append('@')
                    .append(densityDpi).append(", tile ").append(tileWidth).append('x').append(tileHeight);
            if (fixedSize) b.append(", fixed size");
            b.append(", fit ").append(PaneFit.modeName(fitMode)).append('/').append(PaneFit.kindName(fitKind));
            if ((flags & PanesContract.STATE_UNRESIZEABLE) != 0) b.append(", unresizeable");
            if ((flags & PanesContract.STATE_REDUCED) != 0) b.append(", reduced");
            if ((flags & PanesContract.STATE_PARKED) != 0) b.append(", parked");
            if ((flags & PanesContract.STATE_UPRIGHT_HOLD) != 0) b.append(", upright hold");
            return b.toString();
        }
    }

    /** The pane now (pane thread); null once the receiver's screen no longer runs there. */
    interface Dims {
        @Nullable
        Geometry now();
    }

    /** What a capture reads on the head unit (a fake one in tests). */
    interface Device {
        /** A command's output; null on failure or timeout. */
        @Nullable
        String run(long timeoutMs, String... cmd);

        /** The pid of {@code pkg}'s own process; -1 when none runs or it is unknown. */
        int pidOf(String pkg);

        /**
         * The window manager's dump of the windows titled {@code name} ({@code dumpsys window <name>}); null when
         * unreadable.
         */
        @Nullable
        String windows(String name);
    }

    /** The head unit, through the shell UID's own entry points; {@code ctx} lists the processes. */
    static Device device(@Nullable Context ctx) {
        return new Device() {
            @Nullable
            @Override
            public String run(long timeoutMs, String... cmd) {
                return PaneTasks.shell(timeoutMs, cmd);
            }

            @Override
            public int pidOf(String pkg) {
                return PaneTasks.pidOf(ctx, pkg);
            }

            @Nullable
            @Override
            public String windows(String name) {
                return PaneTasks.dump("window", new String[] {name}, WINDOW_BYTES, WINDOW_MS);
            }
        };
    }

    /**
     * Schedules the captures for receiver {@code pkg} in pane {@code key}, whose screen there is activity
     * {@code screenClass} (pane thread).
     */
    static void schedule(Handler handler, String key, @Nullable String pkg, @Nullable String screenClass, Dims dims,
                         @Nullable Context ctx) {
        if (!ProjectionApps.isProjection(pkg)) return;
        Device device = device(ctx);
        for (long delay : DELAYS_MS) {
            String when = (delay / 1000L) + " s in";
            handler.postDelayed(() -> {
                Geometry g = dims.now();
                if (g != null) RUNNER.execute(() -> capture(key, pkg, screenClass, when, g, device));
            }, delay);
        }
    }

    private static void capture(String key, String pkg, @Nullable String screenClass, String when, Geometry g,
                                Device device) {
        DaemonLogger logger = PaneHost.logger;
        try {
            for (String l : report(key, pkg, screenClass, when, g, device)) logger.info(l);
        } catch (Throwable t) {
            logger.warn("Pane " + key + ": placement not read: " + t);
        }
    }

    /**
     * One capture's lines for our log: the pane and the receiver's window, where its lines came from, then its
     * placement lines ({@link #select}). Android Auto's come by BYD's tags from any process, as before, and by its own
     * process when its pid is known; CarPlay's panel height as before, and its own process's lines.
     */
    static List<String> report(String key, String pkg, String when, Geometry g, Device device) {
        return report(key, pkg, null, when, g, device);
    }

    /**
     * {@link #report}, for the screen the receiver showed in the pane ({@code screenClass}, null when not known). A
     * receiver whose screen isn't known in advance ({@link ProjectionApps#isScreen}: DiLink 5's CarPlay) has it named,
     * so one log tells which activity that is.
     */
    static List<String> report(String key, String pkg, @Nullable String screenClass, String when, Geometry g,
                               Device device) {
        String p = "Pane " + key + ": ";
        boolean carPlay = ProjectionApps.isCarPlay(pkg);
        StringBuilder head = new StringBuilder(p).append(carPlay ? "CarPlay" : "Android Auto").append(" placement ")
                .append(when).append(": display ").append(g);
        if (ProjectionApps.CARPLAY.equals(pkg)) {
            String h = device.run(1_500L, "getprop", "sys.carplay.real_height");
            head.append(", sys.carplay.real_height=").append(h == null || h.trim().isEmpty() ? "?" : h.trim());
        }
        String known = ProjectionApps.screenOf(pkg);
        String screen = known != null ? known : screenClass;
        if (known == null) head.append("; screen ").append(screenClass != null ? screenClass : "unknown");
        String window = windowSize(device.windows(screen != null ? pkg + "/" + screen : pkg), g.displayId);
        head.append("; window ").append(window != null ? window : "unreadable");
        String byTags = carPlay ? null : device.run(LOGCAT_MS, "logcat", "-d", "-v", "time",
                "-s", "AHU.VIDEO:V", "AAPService:V", "AAPVideoActivity:V");
        int pid = device.pidOf(pkg);
        String byPid = pid > 0 ? device.run(LOGCAT_MS, "logcat", "-d", "-v", "time", "--pid=" + pid,
                "-t", Integer.toString(PID_TAIL)) : null;
        List<String> lines = select(byTags, byPid);
        StringBuilder from = new StringBuilder(p).append("  ").append(pkg);
        if (pid > 0) {
            from.append(" pid ").append(pid);
            if (byPid == null) from.append(" (its logcat unreadable)");
        } else {
            from.append(carPlay ? ", pid unknown" : ", pid unknown (BYD's tags only)");
        }
        if (!carPlay && byTags == null) from.append(" (BYD's tags unreadable)");
        int n = lines.size();
        from.append(": ").append(n == 0 ? "no placement lines" : n == 1 ? "1 placement line" : n + " placement lines");
        List<String> out = new ArrayList<>(lines.size() + 2);
        out.add(head.toString());
        out.add(from.toString());
        for (String l : lines) out.add(p + "  " + l);
        return out;
    }

    /**
     * The receiver's placement lines in two logcat dumps ("-v time"; either may be null), BYD's tags' and its own
     * process's: each line once, oldest first, at most {@link #MAX_SAME} of one shape, the latest {@link #MAX_LINES}
     * within {@link #MAX_CHARS}. Only lines about the video's size or place, never one that may be personal, with
     * addresses and IDs replaced ({@link #clean}).
     */
    static List<String> select(@Nullable String byTags, @Nullable String byPid) {
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        collect(byTags, seen);
        collect(byPid, seen);
        List<String> all = new ArrayList<>(seen);
        // Each dump is in time order; both together by their time (the same "MM-DD hh:mm:ss.mmm" start), stably
        Collections.sort(all, (a, b) -> a.substring(0, 18).compareTo(b.substring(0, 18)));
        List<String> out = new ArrayList<>();
        Map<String, Integer> shapes = new HashMap<>();
        int chars = 0;
        for (int i = all.size() - 1; i >= 0 && out.size() < MAX_LINES; i--) {
            String l = all.get(i);
            String shape = l.substring(19).replaceAll("\\d+", "#");
            int n = shapes.merge(shape, 1, Integer::sum);
            if (n > MAX_SAME) continue;
            if (chars + l.length() > MAX_CHARS) break;
            chars += l.length();
            out.add(l);
        }
        Collections.reverse(out);
        return out;
    }

    private static void collect(@Nullable String logcat, LinkedHashSet<String> into) {
        if (logcat == null) return;
        for (String raw : logcat.split("\n")) {
            Matcher m = LINE.matcher(raw.trim());
            if (!m.matches() || !placement(m.group(2))) continue;
            String l = clean(m.group(1), m.group(2));
            if (l != null) into.add(l);
        }
    }

    /**
     * Whether a log message is about the video's size or place: it has a size (1920x1080), or one of {@link #TERMS}
     * and a number of two digits or more (hex values aside).
     */
    static boolean placement(String msg) {
        if (SIZE.matcher(msg).find()) return true;
        String m = msg.toLowerCase(Locale.ROOT);
        for (String t : TERMS) {
            if (m.contains(t)) return NUMBER.matcher(HEX.matcher(msg).replaceAll(" ")).find();
        }
        return false;
    }

    /**
     * The line to copy ({@code head}: its time, level, tag and pid), cut to {@link #MAX_LINE}, or null when it may be
     * personal ({@link #PRIVATE}); addresses become "<addr>" and IDs "<id>".
     */
    @Nullable
    static String clean(String head, String msg) {
        String m = SURFACE_NAME.matcher(msg).replaceAll("Surface(…)");
        if (PRIVATE.matcher(head).find() || PRIVATE.matcher(m).find()) return null;
        m = ID.matcher(ADDRESS.matcher(m).replaceAll("<addr>")).replaceAll("<id>");
        String l = head + m;
        return l.length() > MAX_LINE ? l.substring(0, MAX_LINE) + "…" : l;
    }

    /**
     * The receiver's window on display {@code displayId} in the window manager's dump of its windows ({@code dumpsys
     * window <name>}): its frame, the size it asked for, its app bounds, and the size compatibility frame or scales
     * Android gave it, as "1920x1080 at 0,0 (requested 1920x1080, app bounds 1920x1080 at 0,0)". Null when the dump
     * is unreadable or names no window.
     */
    @Nullable
    static String windowSize(@Nullable String dump, int displayId) {
        if (dump == null) return null;
        String other = null;
        for (String w : windowBlocks(dump)) {
            Matcher d = DISPLAY_ID.matcher(w);
            if (!d.find()) continue;
            if (!d.group(1).equals(Integer.toString(displayId))) {
                if (other == null) other = d.group(1);
                continue;
            }
            Matcher f = FRAME.matcher(w);
            StringBuilder b = new StringBuilder(f.find() ? rect(f) : "frame unknown");
            List<String> more = new ArrayList<>(4);
            Matcher r = REQUESTED.matcher(w);
            if (r.find()) more.add("requested " + r.group(1) + "x" + r.group(2));
            Matcher a = APP_BOUNDS.matcher(w);
            if (a.find()) more.add("app bounds " + rect(a));
            Matcher c = COMPAT_FRAME.matcher(w);
            if (c.find()) more.add("size compat " + rect(c));
            Matcher s = GLOBAL_SCALE.matcher(w);
            if (s.find()) more.add("scale " + s.group(1));
            Matcher hv = SCALES.matcher(w);
            if (hv.find()) more.add("h/v scale " + hv.group(1) + "/" + hv.group(2));
            if (!more.isEmpty()) b.append(" (").append(String.join(", ", more)).append(')');
            return b.toString();
        }
        return other != null ? "not on this display (on display " + other + ")" : null;
    }

    /** Each window's part of the dump, headed "Window #N Window{…}:". */
    private static List<String> windowBlocks(String dump) {
        List<String> out = new ArrayList<>(2);
        StringBuilder b = null;
        for (String line : dump.split("\n")) {
            if (line.trim().startsWith("Window #")) {
                if (b != null) out.add(b.toString());
                b = new StringBuilder();
            }
            if (b != null) b.append(line).append('\n');
        }
        if (b != null) out.add(b.toString());
        return out;
    }

    /** "1920x1080 at 0,0" from a matched left, top, right and bottom. */
    private static String rect(Matcher m) {
        int l = Integer.parseInt(m.group(1));
        int t = Integer.parseInt(m.group(2));
        return (Integer.parseInt(m.group(3)) - l) + "x" + (Integer.parseInt(m.group(4)) - t) + " at " + l + "," + t;
    }
}
