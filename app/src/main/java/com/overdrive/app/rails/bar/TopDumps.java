package com.overdrive.app.rails.bar;

import android.graphics.Rect;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The top band's readings from the window manager's own dumps ({@code dumpsys window ...}, read in process): BYD's
 * status bar's frame, whether its pull-down (BYD's panel on DiLink 3, the shade on AOSP) is open, and BYD's overlays
 * inside the strip; and the bottom bar's: where BYD's navigation bar and camera view lie ({@link Block#visibleFrame},
 * {@link Block#shown}). Text only, so it runs on the JVM: of {@link Rect} only the fields are used (its methods are
 * stubs there).
 *
 * <p>A window's block starts at its {@code Window #N Window{hash uN title}:} line and runs to the next one or the
 * blank line after the last. Android 10 puts a window's frame in {@code mFrame=[l,t][r,b]}, Android 13 in the
 * {@code Frames:} line's {@code frame=[l,t][r,b]}.
 */
final class TopDumps {
    static final int PULL_CLOSED = 0;
    static final int PULL_OPEN = 1;
    /** Visible but not focusable: a heads-up, or (Android 13) the shade on its way closed. */
    static final int PULL_HEADS_UP = 2;

    static final String BYD_QS_BAR = "BydQSBar";
    static final String NOTIFICATION_SHADE = "NotificationShade";
    static final String STATUS_BAR = "StatusBar";

    private static final Pattern HEADER = Pattern.compile("^\\s*Window #\\d+ Window\\{[0-9a-f]+ u\\d+ (.*)\\}:\\s*$");
    private static final String RECT = "\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]";
    private static final Pattern M_FRAME = Pattern.compile("\\bmFrame=" + RECT);
    private static final Pattern FRAME = Pattern.compile("(?:^|\\s)frame=" + RECT);
    private static final Pattern ATTRS = Pattern.compile("mAttrs=\\{\\((-?\\d+),(-?\\d+)\\)\\((\\w+)x(\\w+)\\)");
    private static final Pattern VIEW_VISIBILITY = Pattern.compile("\\bmViewVisibility=0x([0-9a-f]+)");
    private static final Pattern IS_VISIBLE = Pattern.compile("^\\s*isVisible=(true|false)\\s*$");
    private static final Pattern PACKAGE = Pattern.compile("\\bpackage=(\\S+)");
    private static final Pattern DISPLAY = Pattern.compile("^\\s*Display: mDisplayId=(\\d+)(?:\\s|$)");
    /** A window's own display, the first line of its block ("mDisplayId=0 stackId=1 mSession=..."). */
    private static final Pattern WINDOW_DISPLAY = Pattern.compile("^\\s*mDisplayId=(\\d+)(?:\\s|$)");
    /** Android 10's Frames lines: "content=[l,t][r,b] visible=[l,t][r,b]". */
    private static final Pattern VISIBLE_FRAME = Pattern.compile("^\\s*content=" + RECT + "\\s+visible=" + RECT);
    private static final Pattern HAS_SURFACE = Pattern.compile("\\bmHasSurface=(true|false)\\b");
    private static final Pattern POLICY_VISIBILITY = Pattern.compile("\\bmPolicyVisibility=(true|false)\\b");
    /** Android 11-13's status bar source, and Android 10's (its insets state names it the top bar). */
    private static final Pattern INSETS = Pattern.compile("InsetsSource type=(?:ITYPE_STATUS_BAR|TYPE_TOP_BAR) frame="
            + RECT);
    /** A status bar window this tall or more holds the shade or a heads-up, not just the bar (Android 10). */
    private static final int EXPANDED_MIN_PX = 200;

    private TopDumps() {}

    /**
     * BYD's status bar's frame from its window's block ({@code dumpsys window StatusBar}); null when there is none, it
     * is empty, or the window is expanded (Android 10 lays the shade and heads-ups out in it: not the bar's frame).
     */
    @Nullable
    static Rect statusBarFrame(@NonNull String statusBarWindowDump) {
        Block b = block(statusBarWindowDump, STATUS_BAR);
        if (b == null || b.expanded()) return null;
        Rect f = b.frame();
        return f != null && !empty(f) ? f : null;
    }

    /**
     * The status bar's frame from display 0's insets ({@code dumpsys window displays}): Android 11-13's
     * {@code InsetsSource type=ITYPE_STATUS_BAR}, Android 10's {@code TYPE_TOP_BAR}, which stays the bar's frame while
     * the shade expands its window. Null when absent or empty.
     */
    @Nullable
    static Rect insetsStatusBarFrame(@NonNull String displaysDump) {
        // (A dump without display headings is one display's.)
        boolean sections = displaysDump.contains("Display: mDisplayId=");
        boolean inZero = !sections;
        for (String line : displaysDump.split("\n")) {
            Matcher d = DISPLAY.matcher(line);
            if (d.find()) {
                if (inZero && sections) break;
                inZero = "0".equals(d.group(1));
                continue;
            }
            if (!inZero) continue;
            Matcher m = INSETS.matcher(line);
            if (m.find()) {
                Rect f = rect(m);
                return empty(f) ? null : f;
            }
        }
        return null;
    }

    /**
     * The pull-down window {@code windowName}'s state, per car:
     * <ul>
     *   <li>{@link #BYD_QS_BAR} (DiLink 3): open while visible. It is never focusable.</li>
     *   <li>{@link #STATUS_BAR} (AOSP 10): open while expanded and focusable; a heads-up while expanded but not
     *       focusable; closed at the bar's own height.</li>
     *   <li>{@link #NOTIFICATION_SHADE} (AOSP 13), and any other: open while visible and focusable; a heads-up (or
     *       the shade closing) while visible but not focusable; closed while not visible.</li>
     * </ul>
     * A dump without that window reads closed.
     */
    static int pullDown(@NonNull String windowDump, @NonNull String windowName) {
        Block b = block(windowDump, windowName);
        if (b == null) return PULL_CLOSED;
        if (BYD_QS_BAR.equals(windowName)) return b.visible() ? PULL_OPEN : PULL_CLOSED;
        if (STATUS_BAR.equals(windowName)) {
            if (!b.expanded()) return PULL_CLOSED;
            return b.notFocusable() ? PULL_HEADS_UP : PULL_OPEN;
        }
        if (!b.visible()) return PULL_CLOSED;
        return b.notFocusable() ? PULL_HEADS_UP : PULL_OPEN;
    }

    /** Whether a visible window of a package starting with {@code packagePrefix} has a frame inside {@code band}. */
    static boolean overlayIn(@NonNull String windowsDump, @NonNull Rect band, @NonNull String packagePrefix) {
        for (Block b : blocks(windowsDump)) {
            String pkg = b.packageName();
            if (pkg == null) pkg = b.title;
            if (!pkg.startsWith(packagePrefix) || !b.visible()) continue;
            Rect f = b.frame();
            if (f != null && intersects(f, band)) return true;
        }
        return false;
    }

    // ── Rects, by their fields only ──────────────────────────────────────────────────────────────────────────────

    @NonNull
    static Rect rect(int left, int top, int right, int bottom) {
        Rect r = new Rect();
        r.left = left;
        r.top = top;
        r.right = right;
        r.bottom = bottom;
        return r;
    }

    static boolean empty(@Nullable Rect r) {
        return r == null || r.left >= r.right || r.top >= r.bottom;
    }

    static boolean same(@Nullable Rect a, @Nullable Rect b) {
        if (a == null || b == null) return a == b;
        return a.left == b.left && a.top == b.top && a.right == b.right && a.bottom == b.bottom;
    }

    /** Both non-empty and overlapping. */
    static boolean intersects(@NonNull Rect a, @NonNull Rect b) {
        return !empty(a) && !empty(b) && a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom;
    }

    @NonNull
    static Rect copy(@NonNull Rect r) {
        return rect(r.left, r.top, r.right, r.bottom);
    }

    /** "[l,t][r,b]", as the dumps write it. */
    @NonNull
    static String describe(@Nullable Rect r) {
        return r == null ? "none" : "[" + r.left + "," + r.top + "][" + r.right + "," + r.bottom + "]";
    }

    private static Rect rect(Matcher m) {
        return rect(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)),
                Integer.parseInt(m.group(4)));
    }

    // ── Window blocks ────────────────────────────────────────────────────────────────────────────────────────────

    /** The block of the window titled exactly {@code title}, or null. */
    @Nullable
    static Block block(@NonNull String dump, @NonNull String title) {
        for (Block b : blocks(dump)) {
            if (b.title.equals(title)) return b;
        }
        return null;
    }

    /** Whether the dump has a window titled exactly {@code title}. */
    static boolean hasWindow(@NonNull String dump, @NonNull String title) {
        return block(dump, title) != null;
    }

    @NonNull
    static List<Block> blocks(@NonNull String dump) {
        List<Block> out = new ArrayList<>();
        Block cur = null;
        for (String line : dump.split("\n")) {
            Matcher h = HEADER.matcher(line);
            if (h.find()) {
                cur = new Block(h.group(1).trim());
                out.add(cur);
                continue;
            }
            if (cur == null) continue;
            if (line.trim().isEmpty()) {
                cur = null;
                continue;
            }
            cur.lines.add(line);
        }
        return out;
    }

    /** One window's lines in a dump. */
    static final class Block {
        final String title;
        final List<String> lines = new ArrayList<>();

        Block(String title) {
            this.title = title;
        }

        /** Its frame: Android 10's mFrame, else Android 13's Frames line; null when neither is there. */
        @Nullable
        Rect frame() {
            for (String l : lines) {
                Matcher m = M_FRAME.matcher(l);
                if (m.find()) return rect(m);
            }
            for (String l : lines) {
                if (!l.trim().startsWith("Frames:")) continue;
                Matcher m = FRAME.matcher(l);
                if (m.find()) return rect(m);
            }
            return null;
        }

        /**
         * lv2-reverseseam: its visible frame, Android 10's "content=[..] visible=[..]" Frames line (not the insets
         * lines, which say "visible=" too); null where the dump has none (Android 11 and later).
         */
        @Nullable
        Rect visibleFrame() {
            for (String l : lines) {
                Matcher m = VISIBLE_FRAME.matcher(l);
                if (m.find()) {
                    return rect(Integer.parseInt(m.group(5)), Integer.parseInt(m.group(6)),
                            Integer.parseInt(m.group(7)), Integer.parseInt(m.group(8)));
                }
            }
            return null;
        }

        /** lv2-reverseseam: whether it is on display {@code id}; a block that doesn't say counts as that display's. */
        boolean onDisplay(int id) {
            for (String l : lines) {
                Matcher m = WINDOW_DISPLAY.matcher(l);
                if (m.find()) return Integer.parseInt(m.group(1)) == id;
            }
            return true;
        }

        /**
         * lv2-reverseseam: it can be seen: it has a surface, and the policy doesn't hide it (Android 10 says
         * "mPolicyVisibility=false" only for a window it hides, BYD's navigation bar under immersive.navigation). A
         * block that says neither counts as shown.
         */
        boolean shown() {
            for (String l : lines) {
                Matcher s = HAS_SURFACE.matcher(l);
                if (s.find() && "false".equals(s.group(1))) return false;
                Matcher p = POLICY_VISIBILITY.matcher(l);
                if (p.find() && "false".equals(p.group(1))) return false;
                Matcher v = IS_VISIBLE.matcher(l);
                if (v.find() && "false".equals(v.group(1))) return false;
            }
            return true;
        }

        /** Its layout params' first flags line ({@code fl=}): the window's own, not paramsForRotation's. */
        @NonNull
        String flags() {
            for (String l : lines) {
                String t = l.trim();
                if (t.startsWith("fl=")) return " " + t.substring(3) + " ";
            }
            return " ";
        }

        boolean notFocusable() {
            return flags().contains(" NOT_FOCUSABLE ");
        }

        /**
         * Laid out taller than a status bar: the params' height is fill (match parent), or more than
         * {@link #EXPANDED_MIN_PX}.
         */
        boolean expanded() {
            for (String l : lines) {
                Matcher m = ATTRS.matcher(l);
                if (!m.find()) continue;
                String h = m.group(4);
                if (h.equals("fill") || h.equals("match")) return true;
                try {
                    return Integer.parseInt(h) >= EXPANDED_MIN_PX;
                } catch (NumberFormatException wrap) {
                    Rect f = frame();
                    return f != null && f.bottom - f.top >= EXPANDED_MIN_PX;
                }
            }
            return false;
        }

        /** The window manager's isVisible when it says it; else its view is VISIBLE (0x0). */
        boolean visible() {
            Boolean wm = null;
            Integer view = null;
            for (String l : lines) {
                Matcher v = IS_VISIBLE.matcher(l);
                if (v.find()) wm = "true".equals(v.group(1));
                Matcher vv = VIEW_VISIBILITY.matcher(l);
                if (view == null && vv.find()) {
                    try {
                        view = Integer.parseInt(vv.group(1), 16);
                    } catch (NumberFormatException ignored) {
                        // Unreadable: the window manager's word, if any, decides.
                    }
                }
            }
            if (wm != null) return wm;
            return view != null && view == 0;
        }

        @Nullable
        String packageName() {
            for (String l : lines) {
                Matcher m = PACKAGE.matcher(l);
                if (m.find()) return m.group(1);
            }
            return null;
        }
    }
}
