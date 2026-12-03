package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** #1786: recordingMode=smart mirrors pano while driving; parked only for Proximity Guard. */
public class OemSmartMirrorParkedTest {
    @Test public void drivingSmartMirrorsPanoRecording() {
        assertTrue(OemDashcamApiHandler.smartRecordingMirrorDesired("smart", true, true, false));
    }

    @Test public void parkedSentryEventDoesNotOpenTheDashcam() {
        assertFalse(OemDashcamApiHandler.smartRecordingMirrorDesired("smart", false, true, false));
    }

    @Test public void parkedProximityRecordingStillMirrors() {
        assertTrue(OemDashcamApiHandler.smartRecordingMirrorDesired("smart", false, true, true));
    }

    @Test public void noPanoRecordingOrOtherModeNeverMirrors() {
        assertFalse(OemDashcamApiHandler.smartRecordingMirrorDesired("smart", true, false, true));
        assertFalse(OemDashcamApiHandler.smartRecordingMirrorDesired("continuous", true, true, true));
        assertFalse(OemDashcamApiHandler.smartRecordingMirrorDesired("off", true, true, true));
    }
}
