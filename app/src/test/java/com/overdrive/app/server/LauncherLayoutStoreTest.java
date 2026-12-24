package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class LauncherLayoutStoreTest {
    private JSONObject doc() throws Exception {
        JSONObject d = LauncherLayoutStore.defaults();
        d.getJSONObject("profiles").getJSONObject("park")
                .put("bar", new JSONArray().put("com.example.app"))
                .put("items", new JSONArray().put(new JSONObject()
                        .put("type", "pane").put("id", "maps").put("x", 0).put("y", 0).put("w", 6).put("h", 8)));
        return d;
    }

    @Test public void validDocumentNormalises() throws Exception {
        JSONObject clean = LauncherLayoutStore.validate(doc());
        assertEquals("maps", clean.getJSONObject("profiles").getJSONObject("park")
                .getJSONArray("items").getJSONObject(0).getString("id"));
    }

    @Test public void outOfBoundsItemRejected() throws Exception {
        JSONObject d = doc();
        d.getJSONObject("profiles").getJSONObject("park").getJSONArray("items")
                .getJSONObject(0).put("x", 10);
        assertThrows(IllegalArgumentException.class, () -> LauncherLayoutStore.validate(d));
    }

    @Test public void duplicateItemAndBadBarRejected() throws Exception {
        JSONObject d = doc();
        JSONArray items = d.getJSONObject("profiles").getJSONObject("park").getJSONArray("items");
        items.put(new JSONObject(items.getJSONObject(0).toString()));
        assertThrows(IllegalArgumentException.class, () -> LauncherLayoutStore.validate(d));
        JSONObject e = doc();
        e.getJSONObject("profiles").getJSONObject("drive").put("bar", new JSONArray().put("not a package"));
        assertThrows(IllegalArgumentException.class, () -> LauncherLayoutStore.validate(e));
    }
}
