package com.overdrive.app.launcher.layout;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ClusterLayoutAppOverlayTest {
    private static final String LIST =
            "Stack id=1 bounds=[0,0][1920,1080] displayId=0 userId=0\n"
            + "  configuration={1.0 ?mcc?mnc [en_US] ldltr sw720dp w1920dp h1080dp 160dpi}\n"
            + "  taskId=5: com.example.launcher/.MainActivity bounds=[0,0][1920,1080] userId=0 visible=true\n"
            + "Stack id=9 bounds=[0,0][1920,720] displayId=7 userId=0\n"
            + "  taskId=31: com.example.phone/.MainActivity bounds=[0,0][1920,720] userId=0 visible=true\n"
            + "Stack id=8 bounds=[0,0][640,513] displayId=17 userId=0\n";

    @Test public void taskOnDisplayIsFound() {
        assertTrue(ClusterLayoutAppOverlay.stackListHasTask(LIST, 7));
        assertTrue(ClusterLayoutAppOverlay.stackListHasTask(LIST, 0));
    }

    @Test public void emptyOrMissingDisplayHasNoTask() {
        assertFalse(ClusterLayoutAppOverlay.stackListHasTask(LIST, 17));
        assertFalse(ClusterLayoutAppOverlay.stackListHasTask(LIST, 70));
    }

    @Test public void unreadableListKeepsTheOverlay() {
        assertTrue(ClusterLayoutAppOverlay.stackListHasTask("", 7));
        assertTrue(ClusterLayoutAppOverlay.stackListHasTask(null, 7));
    }
}
