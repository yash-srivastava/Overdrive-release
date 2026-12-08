package com.overdrive.app.rails.bar;

import android.content.Context;
import android.os.SystemClock;

import com.overdrive.rails.bar.BarContract;

/**
 * Whether the launcher's Seat memory key can recall and save this car's memory positions ({@code BarState.seatMemory}),
 * by the signal the Vehicle screen's seat-memory tiles go by ({@code seats.memorySupported} in /api/vehicle/state) and
 * the router refuses a seat-memory command on: {@link com.overdrive.app.byd.BodyworkSeatProbe#seatPositionUnsupported}.
 * A car whose seat answers "not supported" on every axis has none; any other answer, or none yet, keeps the key (as
 * the page keeps its tiles). The probe keeps the car's answer once it has one; until then it is asked again at most
 * every {@link #RECHECK_MS}, so publishing the bar's state never repeats its reads.
 */
final class SeatMemorySupport {
    static final long RECHECK_MS = 30_000L;

    private static final Object LOCK = new Object();
    private static long checkedAt;
    private static boolean lacks;

    private SeatMemorySupport() {}

    /** {@link BarContract#SEAT_MEMORY_DRIVER}, or {@link BarContract#SEAT_MEMORY_NONE} where the car says it has none.
     */
    static int capability() {
        long now = SystemClock.elapsedRealtime();
        synchronized (LOCK) {
            // "None" is the car's own answer (all axes not supported) and stays; "has" may be "not asked yet".
            if (checkedAt == 0L || (!lacks && now - checkedAt >= RECHECK_MS)) {
                lacks = lacksSeatMemory();
                checkedAt = now;
            }
            return lacks ? BarContract.SEAT_MEMORY_NONE : BarContract.SEAT_MEMORY_DRIVER;
        }
    }

    private static boolean lacksSeatMemory() {
        try {
            Context runtime = com.overdrive.app.byd.BydDataCollector.getInstance().getRuntimeContext();
            return runtime != null && com.overdrive.app.byd.BodyworkSeatProbe.seatPositionUnsupported(runtime);
        } catch (Throwable unreadable) {
            return false;
        }
    }
}
