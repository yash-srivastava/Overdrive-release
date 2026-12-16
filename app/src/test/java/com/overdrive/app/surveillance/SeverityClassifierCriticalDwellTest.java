package com.overdrive.app.surveillance;

import static org.junit.Assert.assertEquals;

import com.overdrive.app.surveillance.Actor.ClassGroup;
import com.overdrive.app.surveillance.Actor.Proximity;
import com.overdrive.app.surveillance.Actor.Severity;
import com.overdrive.app.surveillance.Actor.Trend;

import org.junit.After;
import org.junit.Test;

public class SeverityClassifierCriticalDwellTest {

    @After
    public void reset() {
        SeverityClassifier.setCriticalDwellMs(0);
    }

    private static Severity veryClosePerson(long dwellMs) {
        return SeverityClassifier.classify(ClassGroup.PERSON, Proximity.VERY_CLOSE,
                Proximity.VERY_CLOSE, Trend.STABLE, false, dwellMs);
    }

    @Test
    public void defaultKeepsVeryClosePersonCritical() {
        assertEquals(Severity.CRITICAL, veryClosePerson(0));
    }

    @Test
    public void zeroThresholdIgnoresNegativeDwellFromClockStepBack() {
        SeverityClassifier.setCriticalDwellMs(0);
        assertEquals(Severity.CRITICAL, veryClosePerson(-500));
    }

    @Test
    public void dwellGateHoldsPassingPersonAtAlert() {
        SeverityClassifier.setCriticalDwellMs(3000);
        assertEquals(Severity.ALERT, veryClosePerson(1500));
        assertEquals(Severity.CRITICAL, veryClosePerson(3000));
    }

    @Test
    public void dwellGateDoesNotTouchOtherClasses() {
        SeverityClassifier.setCriticalDwellMs(3000);
        assertEquals(Severity.ALERT, SeverityClassifier.classify(ClassGroup.PERSON,
                Proximity.CLOSE, Proximity.CLOSE, Trend.STABLE, false, 0));
        assertEquals(Severity.ALERT, SeverityClassifier.classify(ClassGroup.VEHICLE,
                Proximity.VERY_CLOSE, Proximity.VERY_CLOSE, Trend.APPROACHING, false, 0));
    }
}
