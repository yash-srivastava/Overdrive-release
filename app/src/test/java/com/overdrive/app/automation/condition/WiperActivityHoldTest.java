package com.overdrive.app.automation.condition;

import static org.junit.Assert.assertEquals;

import com.overdrive.app.byd.BydVehicleData;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** Wipers Active turns on at the first stroke and off only once the wipers have been still for 30 s. */
public class WiperActivityHoldTest {

    private long now;
    private final WiperActivityHold hold = new WiperActivityHold(() -> now);

    private int read(long atMs, int raw) {
        now = atMs;
        return hold.next(raw);
    }

    @Test
    public void wipersThatNeverMovedReadStill() {
        assertEquals(0, read(0, 0));
        assertEquals(0, read(60_000, 0));
    }

    @Test
    public void theFirstStrokeReadsActiveAtOnce() {
        assertEquals(0, read(0, 0));
        assertEquals(1, read(500, 1));
    }

    @Test
    public void thePauseBetweenStrokesStillReadsActive() {
        assertEquals(1, read(0, 1));
        assertEquals(1, read(1_500, 0));
        assertEquals(1, read(15_000, 0));
        assertEquals(1, read(29_999, 0));
    }

    @Test
    public void thirtySecondsStillAfterTheLastActiveReadReadsStill() {
        assertEquals(1, read(10_000, 1));
        assertEquals(1, read(39_500, 0));
        assertEquals(0, read(40_000, 0));
    }

    @Test
    public void aStrokeAfterTheWipersStoppedReadsActiveAtOnce() {
        read(0, 1);
        assertEquals(0, read(30_000, 0));
        assertEquals(1, read(30_500, 1));
    }

    @Test
    public void anUnavailableReadPassesThroughAndKeepsTheHold() {
        read(0, 1);
        assertEquals(BydVehicleData.UNAVAILABLE, read(1_000, BydVehicleData.UNAVAILABLE));
        assertEquals(1, read(2_000, 0));
        assertEquals(0, read(30_000, 0));
    }

    /**
     * The strokes of the second drive in field log 2ZTBZLF3 (intermittent or automatic wiping), polled every 500 ms
     * like ClimateEvent: start and length in seconds. The raw reading flipped 38 times; held, it turns on at the first
     * stroke and off 30 s after the last active read (110.0 + 1.0 s, the last poll inside the last stroke).
     */
    @Test
    public void theFieldStrokePatternReadsAsOneWipe() {
        double[][] strokes = {
                {0.0, 1.5}, {11.0, 2.0}, {17.5, 1.5}, {22.5, 1.5}, {27.5, 2.0}, {32.0, 1.5}, {36.0, 2.0},
                {39.5, 2.0}, {43.5, 2.0}, {47.0, 1.5}, {50.0, 2.0}, {54.0, 1.5}, {59.0, 2.0}, {63.0, 2.0},
                {67.5, 2.0}, {73.0, 1.5}, {86.5, 1.5}, {103.0, 2.0}, {110.0, 1.5},
        };
        long lead = 5_000;
        List<String> edges = new ArrayList<>();
        int rawEdges = 0;
        int lastRaw = 0;
        int last = 0;
        for (long t = 0; t <= 160_000; t += 500) {
            int raw = 0;
            for (double[] s : strokes) {
                long from = lead + Math.round(s[0] * 1000);
                if (t >= from && t < from + Math.round(s[1] * 1000)) raw = 1;
            }
            if (raw != lastRaw) rawEdges++;
            lastRaw = raw;
            int held = read(t, raw);
            if (held != last) edges.add((held == 1 ? "on@" : "off@") + t);
            last = held;
        }
        assertEquals(38, rawEdges);
        assertEquals(List.of("on@5000", "off@146000"), edges);
    }
}
