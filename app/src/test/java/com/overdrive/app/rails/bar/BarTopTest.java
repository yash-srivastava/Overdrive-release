package com.overdrive.app.rails.bar;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Rect;
import android.view.MotionEvent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.rails.ProjectionApps;
import com.overdrive.rails.bar.BarContract;
import com.overdrive.rails.bar.BarState;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * The top band's controller on a fake head unit: an Android 13 emulator's dumps by default (the shade, insets, input),
 * with a fake clock, so the window it asks for and every dump it reads can be counted.
 */
public class BarTopTest {
    private static final String APP = "com.example.maps";
    private static final String VIDEO = "com.example.video";
    private static final String HOME = BarContract.LAUNCHER_PACKAGE;

    /** A head unit: what its dumps say, what the band's window does. */
    static final class Unit implements BarTop.Platform, PullDown.Expander, PullDown.Injector, PullDown.Events {
        final PullDownTest.FakeScheduler clock = new PullDownTest.FakeScheduler();
        int sdk = 33;
        int displayH = 1080;
        /** The status bar's frame as the insets say (null: none). */
        @Nullable Rect status = TopDumps.rect(0, 0, 1920, 36);
        /** projbands: the framework's status_bar_height, BYD's receivers' top strip. */
        int statusStrip = 36;
        String pullWindow = TopDumps.NOTIFICATION_SHADE;
        int pull = TopDumps.PULL_CLOSED;
        boolean expandOpens = true;
        boolean swipeOpens;
        boolean trustedInInput = true;
        boolean overlayInstalled;
        boolean overlayShown;
        /** The app whose window hides the status bar, as the policy says (null: none). */
        @Nullable String topFullscreen;
        /** The app owning the policy's top window (null: the app in front, as for an app whose window is up). */
        @Nullable String topOwner;
        /** The policy's top window is this app's starting window (its splash) instead. */
        @Nullable String splashOf;
        /** The window manager's displays dump can't be read. */
        boolean displaysUnreadable;
        /** Every aside the band published, with when: {time, TOP_ASIDE_*}. */
        final List<long[]> asides = new ArrayList<>();
        boolean refuseWindow;
        /** The window list has a StatusBar window (Android 10's pull-down is that window itself). */
        boolean statusWindow = true;

        // What the band did.
        boolean shown;
        @Nullable Rect shownFrame;
        boolean touchable;
        boolean cover;
        int adds;
        int removes;
        boolean sensor;
        int changed;
        final List<String> reads = new ArrayList<>();
        final List<String> log = new ArrayList<>();
        BarTop top;

        int reads(String what) {
            int n = 0;
            for (String r : reads) if (r.equals(what)) n++;
            return n;
        }

        @Override public long now() { return clock.now(); }
        @Override public void post(@NonNull Runnable r, long delayMs) { clock.post(r, delayMs); }
        @Override public void cancel(@NonNull Runnable r) { clock.cancel(r); }
        @Override public int sdk() { return sdk; }
        @Override public int displayHeight() { return displayH; }
        @Override public int statusStripPx() { return statusStrip; }

        @Override
        public void show(@NonNull Rect frame, boolean touchable, boolean cover) {
            if (refuseWindow) {
                // As core's window thread: the refusal comes back to the state thread a moment later.
                clock.post(() -> top.onWindowFailed("refused"), 0L);
                return;
            }
            if (!shown) adds++;
            shown = true;
            shownFrame = TopDumps.copy(frame);
            this.touchable = touchable;
            this.cover = cover;
        }

        @Override
        public void remove() {
            if (shown) removes++;
            shown = false;
            touchable = false;
        }

        @Override public void sensor(boolean on) { sensor = on; }

        @Override
        public String windows(@Nullable String name) {
            reads.add(name == null ? "windows" : name);
            StringBuilder b = new StringBuilder("WINDOW MANAGER WINDOWS (dumpsys window windows)\n");
            boolean statusIsPull = TopDumps.STATUS_BAR.equals(pullWindow);
            if (name == null || name.equals(pullWindow)) b.append(pullBlock(statusIsPull));
            if (name == null || BarWindows.TOP_TITLE.startsWith(name)) {
                if (shown) b.append(block(BarWindows.TOP_TITLE, "1920x36", "fl=NOT_FOCUSABLE", true, shownFrame));
            }
            if ((name == null || name.equals(BarTop.OVERLAY_PREFIX)) && overlayInstalled) {
                b.append(block("com.byd.vrassistant.xf.image", "wrapxwrap", "fl=NOT_FOCUSABLE NOT_TOUCHABLE",
                        overlayShown, overlayShown ? TopDumps.rect(100, 30, 820, 190) : TopDumps.rect(100, 30, 100, 30)));
            }
            if ((name == null || name.equals(TopDumps.STATUS_BAR)) && statusWindow && !statusIsPull) {
                b.append(block(TopDumps.STATUS_BAR, "fillx36", "fl=NOT_FOCUSABLE", true, status));
            }
            return b.toString();
        }

        /** The pull-down window as {@link #pull} says; Android 10's is the StatusBar window, expanded while used. */
        private String pullBlock(boolean statusIsPull) {
            boolean visible = statusIsPull || pull != TopDumps.PULL_CLOSED;
            String fl = pull == TopDumps.PULL_OPEN ? "fl=TOUCHABLE_WHEN_WAKING" : "fl=NOT_FOCUSABLE NOT_TOUCH_MODAL";
            if (statusIsPull && pull == TopDumps.PULL_CLOSED) {
                return block(pullWindow, "fillx36", "fl=NOT_FOCUSABLE", true, status);
            }
            return block(pullWindow, "fillxfill", fl, visible, TopDumps.rect(0, 0, 1920, displayH));
        }

        private static String block(String title, String size, String flags, boolean visible, @Nullable Rect frame) {
            Rect f = frame != null ? frame : TopDumps.rect(0, 0, 0, 0);
            return "  Window #1 Window{1 u0 " + title + "}:\n"
                    + "    mOwnerUid=1000 package=" + (title.startsWith("com.") ? title : "com.android.systemui") + "\n"
                    + "    mAttrs={(0,0)(" + size + ") ty=STATUS_BAR\n"
                    + "      " + flags + "\n"
                    + "    mViewVisibility=" + (visible ? "0x0" : "0x8") + "\n"
                    + "    Frames: parent=[0,0][1920,1080] frame=" + TopDumps.describe(f) + " last=[0,0][0,0]\n"
                    + "    isVisible=" + visible + "\n";
        }

