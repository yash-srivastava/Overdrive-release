package com.overdrive.app.mcp.tools;

import com.overdrive.app.camera.CameraRole;
import com.overdrive.app.camera.CameraSourceRef;
import com.overdrive.app.camera.CameraVirtualView;
import com.overdrive.app.camera.Dilink4Constants;
import com.overdrive.app.camera.PanoramicSlice;
import com.overdrive.app.camera.ResolvedCameraConfig;
import com.overdrive.app.camera.dilink5.DiLink5MosaicLayout;

import org.json.JSONArray;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Where each camera's picture is, taken from the camera code rather than guessed. Pure JVM.
 *
 * <p>Live tiles follow the recorder, so "front" is the tile the car's recordings show top-left: a role picks its
 * slice through the resolved camera config ({@code ResolvedCameraConfig.getSliceForRole}: the profile's order, the
 * owner's saved remap on strip cars, the HAL's order on camera2), DiLink 4 places roles by
 * {@link Dilink4Constants}, and DiLink 5 by {@link DiLink5MosaicLayout} (the samplers of
 * {@code CameraPreviewHelper.highResSliceJpeg}). Recorded clips use the grid their sidecar names
 * ({@code LensTag.buildGrid}).
 */
public final class CameraViews {

    public static final String FRONT = "front";
    public static final String REAR = "rear";
    public static final String LEFT = "left";
    public static final String RIGHT = "right";
    public static final String ALL = "all";

    /** Values of the {@code camera} argument. */
    public static final Set<String> CAMERAS = Collections.unmodifiableSet(
            new LinkedHashSet<>(Arrays.asList(FRONT, REAR, LEFT, RIGHT, ALL)));

    /** Tiles of the "all" mosaic, top-left, top-right, bottom-left, bottom-right: the recorder's grid order. */
    private static final String[] MOSAIC_TILES = {FRONT, RIGHT, REAR, LEFT};

    private static final CameraRole[] PANO_ROLES = {
        CameraRole.PANO_FRONT, CameraRole.PANO_RIGHT, CameraRole.PANO_REAR, CameraRole.PANO_LEFT
    };

    /** How the live camera texture is laid out ({@code PanoramicCameraGpu.getCameraLayoutMode()}). */
    public enum Layout {
        /** Four cameras side by side in one strip (layout 0: legacy, camera2, DiLink 100). */
        STRIP,
        /** DiLink 4 2x2 producer frame, a corner and a flip per camera (layout 3). */
        DILINK4_CORNERS,
        /** DiLink 5 native 2x2 mosaic. */
        DILINK5_GRID,
        /** One combined picture with no per-camera map (layout 1 outside DiLink 5: passive mode). */
        SINGLE_VIEW
    }

    /** Where one camera tile is sampled: a strip offset, or a corner with flips. */
    public static final class Window {
        public final float stripOffsetX;
        public final boolean corner;
        public final float cornerX;
        public final float cornerY;
        public final float flipX;
        public final float flipY;

        private Window(float stripOffsetX, boolean corner, float cornerX, float cornerY, float flipX, float flipY) {
            this.stripOffsetX = stripOffsetX;
            this.corner = corner;
            this.cornerX = cornerX;
            this.cornerY = cornerY;
            this.flipX = flipX;
            this.flipY = flipY;
        }

        static Window strip(float stripOffsetX) {
            return new Window(stripOffsetX, false, Float.NaN, Float.NaN, 0f, 0f);
        }

        static Window corner(float stripOffsetX, float cornerX, float cornerY, float flipX, float flipY) {
            return new Window(stripOffsetX, true, cornerX, cornerY, flipX, flipY);
        }
    }

    private CameraViews() {}

    /** The mosaic order as a fresh array (top-left, top-right, bottom-left, bottom-right). */
    public static String[] mosaicTiles() {
        return MOSAIC_TILES.clone();
    }

    /** The 360 role of a camera argument; null for "all" or anything else. */
    public static CameraRole roleFor(String camera) {
        if (FRONT.equals(camera)) return CameraRole.PANO_FRONT;
        if (REAR.equals(camera)) return CameraRole.PANO_REAR;
        if (LEFT.equals(camera)) return CameraRole.PANO_LEFT;
        if (RIGHT.equals(camera)) return CameraRole.PANO_RIGHT;
        return null;
    }

    /** As {@code CameraPreviewHelper.highResSliceJpeg}: DiLink 5 first, then the camera's layout mode. */
    public static Layout layoutFor(boolean diLink5Enabled, int cameraLayoutMode) {
        if (diLink5Enabled) return Layout.DILINK5_GRID;
        if (cameraLayoutMode == 3) return Layout.DILINK4_CORNERS;
        if (cameraLayoutMode == 1) return Layout.SINGLE_VIEW;
        return Layout.STRIP;
    }

