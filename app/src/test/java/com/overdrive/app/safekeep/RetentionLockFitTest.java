package com.overdrive.app.safekeep;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/** Room checks for locking an event's clips together (lock-clips): all or none. */
public class RetentionLockFitTest {

    private static final long MB = 1L << 20;
    private static final long GB = 1L << 30;
    private static final long BIG = 64 * GB;
    private static final String CAM = "/rec/cam_20261201_143200.mp4";
    private static final String DVR = "/rec/dvr_20261201_143206.mp4";
    private static final String REC = "recordings";
    private static final String SURV = "surveillance";

    @Test
    public void bothFilesFit() {
        assertEquals(Arrays.asList(0, 1), fit(new long[]{60 * MB, 25 * MB}, cats(REC, REC), none(2), 0,
                map(), BIG, map(REC, 1024 * MB)));
        // A limit of 0 means unknown: only the global cap applies.
        assertEquals(Arrays.asList(0, 1), fit(new long[]{60 * MB, 25 * MB}, cats(REC, REC), none(2), 0,
                map(), BIG, map(REC, 0)));
    }

    @Test
    public void globalCapFitsOnlyOne() {
        // 30 MB already locked, quota 100 MB: the 60 MB clip fits, the 25 MB one no longer does.
        assertEquals(Collections.singletonList(0), fit(new long[]{60 * MB, 25 * MB}, cats(REC, REC), none(2),
                30 * MB, map(REC, 30 * MB), 100 * MB, map()));
    }

    @Test
    public void categoryShareFitsOnlyOne() {
        // Locks may hold half of the 200 MB recordings limit; 20 MB is locked there already.
        assertEquals(Collections.singletonList(0), fit(new long[]{60 * MB, 25 * MB}, cats(REC, REC), none(2),
                20 * MB, map(REC, 20 * MB), BIG, map(REC, 200 * MB)));
    }

    @Test
    public void eventAndDashcamClipsAreCheckedInTheirOwnCategories() {
        String event = Retention.categoryOf("event_20261201_143200.mp4");
        String dashcam = Retention.categoryOf("dvr_p_20261201_143203.mp4");
        assertEquals(SURV, event);
        assertEquals(REC, dashcam);
        Map<String, Long> limits = map(SURV, 100 * MB, REC, 100 * MB);
        // Surveillance is nearly at its 50 MB share; recordings bytes are counted on their own.
        assertEquals(Collections.singletonList(1), fit(new long[]{20 * MB, 30 * MB}, cats(event, dashcam),
                none(2), 40 * MB, map(SURV, 40 * MB), BIG, limits));
        assertEquals(Arrays.asList(0, 1), fit(new long[]{20 * MB, 30 * MB}, cats(event, dashcam),
                none(2), 0, map(), BIG, limits));
    }

    @Test
    public void alreadyLockedFileAddsNothing() {
        // The 60 MB 360 clip is part of the 90 MB already locked: the 10 MB dashcam clip still fits.
        assertEquals(Collections.singletonList(1), fit(new long[]{60 * MB, 10 * MB}, cats(REC, REC),
                new boolean[]{true, false}, 90 * MB, map(REC, 90 * MB), 100 * MB, map(REC, 1024 * MB)));
        // Not tried again even when it would fit a second time, so it never takes the other's room.
        assertEquals(Collections.singletonList(1), fit(new long[]{10 * MB, 10 * MB}, cats(REC, REC),
                new boolean[]{true, false}, 85 * MB, map(REC, 85 * MB), 100 * MB, map()));
    }

    @Test
    public void exactLimitsStillFit() {
        // Same comparisons as addLock: reaching the quota, or exactly half the category limit, is allowed.
        assertEquals(Arrays.asList(0, 1), fit(new long[]{60 * MB, 40 * MB}, cats(REC, REC), none(2), 0,
                map(), 100 * MB, map()));
        assertEquals(Arrays.asList(0, 1), fit(new long[]{60 * MB, 40 * MB}, cats(REC, REC), none(2), 0,
                map(), 1024 * MB, map(REC, 200 * MB)));
    }

    @Test
    public void noneFit() {
        assertEquals(Collections.emptyList(), fit(new long[]{60 * MB, 25 * MB}, cats(REC, REC), none(2),
                45 * MB, map(REC, 45 * MB), 50 * MB, map()));
    }

