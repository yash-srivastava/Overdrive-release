package com.overdrive.app.rails.bar;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * {@link BarHost} writes to BYD's bar (display 0's overscan, policy_control) only through the gate that waits while
 * BYD's camera view holds the bar away ({@link BarBydDefer}): every caller (bar up, auto-hide, the step-aside for R or
 * BYD's screen, park/unpark, visibility, the launcher dying or hanging, turned off, heal, density, repair) goes through
 * applyByd/restoreByd. The only direct writes left: core stopping, power off, and a repair already refused under BYD's
 * view.
 */
public class BarHostBydWritesContractTest {

    @Test
    public void everyWriteToBydsBarGoesThroughTheGate() throws IOException {
        String src = read("app/src/main/java/com/overdrive/app/rails/bar/BarHost.java");

        assertEquals("one place applies", 1, count(src, "byd.apply("));
        assertEquals("private boolean applyBydNow() {", enclosing(src, src.indexOf("byd.apply(")));

        Set<String> restorers = new HashSet<>(Arrays.asList(
                "private void restoreByd(String why) {",
                "private final Runnable bydFlush = () -> {",
                "private void end(String why) {", // core stopping: the host is going away
                "private void watchPackages() {", // power off
                "private BarRepair repairNow(int flags) {")); // refused under BYD's view, below
        for (int i = src.indexOf("byd.restore("); i >= 0; i = src.indexOf("byd.restore(", i + 1)) {
            String method = enclosing(src, i);
            assertTrue("byd.restore( in " + method, restorers.contains(method));
        }

        Set<String> nowCallers = new HashSet<>(Arrays.asList(
                "private boolean applyByd(String why) {",
                "private final Runnable bydFlush = () -> {",
                "private void heal(boolean periodic) {")); // after bydWaits, below
        for (int i = src.indexOf("applyBydNow();"); i >= 0; i = src.indexOf("applyBydNow();", i + 1)) {
            String method = enclosing(src, i);
            assertTrue("applyBydNow() in " + method, nowCallers.contains(method));
        }
        for (int i = src.indexOf("return applyBydNow();"); i >= 0; i = src.indexOf("return applyBydNow();", i + 1)) {
            assertEquals("private boolean applyByd(String why) {", enclosing(src, i));
        }
        assertFalse("no caller left without a reason", src.contains("applyByd()"));

        assertOrdered(body(src, "private boolean applyByd(String why) {"),
                "bydWaits(BarBydDefer.APPLY, why)", "return applyBydNow();");
        assertOrdered(body(src, "private void restoreByd(String why) {"),
                "bydWaits(BarBydDefer.RESTORE, why)", "byd.restore(why, display);");
        assertOrdered(body(src, "private void heal(boolean periodic) {"),
                "bydWaits(BarBydDefer.APPLY, ", "applyBydNow();");
        assertOrdered(body(src, "private BarRepair repairNow(int flags) {"),
                "if (bydDefer.held())", "byd.restore(\"repair\", display);");
    }

    @Test
    public void theRestorePathsWaitToo() throws IOException {
        String src = read("app/src/main/java/com/overdrive/app/rails/bar/BarHost.java");
        // The launcher dying or hanging, a renderer gone, turned off: bringDown restores through the gate.
        assertTrue(body(src, "private void bringDown(String why) {").contains("restoreByd(why);"));
        assertTrue(body(src, "private void onRendererDied(IBinder b) {").contains("bringDown(\"launcher died\")"));
        assertTrue(body(src, "private void suspend(String why) {").contains("bringDown(why)"));
        assertTrue(body(src, "private void launcherPackageChanged(boolean removed, String why) {")
                .contains("restoreByd(why);"));
        assertTrue(body(src, "private final Runnable graceExpired = new Runnable() {")
                .contains("restoreByd(\"no launcher after start\");"));
    }

    @Test
    public void theHoldFeedsTheGateAndTheWaitingWriteGoesAfterTheLook() throws IOException {
        String src = read("app/src/main/java/com/overdrive/app/rails/bar/BarHost.java");
        assertOrdered(body(src, "private boolean evaluateNativeHold(String why) {"),
                "nativeHold.update(reasons, now)",
                "bydDefer.update(held, reverseFresh, now)",
                "state.post(bydFlush)");
        // No parking (two writes) while BYD's camera view holds the bar away.
        assertTrue(body(src, "private boolean parkWanted() {").contains("if (bydDefer.held()) return false;"));
        // The step-aside still moves the bar's own windows at once: only BYD's writes wait.
        assertOrdered(body(src, "private void setAutoHidden(boolean want, String why) {"),
                "autoHidden = want;", "applyByd(why);", "if (!want) layoutBar();", "publishAndSend();");
    }

