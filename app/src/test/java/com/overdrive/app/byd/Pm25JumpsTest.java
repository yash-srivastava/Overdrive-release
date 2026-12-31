package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** #2806: a log line when the cabin's PM2.5 jumps, and one when it is back. */
public class Pm25JumpsTest {
    private static final int NONE = BydVehicleData.UNAVAILABLE;
    private final Pm25Jumps jumps = new Pm25Jumps();
    private int asked;

    private String read(int inside, int outside, long s, String climate) {
        return jumps.onRead(inside, outside, s * 1000L, climate, () -> {
            asked++;
            return "purify 1";
        });
    }

    private String read(int inside, long s) {
        return read(inside, 10, s, "fan 2");
    }

    @Test
    public void aJumpSaysFromWhereHowFastAndWhatWasOn() {
        assertNull(read(6, 0));
        assertNull(read(8, 15));
        assertEquals("PM2.5 jumped: inside 8 -> 412 in 15 s, outside 10; climate: fan 2; purify 1", read(412, 30));
        assertEquals(1, asked);
    }

    @Test
    public void whileItStaysHighNothingMoreIsSaidUntilItIsBack() {
        read(8, 0);
        assertNotNull(read(300, 15));
        assertNull(read(500, 30));
        assertNull(read(160, 45));
        assertNull("not back yet", read(90, 60));
        assertEquals("PM2.5 is back: inside 9 after 60 s, highest 500, outside 10; climate: fan 2; purify 1", read(9, 75));
        assertNull(read(9, 90));
        assertNotNull("and the next one again", read(200, 105));
    }

    @Test
    public void theLastChangeOfTheClimateIsTold() {
        read(6, 10, 0, "fan 1, fresh air");
        read(6, 10, 15, "fan 1, fresh air");
        read(6, 10, 30, "fan 5, recirculated");
        assertEquals("PM2.5 jumped: inside 6 -> 200 in 40 s, outside 10; climate: fan 5, recirculated (40 s before: fan 1, fresh air); purify 1",
                read(200, 10, 70, "fan 5, recirculated"));
    }

    @Test
    public void highFromTheStartIsNoJump() {
        assertEquals("PM2.5 is high at the first read: inside 200, outside none; climate: fan 2; purify 1", read(200, NONE, 0, "fan 2"));
        assertNull(read(210, 15));
    }

    @Test
    public void aReadingThatIsNotThereChangesNothing() {
        read(6, 0);
        assertNull(read(NONE, 15));
        assertEquals("PM2.5 jumped: inside 6 -> 400 in 30 s, outside 10; climate: fan 2; purify 1", read(400, 30));
        assertNull(read(NONE, 45));
        assertNotNull(read(5, 60));
    }

    @Test
    public void ordinaryAirAsksForNothing() {
        for (int i = 0; i < 1000; i++) assertNull(read(i % 140, i * 15L));
        assertEquals(0, asked);
    }

    @Test
    public void aReadingThatFlapsAllDayDoesNotFillTheLog() {
        int lines = 0;
        for (int i = 0; i < 2000; i++) if (read(i % 2 == 0 ? 5 : 400, i * 15L) != null) lines++;
        assertEquals(Pm25Jumps.MOST, lines);
    }
}
