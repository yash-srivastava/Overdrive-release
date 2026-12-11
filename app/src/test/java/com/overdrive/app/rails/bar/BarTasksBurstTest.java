package com.overdrive.app.rails.bar;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The task notices' bursts: the first notice of one is read soon (the top band knows a new app in front at once), its
 * end once it has gone quiet. Android 13 sends notices for most of a second while some apps open.
 */
public class BarTasksBurstTest {

    @Test
    public void firstNoticeOfABurst_isReadSoon_theRestAtItsEnd() {
        BarTasks.Burst b = new BarTasks.Burst();
        assertTrue(b.notice(1_000L));
        // The burst goes on for 900 ms: no other early read.
        for (long t = 1_050L; t <= 1_900L; t += 50L) assertFalse(b.notice(t));
        assertArrayEquals(new long[] {980L, 19L}, b.end(1_980L));
        // The next notice starts the next burst.
        assertTrue(b.notice(5_000L));
    }

    @Test
    public void firstReadComesLongBeforeAnEndingBurstsRead() {
        // As it was, a burst over 900 ms was read 80 ms after its last notice; now its first is read 20 ms on.
        assertTrue(BarTasks.FIRST_READ_MS < BarTasks.COALESCE_MS);
        assertTrue(BarTasks.FIRST_READ_MS <= 30L);
    }
}