        @Override
        public String displays() {
            reads.add("displays");
            if (displaysUnreadable) return null;
            String owner = topOwner != null ? topOwner : top != null ? top.front() : null;
            String title = splashOf != null ? "Splash Screen " + splashOf : owner != null ? owner + "/" + owner + ".Main"
                    : null;
            String s = "  Display: mDisplayId=0 rootTasks=2\n";
            s += "    mTopFullscreenOpaqueWindowState=" + (title != null ? "Window{2 u0 " + title + "}" : "null") + "\n";
            s += "    mTopIsFullscreen=" + (splashOf == null && topFullscreen != null && topFullscreen.equals(owner)
                    && pull == TopDumps.PULL_CLOSED) + "\n";
            if (status != null) {
                s += "        InsetsSource type=ITYPE_STATUS_BAR frame=" + TopDumps.describe(status) + " visible=true\n";
            }
            return s;
        }

        @Override
        public String input() {
            reads.add("input");
            return "    Windows:\n      0: name='SurfaceView[" + BarWindows.TOP_TITLE + "](BLAST)#9', id=9, displayId=0,"
                    + " inputConfig=NO_INPUT_CHANNEL" + (trustedInInput ? " | TRUSTED_OVERLAY" : "") + ", alpha=1.00\n"
                    + "      1: name='ab " + BarWindows.TOP_TITLE + "', id=8, displayId=0,"
                    + " inputConfig=NOT_FOCUSABLE | TRUSTED_OVERLAY, alpha=1.00\n"
                    // The sensor: same uid, an ordinary window, never trusted (and harmless: invisible, untouchable).
                    + (sensor ? "      2: name='cd " + TopSensor.TITLE + "', id=7, displayId=0,"
                    + " inputConfig=NOT_FOCUSABLE | NOT_TOUCHABLE, alpha=0.00\n" : "");
        }

        @Override public boolean installed(@NonNull String prefix) { return overlayInstalled; }

        @NonNull
        @Override
        public PullDown pullDown(@NonNull PullDown.Reader reader) {
            return new PullDown(this, this, reader, clock, this);
        }

        @Override
        public void changed() {
            changed++;
            BarState s = new BarState();
            top.fill(s);
            asides.add(new long[] {clock.now(), s.topAside});
        }

        /** The band showed (aside none) at some moment from {@code since} on. */
        boolean showedSince(long since) {
            for (long[] a : asides) if (a[0] >= since && a[1] == BarContract.TOP_ASIDE_NONE) return true;
            return false;
        }

        /** When the band first showed from {@code since} on; -1 if it didn't. */
        long shownAt(long since) {
            for (long[] a : asides) if (a[0] >= since && a[1] == BarContract.TOP_ASIDE_NONE) return a[0];
            return -1L;
        }
        @Override public void log(@NonNull String line) { log.add(line); }

        /** How often core asked the main app for its status chips again. */
        int feeds;

        @Override public void launcherFeeds() { feeds++; }

        // The car's pull-down.
        @Override
        public boolean expand() {
            if (expandOpens) pull = TopDumps.PULL_OPEN;
            return true;
        }

        @Override
        public MotionEvent make(long downTime, long eventTime, int action, float x, float y) {
            lastAction = action;
            return null;
        }

        private int lastAction;

        @Override
        public boolean inject(MotionEvent e) {
            injections++;
            if (swipeOpens && lastAction == MotionEvent.ACTION_UP) pull = TopDumps.PULL_OPEN;
            return true;
        }

        int injections;

        void advance(long ms) {
            clock.advance(ms);
        }
    }

    /** A unit with the band on, a launcher attached and its first frame drawn, an app in front: the band shows. */
    private static Unit up() {
        return up(new Unit());
    }

    /** An Android 10 emulator: no sensor, the StatusBar window is the pull-down. */
    private static Unit android10() {
        Unit u = new Unit();
        u.sdk = 29;
        u.pullWindow = TopDumps.STATUS_BAR;
        return u;
    }

