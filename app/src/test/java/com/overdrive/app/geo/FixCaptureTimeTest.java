package com.overdrive.app.geo;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * Some head units stamp GNSS fixes on the uptime clock, which stops in deep sleep, instead of the boot
 * clock. Read as boot-clock times after an overnight sleep, every live fix looks hours old.
 */
public class FixCaptureTimeTest {

    // A unit a day after boot that has slept 21 h of it.
    private static final long BOOT_NOW = 87_221_000L;
    private static final long SLEPT = 76_866_000L;
    private static final long UPTIME_NOW = BOOT_NOW - SLEPT;
    private static final long WALL_NOW = 1_790_000_000_000L;

    @Test
    public void aLiveFixStampedOnTheUptimeClockIsMovedOntoTheBootClock() {
        // Taken 0.8 s ago: 0.8 s on the uptime clock, 0.9 s by its own UTC time.
        long stamp = UPTIME_NOW - 800L;
        assertEquals(87_220_200L,
                FixCaptureTime.onBootClock("gps", stamp, WALL_NOW - 900L, BOOT_NOW, SLEPT, WALL_NOW));
    }

    @Test
    public void aNetworkFixIsNeverMoved() {
        long stamp = UPTIME_NOW - 800L;
        assertEquals(stamp,
                FixCaptureTime.onBootClock("network", stamp, WALL_NOW - 900L, BOOT_NOW, SLEPT, WALL_NOW));
    }

    @Test
    public void aBootClockStampIsKept() {
        long stamp = BOOT_NOW - 800L;
        assertEquals(stamp, FixCaptureTime.onBootClock("gps", stamp, WALL_NOW - 800L, BOOT_NOW, SLEPT, WALL_NOW));
    }

    @Test
    public void aFixFromBeforeTheSleepStaysOld() {
        // 20 s of awake time ago on the uptime clock, but its UTC time says it was taken before the sleep.
        long stamp = UPTIME_NOW - 20_000L;
        long fixUtc = WALL_NOW - SLEPT - 20_000L;
        assertEquals(stamp, FixCaptureTime.onBootClock("gps", stamp, fixUtc, BOOT_NOW, SLEPT, WALL_NOW));
    }

    @Test
    public void aBootClockStampSoonAfterAShortSleepIsKept() {
        // Slept 21 s since boot; a boot-clock fix 20 s old reads 1 s ahead on the uptime clock.
        long boot = 1_000_000L;
        long wall = 1_790_000_000_000L;
        long stamp = boot - 20_000L;
        assertEquals(stamp, FixCaptureTime.onBootClock("gps", stamp, wall - 20_000L, boot, 21_000L, wall));
    }

    @Test
    public void aBootClockStampAfterALongSleepIsKeptWhenTheClockIsAhead() {
        // Slept 60 s since boot; the wall clock runs 5 s ahead of the fix's UTC time.
        long boot = 1_000_000L;
        long wall = 1_790_000_000_000L;
        long stamp = boot - 20_000L;
        assertEquals(stamp, FixCaptureTime.onBootClock("gps", stamp, wall - 25_000L, boot, 60_000L, wall));
    }

    @Test
    public void anOldBootClockSeedIsKeptWhenTheClockIsBehind() {
        // Slept 60 s since boot; a seed fix 58 s old, with the wall clock 28 s behind GNSS time.
        long boot = 1_000_000L;
        long wall = 1_790_000_000_000L;
        long stamp = boot - 58_000L;
        assertEquals(stamp, FixCaptureTime.onBootClock("gps", stamp, wall - 30_000L, boot, 60_000L, wall));
    }

    @Test
    public void aFixWithoutAStampOrUtcTimeIsLeftToTheCaller() {
        assertEquals(0L, FixCaptureTime.onBootClock("gps", 0L, WALL_NOW - 900L, BOOT_NOW, SLEPT, WALL_NOW));
        long stamp = UPTIME_NOW - 800L;
        assertEquals(stamp, FixCaptureTime.onBootClock("gps", stamp, 0L, BOOT_NOW, SLEPT, WALL_NOW));
    }

    @Test
    public void theSleepTotalMovesOnlyWithARealSleep() {
        // The boot and uptime clocks are read one after the other, so their difference wobbles by a millisecond.
        assertEquals(SLEPT, FixCaptureTime.nextSlept(SLEPT, SLEPT + 1L));
        assertEquals(SLEPT, FixCaptureTime.nextSlept(SLEPT, SLEPT - 1L));
        assertEquals(SLEPT + 300_000L, FixCaptureTime.nextSlept(SLEPT, SLEPT + 300_000L));
        assertEquals(SLEPT, FixCaptureTime.nextSlept(-1L, SLEPT));
    }

    @Test
    public void bothDirectReadersOfTheFixStampGoThroughIt() throws Exception {
        String sidecar = read("app/src/main/java/com/overdrive/app/services/LocationSidecarService.java");
        assertTrue(sidecar.contains("FixCaptureTime.onBootClock(location.getProvider(), ern / 1_000_000L, fixUtcRaw)"));
        String map = read("app/src/main/java/com/overdrive/app/navmap/RoadSenseMapActivity.kt");
        assertTrue(map.contains("FixCaptureTime.onBootClock(loc.provider, capRaw, loc.time)"));
    }

    private static String read(String relative) throws Exception {
        Path p = Paths.get(relative);
        if (!Files.exists(p)) p = Paths.get("..").resolve(relative);
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
}
