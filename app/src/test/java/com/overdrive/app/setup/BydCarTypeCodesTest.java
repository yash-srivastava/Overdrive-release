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
        assertNotEquals("seal6-ev", manifest().getString("default"));
    }

    @Test
    public void theQinLDrawsTheHan() throws Exception {
        // No mesh of its own yet. The Han's body is closer to it than the Seal's; the Seal 6 EV is the Qin L EV.
        JSONArray models = manifest().getJSONArray("models");
        java.util.Map<String, JSONObject> byId = new java.util.HashMap<>();
        for (int i = 0; i < models.length(); i++) byId.put(models.getJSONObject(i).getString("id"), models.getJSONObject(i));
        JSONObject han = byId.get("han");
        for (String id : new String[] {"seal6-ev", "qin-l-dmi"}) {
            JSONObject qin = byId.get(id);
            for (String field : new String[] {"file", "sizeBytes", "sha256", "bundled", "forwardAxis"}) {
                assertEquals(id + " " + field, String.valueOf(han.get(field)), String.valueOf(qin.get(field)));
            }
            assertEquals(id, han.optString("paintMeshHint"), qin.optString("paintMeshHint"));
        }
    }

    // #2336: 2025 Song Plus EV on DiLink 5, persist.sys.car.type=243, vehicle_40d_code=0.
    private static Evidence songPlus(String model, String carType, String code40d) {
        return new Evidence("Di5.0_5.0UI", model, "DiLink5.0", "DiLink5.0", false, carType, code40d);
    }

    @Test
    public void reporterDiLink5HeadUnitIsTheSongPlusEv() {
        assertEquals("song-plus-ev",
                BydCarTypeCodes.modelId("DiLink5.0 For BYD AUTO", "DiLink5.0", "243", "0"));
        assertEquals(71.8, BydCarTypeCodes.lookup(
                "DiLink5.0 For BYD AUTO", "DiLink5.0", "243", "0").nominalKwh, 1e-9);
        // A zero 40d code is "not set", not a disagreement; the 40d code alone also names it.
        assertEquals("song-plus-ev",
                BydCarTypeCodes.modelId("dilink5.0  for byd auto", "DiLink5.0", "243", null));
        assertEquals("song-plus-ev",
                BydCarTypeCodes.modelId("DiLink5.0 For BYD AUTO", "DiLink5.0", "", "243"));
        // The code is pinned to its platform: 243 on DiLink 3 or 191 on DiLink 5 names nothing.
        assertNull(BydCarTypeCodes.modelId("BYD AUTO", "DiLink3.0", "243", null));
        assertNull(BydCarTypeCodes.modelId("DiLink5.0 For BYD AUTO", "DiLink5.0", "191", "191"));
        assertNull(BydCarTypeCodes.modelId("DiLink5.0 For BYD AUTO", "DiLink5.0", "243", "138"));
        // A model that names the car still speaks for itself.
        assertNull(BydCarTypeCodes.modelId("D50F_LC for BYD AUTO", "DiLink5.0", "243", "0"));
        assertNull(BydCarTypeCodes.modelId("DiLink5.0 For BYD AUTO Song", "DiLink5.0", "243", "0"));
    }

    @Test
    public void diLink5DetectorHintsTheSongPlusButKeepsItsCameraVerdict() {
        Detection d = VehicleSetupDetector.detect(songPlus("DiLink5.0 For BYD AUTO", "243", "0"));
        assertEquals(Platform.DILINK5, d.platform);
        // Same verdict as before: no DiLink 5 camera library, so low confidence and no mode.
        assertEquals(VehicleSetupDetector.Confidence.LOW, d.confidence);
        assertNull(d.recommendedCameraMode);
        assertEquals(false, d.sharedFirmwareFamily);
        assertEquals("song-plus-ev", d.modelHint);
        // Without the car-type code nothing changes.
        assertNull(VehicleSetupDetector.detect(songPlus("DiLink5.0 For BYD AUTO", null, null)).modelHint);

        // The Shark keeps its own hint.
        Detection shark = VehicleSetupDetector.detect(new Evidence(
                "Di5.0_DMO", "Shark", "DiLink5.0", "", true, "243", "0"));
        assertEquals("shark", shark.modelHint);
    }

    @Test
    public void aDetectedSongPlusNeverChangesThePickedModelOrCamera() {
        Detection d = VehicleSetupDetector.detect(songPlus("DiLink5.0 For BYD AUTO", "243", "0"));
        VehicleSetupPlan plan = VehicleSetupPlan.build(
                "seal-u", d, false, "default", "seal-u", false, false, true, null);
        assertEquals("default", plan.cameraMode);
        assertEquals(false, plan.changeModel);
        assertNull(VehicleSetupPlan.modelDefaultMode("song-plus-ev"));
    }

    @Test
    public void theSongPlusEntryDrawsTheSealUWithItsPack() throws Exception {
        JSONArray models = manifest().getJSONArray("models");
        JSONObject song = null;
        JSONObject sealU = null;
        for (int i = 0; i < models.length(); i++) {
            JSONObject m = models.getJSONObject(i);
            if ("song-plus-ev".equals(m.getString("id"))) song = m;
            if ("seal-u".equals(m.getString("id"))) sealU = m;
        }
        if (song == null || sealU == null) throw new AssertionError("song-plus-ev or seal-u missing");
        assertEquals(71.8, song.getDouble("nominalKwh"), 1e-9);
        // The Seal U is its export name: the same mesh, so one cached download serves both.
        assertEquals(sealU.getString("file"), song.getString("file"));
        assertEquals(sealU.getString("sha256"), song.getString("sha256"));
        assertEquals(sealU.getLong("sizeBytes"), song.getLong("sizeBytes"));
        assertNotEquals("song-plus-ev", manifest().getString("default"));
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
