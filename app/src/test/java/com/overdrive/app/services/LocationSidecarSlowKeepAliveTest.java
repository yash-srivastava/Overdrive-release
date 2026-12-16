package com.overdrive.app.services;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * With the car off the head unit disables the GPS provider, so the sidecar's 1 s keep-alive only re-sends the
 * same position. It slows to SLOW_SEND_MS once no GPS fix has come for a while and the provider reads off,
 * and goes back to 1 s on every daemon start, on the provider coming back and on a failed write.
 */
public class LocationSidecarSlowKeepAliveTest {

    private static final String SRC = "app/src/main/java/com/overdrive/app/services/LocationSidecarService.java";

    @Test
    public void slowsOnlyAfterAQuietSpellAndOutsideTheGrace() {
        long t = 1_000_000L;
        long quiet = LocationSidecarService.SLOW_AFTER_QUIET_MS;
        assertFalse(LocationSidecarService.quietLongEnough(t, t - quiet, 0L));
        assertTrue(LocationSidecarService.quietLongEnough(t, t - quiet - 1, 0L));
        assertTrue(LocationSidecarService.quietLongEnough(t, 0L, 0L));  // no GPS fix since start
        // A re-arm (daemon start, provider back, failed write) keeps 1 s until it runs out.
        assertFalse(LocationSidecarService.quietLongEnough(t, 0L, t + 1));
        assertTrue(LocationSidecarService.quietLongEnough(t, 0L, t));
    }

    @Test
    public void theSlowPeriodStaysUnderTheDaemonTimeouts() {
        // SurveillanceIpcServer drops a silent client after 30 s; GpsMonitor calls a fix stale after 30 s.
        assertTrue(LocationSidecarService.SLOW_SEND_MS * 2 < 30_000L);
        assertTrue(LocationSidecarService.FAST_GRACE_MS >= 3 * LocationSidecarService.SLOW_SEND_MS);
    }

    @Test
    public void theSenderSlowsOnlyWithTheProviderOffAndRearms() throws Exception {
        String src = flat(read(SRC));
        String slow = body(src, "private boolean slowKeepAlive(long now) {");
        assertTrue(slow.contains("!locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)"));
        // One provider read per SLOW_SEND_MS at most, and an error means 1 s.
        assertTrue(slow.contains("if (now - providerReadAtMs >= SLOW_SEND_MS || now < providerReadAtMs) {"));
        assertTrue(slow.contains("} catch (Exception e) { gpsProviderOff = false; }"));
        assertTrue(src.contains("handler.postDelayed(this, slow ? SLOW_SEND_MS : 1000);"));
        // The last-known poll is skipped while slow: the provider is off, it has nothing new.
        assertTrue(src.contains("if (callbacksStale && !slow && permissionGranted && locationManager != null) {"));
        // A daemon start or the provider back sends at once on a fresh socket (the old one may point at
        // the dead daemon, and Safe Location needs a fix before Sentry can arm at home).
        assertTrue(body(src, "public int onStartCommand(Intent intent, int flags, int startId) {")
                .contains("rearmFastSends(0);"));
        assertTrue(body(src, "public void onProviderEnabled(String provider) {").contains("rearmFastSends(0);"));
        String rearm = body(src, "private void rearmFastSends(long sendInMs) {");
        assertTrue(rearm.contains("if (sendInMs == 0) closeIpcSocket();"));
        assertTrue(rearm.indexOf("closeIpcSocket()") < rearm.indexOf("h.postDelayed(sender, sendInMs);"));
        // Every write failure (refused connect, failed write) brings the next pass to 1 s.
        String write = body(src, "private void writeGpsWithReconnect(byte[] payload, boolean allowReconnect) {");
        assertTrue(write.split("rearmFastSends\\(1000\\);", -1).length == 4);
    }

    private static String body(String src, String opening) {
        int start = src.indexOf(opening);
        assertTrue("missing " + opening, start >= 0);
        int depth = 0;
        for (int i = src.indexOf('{', start); i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '{') depth++;
            if (c == '}' && --depth == 0) return src.substring(start, i + 1);
        }
        throw new AssertionError("unbalanced " + opening);
    }

    /** Whitespace runs as one space, so the checks do not depend on line breaks or indentation. */
    private static String flat(String s) {
        return s.replaceAll("\\s+", " ");
    }

    private static String read(String relative) throws Exception {
        Path p = Paths.get(relative);
        if (!Files.exists(p)) p = Paths.get("..").resolve(relative);
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
}