    @Test
    public void theCoverWritesNothingAndTheReturnKeepsThePark() throws IOException {
        String src = read("app/src/main/java/com/overdrive/app/rails/bar/BarHost.java");
        // lv2-reverse: the cover over BYD's bar is our own window only; it never touches display 0.
        String cover = body(src, "private void updateCover() {");
        assertFalse(cover.contains("applyByd"));
        assertFalse(cover.contains("byd.apply("));
        assertFalse(cover.contains("byd.restore("));
        assertFalse(cover.contains("BarSystem.setOverscan"));
        assertFalse(cover.contains("BarSystem.globalPut"));
        // Back after BYD's screen, BYD's bar still parked as before: parked it stays before the band is applied, so
        // that write finds nothing to change (lv2-reverseshown: and so within the hold, nothing written since).
        assertOrdered(body(src, "private void setAutoHidden(boolean want, String why) {"),
                "if (!want && parkKept()) {", "parked = true;", "cancelPark();", "applyByd(why);",
                "updateCover();", "publishAndSend();");
        assertOrdered(body(src, "private boolean parkKept() {"), "if (byd == null || !byd.parked) return false;",
                "if (bydDefer.held()) return true;", "byd.bandInForce == parkBand(apps.foreground)", "parkWanted()");
        // (projbands: the park band is the margin for every app but a receiver whose strips are known, whose margin is
        // nothing until BYD's bar is parked in its strip)
        assertOrdered(body(src, "private int parkBand(@Nullable String pkg) {"),
                "if (strip > 0) return ProjectionApps.receiverParkBand(strip, bydNavPx());", "return marginFor(pkg);");
        // While it covers, the band window keeps the band's frame instead of shrinking to the edge strip.
        assertTrue(body(src, "private void layoutBar() {")
                .contains("boolean edge = autoHidden && !revealed && !coverOn && !nativeHold.held();"));
        // In R its touches stop at the band window (none reaches the view or BYD's bar under it); never with our bar
        // down.
        assertTrue(cover.contains("BarNativeScreens.swallows("));
        assertTrue(body(src, "private void layoutBar() {").contains("bandTouchable(nativeMode, coverSwallows)"));
        assertTrue(body(src, "private void bringDown(String why) {").contains("windows.setCover(BarContract.SURFACE_BAR, false, false)"));
    }

    @Test
    public void shownOverBydsScreenOurBarMovesNothingOfBydsAndKeepsThePark() throws IOException {
        String src = read("app/src/main/java/com/overdrive/app/rails/bar/BarHost.java");
        // lv2-reverseshown: where BYD's bar shows in our band, the held auto-hide keeps (or brings back) our bar
        // instead of sliding it away; only with nothing of BYD's in the band does it step aside.
        assertOrdered(body(src, "private void updateAutoHideNow() {"), "if (nativeHold.held()) {",
                "decideMode(SystemClock.uptimeMillis()) == BarNativeScreens.MODE_SHOWN",
                "if (autoHidden) setAutoHidden(false, \"shown over BYD's screen\");", "return;",
                "setAutoHidden(true, \"steps aside for BYD's screen: \"");
        // Nothing parks or unparks while the hold is on, the band and margin don't follow the app in front, and a
        // visibility under BYD's screen unparks nothing: BYD's bar stays exactly as it was.
        assertOrdered(body(src, "private void updatePark() {"), "if (bydDefer.held()) {", "return;", "parkWanted()");
        assertOrdered(body(src, "private void followFront() {"), "if (bydDefer.held()) return;", "applyByd(");
        assertTrue(body(src, "private void onSystemUi(int visibility) {")
                .contains("if (parked && !autoHidden && !bydDefer.held()) onParkedVisibility(visibility);"));
        assertTrue(body(src, "private final Runnable parkUnconfirmed = () -> {").contains("if (bydDefer.held()) {"));
        assertTrue(body(src, "private void onTasksChanged() {").contains("followFront();"));
        // The mode, the plain cover kept or dropped, and a tap held off are our own windows only: no display write.
        for (String m : new String[] {"private int decideMode(long now) {",
                "private boolean keepCoverOnly(String why) {", "private void dropCoverOnly(String why) {",
                "private void onTapHeld(int id) {"}) {
            String b = body(src, m);
            assertFalse(m, b.contains("applyByd"));
            assertFalse(m, b.contains("byd.apply("));
            assertFalse(m, b.contains("byd.restore("));
            assertFalse(m, b.contains("BarSystem.setOverscan"));
            assertFalse(m, b.contains("BarSystem.globalPut"));
        }
        // After the hold the park is kept before the write that waited goes (posted), so that write finds nothing.
        assertOrdered(body(src, "private boolean evaluateNativeHold(String why) {"), "state.post(bydFlush)",
                "if (!held) afterHold();");
        assertOrdered(body(src, "private void afterHold() {"), "if (!parked && parkKept()) {", "parked = true;",
                "followFront();");
        // The line after the hold is said after the write, and says so when there was nothing to change.
        assertOrdered(body(src, "private final Runnable bydFlush = () -> {"), "byd.wroteLast = false;",
                "applyBydNow();", "!byd.wroteLast ? \"needed no write\"", "log.info(line);");
    }

