package com.overdrive.app.surveillance;

import org.junit.Test;

import java.nio.ByteBuffer;

import static org.junit.Assert.*;

public class CpuOverlayPublicationTest {
    private final ByteBuffer[] tables = {ByteBuffer.allocate(1), ByteBuffer.allocate(1), ByteBuffer.allocate(1)};

    @Test
    public void restartRejectsOldJobsAndBuildersForEachSlotAndStripMode() {
        for (boolean strip : new boolean[]{false, true}) {
            for (int previous = 0; previous < tables.length; previous++) {
                CpuOverlayPublication state = new CpuOverlayPublication();
                int oldGeneration = state.generation();
                state.publish(previous, oldGeneration, tables[previous], strip);
                assertSame(tables[previous], state.acquire(oldGeneration, strip));

                state.invalidate();
                int next = state.generation();
                assertNotEquals(oldGeneration, next);
                assertNull(state.acquire(oldGeneration, strip));
                int free = state.freeSlot();
                assertNotEquals(previous, free);
                state.publish(free, oldGeneration, tables[free], strip);
                assertEquals(free, state.freeSlot());

                state.publish(free, next, tables[free], strip);
                assertNull(state.acquire(oldGeneration, strip));
                int third = state.freeSlot();
                assertNotEquals(previous, third);
                assertNotEquals(free, third);
                state.release();
                assertNull(state.acquire(next, !strip));
                assertSame(tables[free], state.acquire(next, strip));
            }
        }
    }

    @Test
    public void currentJobUsesNoTableUntilFreshPublication() {
        CpuOverlayPublication state = new CpuOverlayPublication();
        int old = state.generation();
        state.publish(1, old, tables[1], false);
        state.invalidate();
        int fresh = state.generation();
        state.publish(2, old, tables[2], false);
        assertNull(state.acquire(fresh, false));
        state.release();
        state.publish(2, fresh, tables[2], false);
        assertSame(tables[2], state.acquire(fresh, false));
    }

    @Test
    public void continuousReplacementKeepsThePinnedTableAndLastGoodPublication() {
        CpuOverlayPublication state = new CpuOverlayPublication();
        int generation = state.generation();
        state.publish(0, generation, tables[0], false);
        assertSame(tables[0], state.acquire(generation, false));
        state.publish(1, generation, tables[1], false);
        assertEquals(2, state.freeSlot());
        // A failed build never publishes its slot.
        state.release();
        assertSame(tables[1], state.acquire(generation, false));
        state.discard(0);
        state.release();
        assertSame(tables[1], state.acquire(generation, false));
        state.discard(1);
        assertNotEquals(1, state.freeSlot());
        state.release();
        assertNull(state.acquire(generation, false));
    }
}
