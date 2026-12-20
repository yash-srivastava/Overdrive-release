package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.camera.CameraProfile;
import com.overdrive.app.camera.CameraProfiles;
import com.overdrive.app.camera.CameraRole;
import com.overdrive.app.camera.CameraSourceRef;
import com.overdrive.app.camera.Dilink4Constants;
import com.overdrive.app.camera.PanoramicSlice;
import com.overdrive.app.camera.ResolvedCameraConfig;
import com.overdrive.app.camera.dilink5.DiLink5MosaicLayout;

import org.json.JSONArray;
import org.junit.Test;

import java.util.EnumMap;
import java.util.Map;

/**
 * Camera → picture mapping per camera layout and resolved camera config, checked against the camera code's own
 * profiles and constants: the recorder's tile for each role.
 */
public class CameraToolsViewsTest {

    private static final String[] CAMERAS = {
        CameraViews.FRONT, CameraViews.RIGHT, CameraViews.REAR, CameraViews.LEFT
    };

    // ── strip offsets (legacy 4-strip, camera2, DiLink 100) ──────────────────────────────────────────────────

    @Test
    public void legacyProfilesSampleFrontSlice4RightSlice3RearSlice1LeftSlice2() {
        Object[][] table = {
            {CameraViews.FRONT, PanoramicSlice.SLICE_4, 0.75f},
            {CameraViews.RIGHT, PanoramicSlice.SLICE_3, 0.50f},
            {CameraViews.REAR, PanoramicSlice.SLICE_1, 0.00f},
            {CameraViews.LEFT, PanoramicSlice.SLICE_2, 0.25f},
        };
        String[] profiles = {
            CameraProfiles.PROFILE_LEGACY_SEAL_ATTO, CameraProfiles.PROFILE_ATTO_3,
            CameraProfiles.PROFILE_SEAL_U_DMI_DILINK3, CameraProfiles.PROFILE_TANG_2022,
            CameraProfiles.PROFILE_DILINK5_SEALION7
        };
        for (String id : profiles) {
            Map<CameraRole, CameraSourceRef> order = CameraViews.orderOf(resolved(CameraProfiles.get(id), null));
            for (Object[] row : table) {
                String camera = (String) row[0];
                float offset = (Float) row[2];
                assertStrip(id, order, camera, (PanoramicSlice) row[1], offset);
                // Same as the fallback order for a role no config names.
                assertSame(id + " " + camera, row[1], CameraViews.sliceFor(CameraViews.roleFor(camera), null));
            }
        }
    }

    @Test
    public void anOwnerRemapSavedOnAStripCarIsFollowedLikeTheRecorder() {
        CameraProfile legacy = CameraProfiles.getLegacyDefault();
        EnumMap<CameraRole, CameraSourceRef> remap = legacy.getDefaultRoleMappings();
        remap.put(CameraRole.PANO_FRONT, CameraSourceRef.panoramicSlice(PanoramicSlice.SLICE_2));
        ResolvedCameraConfig config = resolved(legacy, remap);
        Map<CameraRole, CameraSourceRef> order = CameraViews.orderOf(config);
        assertStrip("remap", order, CameraViews.FRONT, PanoramicSlice.SLICE_2, 0.25f);
        // The displaced role takes the free slice, exactly as the resolved config gives the recorder.
        assertSame(config.getSliceForRole(CameraRole.PANO_LEFT),
                CameraViews.sliceFor(CameraRole.PANO_LEFT, order));
        float[] recorder = config.getQuadrantStripOffsetX();  // front, right, rear, left
        String[] roles = {CameraViews.FRONT, CameraViews.RIGHT, CameraViews.REAR, CameraViews.LEFT};
        for (int i = 0; i < roles.length; i++) {
            CameraRole role = CameraViews.roleFor(roles[i]);
            CameraViews.Window w = CameraViews.windowFor(role, CameraViews.sliceFor(role, order),
                    CameraViews.Layout.STRIP);
            assertEquals(roles[i], recorder[i], w.stripOffsetX, 0f);
        }
    }

