package com.overdrive.app.surveillance;

import com.overdrive.app.ai.Detection;
import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;
import static org.junit.Assert.*;

public class CloudMotionEvidenceTest {
    private static Detection box(int cls, int x) {
        return new Detection(cls, 0.8f, x, 112, 48, 80);
    }

    private static CloudMotionEvidence batch(CloudMotionEvidence previous, long at, Detection... boxes) {
        return CloudMotionEvidence.update(previous, Arrays.asList(boxes), at, at, 1, 2, 100);
    }

    private static int near(CloudMotionEvidence e) { return e.classesAt(4, 2, 32); }

    @Test public void personNeedsTwoFreshMatchingBatchesAndCurrentNearbyMotion() {
        CloudMotionEvidence first = batch(null, 200, box(0, 56));
        assertEquals(0, near(first));
        CloudMotionEvidence second = batch(first, 600, box(0, 64));
        assertEquals(CloudMotionEvidence.PERSON, near(second));
        assertEquals(0, second.classesAt(0, 8, 32));
        assertEquals(0, second.classesAt(Float.NaN, 2, 32));
        assertEquals(3600L, second.validUntilElapsedMs());
        assertTrue(second.isFresh(3600));
        assertFalse(second.isFresh(3601));
        assertFalse(second.isFresh(599));
        assertSame(second, batch(second, 600, box(0, 64)));
        assertEquals(0, near(batch(second, 5601, box(0, 64))));
    }

    @Test public void animalFlickerCannotAuthorizePersonUntilThirdMatchingObservation() {
        CloudMotionEvidence dog = batch(null, 200, box(16, 56));
        CloudMotionEvidence one = batch(dog, 600, box(0, 58));
        CloudMotionEvidence two = batch(one, 950, box(0, 60));
        assertEquals(0, near(dog));
        assertEquals(0, near(one));
        assertEquals(0, near(two));
        assertEquals(0, near(batch(two, 1200, box(16, 62))));
        assertEquals(CloudMotionEvidence.PERSON, near(batch(two, 1200, box(0, 62))));
        assertEquals(0, near(batch(one, 950, box(0, 60), box(16, 60))));
    }

    @Test public void separateAnimalDoesNotVetoPersonAndDifferentPersonDoesNotMatch() {
        CloudMotionEvidence first = batch(null, 200, box(0, 56), box(16, 220));
        assertEquals(CloudMotionEvidence.PERSON, near(batch(first, 600, box(0, 60), box(16, 220))));
        assertEquals(0, near(batch(first, 600, box(0, 220))));
    }

    @Test public void movingVehicleNeedsThreeObservationsButParkedVehicleDoesNotQualify() {
        CloudMotionEvidence first = batch(null, 200, box(2, 56));
        CloudMotionEvidence second = batch(first, 500, box(2, 60));
        assertEquals(0, near(second));
        assertEquals(CloudMotionEvidence.VEHICLE, near(batch(second, 800, box(2, 68))));
        assertEquals(0, near(batch(second, 800, box(2, 57))));
        assertEquals(0, near(batch(second, 800, box(16, 68))));
    }

    @Test public void fourCameraCadenceAndEmptySlotsRetainButDoNotRefreshEvidence() {
        CloudMotionEvidence first = batch(null, 200, box(0, 56));
        CloudMotionEvidence empty = batch(first, 2200);
        assertSame(first, empty);
        assertEquals(0, near(empty));
        CloudMotionEvidence second = batch(empty, 4200, box(0, 60));
        assertEquals(CloudMotionEvidence.PERSON, near(second));
        assertSame(second, batch(second, 6200));
        assertFalse(second.isFresh(7201));
        assertEquals(0, near(batch(second, 9201, box(0, 60))));
        CloudMotionEvidence car = batch(null, 200, box(2, 56));
        car = batch(car, 2200, box(2, 60));
        car = batch(car, 4200, box(2, 68));
        assertEquals(CloudMotionEvidence.VEHICLE, near(car));
    }

    @Test public void inferenceTimeDoesNotConsumePublicationWindowButCaptureAgeIsBounded() {
        CloudMotionEvidence first = batch(null, 200, box(0, 56));
        CloudMotionEvidence second = CloudMotionEvidence.update(first,
                Collections.singletonList(box(0, 60)), 2200, 3400, 1, 2, 100);
        assertEquals(CloudMotionEvidence.PERSON, near(second));
        assertFalse(second.isFresh(3399));
        assertTrue(second.isFresh(6400));
        assertFalse(second.isFresh(6401));
        CloudMotionEvidence slow = CloudMotionEvidence.update(first,
                Collections.singletonList(box(0, 60)), 2200, 6000, 1, 2, 100);
        assertEquals(7200L, slow.validUntilElapsedMs());
        assertFalse(slow.isFresh(7201));
        assertSame(first, CloudMotionEvidence.update(first,
                Collections.singletonList(box(0, 60)), 2200, 7201, 1, 2, 100));
    }

    @Test public void epochOrSequenceChangesBreakConfirmation() {
        CloudMotionEvidence first = batch(null, 200, box(0, 56));
        assertEquals(0, near(CloudMotionEvidence.update(first, Collections.singletonList(box(0, 56)),
                600, 600, 2, 2, 100)));
        assertEquals(0, near(CloudMotionEvidence.update(first, Collections.singletonList(box(0, 56)),
                600, 600, 1, 3, 100)));
        assertEquals(0, near(CloudMotionEvidence.update(first, Collections.singletonList(box(0, 56)),
                600, 600, 1, 2, 500)));
        assertFalse(first.belongsTo(1, 2, 0));
        assertFalse(first.belongsTo(1, 2, 500));
        assertTrue(first.belongsTo(1, 2, 100));
    }
}
