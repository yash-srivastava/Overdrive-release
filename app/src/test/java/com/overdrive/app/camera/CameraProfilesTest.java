package com.overdrive.app.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class CameraProfilesTest {

    @Test
    public void aProbeCannotReplaceAnIdPinnedWhileItWasRunning() throws Exception {
        JSONObject camera = new JSONObject().put("probedCameraId", 5);
        assertTrue(CameraConfigResolver.canSavePanoramicProbe(null, 0));
        assertTrue(CameraConfigResolver.canSavePanoramicProbe(camera, 0));
        camera.put("manualOverride", true);
        assertFalse(CameraConfigResolver.canSavePanoramicProbe(camera, 0));
        assertTrue(CameraConfigResolver.canSavePanoramicProbe(camera, 5));
        camera.put("manualOverride", false);
        assertTrue(CameraConfigResolver.canSavePanoramicProbe(camera, 0));
    }

    @Test
    public void atto3SelectedModelUsesFieldVerifiedCameraZero() {
        CameraProfile profile = CameraProfiles.infer("atto3");

        assertEquals(CameraProfiles.PROFILE_ATTO_3, profile.getId());
        assertEquals(0, profile.getPanoCameraId());
        assertEquals(5120, profile.getPanoWidth());
        assertEquals(960, profile.getPanoHeight());
        assertEquals(0, profile.getPanoSurfaceMode());
    }

    @Test
    public void atto3AliasesResolveToSameProfile() {
        assertEquals(CameraProfiles.PROFILE_ATTO_3,
                CameraProfiles.infer("BYD Atto 3").getId());
        assertEquals(CameraProfiles.PROFILE_ATTO_3,
                CameraProfiles.infer("atto-3").getId());
        assertEquals(CameraProfiles.PROFILE_ATTO_3,
                CameraProfiles.infer("Yuan Plus").getId());
    }

    @Test
    public void unknownSystemModelKeepsConservativeLegacyDefault() {
        CameraProfile profile = CameraProfiles.infer("BYD AUTO");

        assertEquals(CameraProfiles.PROFILE_LEGACY_SEAL_ATTO, profile.getId());
        assertEquals(1, profile.getPanoCameraId());
        assertEquals(2560, profile.getEncoderWidth());
        assertEquals(1920, profile.getEncoderHeight());
    }

    @Test
    public void sealUDmiDiLink3DefaultsToCameraZeroAndTheLegacyStripOrder() {
        CameraProfile profile = CameraProfiles.infer(
                "seal-u-dmi", "default", "DiLink3.0", "DiLink3.0");

        assertEquals(CameraProfiles.PROFILE_SEAL_U_DMI_DILINK3, profile.getId());
        assertTrue(CameraProfiles.isKnownProfile(profile.getId()));
        assertEquals(profile, CameraProfiles.get(CameraProfiles.PROFILE_SEAL_U_DMI_DILINK3));
        assertEquals(0, profile.getPanoCameraId());
        assertEquals(5120, profile.getPanoWidth());
        assertEquals(960, profile.getPanoHeight());
        assertEquals(0, profile.getPanoSurfaceMode());
        assertEquals(PanoramicSlice.SLICE_1,
                profile.getDefaultRoleMappings().get(CameraRole.PANO_REAR).getPanoramicSlice());
        assertEquals(PanoramicSlice.SLICE_2,
                profile.getDefaultRoleMappings().get(CameraRole.PANO_LEFT).getPanoramicSlice());
        assertEquals(PanoramicSlice.SLICE_3,
                profile.getDefaultRoleMappings().get(CameraRole.PANO_RIGHT).getPanoramicSlice());
        assertEquals(PanoramicSlice.SLICE_4,
                profile.getDefaultRoleMappings().get(CameraRole.PANO_FRONT).getPanoramicSlice());
        assertEquals(profile, CameraProfiles.infer(
                "BYD Seal U DM-i", "default", "DiLink3.0", "DiLink3.0"));
        // Reuses RecordingEngine.isDiLink3HeadUnit(PRODUCT, DEVICE): product-only, device fallback,
        // and DiLink 3 variant strings all match.
        assertEquals(profile, CameraProfiles.infer(
                "seal-u-dmi", "default", "DiLink3.0", "qssi"));
        assertEquals(profile, CameraProfiles.infer(
                "seal-u-dmi", "default", "byd_generic", "DiLink3.0"));
        assertEquals(profile, CameraProfiles.infer(
                "seal-u-dmi", "default", "DiLink3.0_eu", null));
        assertEquals(profile, CameraProfiles.infer(
                "seal-u-dmi", "default", null, "DiLink3"));
    }

    @Test
    public void sealUDmiProfileRequiresTheMatchingModelDeviceAndMode() {
        CameraProfile legacy = CameraProfiles.getLegacyDefault();

        assertEquals(legacy, CameraProfiles.infer(
                "seal-u", "default", "DiLink3.0", "DiLink3.0"));
        assertEquals(legacy, CameraProfiles.infer(
                "BYD AUTO", "default", "DiLink3.0", "DiLink3.0"));
        assertEquals(legacy, CameraProfiles.infer(
                "seal-u-dmi", "default", "DiLink4.0", "DiLink4.0"));
        assertEquals(legacy, CameraProfiles.infer(
                "seal-u-dmi", "default", "DiLink4.0", "DiLink3.0"));
        assertEquals(legacy, CameraProfiles.infer(
                "seal-u-dmi", "default", "DiLink30", "DiLink30"));
        assertEquals(legacy, CameraProfiles.infer(
                "seal-u-dmi", "dilink4", "DiLink3.0", "DiLink3.0"));
        assertEquals(legacy, CameraProfiles.infer(
                "seal-u-dmi", "surfacetexture", "DiLink3.0", "DiLink3.0"));
    }

    @Test
    public void dilink5RequiresExplicitProfileAndUsesNativeMosaicGeometry() {
        assertEquals(CameraProfiles.PROFILE_LEGACY_SEAL_ATTO,
                CameraProfiles.infer("BYD Sealion 7").getId());

        CameraProfile profile = CameraProfiles.get(
                CameraProfiles.PROFILE_DILINK5_SEALION7);
        assertEquals(0, profile.getPanoCameraId());
        assertEquals(1920, profile.getPanoWidth());
        assertEquals(1080, profile.getPanoHeight());
        assertEquals(1920, profile.getEncoderWidth());
        assertEquals(1080, profile.getEncoderHeight());
        assertEquals(PanoramicSlice.SLICE_4,
                profile.getDefaultRoleMappings().get(CameraRole.PANO_FRONT)
                        .getPanoramicSlice());
        assertEquals(PanoramicSlice.SLICE_1,
                profile.getDefaultRoleMappings().get(CameraRole.PANO_REAR)
                        .getPanoramicSlice());
    }

    @Test
    public void selectedVehicleModelWinsOverGenericSystemModel() {
        assertEquals("atto3",
                CameraConfigResolver.preferSelectedVehicleModel("atto3", "BYD AUTO"));
        assertEquals("BYD AUTO",
                CameraConfigResolver.preferSelectedVehicleModel("", "BYD AUTO"));
        assertEquals("unknown",
                CameraConfigResolver.preferSelectedVehicleModel(null, null));
    }

    @Test
    public void dilink5ProfileCannotLeakIntoOtherCameraModes() {
        assertEquals(CameraProfiles.PROFILE_AUTO,
                CameraConfigResolver.profileForMode(
                        CameraProfiles.PROFILE_DILINK5_SEALION7, false));
        assertEquals(CameraProfiles.PROFILE_DILINK5_SEALION7,
                CameraConfigResolver.profileForMode(
                        CameraProfiles.PROFILE_DILINK5_SEALION7, true));
    }
}
