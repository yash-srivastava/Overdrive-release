package com.overdrive.app.rails.bar;

import android.graphics.Rect;
import android.os.SystemClock;
import android.view.Display;

import androidx.annotation.Nullable;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.bar.BarContract;
import com.overdrive.rails.bar.BarRepair;
import com.overdrive.rails.bar.BarSpec;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * BYD's own bar on display 0, on Android 10 (DiLink 3 and 4).
 *
 * <p>What it is: SystemUI's navigation bar window (TYPE_NAVIGATION_BAR), which BYD's SystemUI draws with its own
 * buttons. {@link #detect} confirms that, and also looks for any other window along the bottom edge, which the bar
 * covers instead (it cannot be hidden by policy).
 *
 * <p>How it goes: {@code policy_control} {@code immersive.navigation=*} hides the navigation bar for every window, and
 * display 0's overscan grows by the band so apps lay out above our bar and never under it (lv2-portrait2: on the edge
 * that is the screen's bottom as it stands, {@link BarOverscan}). In "cover" mode (Hide BYD's
 * bar off) only the overscan changes, by whatever the band needs beyond the navigation bar's own height.
 *
 * <p>Parked: a hidden navigation bar is still laid out, above the overscan, so Android 10 slides it in right above our
 * bar whenever it shows it for a moment (an upward swipe from the bottom edge, the shade pulled down). When BYD's bar
 * fits under our band, the caller can instead leave it shown, laid out in the band's top and covered by our opaque bar:
 * no policy entry, and an overscan of only what the band needs beyond it. Apps then see an ordinary navigation bar
 * (consistent insets), and nothing it does is visible. The caller keeps the policy for the times our bar is away.
 *
 * <p>Order, always: journal the originals (synced to disk), arm the dead-man's switch, then change. Restore writes the
 * originals back, verifies them, and only then clears the journal and disarms. Bar state thread only.
 */
final class BydBar {
    private static final String NAV_ENTRY = "immersive.navigation=*";

    private final BarJournal journal;
    private final BarDeadman deadman;
    private final DaemonLogger log;

    int kind = BarContract.BYD_UNKNOWN;
    @Nullable String owner;
    int heightPx;
    int state = BarContract.BYD_SHOWN;
    /** The band now added to display 0's overscan (0 when none). */
    int bandApplied;
    /** lv2-reverse: the band last put in force, in px (0 when none): what apps lose at the bottom of display 0. */
    int bandInForce;
    /**
     * lv2-cambar: display 0's rotation that band was written for (-1: none): a screen turned since (the write that
     * would move the band waiting for BYD's camera view) has it along a side.
     */
    int bandRotation = -1;
    /** BYD's navigation bar is parked: shown, laid out inside our band, and covered by our bar. */
    boolean parked;
    /** lv2-reverseshown: the last apply or restore wrote to display 0 (the log tells one that found nothing to do). */
    boolean wroteLast;
    @Nullable String lastError;

    BydBar(BarJournal journal, BarDeadman deadman, DaemonLogger log) {
        this.journal = journal;
        this.deadman = deadman;
        this.log = log;
    }

