package com.overdrive.app.surveillance;

/** Selects decodable history for a new muxer without clearing the shared ring. */
final class RecordingStartHistory {
    private RecordingStartHistory() {}

    static H264ByteRingBuffer.Cursor open(H264ByteRingBuffer ring, long requestedStartPtsUs,
            long latestPtsUs, long floorPtsUs) {
        if (latestPtsUs <= floorPtsUs) return null;
        return floorPtsUs == Long.MIN_VALUE
                ? ring.beginFlushRange(requestedStartPtsUs, latestPtsUs)
                : ring.beginFlushRangeAfter(floorPtsUs, requestedStartPtsUs, latestPtsUs);
    }

    static boolean rejectsInitialVideo(boolean awaitingKeyframe, long laneFloorPtsUs, long ptsUs) {
        return awaitingKeyframe && laneFloorPtsUs != Long.MIN_VALUE && ptsUs <= laneFloorPtsUs;
    }

    // A resync requested for the opening IDR is not evidence of queue pressure.
    static boolean countsRecoveryDrop(boolean spliced, boolean awaitingKeyframe, boolean resyncPending) {
        return !spliced && !awaitingKeyframe && resyncPending;
    }
}
