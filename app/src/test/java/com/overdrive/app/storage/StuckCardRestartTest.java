package com.overdrive.app.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

public class StuckCardRestartTest {
    private static final long NOW = 1_798_000_000_000L, MINUTE = 60_000L, DAY = 24 * 60 * MINUTE;

    @Test
    public void onlyOnAndroid10DiLink3() {
        assertTrue(StuckCardRestart.supported("DiLink3.0", "DiLink3.0", 29));
        assertFalse(StuckCardRestart.supported("DiLink3.0", "DiLink3.0", 33));
        assertFalse(StuckCardRestart.supported("DiLink4.0", "DiLink4.0", 29));
        assertFalse(StuckCardRestart.supported("sdk_gphone", "emulator", 29));
    }

    @Test
    public void theCarHasToBeOffForTenMinutesInARow() {
        StuckCardRestart r = new StuckCardRestart();
        assertFalse(r.offLongEnough(true, 0));
        assertFalse(r.offLongEnough(true, 10 * MINUTE - 1));
        assertTrue(r.offLongEnough(true, 10 * MINUTE));
        assertFalse(r.offLongEnough(false, 11 * MINUTE));
        assertFalse(r.offLongEnough(true, 12 * MINUTE));
        assertFalse(r.offLongEnough(true, 21 * MINUTE));
        assertTrue(r.offLongEnough(true, 22 * MINUTE));
    }

    @Test
    public void theCardIsTestedOnceAnHourAndAtEveryPark() {
        StuckCardRestart r = new StuckCardRestart();
        r.offLongEnough(true, 0);
        assertTrue(r.testDue(10 * MINUTE));
        assertFalse(r.testDue(69 * MINUTE));
        assertTrue(r.testDue(70 * MINUTE));
        r.offLongEnough(false, 71 * MINUTE);
        assertTrue(r.testDue(82 * MINUTE));
    }

    @Test
    public void onceADayWhateverTheClockSays() throws Exception {
        assertEquals(Arrays.asList("note " + NOW, "tell", "restart"), run(0, true, true, true));
        assertEquals(Collections.emptyList(), run(NOW - DAY + 1, true, true, true));
        assertEquals(Collections.emptyList(), run(NOW + 60 * MINUTE, true, true, true));
        assertEquals(3, run(NOW + 900 * DAY, true, true, true).size());
    }

    @Test
    public void nothingWithoutAReasonOrAMemory() throws Exception {
        assertEquals(Collections.emptyList(), run(0, true, false));
        assertEquals(Collections.singletonList("note " + NOW), run(0, false, true, true));
    }

    @Test
    public void aDriverWhoComesBackCallsItOffAndTheDayStaysFree() throws Exception {
        assertEquals(Arrays.asList("note " + NOW, "tell", "note 5"), run(5, true, true, false));
    }

    /** What happens, in order; {@code may} answers one after the other. */
    private static List<String> run(long last, boolean saved, Boolean... may) throws Exception {
        List<String> done = new ArrayList<>();
        ArrayDeque<Boolean> answers = new ArrayDeque<>(Arrays.asList(may));
        boolean restarted = StuckCardRestart.run(answers::poll, last, NOW, at -> {
            done.add("note " + at);
            return saved;
        }, () -> done.add("tell"), 0, () -> done.add("restart"));
        assertEquals(done.contains("restart"), restarted);
        return done;
    }
}
