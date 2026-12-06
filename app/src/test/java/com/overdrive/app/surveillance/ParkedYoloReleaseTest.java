package com.overdrive.app.surveillance;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/**
 * With ACC off and sentry disarmed (a safe location, sentry off) the YOLO interpreter used to
 * stay loaded indefinitely: the idle check only unloaded it with ACC on. It now unloads after
 * the same 5 minutes, and the existing arm path reloads it.
 */
public class ParkedYoloReleaseTest {

    private static final String ENGINE =
            "app/src/main/java/com/overdrive/app/surveillance/SurveillanceEngineGpu.java";
    private static final long FIVE_MIN = 5 * 60_000L;

    @Test
    public void parkedIdleExpiresAfterFiveMinutes() {
        assertFalse(SurveillanceEngineGpu.parkedYoloIdleExpired(1_000L, 1_000L + FIVE_MIN - 1));
        assertTrue(SurveillanceEngineGpu.parkedYoloIdleExpired(1_000L, 1_000L + FIVE_MIN));
    }

    @Test
    public void anArmedEngineNeverExpires() {
        assertFalse(SurveillanceEngineGpu.parkedYoloIdleExpired(0L, 10 * FIVE_MIN));
    }

    @Test
    public void disarmStampsArmClearsAndTheParkedCloseUsesTheArmReload() throws IOException {
        String src = read();
        String disable = after(src, "private void disableLocked() {", 500);
        assertTrue(disable.contains("if (active || yoloIdleSinceMs == 0L) {"));
        assertTrue(disable.contains("yoloIdleSinceMs = android.os.SystemClock.elapsedRealtime();"));
        // A detector loaded at boot while parked (sentry never armed) starts its idle window here.
        String schedule = after(src, "private void scheduleYoloIdleCheck(long delayMs) {", 500);
        assertTrue(schedule.contains("if (!active && yoloIdleSinceMs == 0L) {"));
        String arm = after(src, "private void ensureYoloForArm(boolean preloadTried) {", 300);
        assertTrue(arm.contains("yoloIdleSinceMs = 0L;"));
        String tick = after(src, "private void yoloIdleCheckTick() {", 3000);
        assertTrue(tick.contains("if (parkedYoloIdleExpired(yoloIdleSinceMs, now)) {"));
        int parked = tick.indexOf("if (parkedYoloIdleExpired(");
        String close = tick.substring(parked, parked + 700);
        assertTrue(close.contains("det.close();"));
        assertTrue("arm reload must see the parked close", close.contains("yoloClosedForDrive = true;"));
    }

    private static String after(String src, String marker, int length) {
        int i = src.indexOf(marker);
        assertTrue("missing " + marker, i >= 0);
        return src.substring(i, Math.min(src.length(), i + length));
    }

    private static String read() throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(ENGINE);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(ENGINE.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate " + ENGINE);
    }
}
