package com.overdrive.app.surveillance;

import static org.junit.Assert.assertEquals;

import com.overdrive.app.ai.Detection;

import org.junit.Test;

import java.util.Collections;
import java.util.List;

/**
 * Pins the foveated person-height reference scale (ActorTracker.update's
 * personHeightScale): on a 480-row foveated window a person covering ~92 %
 * of the window must reach VERY_CLOSE by height, with peakProximity and
 * lastProximity consistent. Bikes must NOT be scaled, and the no-affine /
 * mosaic path (scale 1.0) must keep the old behaviour.
 */
public class ActorTrackerProximityScaleTest {
    private static final float FOVEATED_SCALE = 640f / 480f;

    private Actor run(int classId, float scale) {
        return run(classId, scale, 0, 440);
    }

    private Actor run(int classId, float scale, int nativeY, int nativeH) {
        ActorTracker tracker = new ActorTracker();
        // Native box in the 480-row foveated crop; quadrant-mapped box at
        // mapAy = 0.25 (110 px for the default 440-px native box).
        Detection nativeDet = new Detection(classId, 0.9f, 100, nativeY, 40, nativeH);
        Detection quadDet = new Detection(classId, 0.9f, 50, 0, 10, nativeH / 4);
        List<Detection> dets = Collections.singletonList(nativeDet);
        List<Detection> quad = Collections.singletonList(quadDet);
        Actor actor = null;
        for (int i = 0; i < 3; i++) {
            List<Actor> actors = tracker.update(dets, quad, new int[]{0}, 1,
                    640, 480, 0L, 1000L + i * 500L, scale);
            actor = actors.isEmpty() ? null : actors.get(0);
        }
        return actor;
    }

    @Test
    public void foveatedPersonReachesVeryCloseWithPeakAndLastConsistent() {
        Actor a = run(0, FOVEATED_SCALE);
        assertEquals(Actor.Proximity.VERY_CLOSE, a.peakProximity);
        assertEquals("peakProximity and lastProximity must use the same policy",
                a.peakProximity, a.lastProximity);
    }

    @Test
    public void samePersonWithoutTheAffineScaleStaysClose() {
        Actor a = run(0, 1.0f);
        assertEquals(Actor.Proximity.CLOSE, a.peakProximity);
        assertEquals(a.peakProximity, a.lastProximity);
    }

    @Test
    public void bikesAreNotScaled() {
        Actor a = run(1, FOVEATED_SCALE);
        assertEquals(Actor.Proximity.CLOSE, a.peakProximity);
        assertEquals(a.peakProximity, a.lastProximity);
    }

    @Test
    public void bikesWithoutScaleMatchBikesWithScale() {
        Actor scaled = run(1, FOVEATED_SCALE);
        Actor unscaled = run(1, 1.0f);
        assertEquals(unscaled.peakProximity, scaled.peakProximity);
    }

    @Test
    public void fullyVisiblePersonIsNotScaledByRoute() {
        // Fully-visible box (y=20, h=288 -> bottom 308 < 480). Its quadrant
        // height is 72 px = 0.30 (MID). Scaling would make it 0.40 (CLOSE),
        // so this asserts the scale is NOT applied to unclipped boxes.
        Actor a = run(0, FOVEATED_SCALE, 20, 288);
        assertEquals(Actor.Proximity.MID, a.peakProximity);
        assertEquals(a.peakProximity, a.lastProximity);
    }

    @Test
    public void bottomClippedPersonIsScaled() {
        // Head visible but feet cut by the window (y=40, h=440 -> bottom 480).
        Actor a = run(0, FOVEATED_SCALE, 40, 440);
        assertEquals(Actor.Proximity.VERY_CLOSE, a.peakProximity);
        assertEquals(a.peakProximity, a.lastProximity);
    }
}
