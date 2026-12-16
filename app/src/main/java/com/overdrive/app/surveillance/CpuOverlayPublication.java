package com.overdrive.app.surveillance;

import java.nio.ByteBuffer;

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
        Table table;
        do {
            if (expectedGeneration != generation) return null;
            table = front;
            if (table == null || table.strip != strip) return null;
            hazard = table.slot;
        } while (table != front);
        return expectedGeneration == generation ? table.pixels : null;
    }

    void release() {
        hazard = -1;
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