    @Test
    public void camera2FollowsTheSliceRolesTheHalReports() {
        Map<CameraRole, CameraSourceRef> defaults =
                CameraViews.orderOf(resolved(CameraProfiles.camera2Avm(null), null));
        assertStrip("camera2", defaults, CameraViews.FRONT, PanoramicSlice.SLICE_1, 0.00f);
        assertStrip("camera2", defaults, CameraViews.RIGHT, PanoramicSlice.SLICE_2, 0.25f);
        assertStrip("camera2", defaults, CameraViews.LEFT, PanoramicSlice.SLICE_3, 0.50f);
        assertStrip("camera2", defaults, CameraViews.REAR, PanoramicSlice.SLICE_4, 0.75f);

        CameraRole[] roles = {
            CameraRole.PANO_REAR, CameraRole.PANO_LEFT, CameraRole.PANO_FRONT, CameraRole.PANO_RIGHT
        };
        Map<CameraRole, CameraSourceRef> hal = CameraViews.orderOf(resolved(CameraProfiles.camera2Avm(roles), null));
        assertStrip("camera2 hal", hal, CameraViews.REAR, PanoramicSlice.SLICE_1, 0.00f);
        assertStrip("camera2 hal", hal, CameraViews.LEFT, PanoramicSlice.SLICE_2, 0.25f);
        assertStrip("camera2 hal", hal, CameraViews.FRONT, PanoramicSlice.SLICE_3, 0.50f);
        assertStrip("camera2 hal", hal, CameraViews.RIGHT, PanoramicSlice.SLICE_4, 0.75f);

        CameraRole[] duplicate = {
            CameraRole.PANO_FRONT, CameraRole.PANO_FRONT, CameraRole.PANO_LEFT, CameraRole.PANO_REAR
        };
        Map<CameraRole, CameraSourceRef> broken =
                CameraViews.orderOf(resolved(CameraProfiles.camera2Avm(duplicate), null));
        assertStrip("camera2 broken", broken, CameraViews.FRONT, PanoramicSlice.SLICE_1, 0.00f);
        assertStrip("camera2 broken", broken, CameraViews.REAR, PanoramicSlice.SLICE_4, 0.75f);
    }

    @Test
    public void diLink100UsesItsFieldVerifiedOrder() {
        Map<CameraRole, CameraSourceRef> order = CameraViews.orderOf(resolved(CameraProfiles.dilink100Avm(), null));
        assertStrip("dilink100", order, CameraViews.FRONT, PanoramicSlice.SLICE_1, 0.00f);
        assertStrip("dilink100", order, CameraViews.RIGHT, PanoramicSlice.SLICE_2, 0.25f);
        assertStrip("dilink100", order, CameraViews.LEFT, PanoramicSlice.SLICE_3, 0.50f);
        assertStrip("dilink100", order, CameraViews.REAR, PanoramicSlice.SLICE_4, 0.75f);
    }

    @Test
    public void everyRoleGetsASliceAndAMissingOneFallsBackToTheLegacySlice() {
        Map<CameraRole, CameraSourceRef> order = CameraViews.orderOf(resolved(CameraProfiles.getLegacyDefault(), null));
        assertEquals(4, order.size());
        order.remove(CameraRole.PANO_LEFT);
        assertSame(PanoramicSlice.SLICE_2, CameraViews.sliceFor(CameraRole.PANO_LEFT, order));
        assertNull(CameraViews.orderOf(null));
        assertNull(CameraViews.sliceFor(null, order));
    }

    // ── corners (DiLink 4, DiLink 5) ─────────────────────────────────────────────────────────────────────────

    @Test
    public void diLink4PlacesRolesByItsProducerConstants() {
        assertCorner(CameraViews.Layout.DILINK4_CORNERS, CameraViews.FRONT,
                Dilink4Constants.CORNER_FRONT, Dilink4Constants.FLIP_FRONT);
        assertCorner(CameraViews.Layout.DILINK4_CORNERS, CameraViews.RIGHT,
                Dilink4Constants.CORNER_RIGHT, Dilink4Constants.FLIP_RIGHT);
        assertCorner(CameraViews.Layout.DILINK4_CORNERS, CameraViews.REAR,
                Dilink4Constants.CORNER_REAR, Dilink4Constants.FLIP_REAR);
        assertCorner(CameraViews.Layout.DILINK4_CORNERS, CameraViews.LEFT,
                Dilink4Constants.CORNER_LEFT, Dilink4Constants.FLIP_LEFT);
        // The producer's 2x2: front top-left (mirrored), rear top-right, left bottom-left, right bottom-right.
        CameraViews.Window front = window(CameraViews.Layout.DILINK4_CORNERS, CameraViews.FRONT);
        assertEquals(0f, front.cornerX, 0f);
        assertEquals(0f, front.cornerY, 0f);
        assertEquals(1f, front.flipX, 0f);
        CameraViews.Window rear = window(CameraViews.Layout.DILINK4_CORNERS, CameraViews.REAR);
        assertEquals(0.5f, rear.cornerX, 0f);
        assertEquals(0f, rear.cornerY, 0f);
        // By role, as the recorder's producer layout: a slice remap doesn't move DiLink 4 tiles.
        CameraViews.Window remapped = CameraViews.windowFor(CameraRole.PANO_FRONT, PanoramicSlice.SLICE_2,
                CameraViews.Layout.DILINK4_CORNERS);
        assertEquals(Dilink4Constants.CORNER_FRONT[0], remapped.cornerX, 0f);
        assertEquals(Dilink4Constants.CORNER_FRONT[1], remapped.cornerY, 0f);
    }

