package com.overdrive.app.safekeep.dest;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class OneDriveDestinationTest {

    @Test
    public void uploadSessionBodyOmitsFileSize() throws Exception {
        // OneDrive refuses every upload session that names item.fileSize (400 invalidRequest).
        JSONObject item = OneDriveDestination.sessionBody().getJSONObject("item");
        assertFalse(item.has("fileSize"));
        assertEquals("replace", item.getString("@microsoft.graph.conflictBehavior"));
        assertEquals(1, item.length());
    }

    @Test
    public void expiredUploadSessionIsANewSessionNotASignIn() {
        // The session URL gets no account token: its 401 "expiredToken" is the session's own
        // token expiring (#2474), so it must start a new session instead of asking to reconnect.
        assertTrue(OneDriveDestination.sessionUrlGone(401));
        assertTrue(OneDriveDestination.sessionUrlGone(404));
        for (int code : new int[] {200, 202, 400, 403, 409, 416, 429, 500, 503, 507}) {
            assertFalse(String.valueOf(code), OneDriveDestination.sessionUrlGone(code));
        }
    }
}
