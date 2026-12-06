package com.overdrive.app.safekeep.dest;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public class OneDriveDestinationTest {

    @Test
    public void uploadSessionBodyOmitsFileSize() throws Exception {
        // OneDrive refuses every upload session that names item.fileSize (400 invalidRequest).
        JSONObject item = OneDriveDestination.sessionBody().getJSONObject("item");
        assertFalse(item.has("fileSize"));
        assertEquals("replace", item.getString("@microsoft.graph.conflictBehavior"));
        assertEquals(1, item.length());
    }
}
