package com.overdrive.app.roadsense.overlay;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class RoadSenseOverlayPolicyTest {

    @Test
    public void enabledAndVisible_showsOverlay() {
        assertTrue(RoadSenseOverlayPolicy.shouldShow(true, true));
    }

    @Test
    public void masterDisabled_hidesOverlayEvenWhenPreferenceRemainsOn() {
        assertFalse(RoadSenseOverlayPolicy.shouldShow(false, true));
    }

    @Test
    public void visibilityDisabled_hidesOverlayWithoutDisablingRoadSense() {
        assertFalse(RoadSenseOverlayPolicy.shouldShow(true, false));
    }

    @Test
    public void bothDisabled_hidesOverlay() {
        assertFalse(RoadSenseOverlayPolicy.shouldShow(false, false));
    }

    @Test
    public void overDrivesHome_quietPillStepsAsideButWarningsShow() {
        assertTrue(RoadSenseOverlayPolicy.quietOnHome(true, false, false, false));
        // a hazard ahead, a detection to confirm, the card the driver opened
        assertFalse(RoadSenseOverlayPolicy.quietOnHome(true, false, true, false));
        assertFalse(RoadSenseOverlayPolicy.quietOnHome(true, false, false, true));
        assertFalse(RoadSenseOverlayPolicy.quietOnHome(true, true, false, false));
    }

    @Test
    public void otherApps_pillAlwaysShows() {
        assertFalse(RoadSenseOverlayPolicy.quietOnHome(false, false, false, false));
    }
}
