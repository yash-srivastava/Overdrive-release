package com.overdrive.app.surveillance;

import com.overdrive.app.ai.Detection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Immutable, camera-local evidence for class-filtered cloud commands only. */
final class CloudMotionEvidence {
    static final int PERSON = 1;
    static final int VEHICLE = 2;
    // Four cameras share a 500 ms AI lane; allow skipped slots and inference jitter.
    private static final long MAX_BATCH_GAP_MS = 5_000;
    private static final long MAX_AGE_MS = 3_000;
    private static final long MAX_CAPTURE_AGE_MS = 5_000;

    final long observedAt, completedAt;
    final int armEpoch, classEpoch;
    final long sequenceStart;
    private final List<Detection> current, previous, confirmed;
    private final long previousAt;

    private CloudMotionEvidence(CloudMotionEvidence old, List<Detection> detections,
                        long observedAt, long completedAt, int armEpoch, int classEpoch, long sequenceStart) {
        this.observedAt = observedAt;
        this.completedAt = completedAt;
        this.armEpoch = armEpoch;
        this.classEpoch = classEpoch;
        this.sequenceStart = sequenceStart;
        current = new ArrayList<>(detections);
        boolean adjacent = old != null && old.belongsTo(armEpoch, classEpoch, sequenceStart)
                && observedAt > old.observedAt
                && observedAt - old.observedAt <= MAX_BATCH_GAP_MS;
        previous = adjacent ? old.current : Collections.emptyList();
        previousAt = adjacent ? old.observedAt : 0;
        confirmed = new ArrayList<>();
        if (!adjacent) return;
        for (Detection d : current) {
            int kind = kind(d);
            if (kind == 0 || overlapsAnimal(d, current) || overlapsAnimal(d, previous)) continue;
            for (Detection p : previous) {
                if (kind(p) != kind || !sameSubject(d, p)) continue;
                // A recent animal at this location makes a two-frame person flicker ambiguous.
                boolean thirdAvailable = old.previousAt > 0
                        && old.observedAt - old.previousAt <= MAX_BATCH_GAP_MS;
                if (thirdAvailable && overlapsAnimal(p, old.previous)) continue;
                // Vehicles need a third consistent observation and actual box displacement.
                if (kind == VEHICLE && (!thirdAvailable || !movedSince(d, p, old.previous))) continue;
                confirmed.add(d);
                break;
            }
        }
    }

    /** Missing observations neither confirm nor erase the last usable batch. */
    static CloudMotionEvidence update(CloudMotionEvidence old, List<Detection> detections,
                                      long observedAt, long completedAt, int armEpoch,
                                      int classEpoch, long sequenceStart) {
        if (sequenceStart <= 0 || observedAt < sequenceStart || completedAt < observedAt
                || completedAt - observedAt > MAX_CAPTURE_AGE_MS) return old;
        if (detections.isEmpty()) return old;
        if (old != null && old.belongsTo(armEpoch, classEpoch, sequenceStart)
                && observedAt <= old.observedAt) return old;
        return new CloudMotionEvidence(old, detections, observedAt, completedAt,
                armEpoch, classEpoch, sequenceStart);
    }

    boolean belongsTo(int arm, int classes, long sequence) {
        return sequence > 0 && armEpoch == arm && classEpoch == classes && sequenceStart == sequence;
    }

    long validUntilElapsedMs() {
        return Math.min(completedAt + MAX_AGE_MS, observedAt + MAX_CAPTURE_AGE_MS);
    }

    boolean isFresh(long now) {
        return sequenceStart > 0 && completedAt >= observedAt && now >= completedAt
                && now <= validUntilElapsedMs() && observedAt >= sequenceStart;
    }

    /** Current motion must be spatially associated with the confirmed box in this camera. */
    int classesAt(float row, float column, int blockSize) {
        if (!Float.isFinite(row) || !Float.isFinite(column)) return 0;
        float x = (column + 0.5f) * blockSize;
        float y = (row + 0.5f) * blockSize;
        int mask = 0;
        for (Detection d : confirmed) {
            if (x >= d.getX() - blockSize && x <= d.getX() + d.getW() + blockSize
                    && y >= d.getY() - blockSize && y <= d.getY() + d.getH() + blockSize) {
                mask |= kind(d);
            }
        }
        return mask;
    }

    private static int kind(Detection d) {
        switch (d.getClassId()) {
            case 0: return PERSON;
            case 1: case 2: case 3: case 5: case 7: return VEHICLE;
            default: return 0;
        }
    }

    private static boolean overlapsAnimal(Detection d, List<Detection> detections) {
        for (Detection a : detections) {
            if (a.getClassId() >= 14 && a.getClassId() <= 23 && sameSubject(d, a)) return true;
        }
        return false;
    }

    private static boolean movedSince(Detection d, Detection p, List<Detection> older) {
        for (Detection a : older) {
            if (kind(a) != VEHICLE || !sameSubject(a, p)) continue;
            if (movesConsistently(centerX(a), centerX(p), centerX(d))
                    || movesConsistently(centerY(a), centerY(p), centerY(d))
                    || movesConsistently(a.getW(), p.getW(), d.getW())
                    || movesConsistently(a.getH(), p.getH(), d.getH())) return true;
        }
        return false;
    }

    private static boolean movesConsistently(float first, float middle, float last) {
        float a = middle - first, b = last - middle;
        return a * b > 0 && Math.abs(a) >= 2 && Math.abs(b) >= 2 && Math.abs(last - first) >= 8;
    }

    private static float centerX(Detection d) { return d.getX() + d.getW() / 2f; }
    private static float centerY(Detection d) { return d.getY() + d.getH() / 2f; }

    private static boolean sameSubject(Detection a, Detection b) {
        if (a.getW() <= 0 || a.getH() <= 0 || b.getW() <= 0 || b.getH() <= 0) return false;
        int w = Math.min(a.getX() + a.getW(), b.getX() + b.getW()) - Math.max(a.getX(), b.getX());
        int h = Math.min(a.getY() + a.getH(), b.getY() + b.getH()) - Math.max(a.getY(), b.getY());
        if (w <= 0 || h <= 0) return false;
        float intersection = (float) w * h;
        return intersection / ((float) a.getW() * a.getH() + (float) b.getW() * b.getH() - intersection) >= 0.25f;
    }
}
