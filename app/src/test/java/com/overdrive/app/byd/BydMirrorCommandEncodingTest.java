package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** Pins the DiLink 3 manual mirror Setting contract and the DiLink 5 press sequence. */
public class BydMirrorCommandEncodingTest {

    @Test
    public void manualMirrorCommandUsesSettingDeviceType1023() {
        assertEquals(1023, BydConstants.MIRROR_FOLD_SETTING_DEVICE_TYPE);
        assertEquals(0x4C10A028,
                BydFeatureIds.SETTING_OUTSIDE_REARVIEW_MIRROR_FOLD_SET);
    }

    @Test
    public void foldAndUnfoldUseDistinctOneAndTwoEncoding() {
        assertEquals(1, BydConstants.mirrorFoldCommand(true));
        assertEquals(2, BydConstants.mirrorFoldCommand(false));
    }

    @Test
    public void bothCallersUseThePressSequence() throws Exception {
        for (String path : new String[] {
                "app/src/main/java/com/overdrive/app/byd/BydDataCollector.java",
                "app/src/main/java/com/overdrive/app/services/VehicleActuatorService.java"}) {
            String source = readSource(path);
            int method = source.indexOf("boolean setDiLink5MirrorsFolded(");
            assertTrue(path + ": method not found", method >= 0);
            int end = source.indexOf("\n    }\n", method);
            String body = source.substring(method, end);
            assertTrue(path + ": DiLink5MirrorFold.run not used",
                    body.contains("DiLink5MirrorFold.run("));
            // The release after the press must reach the car even past the request deadline.
            assertTrue(path + ": release not sent past the deadline",
                    body.contains("callMethodPastDeadline("));
        }
    }

    /** The source of a project file, from the root or from the app module. */
    private static String readSource(String relativePath) throws Exception {
        Path current = Paths.get("").toAbsolutePath();
        Path direct = current.resolve(relativePath);
        Path inModule = current.resolve(relativePath.replaceFirst("^app/", ""));
        Path file = Files.exists(direct) ? direct : Files.exists(inModule) ? inModule : null;
        if (file == null) {
            throw new AssertionError("Could not locate project file: " + relativePath);
        }
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}
