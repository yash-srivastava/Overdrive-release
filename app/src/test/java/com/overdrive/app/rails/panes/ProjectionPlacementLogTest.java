package com.overdrive.app.rails.panes;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

/** projpane-diag: the receiver's placement lines copied into our log. */
public class ProjectionPlacementLogTest {
    private static final String LOGCAT = String.join("\n",
            "12-09 17:01:02.100 D/AAPService( 812): Transport connected projectionMode：1,emulatedWidth:1920,emulatedHeight:906,naviBarHeight:90,statusBarHeight:84",
            "12-09 17:01:02.300 I/AHU.VIDEO( 812): surfaceChanged, layout changed false",
            "12-09 17:01:02.301 I/AHU.VIDEO( 812): surfaceChanged, format: 4;width=1920;height=906",
            "12-09 17:01:02.310 D/AHU.VIDEO( 812): Surface Rect(0, 0 - 1920, 906) becomes Rect(0, -87 - 1920, 993) for video Rect(0, 0 - 1920, 1080),viewport.height():1080,viewport.top:-87",
            "12-09 17:01:02.311 D/AHU.VIDEO( 812): layout margin lest:0,top:84,right:0,bottom:90",
            "12-09 17:01:02.900 I/AHU.VIDEO( 812): Received frame when shutting down, ignoring.",
            "12-09 17:01:03.000 D/AHU.VIDEO( 812): Configure codec: frame Rect(0, 0 - 1920, 1080)");

    @Test
    public void keepsOnlyThePlacementLines() {
        List<String> lines = ProjectionPlacementLog.placementLines(LOGCAT, 20);
        assertEquals(5, lines.size());
        assertTrue(lines.get(0).contains("emulatedHeight:906"));
        assertTrue(lines.get(2).contains("becomes Rect(0, -87 - 1920, 993)"));
        assertTrue(lines.get(4).contains("Configure codec"));
    }

    @Test
    public void keepsTheLatestAndCutsLongLines() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 30; i++) b.append("D/AHU.VIDEO: Surface #").append(i).append(" becomes x\n");
        b.append("D/AHU.VIDEO: Surface long becomes ").append("y".repeat(400)).append('\n');
        List<String> lines = ProjectionPlacementLog.placementLines(b.toString(), 3);
        assertEquals(3, lines.size());
        assertTrue(lines.get(0).contains("#28"));
        assertTrue(lines.get(2).endsWith("…"));
        assertEquals(ProjectionPlacementLog.MAX_LINE + 1, lines.get(2).length());
    }

    @Test
    public void nothingFromNothing() {
        assertTrue(ProjectionPlacementLog.placementLines(null, 5).isEmpty());
        assertTrue(ProjectionPlacementLog.placementLines("", 5).isEmpty());
        assertTrue(ProjectionPlacementLog.placementLines(LOGCAT, 0).isEmpty());
    }
}