    // ── Detection ────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Finds BYD's bar. The navigation bar's height comes from the window manager's stable insets (they keep counting it
     * while hidden); a scan of the window list names its owner and finds any other bottom-edge window. Slow (the scan
     * runs dumpsys once): call it once per enable, off the window thread.
     */
    void detect(Display display) {
        boolean nav = BarSystem.hasNavigationBar(0);
        Rect stable = new Rect();
        BarSystem.stableInsets(0, stable);
        android.graphics.Point size = new android.graphics.Point();
        display.getRealSize(size);
        Scan scan = scanBottomWindows(size.x, size.y);
        if (nav) {
            kind = BarContract.BYD_NAVIGATION_BAR;
            heightPx = stable.bottom > 0 ? stable.bottom : (scan != null && scan.navigation ? scan.height : 0);
            owner = scan != null && scan.navigation ? scan.title + " (" + scan.pkg + ")" : "navigation bar";
        } else if (scan != null) {
            kind = BarContract.BYD_OTHER;
            heightPx = scan.height;
            owner = scan.title + " (" + scan.pkg + ", " + scan.type + ")";
        } else {
            kind = BarContract.BYD_NONE;
            heightPx = 0;
            owner = null;
        }
        log.info("BYD bar: " + kindName(kind) + (owner != null ? " " + owner : "") + " " + heightPx + " px; stable "
                + stable.toShortString() + "; display " + size.x + "x" + size.y);
    }

    static String kindName(int kind) {
        switch (kind) {
            case BarContract.BYD_NAVIGATION_BAR: return "navigation-bar";
            case BarContract.BYD_OTHER: return "other-window";
            case BarContract.BYD_NONE: return "none";
            default: return "unknown";
        }
    }

    // ── Hide, re-band, restore ───────────────────────────────────────────────────────────────────────────────────

    /**
     * lv2-reverse: BYD's navigation bar is shown now, laid out inside our band (parked, or covered in cover mode): our
     * band window is all that keeps it out of sight. Not while our policy hides it, nor with our band off.
     */
    boolean shownInBand() {
        return kind == BarContract.BYD_NAVIGATION_BAR && heightPx > 0 && journal.held && bandInForce > 0
                && (parked || state == BarContract.BYD_COVERED);
    }

    /** BYD's bar is a navigation bar our band of {@code band} px covers completely, so it can be parked under it. */
    boolean parkable(int band) {
        return kind == BarContract.BYD_NAVIGATION_BAR && heightPx > 0 && band > 0 && heightPx <= band;
    }

    /**
     * Puts our band in force: hides BYD's bar (hide mode) and grows the overscan so apps end above a band of
     * {@code band} px. Call again with another band (auto-hide passes 0) or spec; the originals stay as first journaled.
     * With {@code park} (and a {@link #parkable} bar) BYD's navigation bar stays shown, parked under the band, in either
     * mode. Returns false, having changed nothing it could not undo, when the journal could not be made durable or a
     * write failed.
     */
    boolean apply(BarSpec spec, int band, boolean park, Display display) {
        String policyNow;
        Rect overscanNow = new Rect();
        try {
            policyNow = BarSystem.globalGet(BarSystem.POLICY_CONTROL);
            BarSystem.overscanOf(display, overscanNow);
        } catch (Throwable t) {
            lastError = "read failed: " + BarSystem.describe(t);
            log.warn("BYD bar: " + lastError);
            return false;
        }
        if (!journal.held) {
            journal.held = true;
            journal.heldSinceMs = SystemClock.elapsedRealtime();
            journal.policyOriginal = policyNow;
            journal.overscanOriginal.set(overscanNow);
            journal.policyTouched = false;
            journal.overscanTouched = false;
        } else if (journal.policyTouched && policyNow != null && !policyNow.equals(journal.policyApplied)) {
            // Someone else rewrote policy_control while ours was in force: theirs becomes the original to restore.
            journal.policyOriginal = withoutOurs(policyNow, journal.policyOriginal);
            log.info("BYD bar: policy_control changed by someone else; adopting \"" + journal.policyOriginal + "\"");
        }
        boolean parks = park && parkable(band);
        boolean hide = !parks && spec.hideByd && kind != BarContract.BYD_OTHER && kind != BarContract.BYD_NONE;
        String policyTarget = hide ? withNavigationHidden(journal.policyOriginal) : journal.policyOriginal;
        int extra = hide || kind != BarContract.BYD_NAVIGATION_BAR ? band : Math.max(0, band - heightPx);
        // lv2-portrait2: on the edge that is the screen's bottom as it stands (a side of the panel on a turned screen)
        int rotation = BarOverscan.rotationOf(display);
        Rect overscanTarget = BarOverscan.withBand(journal.overscanOriginal, extra, rotation);

        journal.policyTouched |= hide;
        journal.overscanTouched |= extra > 0;
        journal.policyApplied = policyTarget;
        journal.overscanApplied.set(overscanTarget);
        try {
            journal.save();
        } catch (Throwable t) {
            lastError = "journal not durable: " + BarSystem.describe(t);
            log.warn("BYD bar: " + lastError + "; leaving BYD's bar alone");
            if (!journal.policyTouched && !journal.overscanTouched) journal.clearHeld();
            return false;
        }
        if (!deadman.arm(journal)) log.warn("BYD bar: dead-man's switch unavailable; clean stops still restore");

        wroteLast = !eq(policyNow, policyTarget) || !overscanNow.equals(overscanTarget);
        if (wroteLast) {
            // For the BYD camera view watch's line: display 0 reconfigured (a camera view up then is relaunched).
            com.overdrive.app.camera.BydCameraViewActions.barWrite();
        }
        try {
            // Never a frame with BYD's bar shown above ours. Parking: move its frame down into the band first (it is
            // still hidden), then let it show there. Unparking: hide it first (it is under our bar), then move it up.
            // Apps meanwhile may lay out once under our opaque bar, which nobody sees.
            if (parks) {
                if (!overscanNow.equals(overscanTarget)) BarSystem.setOverscan(0, overscanTarget);
                if (!eq(policyNow, policyTarget)) BarSystem.globalPut(BarSystem.POLICY_CONTROL, policyTarget);
            } else {
                if (!eq(policyNow, policyTarget)) BarSystem.globalPut(BarSystem.POLICY_CONTROL, policyTarget);
                if (!overscanNow.equals(overscanTarget)) BarSystem.setOverscan(0, overscanTarget);
            }
        } catch (Throwable t) {
            lastError = "write failed: " + BarSystem.describe(t);
            log.warn("BYD bar: " + lastError + "; restoring");
            restore("apply failed", display);
            return false;
        }
        boolean changed = !eq(policyNow, policyTarget) || !overscanNow.equals(overscanTarget) || parks != parked;
        state = hide || (parks && spec.hideByd) ? BarContract.BYD_HIDDEN
                : (kind == BarContract.BYD_NONE ? BarContract.BYD_SHOWN : BarContract.BYD_COVERED);
        bandApplied = Math.max(0, extra);
        bandInForce = Math.max(0, band);
        bandRotation = rotation;
        parked = parks;
        lastError = null;
        if (changed) {
            log.info("BYD bar: " + (parks ? "parked under the band" : hide ? "hidden" : "covered") + ", band " + band
                    + " px (overscan " + overscanTarget.toShortString() + (rotation != 0 ? ", screen at " + rotation * 90
                    + "°" : "") + ", policy_control \"" + policyTarget + "\")");
        }
        return true;
    }

    /** Writes the journaled originals back and verifies them; then clears the journal and disarms the switch. */
    boolean restore(String reason, Display display) {
        wroteLast = journal.held && (journal.policyTouched || journal.overscanTouched);
        if (!journal.held) {
            state = BarContract.BYD_SHOWN;
            bandApplied = 0;
            bandInForce = 0;
            bandRotation = -1;
            parked = false;
            deadman.disarm();
            return true;
        }
        boolean ok = true;
        String policyTarget = journal.policyOriginal;
        if (journal.policyTouched || journal.overscanTouched) com.overdrive.app.camera.BydCameraViewActions.barWrite();
        try {
            if (journal.policyTouched) {
                String now = BarSystem.globalGet(BarSystem.POLICY_CONTROL);
                if (now != null && journal.policyApplied != null && !now.equals(journal.policyApplied)) {
                    policyTarget = withoutOurs(now, journal.policyOriginal);
                }
                if (!eq(now, policyTarget)) BarSystem.globalPut(BarSystem.POLICY_CONTROL, policyTarget);
                ok = eq(BarSystem.globalGet(BarSystem.POLICY_CONTROL), policyTarget);
            }
        } catch (Throwable t) {
            ok = false;
            lastError = "policy restore failed: " + BarSystem.describe(t);
        }
        try {
            if (journal.overscanTouched) {
                BarSystem.setOverscan(0, journal.overscanOriginal);
                Rect check = new Rect();
                BarSystem.overscanOf(display, check);
                ok &= check.equals(journal.overscanOriginal);
            }
        } catch (Throwable t) {
            ok = false;
            lastError = "overscan restore failed: " + BarSystem.describe(t);
        }
        if (ok) {
            journal.clearHeld();
            try {
                journal.save();
            } catch (Throwable t) {
                log.warn("BYD bar: journal clear not saved: " + BarSystem.describe(t));
            }
            deadman.disarm();
            log.info("BYD bar: restored (" + reason + ")");
        } else {
            log.warn("BYD bar: restore incomplete (" + reason + "): " + lastError + "; the switch stays armed");
        }
        state = BarContract.BYD_SHOWN;
        bandApplied = 0;
        bandInForce = 0;
        bandRotation = -1;
        parked = false;
        return ok;
    }

    /**
     * Repair: the journal first, then factory defaults (with {@link BarContract#REPAIR_FACTORY}) for any setting that
     * still hides the navigation bar or squeezes display 0: navigation entries in policy_control, and overscan.
     */
    BarRepair repair(int flags, Display display) {
        int found = 0;
        int fixed = 0;
        StringBuilder d = new StringBuilder();
        if (journal.held) {
            found |= BarContract.ITEM_JOURNAL;
            if (restore("repair", display)) fixed |= BarContract.ITEM_JOURNAL;
            d.append("journal restored; ");
        }
        try {
            String policy = BarSystem.globalGet(BarSystem.POLICY_CONTROL);
            int hides = navigationHiding(policy);
            if (hides != 0) {
                found |= hides;
                d.append("policy_control \"").append(policy).append("\"; ");
                if ((flags & BarContract.REPAIR_FACTORY) != 0) {
                    com.overdrive.app.camera.BydCameraViewActions.barWrite();
                    String clean = withoutNavigationHiding(policy);
                    BarSystem.globalPut(BarSystem.POLICY_CONTROL, clean);
                    if (navigationHiding(BarSystem.globalGet(BarSystem.POLICY_CONTROL)) == 0) fixed |= hides;
                }
            }
            Rect o = new Rect();
            BarSystem.overscanOf(display, o);
            if (o.left != 0 || o.top != 0 || o.right != 0 || o.bottom != 0) {
                found |= BarContract.ITEM_OVERSCAN;
                d.append("overscan ").append(o.toShortString()).append("; ");
                if ((flags & BarContract.REPAIR_FACTORY) != 0) {
                    com.overdrive.app.camera.BydCameraViewActions.barWrite();
                    BarSystem.setOverscan(0, new Rect());
                    BarSystem.overscanOf(display, o);
                    if (o.isEmpty() && o.left == 0 && o.top == 0) fixed |= BarContract.ITEM_OVERSCAN;
                }
            }
        } catch (Throwable t) {
            d.append("failed: ").append(BarSystem.describe(t));
            return BarRepair.of(BarContract.REPAIR_FAILED, found, fixed, d.toString());
        }
        int status = found == 0 ? BarContract.REPAIR_NOTHING
                : (fixed & found) == found ? BarContract.REPAIR_FIXED : BarContract.REPAIR_FAILED;
        if (found == 0) d.append("nothing to repair");
        log.info("BYD bar: repair " + d);
        return BarRepair.of(status, found, fixed, d.toString());
    }

    // ── policy_control text ──────────────────────────────────────────────────────────────────────────────────────

    /** original with every window's navigation bar hidden: its own navigation entry replaced by ours, last. */
    static String withNavigationHidden(@Nullable String original) {
        StringBuilder sb = new StringBuilder();
        if (original != null) {
            for (String e : original.split(":")) {
                String t = e.trim();
                if (t.isEmpty() || t.startsWith("immersive.navigation=")) continue;
                if (sb.length() > 0) sb.append(':');
                sb.append(t);
            }
        }
        if (sb.length() > 0) sb.append(':');
        return sb.append(NAV_ENTRY).toString();
    }

    /** now without our entry, and with the original's own navigation entry (if it had one) back. */
    @Nullable
    static String withoutOurs(String now, @Nullable String original) {
        String theirsNav = null;
        if (original != null) {
            for (String e : original.split(":")) if (e.trim().startsWith("immersive.navigation=")) theirsNav = e.trim();
        }
        StringBuilder sb = new StringBuilder();
        for (String e : now.split(":")) {
            String t = e.trim();
            if (t.isEmpty() || t.equals(NAV_ENTRY)) continue;
            if (sb.length() > 0) sb.append(':');
            sb.append(t);
        }
        if (theirsNav != null) {
            if (sb.length() > 0) sb.append(':');
            sb.append(theirsNav);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** ITEM_POLICY_* bits for the entries of policy that hide some window's navigation bar. */
    static int navigationHiding(@Nullable String policy) {
        if (policy == null) return 0;
        int bits = 0;
        for (String e : policy.split(":")) {
            String t = e.trim();
            int i = t.indexOf('=');
            if (i < 0 || i == t.length() - 1) continue;
            String n = t.substring(0, i);
            if (n.equals("immersive.navigation")) bits |= BarContract.ITEM_POLICY_NAVIGATION;
            else if (n.equals("immersive.full")) bits |= BarContract.ITEM_POLICY_FULL;
        }
        return bits;
    }

    @Nullable
    static String withoutNavigationHiding(@Nullable String policy) {
        if (policy == null) return null;
        StringBuilder sb = new StringBuilder();
        for (String e : policy.split(":")) {
            String t = e.trim();
            if (t.isEmpty() || t.startsWith("immersive.navigation=") || t.startsWith("immersive.full=")) continue;
            if (sb.length() > 0) sb.append(':');
            sb.append(t);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static boolean eq(@Nullable String a, @Nullable String b) {
        return a == null ? b == null : a.equals(b);
    }

    // ── The window list ──────────────────────────────────────────────────────────────────────────────────────────

    /** A window along display 0's bottom edge. */
    static final class Scan {
        String title;
        String pkg;
        String type;
        int height;
        boolean navigation;
    }

    private static final Pattern WINDOW = Pattern.compile("^\\s*Window #\\d+ Window\\{[0-9a-f]+ u\\d+ (.*)\\}:\\s*$");
    private static final Pattern TYPE = Pattern.compile("\\bty=([A-Z_0-9]+)");
    private static final Pattern FRAME = Pattern.compile("\\bmFrame=\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]");
    private static final Pattern DISPLAY = Pattern.compile("\\bmDisplayId=(\\d+)");
    private static final Pattern PACKAGE = Pattern.compile("\\bpackage=([A-Za-z0-9_.]+)");
    private static final Pattern READY = Pattern.compile("isReadyForDisplay\\(\\)=(true|false)");

    /** The first visible window (not an app's, not ours) along the bottom of display 0, or null. Bounded to 3 s. */
    @Nullable
    static Scan scanBottomWindows(int w, int h) {
        Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/dumpsys", "window", "windows").redirectErrorStream(true).start();
            Scan best = null;
            Scan cur = null;
            int display = -1;
            Rect frame = null;
            boolean ready = false;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(),
                    StandardCharsets.UTF_8))) {
                long deadline = SystemClock.uptimeMillis() + 3_000L;
                for (String line; (line = r.readLine()) != null; ) {
                    if (SystemClock.uptimeMillis() > deadline) break;
                    Matcher m = WINDOW.matcher(line);
                    if (m.find()) {
                        best = pick(best, cur, display, frame, ready, w, h);
                        cur = new Scan();
                        cur.title = m.group(1);
                        cur.pkg = "?";
                        cur.type = "?";
                        display = -1;
                        frame = null;
                        ready = false;
                        continue;
                    }
                    if (cur == null) continue;
                    if ((m = DISPLAY.matcher(line)).find()) display = Integer.parseInt(m.group(1));
                    if ((m = PACKAGE.matcher(line)).find()) cur.pkg = m.group(1);
                    if ((m = TYPE.matcher(line)).find()) cur.type = m.group(1);
                    if ((m = READY.matcher(line)).find()) ready = "true".equals(m.group(1));
                    if ((m = FRAME.matcher(line)).find()) {
                        frame = new Rect(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                                Integer.parseInt(m.group(3)), Integer.parseInt(m.group(4)));
                    }
                }
            }
            best = pick(best, cur, display, frame, ready, w, h);
            p.waitFor(500, TimeUnit.MILLISECONDS);
            return best;
        } catch (Throwable t) {
            return null;
        } finally {
            if (p != null) p.destroy();
        }
    }

    @Nullable
    private static Scan pick(@Nullable Scan best, @Nullable Scan cur, int display, @Nullable Rect frame, boolean ready,
                             int w, int h) {
        if (cur == null || frame == null || display != 0) return best;
        if (cur.title.startsWith("OverDriveBar")) return best;
        String t = cur.type;
        if (t.equals("BASE_APPLICATION") || t.equals("APPLICATION_STARTING") || t.equals("WALLPAPER")
                || t.equals("INPUT_METHOD") || t.equals("APPLICATION") || t.equals("DOCK_DIVIDER")) {
            return best;
        }
        int height = frame.height();
        boolean bottom = frame.bottom >= h - 4 || t.equals("NAVIGATION_BAR");
        boolean wide = frame.width() >= w * 0.6f;
        if (!bottom || !wide || height < 16 || height > h * 0.3f) return best;
        cur.height = height;
        cur.navigation = t.equals("NAVIGATION_BAR");
        if (best == null || (cur.navigation && !best.navigation) || (ready && !best.navigation)) return cur;
        return best;
    }
}
