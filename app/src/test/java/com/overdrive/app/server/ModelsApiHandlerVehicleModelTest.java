package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class ModelsApiHandlerVehicleModelTest {

    @Test
    public void resolvesTheConfiguredModelToItsManifestName() throws Exception {
        JSONObject manifest = new JSONObject().put("models", new JSONArray().put(
                new JSONObject().put("id", "seal").put("name", "BYD Seal")));

        assertEquals("BYD Seal", ModelsApiHandler.modelNameForId(manifest, "seal"));
    }

    @Test
    public void leavesUnsetUnknownAndUnnamedModelsUnavailable() throws Exception {
        JSONObject manifest = new JSONObject().put("models", new JSONArray()
                .put(new JSONObject().put("id", "seal").put("name", "BYD Seal"))
                .put(new JSONObject().put("id", "unnamed")));

        assertNull(ModelsApiHandler.modelNameForId(manifest, null));
        assertNull(ModelsApiHandler.modelNameForId(manifest, "unknown"));
        assertNull(ModelsApiHandler.modelNameForId(manifest, "unnamed"));
    }
}
