package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CarWritesTest {
    private final CarWrites writes = new CarWrites();

    @Test
    public void nothingWasSent() {
        assertEquals("nothing", writes.since(60_000L, 100_000L));
    }

    @Test
    public void theNewestComesFirstWithItsAge() {
        writes.note("setAcWindLevel", 0, 10_000L, 0, 3);
        writes.note(null, 0x4FC00010, 40_000L, 1);
        writes.note("CAN 2b4", 0, 41_000L);
        assertEquals("CAN 2b4 1 s before, 0x4FC00010(1) 2 s before, setAcWindLevel(0 3) 32 s before", writes.since(600_000L, 42_000L));
    }

    @Test
    public void olderOnesAreLeftOut() {
        writes.note("setAcWindLevel", 0, 10_000L, 0, 3);
        writes.note("setAcCycleMode", 0, 90_000L, 1);
        assertEquals("setAcCycleMode(1) 10 s before", writes.since(60_000L, 100_000L));
        assertEquals("nothing", writes.since(5_000L, 100_000L));
    }

    @Test
    public void oneThatRepeatsTakesOnePlace() {
        writes.note("setAcWindLevel", 0, 1_000L, 0, 3);
        for (int i = 0; i < 500; i++) writes.note("setIALColor", 0, 2_000L + i * 10L, 1, i, 0);
        assertEquals("setIALColor(1 499 0) x500 1 s before, setAcWindLevel(0 3) 7 s before", writes.since(60_000L, 8_000L));
        writes.note("setAcWindLevel", 0, 9_000L, 0, 4);
        assertEquals("setAcWindLevel(0 4) x2 1 s before, setIALColor(1 499 0) x500 3 s before", writes.since(60_000L, 10_000L));
    }

    @Test
    public void twoFeaturesAreTwo() {
        writes.note(null, 1, 1_000L, 5);
        writes.note(null, 2, 1_000L, 5);
        writes.note(null, 1, 2_000L, 6);
        assertEquals("0x1(6) x2 0 s before, 0x2(5) 1 s before", writes.since(60_000L, 2_000L));
    }

    @Test
    public void theOldestMakesRoom() {
        for (int i = 0; i < CarWrites.KEPT + 3; i++) writes.note("set" + i, 0, 1_000L * i, i);
        String all = writes.since(600_000L, 60_000L);
        assertEquals(CarWrites.KEPT, all.split(" before").length);
        assertTrue(all, all.startsWith("set" + (CarWrites.KEPT + 2) + "("));
        assertTrue(all, all.contains("set3(3)") && !all.contains("set2(2)"));
        writes.note("set0", 0, 61_000L, 9);
        assertTrue("it counts from one again", writes.since(5_000L, 61_000L).equals("set0(9) 0 s before"));
    }

    @Test
    public void manyArgumentsAreCut() {
        writes.note("setAll", 0, 1_000L, 1, 2, 3, 4, 5, 6, 7);
        assertEquals("setAll(1 2 3 4 ..) 1 s before", writes.since(60_000L, 2_000L));
    }

    @Test
    public void readsAreNotKept() {
        writes.method("getAcDefrostState", 1);
        writes.method("isOnline", 1);
        writes.method("hasFeature", 1);
        assertEquals("nothing", writes.since(60_000L, CarWrites.clock()));
        writes.method("setAcDefrostState", 0, 1);
        writes.method("voiceCtlMoonRoof", 1);
        assertTrue(writes.since(60_000L, CarWrites.clock()).startsWith("voiceCtlMoonRoof(1) 0 s before, setAcDefrostState(0 1) "));
    }
}
