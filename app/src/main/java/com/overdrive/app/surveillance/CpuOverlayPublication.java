package com.overdrive.app.surveillance;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicReference;

/** Ownership and generation of the three CPU overlay table slots. */
final class CpuOverlayPublication {
    static final int SLOT_COUNT = 3;

    private static final class Table {
        final int slot;
        final ByteBuffer pixels;
        final boolean strip;

        Table(int slot, ByteBuffer pixels, boolean strip) {
            this.slot = slot;
            this.pixels = pixels;
            this.strip = strip;
        }
    }

    private volatile int generation;
    private volatile Table front;
    private final AtomicReference<Thread> reader = new AtomicReference<>();
    private volatile int hazard = -1;

    int generation() {
        return generation;
    }

    synchronized void invalidate() {
        // Clear the front before the new generation can be observed by a frame.
        front = null;
        generation++;
        // A frame that already acquired its table still owns it until the queue call returns.
    }

    ByteBuffer acquire(int expectedGeneration, boolean strip) {
        // A replacement lane can start before the old one exits. Only one slot can be pinned.
        if (expectedGeneration != generation) return null;
        if (!reader.compareAndSet(null, Thread.currentThread())) return null;
        while (true) {
            Table table = front;
            if (table == null || table.strip != strip) break;
            hazard = table.slot;
            if (expectedGeneration != generation) break;
            if (table == front) return table.pixels;
        }
        release();
        return null;
    }

    void release() {
        // A busy encoder skips acquire() but still runs the queue's finally block.
        if (reader.get() != Thread.currentThread()) return;
        hazard = -1;
        reader.set(null);
    }

    synchronized int freeSlot() {
        int slot = 0;
        int latest = front == null ? -1 : front.slot;
        int inUse = hazard;
        while (slot == latest || slot == inUse) slot++;
        return slot;
    }

    synchronized void discard(int slot) {
        if (front != null && front.slot == slot) front = null;
    }

    synchronized void publish(int slot, int expectedGeneration, ByteBuffer pixels, boolean strip) {
        if (expectedGeneration == generation) front = new Table(slot, pixels, strip);
    }
}
