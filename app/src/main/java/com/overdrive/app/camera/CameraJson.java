package com.overdrive.app.camera;

import org.json.JSONException;
import org.json.JSONObject;

/** Shared JSON field writing for camera configuration models. */
final class CameraJson {
    private CameraJson() {}

    static void putSafely(JSONObject object, String key, Object value) {
        try {
            object.put(key, value);
        } catch (JSONException e) {
            throw new IllegalStateException("Failed to write JSON field '" + key + "'", e);
        }
    }
}
