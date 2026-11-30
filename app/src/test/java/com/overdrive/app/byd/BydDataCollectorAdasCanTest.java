package com.overdrive.app.byd;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.can.AdasCanSnapshot;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public class BydDataCollectorAdasCanTest {
    @Test public void theCollectorServesAnEmptySnapshotBeforeItsMonitorExists() {
        BydDataCollector collector = BydDataCollector.getInstance();
        assertNull(collector.adasCan());
        assertSame(AdasCanSnapshot.EMPTY, collector.adasCanSnapshot());
    }

    @Test public void theMonitorRunsOnlyBesideTheLegacyDriveModeReportInTheDaemon() throws Exception {
        String source = read("app/src/main/java/com/overdrive/app/byd/BydDataCollector.java");
        assertTrue(source.contains("        closeDriveModeMonitor();\n"
                + "        if (!isDiLink5Vehicle()) {\n"
                + "            driveModeReportMonitor = new DriveModeReportMonitor(context);\n"
                + "            openAdasCanMonitor(context);\n"
                + "        }\n"));
        assertTrue(source.contains("    private void openAdasCanMonitor(Context context) {\n"
                + "        if (isMainAppProcess()) return;\n"));
        // Both follow the same power reading, and close and the ignition edge reach the monitor.
        assertTrue(source.contains("        monitor.setAccOn(level > 0);\n"
                + "        AdasCanMonitor adas = adasCanMonitor;\n"
                + "        if (adas != null) adas.setAccOn(level > 0);\n"));
        assertTrue(source.contains("        if (monitor != null) monitor.close();\n"
                + "        AdasCanMonitor adas = adasCanMonitor;\n"
                + "        if (adas != null) adas.close();\n"));
        assertTrue(source.contains("            updateDriveModeMonitorPower();\n"
                + "            if (!isOn) endAdasCanIgnitionCycle();\n"));
    }

    private static String read(String relative) throws Exception {
        Path fromModule = Paths.get(relative.substring("app/".length()));
        Path path = Files.exists(fromModule) ? fromModule : Paths.get(relative);
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