    @Test
    public void diLink5UsesItsNativeMosaicCorners() {
        float[] noFlip = DiLink5MosaicLayout.NO_FLIP;
        assertCorner(CameraViews.Layout.DILINK5_GRID, CameraViews.FRONT, DiLink5MosaicLayout.CORNER_FRONT, noFlip);
        assertCorner(CameraViews.Layout.DILINK5_GRID, CameraViews.RIGHT, DiLink5MosaicLayout.CORNER_RIGHT, noFlip);
        assertCorner(CameraViews.Layout.DILINK5_GRID, CameraViews.REAR, DiLink5MosaicLayout.CORNER_REAR, noFlip);
        assertCorner(CameraViews.Layout.DILINK5_GRID, CameraViews.LEFT, DiLink5MosaicLayout.CORNER_LEFT, noFlip);
    }

    @Test
    public void theCombinedViewHasNoPerCameraTile() {
        for (String camera : CAMERAS) {
            assertNull(camera, window(CameraViews.Layout.SINGLE_VIEW, camera));
        }
        assertNull(CameraViews.windowFor(null, PanoramicSlice.SLICE_1, CameraViews.Layout.STRIP));
        assertNull(CameraViews.windowFor(CameraRole.PANO_FRONT, null, CameraViews.Layout.STRIP));
        assertNull(CameraViews.windowFor(CameraRole.CABIN, PanoramicSlice.SLICE_1, CameraViews.Layout.DILINK4_CORNERS));
    }

    @Test
    public void layoutFollowsDiLink5ThenTheCameraLayoutMode() {
        assertEquals(CameraViews.Layout.DILINK5_GRID, CameraViews.layoutFor(true, 1));
        assertEquals(CameraViews.Layout.DILINK5_GRID, CameraViews.layoutFor(true, 0));
        assertEquals(CameraViews.Layout.DILINK4_CORNERS, CameraViews.layoutFor(false, 3));
        assertEquals(CameraViews.Layout.SINGLE_VIEW, CameraViews.layoutFor(false, 1));
        assertEquals(CameraViews.Layout.STRIP, CameraViews.layoutFor(false, 0));
        assertEquals(CameraViews.Layout.STRIP, CameraViews.layoutFor(false, 2));
    }

    // ── arguments and the "all" mosaic ───────────────────────────────────────────────────────────────────────

    @Test
    public void cameraArgumentsMapToTheFour360Roles() {
        assertSame(CameraRole.PANO_FRONT, CameraViews.roleFor("front"));
        assertSame(CameraRole.PANO_REAR, CameraViews.roleFor("rear"));
        assertSame(CameraRole.PANO_LEFT, CameraViews.roleFor("left"));
        assertSame(CameraRole.PANO_RIGHT, CameraViews.roleFor("right"));
        assertNull(CameraViews.roleFor("all"));
        assertNull(CameraViews.roleFor("cabin"));
        assertNull(CameraViews.roleFor(null));
        assertEquals("[front, rear, left, right, all]", CameraViews.CAMERAS.toString());
    }

    @Test
    public void mosaicUsesTheRecorderGridOrder() {
        assertArrayEquals(new String[] {"front", "right", "rear", "left"}, CameraViews.mosaicTiles());
        // Same corners the recorder paints the legacy slices into (PanoramicSlice cornerX/cornerY).
        String[] tiles = CameraViews.mosaicTiles();
        for (int q = 0; q < tiles.length; q++) {
            PanoramicSlice slice = CameraViews.sliceFor(CameraViews.roleFor(tiles[q]), null);
            int[] r = CameraViews.quadrantRect(q, 2, 2);
            assertEquals(tiles[q], slice.getCornerX(), r[0] / 2f, 0f);
            assertEquals(tiles[q], slice.getCornerY(), r[1] / 2f, 0f);
            assertEquals(q, CameraViews.mosaicQuadrant(tiles[q]));
        }
        assertEquals(-1, CameraViews.mosaicQuadrant("all"));
        tiles[0] = "changed";
        assertEquals("front", CameraViews.mosaicTiles()[0]);
    }

