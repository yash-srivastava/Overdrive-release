package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** #1483: steeringHeat in the climate preset, applied after the seat heat. */
public class ClimatePresetSteeringHeatTest {

    @Test
    public void acceptsKeepOnOffOnly() {
        assertTrue(VehicleControlApiHandler.isValidClimatePresetSteeringHeat("keep"));
        assertTrue(VehicleControlApiHandler.isValidClimatePresetSteeringHeat("on"));
        assertTrue(VehicleControlApiHandler.isValidClimatePresetSteeringHeat("off"));
        assertFalse(VehicleControlApiHandler.isValidClimatePresetSteeringHeat("high"));
        assertFalse(VehicleControlApiHandler.isValidClimatePresetSteeringHeat(""));
    }

    @Test
    public void runsLastAndOnlyWhenAsked() throws Exception {
        Path p = Paths.get("app/src/main/java/com/overdrive/app/server/VehicleControlApiHandler.java");
        if (!Files.exists(p)) p = Paths.get("..").resolve(p);
        String src = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        String preset = src.substring(src.indexOf("private static void handleClimatePreset("));
        preset = preset.substring(0, preset.indexOf("HttpResponse.sendJson(out, result.toString());\n    }"));
        assertTrue(preset.contains("String steeringHeat = req.optString(\"steeringHeat\", \"keep\")"));
        int passenger = preset.indexOf("climatePresetSeatHeatResult(steps, 2, passengerHeat)");
        int wheel = preset.indexOf("if (!\"keep\".equals(steeringHeat)) {");
        assertTrue(passenger > 0 && wheel > passenger);
        assertTrue(preset.contains("climatePresetSteeringHeatResult(steps, \"on\".equals(steeringHeat))"));
        // Validated before the step-up gate and before anything runs.
        assertTrue(preset.indexOf("steeringHeat must be keep, on or off")
                < preset.indexOf("StepUpGate.require(StepUpGate.POWER_ON, out)"));
    }
}