    @Test
    public void ourBarGoingOverBydsScreenLeavesThePlainCoverTillBydsBarIsBack() throws IOException {
        String src = read("app/src/main/java/com/overdrive/app/rails/bar/BarHost.java");
        // lv2-reverseshown: the launcher dead, hung or gone in the hold: the band window stays plain (its surface gone)
        // instead of going, while BYD's restore waits for the view; it goes once BYD's bar is back.
        String down = body(src, "private void bringDown(String why) {");
        assertOrdered(down, "restoreByd(why);", "if (windowUp && keepCoverOnly(why)) return;",
                "ui.postDelayed(removeWindows, REMOVE_AFTER_RESTORE_MS);");
        assertOrdered(body(src, "private boolean keepCoverOnly(String why) {"), "!bydDefer.waiting()",
                "windows.setSurfaceShown(BarContract.SURFACE_BAR, false);",
                "windows.setCover(BarContract.SURFACE_BAR, true, swallow);");
        assertTrue(body(src, "private final Runnable bydFlush = () -> {")
                .contains("if (coverOnly && !byd.shownInBand()) dropCoverOnly(\"BYD's bar is back\");"));
        assertTrue(body(src, "private void dropCoverOnly(String why) {")
                .contains("ui.postDelayed(removeWindows, REMOVE_AFTER_RESTORE_MS);"));
        // A launcher back meanwhile draws into that same window (a new surface), so BYD's bar never shows between.
        assertOrdered(body(src, "private void showFreshBar() {"), "boolean keep = coverOnly;",
                "windows.setSurfaceShown(BarContract.SURFACE_BAR, true);", "windows.removeBottom();");
        // The climate panel: refused over BYD's screen in R and with our bar away; a tap held off is counted for the
        // launcher only with our bar shown.
        assertTrue(body(src, "private void onExpanded(boolean open) {")
                .contains("BarNativeScreens.sheetAllowed(held, nativeMode, reverse)"));
        assertOrdered(body(src, "private void onTapHeld(int id) {"),
                "if (nativeMode != BarNativeScreens.MODE_SHOWN) return;", "heldTaps++;", "publishAndSend();");
        assertTrue(body(src, "private void publish() {").contains("s.heldTaps = heldTaps;"));
        assertTrue(body(src, "private void publish() {").contains("s.nativeMode = nativeMode;"));
        assertTrue(body(src, "private int decideMode(long now) {").contains("publishAndSend();"));
    }

    // ── Source helpers ───────────────────────────────────────────────────────────────────────────────────────────

    /** The declaration (at four spaces' indent) that holds {@code index}, trimmed. */
    private static String enclosing(String src, int index) {
        int lineStart = src.lastIndexOf('\n', index);
        while (lineStart > 0) {
            int prev = src.lastIndexOf('\n', lineStart - 1);
            String line = src.substring(prev + 1, lineStart);
            if (line.startsWith("    ") && !line.startsWith("     ") && line.trim().endsWith("{")
                    && !line.trim().startsWith("//") && !line.trim().startsWith("*")) {
                return line.trim();
            }
            lineStart = prev;
        }
        return "";
    }

    /** From {@code declaration} to the next declaration at the same indent. */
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

    private static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) n++;
        return n;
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