    @Test
    public void quadrantRectsSplitTheFrame() {
        assertArrayEquals(new int[] {0, 0, 640, 480}, CameraViews.quadrantRect(0, 1280, 960));
        assertArrayEquals(new int[] {640, 0, 640, 480}, CameraViews.quadrantRect(1, 1280, 960));
        assertArrayEquals(new int[] {0, 480, 640, 480}, CameraViews.quadrantRect(2, 1280, 960));
        assertArrayEquals(new int[] {640, 480, 640, 480}, CameraViews.quadrantRect(3, 1280, 960));
        // Odd sizes: the last row/column is dropped, never read past the edge.
        assertArrayEquals(new int[] {640, 360, 640, 360}, CameraViews.quadrantRect(3, 1281, 721));
    }

    // ── recorded clips: the sidecar grid ─────────────────────────────────────────────────────────────────────

    @Test
    public void clipQuadrantsComeFromTheSidecarGrid() {
        JSONArray recorder = new JSONArray().put("front").put("right").put("rear").put("left");
        assertEquals(0, CameraViews.gridQuadrant("front", recorder));
        assertEquals(1, CameraViews.gridQuadrant("right", recorder));
        assertEquals(2, CameraViews.gridQuadrant("rear", recorder));
        assertEquals(3, CameraViews.gridQuadrant("left", recorder));
        assertEquals(-1, CameraViews.gridQuadrant("all", recorder));

        JSONArray other = new JSONArray().put("rear").put("left").put("front").put("right");
        assertEquals(2, CameraViews.gridQuadrant("front", other));
        assertEquals(0, CameraViews.gridQuadrant("rear", other));
    }

    @Test
    public void onlyAFullFourCameraGridCounts() {
        assertTrue(CameraViews.isFourCameraGrid(new JSONArray().put("front").put("right").put("rear").put("left")));
        assertFalse(CameraViews.isFourCameraGrid(null));
        assertFalse(CameraViews.isFourCameraGrid(new JSONArray().put("front").put("right").put("rear")));
        assertFalse(CameraViews.isFourCameraGrid(new JSONArray().put("front").put("front").put("rear").put("left")));
        assertFalse(CameraViews.isFourCameraGrid(new JSONArray().put("front").put("cabin").put("rear").put("left")));
        // The dashcam layout's bottom cells are not a grid.
        assertFalse(CameraViews.isFourCameraGrid(new JSONArray().put("left").put("rear").put("right")));
        assertEquals(-1, CameraViews.gridQuadrant("front",
                new JSONArray().put("front").put("front").put("rear").put("left")));
    }

    private static ResolvedCameraConfig resolved(CameraProfile profile, Map<CameraRole, CameraSourceRef> mappings) {
        return new ResolvedCameraConfig(profile, profile.getId(), true, profile.getPanoCameraId(),
                profile.getPanoWidth(), profile.getPanoHeight(), profile.getPanoSurfaceMode(), false, true, false,
                mappings != null ? mappings : profile.getDefaultRoleMappings());
    }

    private static void assertStrip(String what, Map<CameraRole, CameraSourceRef> order, String camera,
                                    PanoramicSlice expected, float offset) {
        CameraRole role = CameraViews.roleFor(camera);
        PanoramicSlice slice = CameraViews.sliceFor(role, order);
        assertSame(what + " " + camera, expected, slice);
        CameraViews.Window w = CameraViews.windowFor(role, slice, CameraViews.Layout.STRIP);
        assertFalse(what + " " + camera, w.corner);
        assertEquals(what + " " + camera, offset, w.stripOffsetX, 0f);
    }

    private static void assertCorner(CameraViews.Layout layout, String camera, float[] corner, float[] flip) {
        CameraViews.Window w = window(layout, camera);
        assertTrue(camera, w.corner);
        assertEquals(camera + " x", corner[0], w.cornerX, 0f);
        assertEquals(camera + " y", corner[1], w.cornerY, 0f);
        assertEquals(camera + " flip x", flip[0], w.flipX, 0f);
        assertEquals(camera + " flip y", flip[1], w.flipY, 0f);
        assertEquals(camera + " strip", CameraViews.sliceFor(CameraViews.roleFor(camera), null).getStripOffsetX(),
                w.stripOffsetX, 0f);
    }

    /** The window of {@code camera} under the DiLink 5 / legacy profile order (what both resolve to). */
    private static CameraViews.Window window(CameraViews.Layout layout, String camera) {
        CameraRole role = CameraViews.roleFor(camera);
        Map<CameraRole, CameraSourceRef> order =
                CameraViews.orderOf(resolved(CameraProfiles.get(CameraProfiles.PROFILE_DILINK5_SEALION7), null));
        return CameraViews.windowFor(role, CameraViews.sliceFor(role, order), layout);
    }
}
