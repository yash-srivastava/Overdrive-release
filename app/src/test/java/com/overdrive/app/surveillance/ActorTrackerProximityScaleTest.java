package com.overdrive.app.surveillance;

import static org.junit.Assert.assertEquals;

import com.overdrive.app.ai.Detection;

import org.junit.Test;

import java.util.Collections;
import java.util.List;

/**
 * Pins the reviewed foveated person-height reference (ActorTracker's
 * FoveatedPersonRef): a person box is rescaled to the 640-row reference ONLY
 * when the WINDOW itself (not the camera's own edge) clips it AND it spans
 * about the whole window — the one case the 0.50 quadrant cap blocks from
 * VERY_CLOSE on 960-row tiles. Bikes, fully-visible boxes, barely-cut
 * passers-by and camera-edge cuts keep their unscaled ratio, and the
 * geometry-capped factor matches the owner's numbers (4/3 here, at most
 * 1.125 on DiLink 5's 540-row tiles).
 */
public class ActorTrackerProximityScaleTest {
    private static final ActorTracker.FoveatedPersonRef FOVEATED_INTERIOR =
            new ActorTracker.FoveatedPersonRef(4f / 3f, false, false);

    private Actor run(int classId, ActorTracker.FoveatedPersonRef ref,
                      int nativeY, int nativeH) {
        ActorTracker tracker = new ActorTracker();
        // Native box in the 480-row foveated crop; quadrant-mapped box at
        // mapAy = 0.25 (nativeH/4 in the 320x240 quadrant).
        Detection nativeDet = new Detection(classId, 0.9f, 100, nativeY, 40, nativeH);
        Detection quadDet = new Detection(classId, 0.9f, 50, 0, 10, nativeH / 4);
        List<Detection> dets = Collections.singletonList(nativeDet);
        List<Detection> quad = Collections.singletonList(quadDet);
        Actor actor = null;
        for (int i = 0; i < 3; i++) {
            List<Actor> actors = tracker.update(dets, quad, new int[]{0}, 1,
                    640, 480, 0L, 1000L + i * 500L, ref);
            actor = actors.isEmpty() ? null : actors.get(0);
        }
        return actor;
    }

    @Test
    public void windowClippedFullSpanPersonReachesVeryClose() {
        // Head cut by the WINDOW (top row inside the tile), 440 of 480 rows.
        Actor a = run(0, FOVEATED_INTERIOR, 0, 440);
        assertEquals(Actor.Proximity.VERY_CLOSE, a.peakProximity);
        assertEquals("peakProximity and lastProximity must use the same policy",
                a.peakProximity, a.lastProximity);
    }

    @Test
    public void cameraEdgeCutIsNotRescaled() {
        // Same box, but the window sits ON the camera's own top edge: the
        // cut is the camera's doing, not the window's (owner review).
        ActorTracker.FoveatedPersonRef atTileTop =
                new ActorTracker.FoveatedPersonRef(4f / 3f, true, false);
        Actor a = run(0, atTileTop, 0, 440);
        assertEquals(Actor.Proximity.CLOSE, a.peakProximity);
        assertEquals(a.peakProximity, a.lastProximity);
    }

    @Test
    public void barelyCutPasserByIsNotRescaled() {
        // The owner's 3-4 m passer-by: 288 of 480 rows, feet clipped by the
        // window. Unscaled it reads 0.30 (MID / NOTICE); the old any-clip
        // 4/3 rule read 0.40 (CLOSE) and sent an ALERT. The whole-window
        // guard keeps it at MID.
        Actor a = run(0, FOVEATED_INTERIOR, 192, 288);
        assertEquals(Actor.Proximity.MID, a.peakProximity);
        assertEquals(a.peakProximity, a.lastProximity);
    }

    @Test
    public void fullyVisiblePersonIsNotRescaled() {
        // Fully-visible box: mosaic and foveated quadrant units already
        // agree, so no route-dependent inflation.
        Actor a = run(0, FOVEATED_INTERIOR, 20, 288);
        assertEquals(Actor.Proximity.MID, a.peakProximity);
        assertEquals(a.peakProximity, a.lastProximity);
    }

    @Test
    public void noneRefNeverRescalesEvenAClippedFullSpanPerson() {
        // Mosaic / no-affine fallback: a clipped full-window person keeps
        // its unscaled ratio.
        Actor a = run(0, ActorTracker.FoveatedPersonRef.NONE, 0, 440);
        assertEquals(Actor.Proximity.CLOSE, a.peakProximity);
        assertEquals(a.peakProximity, a.lastProximity);
    }

    @Test
    public void bikesAreNotRescaled() {
        // Bike with the same geometry as the rescaled person case: the
        // reference applies to PERSON only, so the alert surface for
        // bikes/animals does not widen.
        Actor scaled = run(1, FOVEATED_INTERIOR, 0, 440);
        Actor unscaled = run(1, ActorTracker.FoveatedPersonRef.NONE, 0, 440);
        assertEquals(Actor.Proximity.CLOSE, scaled.peakProximity);
        assertEquals(unscaled.peakProximity, scaled.peakProximity);
        assertEquals(scaled.peakProximity, scaled.lastProximity);
    }

    @Test
    public void geometryFactorMatchesTheReviewNumbers() {
        // 960-row tiles (this car): min(640,960)/480 = 4/3.
        assertEquals(4f / 3f,
                ActorTracker.FoveatedPersonRef.factorFor(960, 480), 0f);
        // 720-row tiles (Tang): capped by the 640 reference, still 4/3.
        assertEquals(4f / 3f,
                ActorTracker.FoveatedPersonRef.factorFor(720, 480), 0f);
        // DiLink 5's 540-row tiles: min(640,540)/480 = 1.125 (owner's cap).
        assertEquals(1.125f,
                ActorTracker.FoveatedPersonRef.factorFor(540, 480), 0f);
        // Unknown strip falls back to this car's 960.
        assertEquals(4f / 3f,
                ActorTracker.FoveatedPersonRef.factorFor(0, 480), 0f);
    }

    @Test
    public void tileRowsDeriveFromTheAffineNotTheProducerHeight() {
        // 4-strip (this car): mapAy = 240/960.
        assertEquals(960, ActorTracker.FoveatedPersonRef.tileRowsFromAffine(0.25f));
        // Tang 4-strip: mapAy = 240/720.
        assertEquals(720, ActorTracker.FoveatedPersonRef.tileRowsFromAffine(1f / 3f));
        // DiLink 5 corner layout: 1080-row producer, 540-row tiles,
        // mapAy = 240/540 (also in its mirrored/negative form).
        assertEquals(540, ActorTracker.FoveatedPersonRef.tileRowsFromAffine(240f / 540f));
        assertEquals(540, ActorTracker.FoveatedPersonRef.tileRowsFromAffine(-240f / 540f));
        // End-to-end: a 540-row affine must NOT yield the 4/3 factor.
        assertEquals(1.125f, ActorTracker.FoveatedPersonRef.factorFor(
                ActorTracker.FoveatedPersonRef.tileRowsFromAffine(240f / 540f), 480), 0f);
        // Degenerate affine: 0 rows, the caller fails safe.
        assertEquals(0, ActorTracker.FoveatedPersonRef.tileRowsFromAffine(0f));
    }
}
