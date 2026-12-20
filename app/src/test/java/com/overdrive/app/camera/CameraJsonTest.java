package com.overdrive.app.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

public class CameraJsonTest {
    @Test
    public void writesValuesAndPreservesNullRemoval() throws JSONException {
        JSONObject object = new JSONObject();
        CameraJson.putSafely(object, "id", "camera");
        CameraJson.putSafely(object, "count", 2);
        CameraJson.putSafely(object, "enabled", true);
        CameraJson.putSafely(object, "optional", "value");
        CameraJson.putSafely(object, "optional", null);

        assertEquals("camera", object.getString("id"));
        assertEquals(2, object.getInt("count"));
        assertTrue(object.getBoolean("enabled"));
        assertFalse(object.has("optional"));
    }

    @Test
    public void wrapsInvalidValuesWithFieldNameAndOriginalCause() {
        JSONObject object = new JSONObject();
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> CameraJson.putSafely(object, "offsetX", Double.NaN));

        assertEquals("Failed to write JSON field 'offsetX'", error.getMessage());
        assertTrue(error.getCause() instanceof JSONException);
        assertFalse(object.has("offsetX"));
    }

    @Test
    public void directAndPanoramicSourcesKeepTheirJsonRoundTrip() throws JSONException {
        JSONObject direct = CameraSourceRef.direct(2).toJson();
        assertEquals(2, direct.getInt("cameraId"));
        assertFalse(direct.has("slice"));
        assertEquals("direct:2", CameraSourceRef.fromJson(direct).getStableId());

        JSONObject pano = CameraSourceRef.panoramicSlice(PanoramicSlice.SLICE_4).toJson();
        assertEquals("slice4", pano.getString("slice"));
        assertFalse(pano.has("cameraId"));
        assertEquals("panoSlice:slice4", CameraSourceRef.fromJson(pano).getStableId());
    }
}
