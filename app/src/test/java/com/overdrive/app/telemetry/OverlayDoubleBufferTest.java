package com.overdrive.app.telemetry;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class OverlayDoubleBufferTest {
    private final Object front = new Object();
    private final Object back = new Object();
    private final List<Object> recycled = new ArrayList<>();
    private final OverlayDoubleBuffer<Object> buffer = new OverlayDoubleBuffer<>(front, back, recycled::add);

    @Test
    public void pendingFrameIsDiscardedAtRestart() {
        long previous = buffer.generation();
        assertSame(back, buffer.getBackForWriting(previous));
        buffer.finishWriting(previous, true);

        buffer.invalidate();
        assertNull(buffer.swapAndGetFront());
        assertNull(buffer.getBackForWriting(previous));
        long next = buffer.generation();
        assertSame(back, buffer.getBackForWriting(next));
        buffer.finishWriting(next, true);
        assertSame(back, buffer.swapAndGetFront());
        assertNull(buffer.swapAndGetFront());
    }

    @Test
    public void oldInFlightDrawCannotPublishOrRaceNewDraw() {
        long previous = buffer.generation();
        assertSame(back, buffer.getBackForWriting(previous));
        buffer.invalidate();
        buffer.invalidate();
        long next = buffer.generation();
        assertNull(buffer.getBackForWriting(next));
        assertNull(buffer.swapAndGetFront());

        buffer.finishWriting(previous, true);
        assertNull(buffer.swapAndGetFront());
        assertSame(back, buffer.getBackForWriting(next));
        buffer.finishWriting(next, true);
        assertSame(back, buffer.swapAndGetFront());
        assertSame(front, buffer.getBackForWriting(next));
        buffer.finishWriting(next, true);
        assertSame(front, buffer.swapAndGetFront());
    }

    @Test
    public void replacementAndFailedDrawDoNotExposePartialBitmap() {
        long generation = buffer.generation();
        assertSame(back, buffer.getBackForWriting(generation));
        buffer.finishWriting(generation, true);
        assertSame(back, buffer.getBackForWriting(generation));
        assertNull(buffer.swapAndGetFront());
        buffer.finishWriting(generation, false);
        assertNull(buffer.swapAndGetFront());
        assertSame(back, buffer.getBackForWriting(generation));
        buffer.finishWriting(generation, true);
        assertSame(back, buffer.swapAndGetFront());
    }

    @Test
    public void releaseDefersRecyclingWhileWriterOwnsBackBuffer() {
        long generation = buffer.generation();
        assertSame(back, buffer.getBackForWriting(generation));
        buffer.release();
        buffer.release();
        assertEquals(List.of(front), recycled);
        assertNull(buffer.swapAndGetFront());
        assertNull(buffer.getBackForWriting(generation));
        buffer.finishWriting(generation, true);
        assertEquals(List.of(front, back), recycled);
        assertNull(buffer.swapAndGetFront());
    }
}
