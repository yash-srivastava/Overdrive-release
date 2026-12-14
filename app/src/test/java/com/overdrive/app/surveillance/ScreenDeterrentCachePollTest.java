package com.overdrive.app.surveillance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** The settings poll runs every second only while the deterrent is on, or on DiLink 5. */
public class ScreenDeterrentCachePollTest {

    @Test
    public void pollsEverySecondOnlyWhenSomethingReadsTheCache() {
        assertEquals(1_000L, ScreenDeterrent.cachePollDelayMs(true, false));
        assertEquals(1_000L, ScreenDeterrent.cachePollDelayMs(true, true));
        assertEquals(1_000L, ScreenDeterrent.cachePollDelayMs(false, true));
        assertEquals(ScreenDeterrent.HOT_CACHE_IDLE_POLL_MS, ScreenDeterrent.cachePollDelayMs(false, false));
        assertEquals(10_000L, ScreenDeterrent.HOT_CACHE_IDLE_POLL_MS);
    }

    @Test
    public void thePollReschedulesItselfAndAUiEnableSpeedsItUp() throws Exception {
        String src = source();
        assertFalse(src.contains("scheduleWithFixedDelay("));
        int ctor = src.indexOf("private ScreenDeterrent() {");
        assertTrue(ctor > 0 && src.indexOf("scheduleCachePoll(0);", ctor) > ctor);
        String poll = between(src, "private void pollHotCache() {", "static long cachePollDelayMs(");
        // One lock around refresh and reschedule; even a failed refresh schedules the next poll.
        int lock = poll.indexOf("synchronized (cachePollLock) {");
        int refresh = poll.indexOf("refreshHotCacheFromDisk();");
        int fin = poll.indexOf("} finally {");
        assertTrue(lock >= 0 && lock < refresh && refresh < fin
                && fin < poll.indexOf("scheduleCachePoll(cachePollDelayMs(hotCacheEnabled,"));
        // reset() goes through the same locked path instead of a bare refresh.
        String reset = between(src, "public void reset() {", "// ── fire()");
        assertTrue(reset.contains("pollHotCache();") && !reset.contains("refreshHotCacheFromDisk();"));
        String schedule = between(src, "private void scheduleCachePoll(long delayMs) {", "private void refreshHotCacheFromDisk() {");
        assertTrue(schedule.contains("synchronized (cachePollLock)")
                && schedule.contains("cachePoll.cancel(false)")
                && schedule.contains("cacheScheduler.schedule(this::pollHotCache, delayMs,"));
    }

    private static String between(String text, String start, String end) {
        int a = text.indexOf(start);
        int b = text.indexOf(end, a);
        assertTrue("missing " + start, a >= 0);
        assertTrue("missing " + end, b > a);
        return text.substring(a, b);
    }

    private static String source() throws Exception {
        String rel = "src/main/java/com/overdrive/app/surveillance/ScreenDeterrent.java";
        for (Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath(); dir != null; dir = dir.getParent()) {
            for (Path p : new Path[] {dir.resolve(rel), dir.resolve("app").resolve(rel)}) {
                if (Files.isRegularFile(p)) return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("source not found");
    }
}
