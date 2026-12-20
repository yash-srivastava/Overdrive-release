package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * seat-levels: a front seat offers a third heating or cooling level only once the car proved it, and keeps the proof
 * across core's restarts; a seat with two levels never gains a third.
 */
public class SeatTopLevelsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void everySeatHasTwoLevelsUntilProven() {
        SeatTopLevels tops = new SeatTopLevels(null);
        for (int position = 1; position <= 2; position++) {
            assertEquals(SeatTopLevels.USUAL, tops.top(position, true));
            assertEquals(SeatTopLevels.USUAL, tops.top(position, false));
        }
    }

    @Test
    public void aProofIsPerSeatAndFunction() {
        SeatTopLevels tops = new SeatTopLevels(null);
        assertTrue(tops.prove(1, true));
        assertFalse(tops.prove(1, true)); // not news the second time
        assertEquals(SeatTopLevels.THIRD, tops.top(1, true));
        assertEquals(SeatTopLevels.USUAL, tops.top(1, false));
        assertEquals(SeatTopLevels.USUAL, tops.top(2, true));
        assertEquals(SeatTopLevels.USUAL, tops.top(2, false));
    }

    @Test
    public void rearSeatsAndNonsenseAreNeverProven() {
        SeatTopLevels tops = new SeatTopLevels(null);
        assertFalse(tops.prove(3, true));
        assertFalse(tops.prove(0, false));
        assertEquals(SeatTopLevels.USUAL, tops.top(3, true));
        assertEquals(SeatTopLevels.USUAL, tops.top(-1, false));
    }

    @Test
    public void aProofOutlivesARestart() throws Exception {
        File file = new File(tmp.getRoot(), "seats/top-levels.json");
        SeatTopLevels before = new SeatTopLevels(file);
        before.prove(2, false);
        before.prove(1, true);
        assertTrue(file.isFile());
        SeatTopLevels after = new SeatTopLevels(file);
        assertEquals(SeatTopLevels.THIRD, after.top(2, false));
        assertEquals(SeatTopLevels.THIRD, after.top(1, true));
        assertEquals(SeatTopLevels.USUAL, after.top(1, false));
        assertEquals(SeatTopLevels.USUAL, after.top(2, true));
    }

    @Test
    public void anUnreadableFileProvesNothing() throws Exception {
        File file = tmp.newFile("top-levels.json");
        Files.write(file.toPath(), "not json".getBytes(StandardCharsets.UTF_8));
        SeatTopLevels tops = new SeatTopLevels(file);
        assertEquals(SeatTopLevels.USUAL, tops.top(1, true));
        assertEquals(SeatTopLevels.USUAL, tops.top(2, false));
    }

    @Test
    public void bydsHeatingValuesAreLevels() {
        // 1 off, 2 low, 3 high, 4 BYD's SEAT_HEATING_LEVEL3 (a seat's third level)
        assertEquals(0, SeatTopLevels.heatLevel(1));
        assertEquals(1, SeatTopLevels.heatLevel(2));
        assertEquals(2, SeatTopLevels.heatLevel(3));
        assertEquals(3, SeatTopLevels.heatLevel(4));
        // anything else is no level: 0 unpopulated, 5 and 6 are setter codes, 65535 not available
        assertEquals(-1, SeatTopLevels.heatLevel(0));
        assertEquals(-1, SeatTopLevels.heatLevel(5));
        assertEquals(-1, SeatTopLevels.heatLevel(6));
        assertEquals(-1, SeatTopLevels.heatLevel(65535));
        assertEquals(-1, SeatTopLevels.heatLevel(-2147482645));
    }

    @Test
    public void aSeatReadingItsThirdHeatingLevelHasAHeater() {
        assertEquals(Boolean.TRUE, BydDataCollector.seatHeatSupportFromRead(4, false));
        assertEquals(null, BydDataCollector.seatHeatSupportFromRead(5, true));
    }
}