    /** The role → slice order the recorder uses, from a resolved camera config; null when there is none. */
    public static Map<CameraRole, CameraSourceRef> orderOf(ResolvedCameraConfig resolved) {
        if (resolved == null) return null;
        EnumMap<CameraRole, CameraSourceRef> order = new EnumMap<>(CameraRole.class);
        for (CameraRole role : PANO_ROLES) {
            PanoramicSlice slice = resolved.getSliceForRole(role);
            if (slice != null) order.put(role, CameraSourceRef.panoramicSlice(slice));
        }
        return order;
    }

    /**
     * The slice that shows {@code role} in {@code order} (see {@link #orderOf}); the legacy order (front slice 4,
     * right 3, rear 1, left 2) for a role the order doesn't name.
     */
    public static PanoramicSlice sliceFor(CameraRole role, Map<CameraRole, CameraSourceRef> order) {
        if (role == null) return null;
        if (order != null) {
            CameraSourceRef ref = order.get(role);
            PanoramicSlice slice = ref != null ? ref.getPanoramicSlice() : null;
            if (slice != null) return slice;
        }
        return PanoramicSlice.fromLegacyView(viewFor(role));
    }

    /**
     * Where {@code role}, shown by {@code slice}, is sampled in {@code layout}; null for {@link Layout#SINGLE_VIEW}
     * (no per-camera tile). DiLink 4 goes by role, as the recorder's producer layout does.
     */
    public static Window windowFor(CameraRole role, PanoramicSlice slice, Layout layout) {
        if (role == null || slice == null || layout == null) return null;
        switch (layout) {
            case DILINK5_GRID:
                return Window.corner(slice.getStripOffsetX(), slice.getCornerX(),
                        DiLink5MosaicLayout.tileV(slice.getCornerY()), 0f, 0f);
            case DILINK4_CORNERS: {
                float[] corner;
                float[] flip;
                switch (role) {
                    case PANO_FRONT:
                        corner = Dilink4Constants.CORNER_FRONT;
                        flip = Dilink4Constants.FLIP_FRONT;
                        break;
                    case PANO_RIGHT:
                        corner = Dilink4Constants.CORNER_RIGHT;
                        flip = Dilink4Constants.FLIP_RIGHT;
                        break;
                    case PANO_REAR:
                        corner = Dilink4Constants.CORNER_REAR;
                        flip = Dilink4Constants.FLIP_REAR;
                        break;
                    case PANO_LEFT:
                        corner = Dilink4Constants.CORNER_LEFT;
                        flip = Dilink4Constants.FLIP_LEFT;
                        break;
                    default:
                        return null;
                }
                return Window.corner(slice.getStripOffsetX(), corner[0], corner[1], flip[0], flip[1]);
            }
            case STRIP:
                return Window.strip(slice.getStripOffsetX());
            case SINGLE_VIEW:
            default:
                return null;
        }
    }

    /** True when {@code tiles} names each of the four cameras exactly once (a sidecar grid block). */
    public static boolean isFourCameraGrid(JSONArray tiles) {
        if (tiles == null || tiles.length() != 4) return false;
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < 4; i++) {
            String t = tiles.optString(i, "");
            if (roleFor(t) == null || !seen.add(t)) return false;
        }
        return true;
    }

    /** Quadrant (0 top-left, 1 top-right, 2 bottom-left, 3 bottom-right) of {@code camera} in a grid; -1 if absent. */
    public static int gridQuadrant(String camera, JSONArray tiles) {
        if (camera == null || !isFourCameraGrid(tiles)) return -1;
        for (int i = 0; i < 4; i++) {
            if (camera.equals(tiles.optString(i, ""))) return i;
        }
        return -1;
    }

    /** Quadrant of {@code camera} in the "all" mosaic this tool composes; -1 for anything else. */
    public static int mosaicQuadrant(String camera) {
        for (int i = 0; i < MOSAIC_TILES.length; i++) {
            if (MOSAIC_TILES[i].equals(camera)) return i;
        }
        return -1;
    }

    /** {@code {x, y, width, height}} of quadrant {@code q} (0..3) in a {@code width}x{@code height} frame. */
    public static int[] quadrantRect(int q, int width, int height) {
        int qw = Math.max(1, width / 2);
        int qh = Math.max(1, height / 2);
        int x = (q == 1 || q == 3) ? qw : 0;
        int y = (q == 2 || q == 3) ? qh : 0;
        return new int[] {x, y, qw, qh};
    }

    private static CameraVirtualView viewFor(CameraRole role) {
        switch (role) {
            case PANO_RIGHT:
                return CameraVirtualView.RIGHT;
            case PANO_REAR:
                return CameraVirtualView.REAR;
            case PANO_LEFT:
                return CameraVirtualView.LEFT;
            case PANO_FRONT:
            default:
                return CameraVirtualView.FRONT;
        }
    }
}
