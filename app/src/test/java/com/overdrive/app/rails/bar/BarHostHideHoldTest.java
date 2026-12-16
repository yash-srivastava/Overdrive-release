package com.overdrive.app.rails.bar;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * BYD's bar held hidden for a feature ({@link BarHost#holdBydBarHidden}): it stays hidden across a launcher death and
 * comes back under our band once the launcher draws again; releasing the hold brings BYD's bar back, after BYD's camera
 * view like every write to it (#2013); and a hold never outlives our bar for good.
 *
 * <p>The decisions are driven here the way {@link BarHost} drives them, through the real {@link BydHideHolds} and
 * {@link BarBydDefer}; the source checks below pin BarHost to that wiring.
 */
public class BarHostHideHoldTest {
    private static final long T0 = 1_000_000L;
    private static final long SETTLE = BarNativeScreens.SETTLE_MS;

    // ── BarHost's BYD bar funnel, as a script ────────────────────────────────────────────────────────────────────

    private final BydHideHolds holds = new BydHideHolds();
    private final BarBydDefer defer = new BarBydDefer();
    private final List<String> writes = new ArrayList<>();
    private boolean ourBarUp;
    private boolean hiddenForHold;
    private boolean launcherThere = true;
    private boolean flushPosted;

    /** restoreByd: kept hidden while held and ours is only away, else restored; both wait for BYD's camera view. */
    private void restoreByd(String why, long at) {
        if (holds.keepsHidden(true, true, launcherThere, true)) {
            hiddenForHold = true;
            applyByd(why, at);
            return;
        }
        hiddenForHold = false;
        if (defer.defer(BarBydDefer.RESTORE, why, T0 + at) == BarBydDefer.GO) writes.add("restore: " + why);
    }

    /** applyByd: our band, or with ours away and the hold on, hidden with no band. */
    private void applyByd(String why, long at) {
        if (defer.defer(BarBydDefer.APPLY, why, T0 + at) == BarBydDefer.GO) writes.add(applied() + ": " + why);
    }

    private String applied() {
        return hiddenForHold ? "hidden, no band" : "band";
    }

    /** A look at BYD's camera view; the flush it posts runs after it, as bydFlush. */
    private void look(boolean held, long at) {
        if (defer.update(held, false, T0 + at)) flushPosted = true;
        if (!flushPosted) return;
        flushPosted = false;
        int kind = defer.take();
        if (kind == BarBydDefer.NONE) return;
        boolean restore = kind == BarBydDefer.RESTORE || !ourBarUp;
        if (restore && holds.keepsHidden(true, true, launcherThere, true)) {
            hiddenForHold = !ourBarUp;
            writes.add(applied() + ": " + defer.takenWhy());
        } else if (restore) {
            hiddenForHold = false;
            writes.add("restore: " + defer.takenWhy());
        } else {
            writes.add(applied() + ": " + defer.takenWhy());
        }
    }

    private void barUp(long at) {
        ourBarUp = true;
        hiddenForHold = false;
        applyByd("bar up", at);
    }

    private void launcherDies(long at) {
        ourBarUp = false;
        restoreByd("launcher died", at);
    }

    // ── Behaviour ────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void heldItStaysHiddenAcrossALauncherDeathAndOursComesBackOverIt() {
        barUp(0);
        holds.set("kiosk", true);
        launcherDies(1_000);
        assertEquals("hidden, no band: launcher died", last());
        barUp(5_000);
        assertEquals("band: bar up", last());
        // Without the hold, the same death brings BYD's bar back.
        holds.set("kiosk", false);
        launcherDies(9_000);
        assertEquals("restore: launcher died", last());
    }

    @Test
    public void aDeathUnderBydsCameraViewWaitsAndThenStaysHidden() {
        barUp(0);
        holds.set("kiosk", true);
        look(true, 1_000); // R: BYD's camera view holds every write
        launcherDies(1_200);
        assertEquals("nothing written under the camera view", 1, writes.size());
        look(true, 4_000);
        look(false, 6_000); // the view closed
        look(false, 6_000 + SETTLE);
        assertEquals("hidden, no band: launcher died", last());
    }

    @Test
    public void releasingTheHoldRestoresBydsBarAfterTheCameraView() {
        barUp(0);
        holds.set("kiosk", true);
        launcherDies(1_000);
        int before = writes.size();
        look(true, 2_000); // BYD's camera view comes up
        holds.set("kiosk", false);
        restoreByd("hide hold released", 2_500);
        assertEquals("waits for the camera view", before, writes.size());
        look(false, 7_000);
        look(false, 7_000 + SETTLE);
        assertEquals("restore: hide hold released", last());
        assertFalse(hiddenForHold);
    }

    @Test
    public void aHoldNeverOutlivesOurBarForGood() {
        holds.set("kiosk", true);
        assertTrue(holds.keepsHidden(true, true, true, true));
        assertFalse("bar turned off", holds.keepsHidden(false, true, true, true));
        assertFalse("not supported here", holds.keepsHidden(true, false, true, true));
        assertFalse("launcher removed or off", holds.keepsHidden(true, true, false, true));
        assertFalse("OverDrive removed", holds.keepsHidden(true, true, true, false));
        barUp(0);
        launcherThere = false;
        ourBarUp = false;
        restoreByd("launcher removed or disabled", 1_000);
        assertEquals("restore: launcher removed or disabled", last());
    }

    @Test
    public void holdsAreCountedPerOwner() {
        assertFalse(holds.any());
        assertNull(holds.describe());
        assertTrue(holds.set("kiosk", true));
        assertFalse(holds.set("kiosk", true));
        assertTrue(holds.set("service", true));
        assertEquals("kiosk, service", holds.describe());
        assertTrue(holds.set("kiosk", false));
        assertTrue(holds.any());
        assertTrue(holds.set("service", false));
        assertFalse(holds.any());
        assertFalse(holds.set("", true));
        assertFalse(holds.set(null, true));
    }

    private String last() {
        return writes.isEmpty() ? "" : writes.get(writes.size() - 1);
    }

    // ── BarHost's wiring ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void barHostKeepsBydsBarHiddenOnlyThroughItsGates() throws IOException {
        String src = read("app/src/main/java/com/overdrive/app/rails/bar/BarHost.java");
        // Every restore decides first, then waits like any write.
        assertOrdered(body(src, "private void restoreByd(String why) {"),
                "if (keepBydHidden()) {", "hideBydForHold(why);", "return;",
                "bydWaits(BarBydDefer.RESTORE, why)", "byd.restore(why, display);");
        assertOrdered(body(src, "private void hideBydForHold(String why) {"),
                "hiddenForHold = true;", "applyByd(why);");
        // Hidden with ours away: no band and no park; while held, hidden even in cover mode.
        assertOrdered(body(src, "private boolean applyBydNow() {"),
                "boolean away = hiddenForHold;", "autoHidden || away ? 0 :", "HIDE_HOLDS.any() && !s.hideByd",
                "s.hideByd = true;", "byd.apply(s, band, parked && !autoHidden && !away, display);");
        // Ours coming back takes over; the waiting write after the camera view keeps the hold too.
        assertTrue(body(src, "private void bringUp() {").contains("hiddenForHold = false;"));
        assertOrdered(body(src, "private final Runnable bydFlush = () -> {"),
                "if (restore && keepBydHidden()) {", "applyBydNow();", "} else if (restore) {",
                "byd.restore(why, display);");
        // Gone for good: the bar off or unsupported, the launcher or OverDrive removed.
        String keep = body(src, "private boolean keepBydHidden() {");
        assertTrue(keep.contains("spec.enabled && spec.bandPx > 0"));
        assertTrue(keep.contains("platform == BarContract.PLATFORM_OK"));
        assertTrue(keep.contains("launcherEnabled()"));
        assertTrue(keep.contains("installed(com.overdrive.rails.RailsContract.CORE_PACKAGE)"));
        // Releasing restores through the same gate; core stopping still restores at once.
        assertTrue(body(src, "private void hideHoldChanged() {").contains("restoreByd(owners != null"));
        assertOrdered(body(src, "private void end(String why) {"),
                "stopFrontWatch();", "byd.restore(\"core stopping (\" + why + \")\", display);");
        // With no renderer the app in front comes from the tracker, so BYD's camera view still holds writes back.
        assertOrdered(body(src, "private void updateFrontWatch() {"),
                "hiddenForHold && renderer == null", "ForegroundTracker.addListener(l);");
        assertTrue(body(src, "private void onFrontWithoutRenderer(@Nullable String pkg) {")
                .contains("evaluateNativeHold(\"front\");"));
    }

    // ── Source helpers (as BarHostBydWritesContractTest) ─────────────────────────────────────────────────────────

    private static String body(String src, String declaration) {
        int from = src.indexOf("    " + declaration);
        assertTrue("not found: " + declaration, from >= 0);
        int end = from + declaration.length();
        int next = src.length();
        for (int i = src.indexOf("\n    ", end); i >= 0; i = src.indexOf("\n    ", i + 1)) {
            if (src.charAt(i + 5) != ' ' && src.startsWith("}", i + 5)) {
                next = i;
                break;
            }
        }
        return src.substring(from, next);
    }

    private static void assertOrdered(String source, String... needles) {
        int cursor = -1;
        for (String needle : needles) {
            int next = source.indexOf(needle, cursor + 1);
            assertTrue("missing or out of order: " + needle, next > cursor);
            cursor = next;
        }
    }

    private static String read(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate " + relativePath);
    }
}
