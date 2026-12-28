package com.overdrive.app.telemetry;

import java.util.function.Consumer;

/** A single reader swaps in a completed raster, while one raster worker owns the back buffer. */
final class OverlayDoubleBuffer<T> {
    private final Consumer<T> recycle;
    private T front;
    private T back;
    private long generation;
    private boolean writing;
    private boolean ready;
    private boolean released;

    OverlayDoubleBuffer(T front, T back, Consumer<T> recycle) {
        this.front = front;
        this.back = back;
        this.recycle = recycle;
    }

    synchronized long generation() {
        return generation;
    }

    synchronized void invalidate() {
        generation++;
        ready = false;
    }

    synchronized T getBackForWriting(long frameGeneration) {
        if (released || writing || frameGeneration != generation) return null;
        writing = true;
        // A pending bitmap cannot be swapped out once the next draw begins.
        ready = false;
        return back;
    }

    synchronized void finishWriting(long frameGeneration, boolean complete) {
        writing = false;
        if (released) {
            recycle.accept(back);
            back = null;
            return;
        }
        ready = complete && frameGeneration == generation;
    }

    synchronized T swapAndGetFront() {
        if (!ready) return null;
        T previous = front;
        front = back;
        back = previous;
        ready = false;
        return front;
    }

    synchronized void release() {
        if (released) return;
        released = true;
        ready = false;
        recycle.accept(front);
        front = null;
        if (!writing) {
            recycle.accept(back);
            back = null;
        }
    }
}
