package com.overdrive.rails;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.priority.ReversePriority;
import com.overdrive.rails.panes.PanesContract;

import org.junit.Test;

/** panecam: BYD's camera apps as core's reverse priority, bar, panes and Modes and the launcher all list them. */
public class CameraAppsTest {

    @Test
    public void bydsCameraAppsOnEveryDiLink() {
        // DiLink 3, 4 and 100: the camera view
        assertTrue(CameraApps.isCameraApp("com.byd.avc"));
        // DiLink 5: the 360 view the Sealion 7 shows (com.byd.avm/.MainActivity) and the camera service behind it
        assertTrue(CameraApps.isCameraApp("com.byd.avm"));
        assertTrue(CameraApps.isCameraApp("com.ts.avm"));
        // exact package names only
        assertFalse(CameraApps.isCameraApp("com.byd.avmx"));
        assertFalse(CameraApps.isCameraApp("com.byd.av"));
        assertFalse(CameraApps.isCameraApp("com.byd.apa"));
        assertFalse(CameraApps.isCameraApp("com.overdrive.app"));
        assertFalse(CameraApps.isCameraApp(""));
        assertFalse(CameraApps.isCameraApp(null));
    }

    @Test
    public void theListAndTheCheckAgree() {
        assertEquals(3, CameraApps.ALL.size());
        for (String p : CameraApps.ALL) assertTrue(p, CameraApps.isCameraApp(p));
        // reverse priority (and the panes' self-heal, which asks it) sees DiLink 5's view in front now
        for (String p : CameraApps.ALL) assertTrue(p, ReversePriority.isCameraApp(p));
        assertFalse(ReversePriority.isCameraApp("com.waze"));
    }

    @Test
    public void thePanesRefusalHasItsOwnReason() {
        assertEquals("camera-view", PanesContract.reasonName(PanesContract.REASON_CAMERA_VIEW));
        // appended after the last reason, never reusing one
        assertEquals(PanesContract.REASON_PROJECTION_SMALL + 1, PanesContract.REASON_CAMERA_VIEW);
    }
}