    private static Unit up(Unit u) {
        BarTop t = new BarTop(u);
        u.top = t;
        t.onScreen(true);
        t.onForeground(APP, false, false);
        t.onRenderer(true);
        t.setSpec(true);
        t.onTrusted(true);
        t.onFirstFrame();
        u.advance(3_000L);
        assertEquals("self-check: " + u.log, BarContract.TOP_OK, state(t).topSupport);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(t).topAside);
        assertTrue(u.shown);
        assertTrue(u.touchable);
        return u;
    }

    private static BarState state(BarTop t) {
        BarState s = new BarState();
        t.fill(s);
        return s;
    }

    @Test
    public void up_showsExactlyOnTheStatusBar() {
        Unit u = up();
        assertEquals("[0,0][1920,36]", TopDumps.describe(u.shownFrame));
        BarState s = state(u.top);
        assertEquals(BarContract.PHASE_UP, s.topPhase);
        assertEquals(0, s.topLeft);
        assertEquals(1920, s.topRight);
        assertEquals(36, s.topBottom);
        assertNull(s.topReason);
        assertTrue("Android 13 watches fullscreen with the sensor", u.sensor);
        assertEquals(1, u.adds);
    }

    @Test
    public void held_bandOffUntilLifted() {
        // A hidden Service Mode visit (BarHost.setTopHold): BYD's status bar alone, whatever the toggle says.
        Unit u = up();
        u.top.setHeld(true);
        assertFalse(u.shown);
        assertEquals(1, u.removes);
        assertFalse(u.sensor);
        BarState s = state(u.top);
        assertEquals(BarContract.TOP_ASIDE_OFF, s.topAside);
        assertEquals(BarContract.PHASE_OFF, s.topPhase);
        assertTrue("the launcher keeps running for the band's return", u.top.wantsLauncher());
        u.top.setSpec(false);
        u.top.setSpec(true);
        u.top.onForeground(VIDEO, false, false);
        u.advance(5_000L);
        assertFalse("nothing brings it back while held", u.shown);
        // Lifted: a fresh window, shown once the launcher draws into it.
        u.top.setHeld(false);
        assertTrue(u.shown);
        assertEquals(2, u.adds);
        u.top.onTrusted(true);
        u.top.onFirstFrame();
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        assertTrue(u.touchable);
    }

    @Test
    public void notHeld_nothingChanges() {
        Unit u = up();
        u.top.setHeld(false);
        assertTrue(u.shown);
        assertEquals(1, u.adds);
        assertEquals(0, u.removes);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
    }

    @Test
    public void rendererGone_removesWindow() {
        Unit u = up();
        u.top.onRendererGone();
        assertFalse(u.shown);
        assertEquals(1, u.removes);
        BarState s = state(u.top);
        assertEquals(BarContract.TOP_ASIDE_OFF, s.topAside);
        assertEquals(BarContract.PHASE_WAITING, s.topPhase);
        // A launcher back: a fresh window, which shows the band once its first frame is drawn.
        u.top.onRenderer(true);
        assertTrue(u.shown);
        assertFalse(u.touchable);
        assertEquals(BarContract.TOP_ASIDE_OFF, state(u.top).topAside);
        u.top.onTrusted(true);
        u.top.onFirstFrame();
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        assertTrue(u.touchable);
        assertEquals(2, u.adds);
    }

    @Test
    public void rapidSwitches_settleOnLastForeground() {
        Unit u = up();
        String[] fronts = {HOME, APP, HOME, VIDEO, HOME, APP};
        for (String f : fronts) {
            u.top.onForeground(f, HOME.equals(f), false);
            u.advance(60L);
        }
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        assertTrue(u.touchable);
        u.advance(5_000L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        // And back to the home last: aside, the home draws its own strip.
        for (String f : new String[] {VIDEO, APP, HOME}) {
            u.top.onForeground(f, HOME.equals(f), false);
            u.advance(40L);
        }
        assertEquals(BarContract.TOP_ASIDE_HOME, state(u.top).topAside);
        assertFalse(u.touchable);
        u.advance(5_000L);
        assertEquals(BarContract.TOP_ASIDE_HOME, state(u.top).topAside);
        // Never a second window, never a removal: the band only stepped aside and back.
        assertEquals(1, u.adds);
        assertEquals(0, u.removes);
    }

    @Test
    public void staleFullscreenReadForTheLastAppNeverSticks() {
        Unit u = up();
        u.topFullscreen = VIDEO;
        u.topOwner = VIDEO;
        u.top.onForeground(VIDEO, false, false);
        u.advance(100L);
        u.top.onForeground(APP, false, false);
        u.topOwner = APP;
        u.advance(6_000L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
    }

    @Test
    public void frameChange_relaysOut() {
        Unit u = up();
        u.status = TopDumps.rect(0, 0, 1080, 36);
        u.top.onDisplayChanged();
        u.advance(3_000L);
        assertEquals("[0,0][1080,36]", TopDumps.describe(u.shownFrame));
        assertEquals(1080, state(u.top).topRight);
        // The window manager slow to lay the status bar out again: the later read still finds it.
        u.status = TopDumps.rect(0, 0, 1920, 36);
        u.top.onDisplayChanged();
        u.advance(400L);
        u.status = TopDumps.rect(0, 0, 1920, 48);
        u.advance(3_000L);
        assertEquals("[0,0][1920,48]", TopDumps.describe(u.shownFrame));
    }

    @Test
    public void frameGone_noBand() {
        Unit u = up();
        u.status = null;
        u.top.onDisplayChanged();
        u.advance(3_000L);
        assertFalse(u.shown);
        u.status = TopDumps.rect(0, 0, 1920, 36);
        u.top.onDisplayChanged();
        u.advance(3_000L);
        assertTrue(u.shown);
    }

    @Test
    public void frameChangedWhileOff_relaysOutOnShow() {
        // The band turned off; the display changes meanwhile (a new density, say), and nothing is read while off.
        Unit u = up();
        u.top.setSpec(false);
        assertFalse(u.shown);
        u.status = TopDumps.rect(0, 0, 1920, 84);
        u.top.onDisplayChanged();
        u.advance(3_000L);
        // On again: the window comes up on the status bar as it is now, and the launcher hears where that is.
        u.top.setSpec(true);
        assertTrue(u.shown);
        assertEquals("[0,0][1920,84]", TopDumps.describe(u.shownFrame));
        u.top.onTrusted(true);
        u.top.onFirstFrame();
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        assertEquals("[0,0][1920,84]", TopDumps.describe(u.shownFrame));
        assertEquals(84, state(u.top).topBottom);
    }

    @Test
    public void frameChangedWhileAside_relaysOutOnShow() {
        // Aside for our home a while; the status bar changes with no display change heard.
        Unit u = up();
        u.top.onForeground(HOME, true, false);
        u.advance(1_000L);
        u.status = TopDumps.rect(0, 0, 1920, 48);
        u.top.onForeground(APP, false, false);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        assertEquals("[0,0][1920,48]", TopDumps.describe(u.shownFrame));
        assertEquals(48, state(u.top).topBottom);
    }

    @Test
    public void frameChangedWhileScreenOff_relaysOutOnScreenOn() {
        Unit u = up();
        u.top.onScreen(false);
        u.status = TopDumps.rect(0, 0, 1920, 84);
        u.reads.clear();
        u.advance(30_000L);
        assertTrue("nothing read while the screen is off: " + u.reads, u.reads.isEmpty());
        u.top.onScreen(true);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        assertEquals("[0,0][1920,84]", TopDumps.describe(u.shownFrame));
        assertEquals(84, state(u.top).topBottom);
    }

    @Test
    public void screenOffOn_noReadsWhileOff_showsAfter() {
        Unit u = up();
        u.top.onScreen(false);
        assertEquals(BarContract.TOP_ASIDE_SCREEN_OFF, state(u.top).topAside);
        assertFalse(u.touchable);
        u.reads.clear();
        u.advance(60_000L);
        assertTrue("no reads while the screen is off: " + u.reads, u.reads.isEmpty());
        u.top.onScreen(true);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        assertTrue(u.touchable);
        assertTrue("the pull-down is read before the band shows again", u.reads(u.pullWindow) >= 1);
    }

    @Test
    public void topBarFalse_neverShows() {
        Unit u = new Unit();
        BarTop t = new BarTop(u);
        u.top = t;
        t.onScreen(true);
        t.onForeground(APP, false, false);
        t.onRenderer(true);
        t.setSpec(false);
        t.onFirstFrame();
        u.advance(60_000L);
        assertFalse(u.shown);
        assertEquals(0, u.adds);
        assertTrue("nothing read: " + u.reads, u.reads.isEmpty());
        BarState s = state(t);
        assertEquals(BarContract.TOP_ASIDE_OFF, s.topAside);
        assertEquals(BarContract.PHASE_OFF, s.topPhase);
        assertEquals(BarContract.TOP_UNCHECKED, s.topSupport);
        assertFalse(u.sensor);
    }

    @Test
    public void pulldownFailed_offUntilRestart() {
        Unit u = up();
        u.expandOpens = false;
        u.swipeOpens = false;
        // Twice in a row (see twoFailuresInARow_off): off.
        u.top.openPullDown(700);
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, state(u.top).topAside);
        u.advance(BarTop.PULL_FAILED_ASIDE_MS + 5_000L);
        u.top.openPullDown(700);
        u.advance(5_000L);
        BarState s = state(u.top);
        assertEquals(BarContract.TOP_PULLDOWN_FAILED, s.topSupport);
        assertEquals(BarContract.TOP_ASIDE_OFF, s.topAside);
        assertEquals(BarContract.PHASE_FAILED, s.topPhase);
        assertNotNull(s.topReason);
        assertFalse(u.shown);
        // Off and on again, a new launcher: still off for this core run.
        u.top.setSpec(false);
        u.top.setSpec(true);
        u.top.onRendererGone();
        u.top.onRenderer(true);
        u.top.onFirstFrame();
        u.advance(10_000L);
        assertFalse(u.shown);
        assertEquals(BarContract.TOP_PULLDOWN_FAILED, state(u.top).topSupport);
    }

    @Test
    public void oneFailure_asideFor60s_thenBack() {
        Unit u = up();
        u.expandOpens = false;
        u.swipeOpens = false;
        u.top.openPullDown(700);
        // Both ways tried within about 2.3 s: the status bar service, then the replayed swipe.
        u.advance(3_000L);
        BarState s = state(u.top);
        assertEquals("one failure doesn't turn the band off", BarContract.TOP_OK, s.topSupport);
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, s.topAside);
        assertTrue("the window stays, aside", u.shown);
        assertFalse("BYD's own bar under it takes the touches", u.touchable);
        u.advance(BarTop.PULL_FAILED_ASIDE_MS - 3_000L);
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, state(u.top).topAside);
        u.advance(3_000L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        assertTrue(u.touchable);
        assertEquals(BarContract.TOP_OK, state(u.top).topSupport);
    }

    @Test
    public void oneFailure_noOpenWhileAside() {
        Unit u = up();
        u.expandOpens = false;
        u.top.openPullDown(700);
        u.advance(3_000L);
        int injected = u.injections;
        u.expandOpens = true;
        u.top.openPullDown(700);
        u.advance(3_000L);
        assertEquals("a band aside opens nothing", injected, u.injections);
        assertEquals(TopDumps.PULL_CLOSED, u.pull);
    }

    @Test
    public void twoFailuresInARow_off() {
        Unit u = up();
        u.expandOpens = false;
        u.swipeOpens = false;
        u.top.openPullDown(700);
        u.advance(3_000L);
        assertEquals(BarContract.TOP_OK, state(u.top).topSupport);
        u.advance(BarTop.PULL_FAILED_ASIDE_MS);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        u.top.openPullDown(700);
        u.advance(5_000L);
        BarState s = state(u.top);
        assertEquals(BarContract.TOP_PULLDOWN_FAILED, s.topSupport);
        assertEquals(BarContract.TOP_ASIDE_OFF, s.topAside);
        assertEquals(BarContract.PHASE_FAILED, s.topPhase);
        assertNotNull(s.topReason);
        assertFalse(u.shown);
    }

    @Test
    public void anOpenThatWorked_startsTheCountAgain() {
        Unit u = up();
        u.expandOpens = false;
        u.swipeOpens = false;
        u.top.openPullDown(700);
        u.advance(BarTop.PULL_FAILED_ASIDE_MS + 3_000L);
        // It works this time, and the panel closes.
        u.expandOpens = true;
        u.top.openPullDown(700);
        u.advance(1_000L);
        u.pull = TopDumps.PULL_CLOSED;
        u.advance(1_000L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        // A failure again: the first in a row, aside, not off.
        u.expandOpens = false;
        u.top.openPullDown(700);
        u.advance(5_000L);
        assertEquals(BarContract.TOP_OK, state(u.top).topSupport);
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, state(u.top).topAside);
        assertTrue(u.shown);
    }

    @Test
    public void lateLanding_startsTheCountAgain() {
        Unit u = up();
        u.expandOpens = false;
        u.swipeOpens = false;
        u.top.openPullDown(700);
        u.advance(3_000L);
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, state(u.top).topAside);
        // The panel lands about 1 s after the failure was marked: our open, late.
        u.pull = TopDumps.PULL_OPEN;
        u.advance(2_000L);
        u.pull = TopDumps.PULL_CLOSED;
        u.advance(1_000L);
        assertEquals("aside ends with the panel, not after 60 s", BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        // A failure again: the first in a row, aside, not off.
        u.top.openPullDown(700);
        u.advance(5_000L);
        BarState s = state(u.top);
        assertEquals("seen open between, so this is 1 of 2", BarContract.TOP_OK, s.topSupport);
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, s.topAside);
        assertTrue(u.shown);
        u.advance(BarTop.PULL_FAILED_ASIDE_MS);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
    }

    @Test
    public void bydsOwnOpenLateInTheAside_stillTurnsOff() {
        Unit u = up();
        u.expandOpens = false;
        u.swipeOpens = false;
        u.top.openPullDown(700);
        u.advance(3_000L);
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, state(u.top).topAside);
        // BYD's bar swiped just past the late window: not a late landing, count stays.
        u.advance(BarTop.PULL_LATE_MS);
        u.pull = TopDumps.PULL_OPEN;
        u.advance(2_000L);
        u.pull = TopDumps.PULL_CLOSED;
        u.advance(BarTop.PULL_FAILED_ASIDE_MS);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        u.top.openPullDown(700);
        u.advance(5_000L);
        BarState s = state(u.top);
        assertEquals(BarContract.TOP_PULLDOWN_FAILED, s.topSupport);
        assertEquals(BarContract.TOP_ASIDE_OFF, s.topAside);
        assertEquals(BarContract.PHASE_FAILED, s.topPhase);
        assertFalse(u.shown);
    }

    @Test
    public void pullDownReplay_waitsForTheBandsFingerUp() {
        Unit u = up();
        u.expandOpens = false;
        u.swipeOpens = true;
        // The launcher sees the swipe while the finger is still on the band.
        u.top.onTouch(MotionEvent.ACTION_DOWN);
        u.top.openPullDown(700);
        u.advance(3_000L);
        assertEquals("no replayed touch over the finger", 0, u.injections);
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, state(u.top).topAside);
        u.top.onTouch(MotionEvent.ACTION_UP);
        u.advance(1_000L);
        assertEquals(10, u.injections);
        assertEquals(TopDumps.PULL_OPEN, u.pull);
        assertEquals(BarContract.TOP_OK, state(u.top).topSupport);
        u.pull = TopDumps.PULL_CLOSED;
        u.advance(1_000L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
    }

    @Test
    public void pulldownOpens_bandAsideUntilClosed() {
        Unit u = up();
        u.top.openPullDown(700);
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, state(u.top).topAside);
        assertFalse(u.touchable);
        u.advance(2_000L);
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, state(u.top).topAside);
        // Closing: visible but not focusable for a moment (not a heads-up), then closed.
        u.pull = TopDumps.PULL_HEADS_UP;
        u.advance(1_000L);
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, state(u.top).topAside);
        u.pull = TopDumps.PULL_CLOSED;
        u.advance(300L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        assertTrue(u.touchable);
        assertEquals(BarContract.TOP_OK, state(u.top).topSupport);
    }

    @Test
    public void pulldownByReplay_untouchableForTheSwipe() {
        Unit u = up();
        u.expandOpens = false;
        u.swipeOpens = true;
        u.top.openPullDown(700);
        u.advance(5_000L);
        assertEquals(BarContract.TOP_OK, state(u.top).topSupport);
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, state(u.top).topAside);
        u.pull = TopDumps.PULL_CLOSED;
        u.advance(300L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
    }

    @Test
    public void cancelOnTop_readsPullAtOnce() {
        Unit u = up();
        u.reads.clear();
        u.top.onTouch(MotionEvent.ACTION_CANCEL);
        assertEquals(1, u.reads(u.pullWindow));
        // Android 13: the system took the swipe for its own shade; the band steps aside meanwhile.
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, state(u.top).topAside);
        assertFalse(u.touchable);
        u.pull = TopDumps.PULL_OPEN;
        u.advance(300L);
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, state(u.top).topAside);
        u.pull = TopDumps.PULL_CLOSED;
        u.advance(300L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
    }

    @Test
    public void cancelWithoutAShade_backAfterASecond() {
        Unit u = up();
        u.top.onTouch(MotionEvent.ACTION_CANCEL);
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, state(u.top).topAside);
        u.advance(BarTop.OPENING_MS + 300L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
    }

    @Test
    public void cancelOnAndroid10_isNoPullDown() {
        Unit u = up(android10());
        BarTop t = u.top;
        assertFalse("no sensor on Android 10: the band's own window hears the visibility", u.sensor);
        u.reads.clear();
        t.onTouch(MotionEvent.ACTION_DOWN);
        t.onTouch(MotionEvent.ACTION_CANCEL);
        assertEquals(2, u.reads(TopDumps.STATUS_BAR));
        assertEquals(BarContract.TOP_ASIDE_NONE, state(t).topAside);
    }

    @Test
    public void watchRates_1HzShown_250msWhilePull_noneWhenOff() {
        Unit u = up();
        u.reads.clear();
        u.advance(10_000L);
        int shown = u.reads(u.pullWindow);
        assertTrue("about 1 Hz while shown: " + shown, shown >= 9 && shown <= 11);
        assertEquals("BYD's overlays only where BYD's assistant is installed", 0, u.reads(BarTop.OVERLAY_PREFIX));

        // A pull-down open: every 250 ms while it is open and closing.
        u.pull = TopDumps.PULL_OPEN;
        u.top.onTouch(MotionEvent.ACTION_DOWN);
        u.reads.clear();
        u.advance(2_000L);
        int pulling = u.reads(u.pullWindow);
        assertTrue("4 Hz while the pull-down shows: " + pulling, pulling >= 7 && pulling <= 9);
        u.pull = TopDumps.PULL_CLOSED;
        u.advance(500L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);

        // Aside for the home or a fullscreen app: nothing read; nothing at all while off.
        u.top.onForeground(HOME, true, false);
        u.reads.clear();
        u.advance(10_000L);
        assertEquals(0, u.reads(u.pullWindow));
        u.top.onForeground(APP, false, false);
        u.advance(100L);
        u.top.setSpec(false);
        u.reads.clear();
        u.advance(60_000L);
        assertTrue("off: nothing read " + u.reads, u.reads.isEmpty());
        assertFalse(u.shown);
    }

    @Test
    public void watchesTheVoiceAssistantWhereItIsInstalled() {
        Unit u = new Unit();
        u.overlayInstalled = true;
        BarTop t = new BarTop(u);
        u.top = t;
        t.onScreen(true);
        t.onForeground(APP, false, false);
        t.onRenderer(true);
        t.setSpec(true);
        t.onTrusted(true);
        t.onFirstFrame();
        u.advance(3_000L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(t).topAside);
        u.overlayShown = true;
        u.advance(1_100L);
        assertEquals(BarContract.TOP_ASIDE_OVERLAY, state(t).topAside);
        assertFalse(u.touchable);
        u.overlayShown = false;
        u.advance(1_100L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(t).topAside);
    }

    @Test
    public void fullscreenBySensor_asideAndBack() {
        Unit u = up();
        u.topFullscreen = APP;
        u.topOwner = APP;
        u.top.onForeground(APP, false, true);
        assertEquals(BarContract.TOP_ASIDE_FULLSCREEN, state(u.top).topAside);
        // Its status bar back: the policy confirms before the band returns.
        u.topFullscreen = null;
        u.top.onForeground(APP, false, false);
        u.advance(BarTop.FULLSCREEN_CONFIRM_MS + 50L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
    }

    @Test
    public void fullscreenByWindowFlag_readAfterTheAppComes() {
        Unit u = up(android10());
        assertFalse(u.sensor);
        // Starting from another app: its window isn't up as it comes (the policy still names the last app's).
        u.topOwner = APP;
        u.top.onForeground(VIDEO, false, false);
        assertEquals("no flag yet: the band shows as the app comes", BarContract.TOP_ASIDE_NONE,
                state(u.top).topAside);
        u.topFullscreen = VIDEO;
        u.topOwner = VIDEO;
        u.advance(BarTop.FULLSCREEN_CHECKS_MS[0] + 50L);
        assertEquals(BarContract.TOP_ASIDE_FULLSCREEN, state(u.top).topAside);
        u.advance(BarTop.FULLSCREEN_CHECKS_MS[BarTop.FULLSCREEN_CHECKS_MS.length - 1]);
        assertEquals(BarContract.TOP_ASIDE_FULLSCREEN, state(u.top).topAside);
        // It leaves fullscreen without a visibility (Android 10 says nothing of a window's flag): the poll sees it.
        u.topFullscreen = null;
        u.advance(BarTop.FULLSCREEN_POLL_MS + 100L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
    }

    @Test
    public void fullscreenWithTheSensor_noPoll() {
        Unit u = up();
        u.topFullscreen = VIDEO;
        u.topOwner = VIDEO;
        u.top.onForeground(VIDEO, false, false);
        u.advance(BarTop.FULLSCREEN_CHECKS_MS[BarTop.FULLSCREEN_CHECKS_MS.length - 1] + 100L);
        assertEquals(BarContract.TOP_ASIDE_FULLSCREEN, state(u.top).topAside);
        u.reads.clear();
        u.advance(30_000L);
        assertEquals("the sensor tells when it leaves: no poll", 0, u.reads("displays"));
        u.topFullscreen = null;
        u.top.onForeground(VIDEO, false, true);
        u.top.onForeground(VIDEO, false, false);
        u.advance(BarTop.FULLSCREEN_CONFIRM_MS + 50L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
    }

    // ── projbands: over BYD's receivers whose strips are known ─────────────────────────────────────────────────

    @Test
    public void overAReceiver_theBandIsExactlyItsTopStrip() {
        // BYD's status bar a little taller than the framework's status_bar_height the receivers leave free
        Unit u = new Unit();
        u.status = TopDumps.rect(0, 0, 1920, 40);
        up(u);
        assertEquals("an ordinary app: the status bar's frame", "[0,0][1920,40]", TopDumps.describe(u.shownFrame));
        for (String receiver : new String[] {ProjectionApps.CARPLAY, ProjectionApps.ANDROID_AUTO,
                ProjectionApps.ANDROID_AUTO_SINK}) {
            u.top.onForeground(receiver, false, false);
            assertEquals(receiver, "[0,0][1920,36]", TopDumps.describe(u.shownFrame));
            assertEquals(receiver, 36, state(u.top).topBottom);
            assertEquals(receiver, BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
            assertTrue(receiver, u.touchable);
        }
        // An ordinary app again, and DiLink 5's receivers (their layout unknown): the status bar's frame
        for (String app : new String[] {APP, ProjectionApps.ANDROID_AUTO_DILINK5, ProjectionApps.CARPLAY_DILINK5}) {
            u.top.onForeground(app, false, false);
            assertEquals(app, "[0,0][1920,40]", TopDumps.describe(u.shownFrame));
        }
        // A status bar shorter than the strip: the band still fills the whole strip
        u.status = TopDumps.rect(0, 0, 1920, 30);
        u.top.onDisplayChanged();
        u.advance(3_000L);
        assertEquals("[0,0][1920,30]", TopDumps.describe(u.shownFrame));
        u.top.onForeground(ProjectionApps.CARPLAY, false, false);
        assertEquals("[0,0][1920,36]", TopDumps.describe(u.shownFrame));
        // The strip unreadable: the status bar's frame, as before
        u.statusStrip = 0;
        u.top.onForeground(APP, false, false);
        u.top.onForeground(ProjectionApps.CARPLAY, false, false);
        assertEquals("[0,0][1920,30]", TopDumps.describe(u.shownFrame));
        assertEquals("one window all along", 1, u.adds);
    }

    @Test
    public void aReceiverHidingTheStatusBar_keepsTheBand() {
        // Its picture never grows into the strip: the band stays over it, where an ordinary app's steps aside
        Unit u = up();
        u.topFullscreen = ProjectionApps.ANDROID_AUTO;
        u.topOwner = ProjectionApps.ANDROID_AUTO;
        u.top.onForeground(ProjectionApps.ANDROID_AUTO, false, true);
        u.advance(BarTop.FULLSCREEN_CHECKS_MS[BarTop.FULLSCREEN_CHECKS_MS.length - 1] + 100L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        assertTrue(u.shown);
        assertTrue(u.touchable);
        // BYD's status bar under the band is hidden: no pull-down opens from it, and none counts as failed
        u.top.openPullDown(400);
        u.advance(3_000L);
        assertEquals(0, u.injections);
        assertEquals(TopDumps.PULL_CLOSED, u.pull);
        assertEquals(BarContract.TOP_OK, state(u.top).topSupport);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        u.topFullscreen = VIDEO;
        u.topOwner = VIDEO;
        u.top.onForeground(VIDEO, false, true);
        assertEquals(BarContract.TOP_ASIDE_FULLSCREEN, state(u.top).topAside);
        // The strip unreadable: a receiver hiding the status bar is any app hiding it
        u.statusStrip = 0;
        u.topFullscreen = ProjectionApps.CARPLAY;
        u.topOwner = ProjectionApps.CARPLAY;
        u.top.onForeground(ProjectionApps.CARPLAY, false, true);
        assertEquals(BarContract.TOP_ASIDE_FULLSCREEN, state(u.top).topAside);
    }

    @Test
    public void selfCheckOverAReceiver_readsTheStatusBarsOwnFrameThenFitsTheStrip() {
        Unit u = new Unit();
        u.status = TopDumps.rect(0, 0, 1920, 40);
        BarTop t = new BarTop(u);
        u.top = t;
        t.onScreen(true);
        t.onForeground(ProjectionApps.CARPLAY, false, false);
        t.onRenderer(true);
        t.setSpec(true);
        t.onTrusted(true);
        t.onFirstFrame();
        u.advance(100L);
        assertEquals("checked on the status bar's own frame", "[0,0][1920,40]", TopDumps.describe(u.shownFrame));
        u.advance(3_000L);
        assertEquals("self-check: " + u.log, BarContract.TOP_OK, state(t).topSupport);
        assertEquals("[0,0][1920,36]", TopDumps.describe(u.shownFrame));
        assertEquals(BarContract.TOP_ASIDE_NONE, state(t).topAside);
    }

    @Test
    public void newAppsOwnVisibility_takenAtOnce_theLastAppsIgnored() {
        Unit u = up();
        // Core read who is in front as the visibility came: a new hint with a new app is that app's.
        u.top.onForeground(VIDEO, false, true);
        assertEquals(BarContract.TOP_ASIDE_FULLSCREEN, state(u.top).topAside);
        u.top.onForeground(HOME, true, true);
        assertEquals(BarContract.TOP_ASIDE_HOME, state(u.top).topAside);
        // The home hides the status bar too; the next app's task notice repeats that flag: not this app's.
        u.top.onForeground(APP, false, true);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        // Its own visibility then says the status bar shows: nothing changes.
        u.top.onForeground(APP, false, false);
        u.advance(BarTop.FULLSCREEN_CONFIRM_MS + 50L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
    }

    // ── Leaving our home for an app hiding the status bar by its window's flag (no visibility comes) ────────────

    /** The band over the home (aside), the home's own window hiding the status bar, on unit u. */
    private static void atHome(Unit u, boolean homeHint) {
        u.top.onForeground(HOME, true, homeHint);
        u.advance(1_000L);
        assertEquals(BarContract.TOP_ASIDE_HOME, state(u.top).topAside);
        u.topOwner = HOME;
        u.topFullscreen = HOME;
    }

    @Test
    public void windowFlagAppFromTheHome_bandNeverShows() {
        // Android 13: the sensor hears the home's window flag, so the visibility says hidden already and stays so.
        Unit u = up();
        atHome(u, true);
        long at = u.clock.now();
        u.top.onForeground(VIDEO, false, true);
        // Its window comes a moment later, hiding the status bar by its flag.
        u.advance(100L);
        u.topOwner = VIDEO;
        u.topFullscreen = VIDEO;
        u.advance(5_000L);
        assertEquals(BarContract.TOP_ASIDE_FULLSCREEN, state(u.top).topAside);
        assertFalse("never shown over it: " + timeline(u, at), u.showedSince(at));
    }

    @Test
    public void windowFlagAppFromTheHome_android10_bandNeverShows() {
        // Android 10: the band's window hears no window flag at all; the visibility says shown throughout.
        Unit u = up(android10());
        atHome(u, false);
        long at = u.clock.now();
        u.top.onForeground(VIDEO, false, false);
        u.advance(300L);
        u.topOwner = VIDEO;
        u.topFullscreen = VIDEO;
        u.advance(5_000L);
        assertEquals(BarContract.TOP_ASIDE_FULLSCREEN, state(u.top).topAside);
        assertFalse("never shown over it: " + timeline(u, at), u.showedSince(at));
    }

    @Test
    public void fromTheHome_appAlreadyUp_showsOnTheReadAtOnce() {
        Unit u = up();
        atHome(u, true);
        // It was running: its window is the policy's as it comes, and shows the status bar.
        u.topOwner = null;
        u.topFullscreen = null;
        u.top.onForeground(APP, false, true);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
    }

    @Test
    public void fromTheHome_ordinaryApp_showsOnTheFirstReadNamingIt() {
        Unit u = up();
        atHome(u, true);
        long at = u.clock.now();
        u.top.onForeground(APP, false, true);
        assertEquals("aside as for the home until a read names its window", BarContract.TOP_ASIDE_HOME,
                state(u.top).topAside);
        u.advance(250L);
        u.topOwner = APP;
        u.topFullscreen = null;
        u.advance(BarTop.LEAVE_WAIT_MS);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        // Read at about 400 ms: the read after its window came.
        long shown = u.shownAt(at) - at;
        assertTrue("shown " + shown + " ms after it came", shown >= 250L && shown <= BarTop.FULLSCREEN_CHECKS_MS[1]);
    }

    @Test
    public void fromTheHome_readsNeverNamingTheApp_showAtTheCap() {
        Unit u = up();
        atHome(u, true);
        // A translucent app, say: the policy keeps the home's window.
        long at = u.clock.now();
        u.reads.clear();
        u.top.onForeground(APP, false, true);
        u.advance(BarTop.LEAVE_WAIT_MS - 10L);
        assertEquals(BarContract.TOP_ASIDE_HOME, state(u.top).topAside);
        u.advance(20L);
        assertEquals("never away for nothing", BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        assertEquals("at once, ~150, ~400 and at the cap", 4, u.reads("displays"));
        assertEquals(BarTop.LEAVE_WAIT_MS, u.shownAt(at) - at);
    }

    @Test
    public void fromTheHome_unreadableDumps_showAtTheCap() {
        Unit u = up();
        atHome(u, true);
        u.displaysUnreadable = true;
        long at = u.clock.now();
        u.top.onForeground(APP, false, true);
        u.advance(BarTop.LEAVE_WAIT_MS + 10L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        assertEquals(BarTop.LEAVE_WAIT_MS, u.shownAt(at) - at);
    }

    @Test
    public void fromTheHome_coldStart_waitsPastItsSplashForItsWindow() {
        // Android 13 measured: a cold app's own window replaces its splash about 700 ms after its task comes.
        Unit u = up();
        atHome(u, true);
        u.splashOf = VIDEO;
        long at = u.clock.now();
        u.top.onForeground(VIDEO, false, true);
        u.advance(700L);
        assertEquals("its splash is still up: waiting", BarContract.TOP_ASIDE_HOME, state(u.top).topAside);
        u.splashOf = null;
        u.topOwner = VIDEO;
        u.topFullscreen = VIDEO;
        u.advance(BarTop.STARTING_READ_MS + 10L);
        assertEquals(BarContract.TOP_ASIDE_FULLSCREEN, state(u.top).topAside);
        assertFalse("never shown over it: " + timeline(u, at), u.showedSince(at));
    }

    @Test
    public void fromTheHome_coldStart_ordinaryApp_showsWithItsWindow() {
        Unit u = up();
        atHome(u, true);
        u.splashOf = APP;
        long at = u.clock.now();
        u.top.onForeground(APP, false, true);
        u.advance(800L);
        assertEquals(BarContract.TOP_ASIDE_HOME, state(u.top).topAside);
        u.splashOf = null;
        u.topOwner = APP;
        u.topFullscreen = null;
        u.advance(BarTop.STARTING_READ_MS + 10L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        assertTrue(u.shownAt(at) - at <= 800L + BarTop.STARTING_READ_MS);
    }

    @Test
    public void fromTheHome_splashThatStays_showsAtItsCap() {
        Unit u = up();
        atHome(u, true);
        u.splashOf = APP;
        long at = u.clock.now();
        u.top.onForeground(APP, false, true);
        u.advance(BarTop.LEAVE_STARTING_MS + 200L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        long shown = u.shownAt(at) - at;
        assertTrue("shown at " + shown, shown >= BarTop.LEAVE_STARTING_MS
                && shown <= BarTop.LEAVE_STARTING_MS + BarTop.STARTING_READ_MS);
    }

    @Test
    public void fromTheHome_backHomeWhileWaiting_staysForTheHome() {
        Unit u = up();
        atHome(u, true);
        u.top.onForeground(APP, false, true);
        u.advance(100L);
        u.top.onForeground(HOME, true, true);
        u.advance(5_000L);
        assertEquals(BarContract.TOP_ASIDE_HOME, state(u.top).topAside);
    }

    @Test
    public void fromTheHome_aSecondAppWhileWaiting_waitsForItsWindowToo() {
        Unit u = up();
        atHome(u, true);
        long at = u.clock.now();
        u.top.onForeground(APP, false, true);
        u.advance(100L);
        // A trampoline: another app comes before the first's window did; it hides the status bar by its flag.
        u.top.onForeground(VIDEO, false, true);
        u.advance(200L);
        u.topOwner = VIDEO;
        u.topFullscreen = VIDEO;
        u.advance(3_000L);
        assertEquals(BarContract.TOP_ASIDE_FULLSCREEN, state(u.top).topAside);
        assertFalse("never shown: " + timeline(u, at), u.showedSince(at));
    }

    // ── Android 13: the arriving app's visibility before its task ───────────────────────────────────────────────

    @Test
    public void visibilityJustBeforeTheTaskChange_isTheArrivingApps() {
        // Settings in front, the band up; a fullscreen app opens from it. Its visibility (the status bar hidden) comes
        // first, Settings still read in front; its task follows; its window a moment after.
        Unit u = up();
        u.topOwner = APP;
        long at = u.clock.now();
        u.top.onForeground(APP, false, true);
        assertEquals(BarContract.TOP_ASIDE_FULLSCREEN, state(u.top).topAside);
        u.advance(120L);
        u.top.onForeground(VIDEO, false, true);
        u.advance(150L);
        u.topOwner = VIDEO;
        u.topFullscreen = VIDEO;
        u.advance(3_000L);
        assertEquals(BarContract.TOP_ASIDE_FULLSCREEN, state(u.top).topAside);
        assertFalse("no flap: " + timeline(u, at), u.showedSince(at + 1L));
    }

    @Test
    public void visibilityLongBeforeTheTaskChange_staysTheLastApps() {
        Unit u = up();
        // The app in front itself went fullscreen; a while later another app comes, showing the status bar.
        u.top.onForeground(APP, false, true);
        u.advance(BarTop.VISIBILITY_AHEAD_MS + 300L);
        u.top.onForeground(VIDEO, false, true);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
    }

    // ── The main app's chips after a launcher (re)start ──────────────────────────────────────────────────────────

    @Test
    public void launcherDrawingTheBand_asksForTheChipsOncePerAttach() {
        Unit u = up();
        assertEquals("once the launcher draws the band", 1, u.feeds);
        // Aside and back, home and back: the same launcher, nothing to ask again.
        u.top.onForeground(HOME, true, false);
        u.advance(1_000L);
        u.top.onForeground(APP, false, false);
        u.advance(3_000L);
        assertEquals(1, u.feeds);
        // The launcher restarts: its new process has none of the chips until they change.
        u.top.onRendererGone();
        u.top.onRenderer(true);
        u.top.onTrusted(true);
        assertEquals("not before its first frame", 1, u.feeds);
        u.top.onFirstFrame();
        assertEquals(2, u.feeds);
        u.advance(5_000L);
        assertEquals(2, u.feeds);
    }

    @Test
    public void launcherDrawingTheBand_asksOnlyOnceTheScreenIsOn() {
        Unit u = up();
        u.top.onScreen(false);
        u.top.onRendererGone();
        u.top.onRenderer(true);
        u.top.onTrusted(true);
        u.top.onFirstFrame();
        u.advance(2_000L);
        assertEquals("the launcher draws nothing of the band while the screen is off", 1, u.feeds);
        u.top.onScreen(true);
        assertEquals(2, u.feeds);
    }

    @Test
    public void launcherDrawingTheBand_overTheHomeAsksToo() {
        // The launcher restarts with our home in front: the band is aside for it, and draws its data all the same.
        Unit u = up();
        u.top.onForeground(HOME, true, false);
        u.top.onRendererGone();
        u.top.onRenderer(true);
        u.top.onTrusted(true);
        u.top.onFirstFrame();
        assertEquals(BarContract.TOP_ASIDE_HOME, state(u.top).topAside);
        assertEquals(2, u.feeds);
    }

    @Test
    public void bandOff_neverAsks() {
        Unit u = new Unit();
        BarTop t = new BarTop(u);
        u.top = t;
        t.onScreen(true);
        t.onForeground(APP, false, false);
        t.onRenderer(true);
        t.setSpec(false);
        t.onFirstFrame();
        u.advance(10_000L);
        assertEquals(0, u.feeds);
    }

    private static String timeline(Unit u, long since) {
        StringBuilder b = new StringBuilder();
        for (long[] a : u.asides) {
            if (a[0] >= since) b.append('+').append(a[0] - since).append(':').append(a[1]).append(' ');
        }
        return b.toString();
    }

    @Test
    public void headsUpOverFullscreen_staysAside() {
        Unit u = up();
        u.topFullscreen = APP;
        u.topOwner = APP;
        u.top.onForeground(APP, false, true);
        assertEquals(BarContract.TOP_ASIDE_FULLSCREEN, state(u.top).topAside);
        // A heads-up over it: the status bar shows for it and the policy reads "not fullscreen" meanwhile.
        u.pull = TopDumps.PULL_HEADS_UP;
        u.top.onForeground(APP, false, false);
        u.advance(2_000L);
        assertEquals(BarContract.TOP_ASIDE_FULLSCREEN, state(u.top).topAside);
        u.pull = TopDumps.PULL_CLOSED;
        u.top.onForeground(APP, false, true);
        u.advance(2_000L);
        assertEquals(BarContract.TOP_ASIDE_FULLSCREEN, state(u.top).topAside);
    }

    @Test
    public void nativeScreenAndUnknownFront_aside() {
        Unit u = up();
        u.top.onNativeScreen(true);
        assertEquals(BarContract.TOP_ASIDE_NATIVE, state(u.top).topAside);
        u.top.onNativeScreen(false);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(u.top).topAside);
        u.top.onForeground(null, false, false);
        assertEquals("no front known: BYD's bar", BarContract.TOP_ASIDE_HOME, state(u.top).topAside);
    }

    @Test
    public void selfCheck_failsTowardBydsBar() {
        // No status bar frame.
        Unit u = new Unit();
        u.status = null;
        assertEquals(BarContract.TOP_NO_FRAME, checked(u).topSupport);
        // Android 14.
        u = new Unit();
        u.sdk = 34;
        assertEquals(BarContract.TOP_SDK, checked(u).topSupport);
        // No known pull-down window.
        u = new Unit();
        u.pullWindow = "SomethingElse";
        u.statusWindow = false;
        assertEquals(BarContract.TOP_NO_PULLDOWN, checked(u).topSupport);
        // The window refused.
        u = new Unit();
        u.refuseWindow = true;
        assertEquals(BarContract.TOP_NO_WINDOW, checked(u).topSupport);
        // Android 13, the surface's trust not taken.
        u = new Unit();
        u.trustedInInput = false;
        BarState s = checked(u);
        assertEquals(BarContract.TOP_NOT_TRUSTED, s.topSupport);
        assertFalse(u.shown);
        assertNotNull(s.topReason);
        assertEquals(BarContract.PHASE_FAILED, s.topPhase);
        // Android 12+: the trust call itself failed.
        u = new Unit();
        BarTop t = new BarTop(u);
        u.top = t;
        t.onScreen(true);
        t.onForeground(APP, false, false);
        t.onRenderer(true);
        t.setSpec(true);
        t.onTrusted(false);
        u.advance(3_000L);
        assertEquals(BarContract.TOP_NOT_TRUSTED, state(t).topSupport);
        assertFalse(u.shown);
    }

    @Test
    public void selfCheck_android10SkipsTheInputDump() {
        Unit u = new Unit();
        u.sdk = 29;
        u.pullWindow = TopDumps.STATUS_BAR;
        u.trustedInInput = false;
        BarState s = checked(u);
        assertEquals(BarContract.TOP_OK, s.topSupport);
        assertEquals(0, u.reads("input"));
    }

    @Test
    public void debugCover_showsWithoutALauncher() {
        Unit u = new Unit();
        BarTop t = new BarTop(u);
        u.top = t;
        t.onScreen(true);
        t.onForeground(APP, false, false);
        t.setDebugCover(true);
        t.onTrusted(true);
        u.advance(3_000L);
        assertEquals(BarContract.TOP_ASIDE_NONE, state(t).topAside);
        assertTrue(u.shown);
        assertTrue(u.cover);
        t.onForeground(HOME, true, false);
        assertFalse("the cover goes with the band", u.cover);
        t.setDebugCover(false);
        assertFalse(u.shown);
    }

    @Test
    public void wantsTheLauncherOnlyWhileTheBandCanRun() {
        Unit u = new Unit();
        BarTop t = new BarTop(u);
        u.top = t;
        assertFalse(t.wantsLauncher());
        t.setSpec(true);
        assertTrue(t.wantsLauncher());
        t.setSpec(false);
        assertFalse(t.wantsLauncher());
        u = up();
        u.top.openPullDown(1);
        u.expandOpens = false;
        u.pull = TopDumps.PULL_CLOSED;
        assertTrue(u.top.wantsLauncher());
    }

    private static BarState checked(Unit u) {
        BarTop t = new BarTop(u);
        u.top = t;
        t.onScreen(true);
        t.onForeground(APP, false, false);
        t.onRenderer(true);
        t.setSpec(true);
        if (u.shown) t.onTrusted(true);
        t.onFirstFrame();
        u.advance(5_000L);
        return state(t);
    }
}
