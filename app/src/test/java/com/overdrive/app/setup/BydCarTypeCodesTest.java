package com.overdrive.app.setup;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;

import com.overdrive.app.setup.VehicleSetupDetector.Detection;
import com.overdrive.app.setup.VehicleSetupDetector.Evidence;
import com.overdrive.app.setup.VehicleSetupDetector.Platform;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** #2095: a generic "BYD AUTO" DiLink 3.0 unit with car type 191 is the Seal 6 EV / Qin L EV. */
public class BydCarTypeCodesTest {

    private static Evidence seal6(String model, String product, String carType, String code40d) {
        return new Evidence("DiLink50_5.0UI", model, product, "", false, carType, code40d);
    }

    @Test
    public void reporterHeadUnitIsTheSeal6Ev() {
        assertEquals("seal6-ev", BydCarTypeCodes.modelId("BYD AUTO", "DiLink3.0", "191", "191"));
        assertEquals(56.64, BydCarTypeCodes.lookup("BYD AUTO", "DiLink3.0", "191", "191").nominalKwh, 1e-9);
        // Either property alone is enough; spacing and case of the model do not matter.
        assertEquals("seal6-ev", BydCarTypeCodes.modelId(" byd  auto ", "DiLink3.0", "191", null));
        assertEquals("seal6-ev", BydCarTypeCodes.modelId("BYD AUTO", "DiLink3.0", "", " 191 "));
    }

    @Test
    public void aModelThatNamesTheCarIsNeverOverridden() {
        assertNull(BydCarTypeCodes.modelId("BYD Seal", "DiLink3.0", "191", "191"));
        assertNull(BydCarTypeCodes.modelId("D50F_LC for BYD AUTO", "DiLink3.0", "191", "191"));
        assertNull(BydCarTypeCodes.modelId("", "DiLink3.0", "191", "191"));
        assertNull(BydCarTypeCodes.modelId(null, "DiLink3.0", "191", "191"));
    }

    @Test
    public void otherPlatformsCodesAndDisagreementsNameNothing() {
        assertNull(BydCarTypeCodes.modelId("BYD AUTO", "DiLink4.0", "191", "191"));
        assertNull(BydCarTypeCodes.modelId("BYD AUTO", "DiLink50", "191", "191"));
        assertNull(BydCarTypeCodes.modelId("BYD AUTO", "", "191", "191"));
        assertNull(BydCarTypeCodes.modelId("BYD AUTO", "DiLink3.0", "138", "138"));
        assertNull(BydCarTypeCodes.modelId("BYD AUTO", "DiLink3.0", "191", "138"));
        assertNull(BydCarTypeCodes.modelId("BYD AUTO", "DiLink3.0", "1910", null));
        assertNull(BydCarTypeCodes.modelId("BYD AUTO", "DiLink3.0", "19a", null));
        assertNull(BydCarTypeCodes.modelId("BYD AUTO", "DiLink3.0", "-191", null));
        assertNull(BydCarTypeCodes.modelId("BYD AUTO", "DiLink3.0", null, null));
    }

    @Test
    public void detectorHintsTheModelButKeepsThePlatform() {
        Detection d = VehicleSetupDetector.detect(seal6("BYD AUTO", "DiLink3.0", "191", "191"));
        assertEquals(Platform.LEGACY, d.platform);
        assertEquals(VehicleSetupDetector.Confidence.HIGH, d.confidence);
        assertNull(d.recommendedCameraMode);
        assertEquals("seal6-ev", d.modelHint);

        // The five-argument evidence (no car-type properties) is unchanged.
        assertNull(VehicleSetupDetector.detect(
                new Evidence("DiLink50_5.0UI", "BYD AUTO", "DiLink3.0", "", false)).modelHint);
        assertNull(VehicleSetupDetector.detect(seal6("BYD Seal", "DiLink3.0", "191", "191")).modelHint);
    }

    @Test
    public void aDetectedSeal6NeverChangesThePickedModelOrCamera() {
        Detection d = VehicleSetupDetector.detect(seal6("BYD AUTO", "DiLink3.0", "191", "191"));
        // The owner picked another car: the plan keeps it; the hint only marks a picker tile.
        VehicleSetupPlan plan = VehicleSetupPlan.build(
                "seal", d, false, "default", "seal", false, false, true, null);
        assertEquals("default", plan.cameraMode);
        assertEquals(false, plan.changeModel);
        assertEquals(VehicleSetupPlan.Storage.NONE, plan.storage);
        assertNull(VehicleSetupPlan.modelDefaultMode("seal6-ev"));
    }

    @Test
    public void everyTableModelIsInTheBundledManifestWithItsPack() throws Exception {
        JSONArray models = manifest().getJSONArray("models");
        BydCarTypeCodes.Entry e = BydCarTypeCodes.lookup("BYD AUTO", "DiLink3.0", "191", null);
        JSONObject found = null;
        for (int i = 0; i < models.length(); i++) {
            if (e.modelId.equals(models.getJSONObject(i).getString("id"))) found = models.getJSONObject(i);
        }
        if (found == null) throw new AssertionError(e.modelId + " missing from the manifest");
        assertEquals(e.nominalKwh, found.getDouble("nominalKwh"), 1e-9);
        // No mesh of its own: it draws the bundled Seal, so no download is ever attempted.
        assertEquals(true, found.getBoolean("bundled"));
        assertEquals("seal.glb", found.getString("file"));
        assertNotEquals("seal6-ev", manifest().getString("default"));
    }

    private static JSONObject manifest() throws Exception {
        String relative = "app/src/main/assets/web/shared/models/manifest.json";
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            for (Path p : new Path[] {current.resolve(relative),
                    current.resolve(relative.replaceFirst("^app/", ""))}) {
                if (Files.isRegularFile(p)) {
                    return new JSONObject(new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
                }
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate " + relative);
    }
}