    @Test
    public void requestOrderWinsSoThe360ClipIsKeptFirst() {
        // Either clip alone fits, both do not: the first one named is kept.
        assertEquals(Collections.singletonList(0), fit(new long[]{60 * MB, 50 * MB}, cats(REC, REC), none(2),
                0, map(), 100 * MB, map()));
        assertEquals(Collections.singletonList(0), fit(new long[]{50 * MB, 60 * MB}, cats(REC, REC), none(2),
                0, map(), 100 * MB, map()));
        // Greedy: a later, smaller clip is still tried after one that did not fit.
        assertEquals(Arrays.asList(0, 2), fit(new long[]{80 * MB, 30 * MB, 15 * MB}, cats(REC, REC, REC),
                none(3), 0, map(), 100 * MB, map()));
    }

    // addLocks on a real Retention: none of these cases reaches saveLocks (LOCKS_FILE is a ScratchRoot path).

    @Test
    public void refusedRequestLocksNothing() {
        Retention r = new Retention();
        List<Integer> fits = new ArrayList<>();
        List<Integer> already = new ArrayList<>();
        // Two 5 GB clips against the default 8 GB quota: refused before any lock or save.
        assertEquals("lock_quota", r.addLocks(Arrays.asList(CAM, DVR), new long[]{5 * GB, 5 * GB},
                new long[]{0, 0}, fits, already));
        assertEquals(Collections.singletonList(0), fits);
        assertEquals(Collections.emptyList(), already);
        assertFalse(r.isLocked(new File(CAM)));
        assertFalse(r.isLocked(new File(DVR)));
        assertEquals(0, r.lockedBytes());
    }

    @Test
    public void lockedClipsAreReportedAndNotLockedAgain() throws Exception {
        Retention r = new Retention();
        lockDirectly(r, CAM, 6 * GB);
        List<Integer> fits = new ArrayList<>();
        List<Integer> already = new ArrayList<>();
        // Everything is locked already: success with nothing to save, not lock_quota.
        assertNull(r.addLocks(Collections.singletonList(CAM), new long[]{6 * GB}, new long[]{0}, fits, already));
        assertEquals(Collections.emptyList(), fits);
        assertEquals(Collections.singletonList(0), already);
        // The 360 clip is kept, the 3 GB dashcam clip no longer fits: the "partly kept" refusal.
        fits.clear();
        already.clear();
        assertEquals("lock_quota", r.addLocks(Arrays.asList(CAM, DVR), new long[]{6 * GB, 3 * GB},
                new long[]{0, 0}, fits, already));
        assertEquals(Collections.emptyList(), fits);
        assertEquals(Collections.singletonList(0), already);
        assertFalse(r.isLocked(new File(DVR)));
    }

    @Test
    public void eventClipsCountAgainstLocksInTheirOwnCategory() throws Exception {
        Retention r = new Retention();
        lockDirectly(r, "/surv/event_20261130_090000.mp4", 1536 * MB);
        List<Integer> fits = new ArrayList<>();
        List<Integer> already = new ArrayList<>();
        // Locks may hold 2 GB of each 4 GB limit; surveillance holds 1.5 GB already, recordings none.
        List<String> paths = Arrays.asList("/surv/event_20261201_143200.mp4", "/rec/dvr_p_20261201_143203.mp4");
        assertEquals("lock_quota", r.addLocks(paths, new long[]{GB, 512 * MB}, new long[]{4 * GB, 4 * GB},
                fits, already));
        assertEquals(Collections.singletonList(1), fits);
        assertEquals(Collections.emptyList(), already);
    }

    /** Puts a lock in memory only, as a previous session would have loaded it. */
    @SuppressWarnings("unchecked")
    private static void lockDirectly(Retention r, String path, long size) throws Exception {
        Field locks = Retention.class.getDeclaredField("locks");
        locks.setAccessible(true);
        Constructor<?> entry = Class.forName(Retention.class.getName() + "$Entry")
                .getDeclaredConstructor(long.class, long.class);
        entry.setAccessible(true);
        ((Map<String, Object>) locks.get(r)).put(path, entry.newInstance(size, 0L));
    }

    private static List<Integer> fit(long[] sizes, String[] categories, boolean[] alreadyLocked, long lockedTotal,
                                     Map<String, Long> lockedByCategory, long cap, Map<String, Long> limits) {
        return Retention.fit(sizes, categories, alreadyLocked, lockedTotal, lockedByCategory, cap, limits);
    }

    private static String[] cats(String... c) {
        return c;
    }

    private static boolean[] none(int n) {
        return new boolean[n];
    }

    private static Map<String, Long> map(Object... kv) {
        Map<String, Long> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], ((Number) kv[i + 1]).longValue());
        return m;
    }
}
