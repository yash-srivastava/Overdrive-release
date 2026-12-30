package com.overdrive.app.surveillance;

import static org.junit.Assert.assertEquals;

import com.overdrive.app.ai.Detection;
import com.overdrive.app.surveillance.Actor.Severity;

import java.util.Collections;
import java.util.List;

import org.junit.After;
import org.junit.Test;

public class ActorTrackerCriticalDwellTest {

    private static final int Q = 3;          // left camera
    private static final int W = 320, H = 240;

    // Person box tall enough for VERY_CLOSE, and one in the CLOSE band with the feet high.
    private static final Detection VERY_CLOSE = new Detection(0, 0.9f, 100, 60, 60, 160);
    private static final Detection CLOSE = new Detection(0, 0.9f, 100, 10, 60, 100);

    private final ActorTracker tracker = new ActorTracker();

    @After
    public void reset() {
        SeverityClassifier.setCriticalDwellMs(0);
    }

    private Severity observe(Detection d, long t) {
        List<Actor> actors = tracker.update(Collections.singletonList(d), Q, W, H, 0L, t);
        assertEquals(1, actors.size());
        return actors.get(0).peakSeverity;
    }

    @Test
    public void timeSpentFartherAwayIsNotCreditedAsDwell() {
        SeverityClassifier.setCriticalDwellMs(3000);
        long t = 1_000_000L;
        observe(VERY_CLOSE, t);
        observe(VERY_CLOSE, t + 500);
        assertEquals(Severity.ALERT, observe(VERY_CLOSE, t + 1000));
        observe(CLOSE, t + 1500);
        // Back at VERY_CLOSE 3.5 s after leaving it: the dwell restarts here.
        assertEquals(Severity.ALERT, observe(VERY_CLOSE, t + 5000));
        for (long dt = 5500; dt < 8000; dt += 500) observe(VERY_CLOSE, t + dt);
        assertEquals(Severity.CRITICAL, observe(VERY_CLOSE, t + 8000));
    }

    @Test
    public void heartbeatSpacedObservationsKeepDwellContinuous() {
        SeverityClassifier.setCriticalDwellMs(8000);
        long t = 1_000_000L;
        // One observation per 5 s heartbeat while the person stands at the door.
        observe(VERY_CLOSE, t);
        observe(VERY_CLOSE, t + 5000);
        assertEquals(Severity.CRITICAL, observe(VERY_CLOSE, t + 10_000));
    }

    @Test
    public void defaultStillEscalatesImmediately() {
        long t = 1_000_000L;
        observe(VERY_CLOSE, t);
        observe(VERY_CLOSE, t + 500);
        assertEquals(Severity.CRITICAL, observe(VERY_CLOSE, t + 1000));
    }
}
