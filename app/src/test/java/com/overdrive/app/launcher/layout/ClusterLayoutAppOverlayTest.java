package com.overdrive.app.launcher.layout;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.launcher.ClusterTask;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

public class ClusterLayoutAppOverlayTest {
    private static final List<ClusterTask> TASKS = Arrays.asList(
            new ClusterTask(5, 0, "com.example.launcher", true),
            new ClusterTask(31, 7, "com.example.phone", true));

    @Test public void taskOnDisplayIsFound() {
        assertTrue(ClusterLayoutAppOverlay.hasTask(TASKS, 7));
        assertTrue(ClusterLayoutAppOverlay.hasTask(TASKS, 0));
    }

    @Test public void emptyOrMissingDisplayHasNoTask() {
        assertFalse(ClusterLayoutAppOverlay.hasTask(TASKS, 17));
        assertFalse(ClusterLayoutAppOverlay.hasTask(Collections.emptyList(), 7));
    }

    @Test public void unreadableListKeepsTheOverlay() {
        assertTrue(ClusterLayoutAppOverlay.hasTask(null, 7));
    }

    @Test public void overlayCoversTheBoundingBoxOfTheSlots() {
        // Three slots side by side, leaving the top and bottom bands to the cluster.
        List<int[]> boxes = Arrays.asList(
                new int[] {0, 75, 639, 569}, new int[] {639, 75, 641, 569}, new int[] {1280, 75, 640, 569});
        assertArrayEquals(new int[] {0, 75, 1920, 569}, ClusterLayoutAppOverlay.unionArea(boxes));
    }

    @Test public void emptySlotsAreIgnored() {
        List<int[]> boxes = Arrays.asList(new int[] {100, 50, 400, 300}, new int[] {1500, 0, 0, 720});
        assertArrayEquals(new int[] {100, 50, 400, 300}, ClusterLayoutAppOverlay.unionArea(boxes));
    }

    @Test public void noSlotsNoArea() {
        assertNull(ClusterLayoutAppOverlay.unionArea(Collections.emptyList()));
    }

    @Test public void filledBandUsesTheBoundingBox() {
        List<int[]> boxes = Arrays.asList(
                new int[] {0, 75, 639, 569}, new int[] {639, 75, 641, 569}, new int[] {1280, 75, 640, 569});
        assertArrayEquals(new int[] {0, 75, 1920, 569}, ClusterLayoutAppOverlay.chooseArea(boxes));
    }

    @Test public void sideSlotsAroundAGapUseTheLargestSlot() {
        // Two slots either side of the car's own speedometer: their box would cover it.
        List<int[]> boxes = Arrays.asList(new int[] {0, 0, 600, 720}, new int[] {1320, 0, 500, 720});
        assertArrayEquals(new int[] {0, 0, 600, 720}, ClusterLayoutAppOverlay.chooseArea(boxes));
    }

    @Test public void noSlotsNoChoice() {
        assertNull(ClusterLayoutAppOverlay.chooseArea(Collections.emptyList()));
    }
}
